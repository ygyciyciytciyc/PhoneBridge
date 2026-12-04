#define FUSE_USE_VERSION 35
#include <fuse3/fuse.h>
#include <QtCore>
#include <QtNetwork/QLocalSocket>
#include <algorithm>
#include <cerrno>
#include <csignal>
#include <fcntl.h>
#include <linux/fs.h>
#include <poll.h>
#include <thread>
#include <unistd.h>

namespace {
using Obj = QJsonObject;
constexpr int blockSize = 64 * 1024;
struct Block { QByteArray data; QString version; };
struct Mount {
  QString socket, lease;
  QCache<QString, Block> cache{16 * 1024 * 1024};
  pthread_t mainThread = pthread_self();
  std::atomic<bool> quitting = false;
  std::thread lifetime;

  Obj call(QString method, Obj p) {
    QLocalSocket s;
    s.connectToServer(socket);
    if (!s.waitForConnected(1500)) return {{"errno", ENOTCONN}};
    p["lease"] = lease;
    Obj packet{{"op", method}, {"payload", p}};
    s.write(QJsonDocument(packet).toJson(QJsonDocument::Compact) + '\n');
    s.flush();
    QDeadlineTimer deadline(12000);
    while (!s.canReadLine()) {
      if (s.bytesAvailable() > 160000 || deadline.hasExpired() ||
          (!s.waitForReadyRead(deadline.remainingTime()) && !s.canReadLine()))
        return {{"errno", ENOTCONN}};
    }
    const auto doc = QJsonDocument::fromJson(s.readLine());
    return doc.isObject() ? doc.object() : Obj{{"errno", EIO}};
  }
  int request(QString op, Obj p, Obj *out = nullptr) {
    p["op"] = op;
    auto result = call("files.mount.rpc", p);
    const int error = result["errno"].toInt();
    if (error) { cache.clear(); return -qBound(1, error, 4095); }
    const int mib = qBound(0, result["cacheMiB"].toInt(), 256);
    cache.setMaxCost(mib * 1024 * 1024);
    if (out) *out = result;
    return 0;
  }
};
Mount &mount() { return *static_cast<Mount *>(fuse_get_context()->private_data); }
Obj at(const char *path) {
  const QByteArrayView name(path);
  return {{"path", name.isValidUtf8() ? QString::fromUtf8(name) : QString()}};
}
Obj file(fuse_file_info *fi) { return {{"handle", qint64(fi->fh)}}; }
void *initialize(fuse_conn_info *conn, fuse_config *cfg) {
  auto &m = mount();
  cfg->entry_timeout = cfg->attr_timeout = cfg->negative_timeout = 0;
  cfg->direct_io = 1;
  conn->max_write = std::min(conn->max_write, unsigned(blockSize));
  conn->want &= ~FUSE_CAP_WRITEBACK_CACHE;
  const auto ready = m.call("files.mount.ready", {});
  if (!ready["ok"].toBool()) { fuse_exit(fuse_get_context()->fuse); return &m; }
  m.lifetime = std::thread([&m] {
    // systemd-run --pipe passes the daemon's stdin pipe to this process.
    pollfd input{STDIN_FILENO, POLLIN, 0};
    while (!m.quitting) {
      const auto n = poll(&input, 1, 150);
      if (n > 0) { pthread_kill(m.mainThread, SIGTERM); break; }
      if (n < 0 && errno != EINTR) break;
    }
  });
  return &m;
}
int attributes(const char *path, struct stat *st, fuse_file_info *) {
  Obj r;
  const int e = mount().request("stat", at(path), &r);
  if (e) return e;
  const bool dir = r["dir"].toBool();
  *st = {};
  st->st_mode = (dir ? S_IFDIR | 0500 : S_IFREG | 0400) | (r["write"].toBool() ? 0200 : 0);
  st->st_uid = getuid(); st->st_gid = getgid(); st->st_nlink = dir ? 2 : 1;
  st->st_size = r["size"].toInteger(); st->st_blocks = st->st_size / 512 + (st->st_size % 512 != 0);
  const auto ms = r["mtime"].toInteger();
  st->st_mtim = {ms / 1000, (ms % 1000) * 1000000};
  st->st_atim = st->st_ctim = st->st_mtim;
  return 0;
}
int directory(const char *path, void *buf, fuse_fill_dir_t fill, off_t off, fuse_file_info *, fuse_readdir_flags) {
  if (off < 0) return -EINVAL;
  const auto flags = static_cast<fuse_fill_dir_flags>(0);
  if (off == 0 && fill(buf, ".", nullptr, 1, flags)) return 0;
  if (off <= 1 && fill(buf, "..", nullptr, 2, flags)) return 0;
  qint64 start = std::max<off_t>(0, off - 2);
  while (true) {
    auto p = at(path); p["start"] = start;
    Obj r;
    if (int e = mount().request("list", p, &r)) return e;
    const auto names = r["names"].toArray(), cookies = r["cookies"].toArray();
    if (names.size() != cookies.size()) return -EIO;
    for (qsizetype i = 0; i < names.size(); ++i) {
      const auto n = names[i].toString().toUtf8();
      if (n.isEmpty() || n.contains('/') || n.contains('\0') || n == "." || n == "..") return -EIO;
      if (fill(buf, n.constData(), nullptr, cookies[i].toInteger() + 2, flags)) return 0;
    }
    const auto next = r["next"].toInteger(-1);
    if (next < 0) return 0;
    if (next <= start) return -EIO;
    start = next;
  }
}
int openFile(const char *path, fuse_file_info *fi, bool create) {
  auto p = at(path);
  const auto access = fi->flags & O_ACCMODE;
  p["read"] = access != O_WRONLY; p["write"] = access != O_RDONLY; p["truncate"] = bool(fi->flags & O_TRUNC);
  Obj r;
  if (int e = mount().request(create ? "create" : "open", p, &r)) return e;
  fi->fh = r["handle"].toInteger();
  fi->direct_io = 1;
  return fi->fh ? 0 : -EIO;
}
int readFile(const char *, char *dest, size_t size, off_t off, fuse_file_info *fi) {
  auto &m = mount();
  size_t total = 0;
  if (off < 0 || size > size_t(INT_MAX) || off > INT64_MAX - qint64(size)) return -EINVAL;
  while (total < size) {
    const auto position = qint64(off + total);
    const bool caching = m.cache.maxCost() > 0;
    const int skip = caching ? position % blockSize : 0;
    const auto base = position - skip;
    const int length = caching ? blockSize : std::min<size_t>(size - total, blockSize);
    const auto key = QString::number(fi->fh) + "/" + QString::number(base);
    auto p = file(fi);
    p["offset"] = base; p["length"] = length;
    Block previous;
    if (auto *b = m.cache.object(key)) { previous = *b; p["version"] = b->version; }
    Obj r;
    if (int e = m.request("read", p, &r)) return total ? int(total) : e;
    QByteArray data;
    if (r["unchanged"].toBool()) {
      if (previous.version.isEmpty()) return -EIO;
      data = previous.data;
    } else {
      auto decoded = QByteArray::fromBase64Encoding(r["data"].toString().toLatin1(), QByteArray::AbortOnBase64DecodingErrors);
      if (!r["data"].isString() || !decoded || decoded.decoded.size() > length) return -EIO;
      data = std::move(decoded.decoded);
      const auto version = r["version"].toString();
      if (caching && m.cache.maxCost() && !version.isEmpty() && !data.isEmpty())
        m.cache.insert(key, new Block{data, version}, data.size() + 256);
    }
    const int count = std::min<qint64>(size - total, qMax<qint64>(0, data.size() - skip));
    if (count) memcpy(dest + total, data.constData() + skip, count);
    total += count;
    if (!count || data.size() < length) break;
  }
  return int(total);
}
int writeFile(const char *, const char *src, size_t size, off_t off, fuse_file_info *fi) {
  if (off < 0 || size > size_t(INT_MAX) || off > INT64_MAX - qint64(size)) return -EINVAL;
  mount().cache.clear();
  size_t total = 0;
  while (total < size) {
    const auto n = std::min<size_t>(size - total, blockSize);
    auto p = file(fi);
    p["offset"] = qint64(off + total);
    p["data"] = QString::fromLatin1(QByteArray::fromRawData(src + total, n).toBase64());
    Obj r;
    if (int e = mount().request("write", p, &r)) return total ? int(total) : e;
    const auto count = r["count"].toInteger(-1);
    if (count <= 0 || size_t(count) > n) return total ? int(total) : -EIO;
    total += count;
  }
  return int(total);
}
int renameFile(const char *from, const char *to, unsigned flags) {
  if (flags & ~RENAME_NOREPLACE) return -EOPNOTSUPP;
  auto p = at(from); p["to"] = at(to)["path"]; p["noReplace"] = bool(flags & RENAME_NOREPLACE);
  mount().cache.clear();
  return mount().request("rename", p);
}
int resize(const char *path, off_t size, fuse_file_info *fi) {
  auto p = at(path); p["offset"] = qint64(size);
  if (fi) p["handle"] = qint64(fi->fh);
  mount().cache.clear();
  return mount().request("truncate", p);
}
int space(const char *, struct statvfs *s) {
  Obj r;
  if (int e = mount().request("space", {}, &r)) return e;
  *s = {};
  s->f_bsize = s->f_frsize = r["block"].toInteger();
  s->f_blocks = r["blocks"].toInteger(); s->f_bfree = r["free"].toInteger(); s->f_bavail = r["available"].toInteger();
  s->f_namemax = 255;
  return 0;
}
} // namespace
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  if (argc != 4) return 2;
  Mount m;
  m.socket = QFile::decodeName(argv[1]); m.lease = QString::fromLatin1(argv[2]);
  fuse_operations ops{};
  ops.init = initialize; ops.getattr = attributes; ops.readdir = directory; ops.statfs = space;
  ops.open = [](const char *p, fuse_file_info *f) { return openFile(p, f, false); };
  ops.create = [](const char *p, mode_t, fuse_file_info *f) { return openFile(p, f, true); };
  ops.read = readFile; ops.write = writeFile; ops.rename = renameFile; ops.truncate = resize;
  ops.mkdir = [](const char *p, mode_t) { return mount().request("mkdir", at(p)); };
  ops.unlink = [](const char *p) { return mount().request("unlink", at(p)); };
  ops.rmdir = [](const char *p) { return mount().request("rmdir", at(p)); };
  ops.release = [](const char *, fuse_file_info *f) { return mount().request("close", file(f)); };
  ops.fsync = [](const char *, int, fuse_file_info *f) { return mount().request("fsync", file(f)); };
  char foreground[] = "-f", single[] = "-s", option[] = "-o";
  char options[] = "fsname=PhoneBridge,subtype=phonebridge,default_permissions,nodev,nosuid,noexec,auto_unmount";
  char *args[]{argv[0], foreground, single, option, options, argv[3], nullptr};
  const auto rc = fuse_main(6, args, &ops, &m);
  m.quitting = true;
  if (m.lifetime.joinable()) m.lifetime.join();
  return rc;
}
