#include "clip_content.hpp"
#include "ext-data-control-v1-client.h"
#include "wlr-data-control-unstable-v1-client.h"
#include <QGuiApplication>
#include <QTextDocumentFragment>
#include <cstdio>
#include <fcntl.h>
#include <memory>
#include <poll.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>
#include <wayland-client.h>

namespace {
constexpr auto marker = "application/x-phonebridge-clipboard-id";
void line(const Obj &value) {
  auto b = bytes(value);
  fwrite(b.constData(), 1, b.size(), stdout);
  fputc('\n', stdout);
  fflush(stdout);
}
bool safeMime(const QString &s) {
  return s.size() <= 128 && !s.contains(QChar::Null);
}
QString decoded(const QByteArray &b) {
  auto s = QString::fromUtf8(b);
  return s.toUtf8() == b ? s : QString();
}
QByteArray readFd(int fd, int max) {
  QFile f;
  if (!f.open(fd, QIODevice::ReadOnly, QFileDevice::AutoCloseHandle))
    throw std::runtime_error("clipboard pipe");
  QByteArray out;
  QDeadlineTimer deadline(3500);
  while (!deadline.hasExpired()) {
    pollfd p{fd, POLLIN, 0};
    if (poll(&p, 1, int(deadline.remainingTime())) <= 0)
      break;
    char buf[16384];
    const auto n = ::read(fd, buf, sizeof(buf));
    if (n == 0)
      return out;
    if (n < 0) {
      if (errno == EINTR || errno == EAGAIN)
        continue;
      break;
    }
    if (out.size() + n > max)
      break;
    out.append(buf, n);
  }
  throw std::runtime_error("Clipboard item is unavailable or too large");
}
QByteArray getFile(const QString &path, int left) {
  const int fd = ::open(QFile::encodeName(path),
                        O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
  if (fd < 0)
    throw std::runtime_error("Unreadable file");
  QFile file;
  if (!file.open(fd, QIODevice::ReadOnly, QFileDevice::AutoCloseHandle)) {
    ::close(fd);
    throw std::runtime_error("Unreadable file");
  }
  struct stat st{};
  if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size > left)
    throw std::runtime_error("Not a supported clipboard file");
  auto data = file.read(left + 1);
  if (data.size() != st.st_size || data.size() > left)
    throw std::runtime_error("File changed");
  return data;
}
QString plain(const QStringList &mimes) {
  for (const auto &m :
       {"text/plain;charset=utf-8", "text/plain", "UTF8_STRING"})
    if (mimes.contains(m))
      return m;
  return {};
}
using Read = std::function<QByteArray(const QString &, int)>;
Obj capture(const QStringList &mimes, const Read &read) {
  for (const auto &m : mimes)
    if (m.contains("passwordManagerHint", Qt::CaseInsensitive) ||
        m.contains("password-manager", Qt::CaseInsensitive))
      return {};
  const auto pt = plain(mimes);
  if (mimes.contains("text/uri-list")) {
    const auto lines = read("text/uri-list", Clip::textLimit).split('\n');
    Arr files;
    qsizetype left = Clip::binaryLimit;
    QStringList links;
    for (auto row : lines) {
      row = row.trimmed();
      if (row.isEmpty() || row.startsWith('#'))
        continue;
      const auto u = QUrl::fromEncoded(row, QUrl::StrictMode);
      if (!u.isValid() || files.size() + links.size() >= 8)
        return {};
      if (!u.isLocalFile()) {
        if (u.scheme() != "https" && u.scheme() != "http")
          return {};
        links << u.toString();
        continue;
      }
      if (!u.host().isEmpty() && u.host() != "localhost")
        return {};
      const QString path = u.toLocalFile();
      if (!QDir::isAbsolutePath(path))
        return {};
      const auto b = getFile(path, int(left));
      left -= b.size();
      const auto name = QFileInfo(path).fileName();
      files.append(
          Obj{{"name", name},
              {"mime", QMimeDatabase()
                           .mimeTypeForFile(name, QMimeDatabase::MatchExtension)
                           .name()},
              {"data", QString::fromLatin1(b.toBase64())}});
    }
    if (!files.isEmpty() && links.isEmpty())
      return Clip::parse({{"clip", Obj{{"files", files}}}});
    if (files.isEmpty() && !links.isEmpty())
      return Clip::parse({{"text", links.join('\n')}});
    return {};
  }
  for (const auto &m : {"image/png", "image/jpeg", "image/webp", "image/gif"})
    if (mimes.contains(m)) {
      const auto b = read(m, Clip::binaryLimit);
      const QString ext = QString(m).section('/', 1);
      return Clip::parse(
          {{"clip",
            Obj{{"image", true},
                {"files",
                 Arr{Obj{{"name", "Clipboard." + ext},
                         {"mime", m},
                         {"data", QString::fromLatin1(b.toBase64())}}}}}}});
    }
  QString html, text;
  if (mimes.contains("text/html"))
    html = decoded(read("text/html", Clip::htmlLimit));
  if (!pt.isEmpty())
    text = decoded(read(pt, Clip::textLimit));
  if (!html.isEmpty() && (text.isEmpty() || text == html))
    text = QTextDocumentFragment::fromHtml(html).toPlainText();
  return Clip::parse({{"clip", Obj{{"text", text}, {"html", html}}}});
}
using Parts = QMap<QString, QByteArray>;
Parts representations(const Obj &c, const QString &id, const QString &dir) {
  Parts parts;
  parts[marker] = id.toLatin1();
  if (c.contains("text")) {
    const auto b = c["text"].toString().toUtf8();
    parts["text/plain;charset=utf-8"] = b;
    parts["text/plain"] = b;
    parts["UTF8_STRING"] = b;
    if (c.contains("html"))
      parts["text/html"] = c["html"].toString().toUtf8();
  } else if (c["image"].toBool()) {
    auto f = c["files"].toArray().first().toObject();
    parts[f["mime"].toString()] =
        QByteArray::fromBase64(f["data"].toString().toLatin1());
  } else {
    int i = 0;
    QByteArray refs;
    for (const auto &entry : c["files"].toArray()) {
      const auto f = entry.toObject();
      const auto folder =
          privateDir(privateDir(dir + "/" + id) + "/" + QString::number(i++));
      const auto path = folder + "/" + f["name"].toString();
      saveFile(path, QByteArray::fromBase64(f["data"].toString().toLatin1()));
      refs += QUrl::fromLocalFile(path).toEncoded() + "\r\n";
    }
    parts["text/uri-list"] = refs;
  }
  return parts;
}

// Both standardized and wlroots data-control expose the same offer, selection
// and source lifecycle.
#define ADAPTER(Name, Prefix)                                                  \
  struct Name {                                                                \
    using Manager = Prefix##_data_control_manager_v1;                          \
    using Device = Prefix##_data_control_device_v1;                            \
    using Offer = Prefix##_data_control_offer_v1;                              \
    using Source = Prefix##_data_control_source_v1;                            \
    using DL = Prefix##_data_control_device_v1_listener;                       \
    using OL = Prefix##_data_control_offer_v1_listener;                        \
    using SL = Prefix##_data_control_source_v1_listener;                       \
    static constexpr auto iface = &Prefix##_data_control_manager_v1_interface; \
    static constexpr auto get =                                                \
        Prefix##_data_control_manager_v1_get_data_device;                      \
    static constexpr auto create =                                             \
        Prefix##_data_control_manager_v1_create_data_source;                   \
    static constexpr auto deviceListen =                                       \
        Prefix##_data_control_device_v1_add_listener;                          \
    static constexpr auto offerListen =                                        \
        Prefix##_data_control_offer_v1_add_listener;                           \
    static constexpr auto sourceListen =                                       \
        Prefix##_data_control_source_v1_add_listener;                          \
    static constexpr auto select =                                             \
        Prefix##_data_control_device_v1_set_selection;                         \
    static constexpr auto receive = Prefix##_data_control_offer_v1_receive;    \
    static constexpr auto offer = Prefix##_data_control_source_v1_offer;       \
    static constexpr auto destroy = Prefix##_data_control_offer_v1_destroy;    \
  };
ADAPTER(Ext, ext)
ADAPTER(Wlr, zwlr)
struct Globals {
  wl_display *display{};
  wl_registry *registry{};
  uint32_t seat = 0, ext = 0, wlr = 0;
  static void add(void *p, wl_registry *, uint32_t id, const char *name,
                  uint32_t) {
    auto &g = *static_cast<Globals *>(p);
    const QByteArray n(name);
    if (n == "wl_seat" && !g.seat)
      g.seat = id;
    else if (n == Ext::iface->name)
      g.ext = id;
    else if (n == Wlr::iface->name)
      g.wlr = id;
  }
};
template <typename P> struct Session {
  using D = typename P::Device;
  using O = typename P::Offer;
  using S = typename P::Source;
  Globals &g;
  QString mode, id;
  Parts parts;
  QHash<O *, QStringList> offers;
  O *current = nullptr;
  bool done = false;
  int code = 0;
  QByteArray read(O *o, const QString &m, int cap) {
    int fd[2];
    if (pipe2(fd, O_CLOEXEC) != 0)
      throw std::runtime_error("Clipboard pipe");
    P::receive(o, m.toUtf8().constData(), fd[1]);
    ::close(fd[1]);
    wl_display_flush(g.display);
    return readFd(fd[0], cap);
  }
  static void offered(void *p, D *, O *o) {
    auto &self = *static_cast<Session *>(p);
    self.offers.insert(o, {});
    static const typename P::OL l{[](void *v, O *x, const char *m) {
      auto &items = static_cast<Session *>(v)->offers[x];
      const QString name = QString::fromUtf8(m);
      if (items.size() < 128 && safeMime(name))
        items << name;
    }};
    P::offerListen(o, &l, p);
  }
  static void selection(void *p, D *dev, O *o) {
    auto &s = *static_cast<Session *>(p);
    if (s.current && s.current != o) {
      s.offers.remove(s.current);
      P::destroy(s.current);
    }
    s.current = o;
    if (s.mode == "copy" || s.done)
      return;
    try {
      const auto types = s.offers.value(o);
      const auto owner =
          types.contains(marker) ? s.read(o, marker, 64) : QByteArray{};
      if (s.mode == "clear") {
        if (owner == s.id.toLatin1())
          P::select(dev, nullptr);
      } else if (o && !(s.mode == "watch" && !owner.isEmpty())) {
        auto content = capture(types, [&](const QString &m, int cap) {
          return s.read(o, m, cap);
        });
        if (!content.isEmpty()) {
          auto packet = Clip::packet(content);
          if (!owner.isEmpty())
            packet["owner"] = QString::fromLatin1(owner);
          line(packet);
        } else if (s.mode == "read")
          s.code = 1;
      } else if (s.mode == "read")
        s.code = 1;
    } catch (const std::exception &) {
      if (s.mode == "read")
        s.code = 1;
    }
    if (s.mode != "watch")
      s.done = true;
  }
  static void primary(void *p, D *, O *o) {
    auto &s = *static_cast<Session *>(p);
    if (o && o != s.current) {
      s.offers.remove(o);
      P::destroy(o);
    }
  }
  static void send(void *p, S *, const char *m, int fd) {
    auto &s = *static_cast<Session *>(p);
    const auto data = s.parts.value(QString::fromUtf8(m));
    qsizetype pos = 0;
    QDeadlineTimer limit(4500);
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    while (pos < data.size() && !limit.hasExpired()) {
      pollfd pf{fd, POLLOUT, 0};
      if (poll(&pf, 1, int(limit.remainingTime())) <= 0)
        break;
      const ssize_t n = ::write(fd, data.constData() + pos, data.size() - pos);
      if (n > 0)
        pos += n;
      else if (errno != EAGAIN && errno != EINTR)
        break;
    }
    ::close(fd);
  }
  int run(uint32_t name) {
    auto *mgr = static_cast<typename P::Manager *>(
        wl_registry_bind(g.registry, name, P::iface, 1));
    auto *seat = static_cast<wl_seat *>(
        wl_registry_bind(g.registry, g.seat, &wl_seat_interface, 1));
    auto *dev = P::get(mgr, seat);
    static const typename P::DL listener{
        offered, selection,
        [](void *p, D *) { static_cast<Session *>(p)->done = true; }, primary};
    P::deviceListen(dev, &listener, this);
    if (wl_display_roundtrip(g.display) < 0)
      return 2;
    if (mode == "copy") {
      auto *src = P::create(mgr);
      static const typename P::SL sl{
          send, [](void *p, S *) { static_cast<Session *>(p)->done = true; }};
      P::sourceListen(src, &sl, this);
      for (auto it = parts.cbegin(); it != parts.cend(); ++it)
        P::offer(src, it.key().toUtf8().constData());
      P::select(dev, src);
      if (wl_display_roundtrip(g.display) < 0)
        return 2;
      line({{"ready", true}});
    }
    while (!done && wl_display_dispatch(g.display) >= 0) {
    }
    wl_display_flush(g.display);
    return code;
  }
};
} // namespace
int main(int argc, char **argv) {
  qputenv("QT_QPA_PLATFORM", "offscreen");
  QGuiApplication app(argc, argv);
  signal(SIGPIPE, SIG_IGN);
  auto args = app.arguments();
  const auto mode = args.value(1), id = args.value(2);
  if (mode != "watch" && mode != "read" && mode != "copy" && mode != "clear")
    return 2;
  Parts parts;
  if (mode == "copy" || mode == "clear") {
    if (QUuid(id).isNull() || QUuid(id).toString(QUuid::WithoutBraces) != id)
      return 2;
    if (mode == "copy") {
      QByteArray packet;
      try {
        packet = readFd(::dup(STDIN_FILENO), 3 * 1024 * 1024 + 4096);
      } catch (const std::exception &) {
        return 2;
      }
      auto c = Clip::parse(QJsonDocument::fromJson(packet).object());
      if (c.isEmpty() || !QDir::isAbsolutePath(args.value(3)))
        return 2;
      try {
        parts = representations(c, id, args[3]);
      } catch (...) {
        return 2;
      }
    }
  }
  // An explicit clipboard seat stays pinned even when the desktop service
  // refreshes its login environment.
  const auto display = qgetenv("PHONEBRIDGE_CLIPBOARD_DISPLAY");
  Globals g;
  g.display =
      wl_display_connect(display.isEmpty() ? nullptr : display.constData());
  if (!g.display)
    return 2;
  g.registry = wl_display_get_registry(g.display);
  static const wl_registry_listener rl{Globals::add,
                                       [](void *, wl_registry *, uint32_t) {}};
  wl_registry_add_listener(g.registry, &rl, &g);
  if (wl_display_roundtrip(g.display) < 0 || !g.seat || (!g.ext && !g.wlr))
    return 2;
  const int code = g.ext ? Session<Ext>{g, mode, id, parts}.run(g.ext)
                         : Session<Wlr>{g, mode, id, parts}.run(g.wlr);
  wl_display_disconnect(g.display);
  return code;
}
