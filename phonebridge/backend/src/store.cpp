#include "store.hpp"
#include "clip_content.hpp"
#include <memory>
#include <openssl/core_names.h>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/rand.h>
#include <sndfile.h>
#include <stdexcept>
#include <unistd.h>
namespace {
void require(bool v, const char *s) {
  if (!v)
    throw std::runtime_error(s);
}
using Stmt = std::unique_ptr<sqlite3_stmt, decltype(&sqlite3_finalize)>;
QByteArray decode(const QString &s) {
  return QByteArray::fromBase64(s.toLatin1(),
                                QByteArray::Base64UrlEncoding |
                                    QByteArray::AbortOnBase64DecodingErrors);
}
} // namespace
Store::Rows Store::query(const char *sql, const QStringList &args) const {
  sqlite3_stmt *raw = nullptr;
  require(sqlite3_prepare_v2(db, sql, -1, &raw, nullptr) == SQLITE_OK,
          "Database prepare failed");
  Stmt stmt(raw, sqlite3_finalize);
  for (qsizetype i = 0; i < args.size(); i++) {
    auto a = args[i].toUtf8();
    require(sqlite3_bind_text(raw, int(i) + 1, a.constData(), a.size(),
                              SQLITE_TRANSIENT) == SQLITE_OK,
            "Database binding failed");
  }
  Rows rows;
  int rc;
  while ((rc = sqlite3_step(raw)) == SQLITE_ROW) {
    QStringList fields;
    for (int i = 0; i < sqlite3_column_count(raw); i++)
      fields << QString::fromUtf8(
          reinterpret_cast<const char *>(sqlite3_column_text(raw, i)));
    rows << fields;
  }
  require(rc == SQLITE_DONE, "Database operation failed");
  return rows;
}
Store::Store(const QString &path) : home(privateDir(path)) {
  require(sqlite3_open_v2(QFile::encodeName(home + "/bridge.sqlite"), &db,
                          SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE,
                          nullptr) == SQLITE_OK,
          "Database unavailable");
  sqlite3_busy_timeout(db, 1500);
  query("PRAGMA journal_mode=WAL");
  auto version = query("PRAGMA user_version").first().first().toInt();
  require(version <= 3, "Database is newer than this daemon");
  query("BEGIN IMMEDIATE");
  for (auto sql :
       {"CREATE TABLE IF NOT EXISTS config(k TEXT PRIMARY KEY,v TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS clipboard_entry(id TEXT PRIMARY KEY,digest TEXT UNIQUE NOT NULL,title TEXT NOT NULL,format TEXT NOT NULL,content TEXT NOT NULL,bytes INTEGER NOT NULL,created INTEGER NOT NULL,expires INTEGER NOT NULL,pinned INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS phone(pub TEXT PRIMARY KEY,label TEXT,bt "
        "TEXT DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS share_discovery(pub TEXT PRIMARY KEY,secret TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS records(pub TEXT,kind TEXT,id TEXT,body "
        "TEXT,PRIMARY KEY(pub,kind,id))",
        "CREATE TABLE IF NOT EXISTS blobs(pub TEXT,hash TEXT,PRIMARY "
        "KEY(pub,hash))",
        "CREATE TABLE IF NOT EXISTS mailbox(pub TEXT,id TEXT,body TEXT,PRIMARY "
        "KEY(pub,id))",
        "CREATE TABLE IF NOT EXISTS commands(id TEXT PRIMARY KEY, expires "
        "INTEGER NOT NULL, result TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS hidden_history(pub TEXT,id TEXT,PRIMARY "
        "KEY(pub,id))",
        "CREATE TABLE IF NOT EXISTS maildraft(pub TEXT,id TEXT,body "
        "TEXT,PRIMARY KEY(pub,id))",
        "PRAGMA user_version=3", "COMMIT"})
    query(sql);
  if (get("id").isEmpty())
    set("id", uid());
  QString key = home + "/identity.key", cert = home + "/identity.pem";
  if (!QFileInfo::exists(key) && !QFileInfo::exists(cert)) {
    QTemporaryDir tmp(home + "/.identity-XXXXXX");
    require(tmp.isValid(), "Identity staging unavailable");
    QProcess gen;
    gen.setProcessChannelMode(QProcess::SeparateChannels);
    gen.start("openssl",
              {"req", "-new", "-x509", "-noenc", "-newkey", "ec", "-pkeyopt",
               "ec_paramgen_curve:prime256v1", "-sha256", "-days", "1825",
               "-subj", "/CN=PhoneBridge desktop", "-keyout",
               tmp.filePath("key"), "-out", tmp.filePath("cert")});
    require(gen.waitForFinished(6000) && gen.exitCode() == 0,
            "Identity generation failed");
    require(QFile::rename(tmp.filePath("key"), key) &&
                QFile::rename(tmp.filePath("cert"), cert),
            "Identity installation failed");
  }
  QFile f(cert);
  require(f.open(QIODevice::ReadOnly) && QFileInfo::exists(key),
          "Incomplete desktop identity");
  auto pem = f.readAll();
  std::unique_ptr<BIO, decltype(&BIO_free)> bio(
      BIO_new_mem_buf(pem.constData(), pem.size()), BIO_free);
  std::unique_ptr<X509, decltype(&X509_free)> x(
      PEM_read_bio_X509(bio.get(), nullptr, nullptr, nullptr), X509_free);
  require(bool(x), "Invalid desktop certificate");
  auto pub = X509_get0_pubkey(x.get());
  auto n = i2d_PUBKEY(pub, nullptr);
  require(n > 0, "Invalid desktop key");
  QByteArray der(n, Qt::Uninitialized);
  auto *dest = reinterpret_cast<unsigned char *>(der.data());
  i2d_PUBKEY(pub, &dest);
  pin = b64(digest(der));
  for (const auto &f :
       QDir(home + "/assets").entryInfoList(QDir::Files | QDir::NoSymLinks))
    if (validHash(f.fileName()))
      assetBytes += f.size();
  recoverMail();
}
Store::~Store() { sqlite3_close(db); }
QString Store::get(const QString &k) const {
  auto r = query("SELECT v FROM config WHERE k=?", {k});
  return r.isEmpty() ? QString{} : r[0][0];
}
void Store::set(const QString &k, const QString &v) {
  query("INSERT OR REPLACE INTO config VALUES(?,?)", {k, v});
}
QString Store::invitation() {
  QByteArray v(32, Qt::Uninitialized);
  require(RAND_bytes(reinterpret_cast<unsigned char *>(v.data()), 32) == 1,
          "Random source unavailable");
  auto token = b64(v);
  tokenHash = digest(token.toUtf8());
  tokenExpiry = elapsed() + 180000;
  return token;
}
QString Store::prove(const Obj &p, const QString &nonce) {
  auto pub = p["publicKey"].toString();
  auto raw = decode(pub);
  auto id = get("id");
  require(p["desktop"] == id && pub.size() < 256 && !raw.isEmpty() &&
              pub == b64(raw),
          "Invalid identity");
  auto *start = reinterpret_cast<const unsigned char *>(raw.constData());
  auto *ptr = start;
  std::unique_ptr<EVP_PKEY, decltype(&EVP_PKEY_free)> key(
      d2i_PUBKEY(nullptr, &ptr, raw.size()), EVP_PKEY_free);
  char group[64]{};
  require(key && ptr == start + raw.size() && EVP_PKEY_is_a(key.get(), "EC") &&
              EVP_PKEY_get_utf8_string_param(key.get(),
                                             OSSL_PKEY_PARAM_GROUP_NAME, group,
                                             sizeof(group), nullptr) &&
              QByteArray(group) == "prime256v1",
          "Unsupported identity");
  auto canonical =
           ("PhoneBridge/1\n" + id + "\n" + nonce + "\n" + pub).toUtf8(),
       sig = decode(p["signature"].toString());
  std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)> ctx(EVP_MD_CTX_new(),
                                                              EVP_MD_CTX_free);
  require(
      ctx &&
          EVP_DigestVerifyInit(ctx.get(), nullptr, EVP_sha256(), nullptr,
                               key.get()) == 1 &&
          EVP_DigestVerify(
              ctx.get(),
              reinterpret_cast<const unsigned char *>(sig.constData()),
              sig.size(),
              reinterpret_cast<const unsigned char *>(canonical.constData()),
              canonical.size()) == 1,
      "Invalid proof");
  if (query("SELECT 1 FROM phone WHERE pub=?", {pub}).isEmpty()) {
    auto supplied = digest(p["invite"].toString().toUtf8());
    require(
        tokenHash.size() == 32 && elapsed() < tokenExpiry &&
            CRYPTO_memcmp(supplied.constData(), tokenHash.constData(), 32) == 0,
        "Pairing required");
    query("INSERT INTO phone(pub,label) VALUES(?,?)", {pub, "Android phone"});
    tokenHash.clear();
  }
  return pub;
}
QString Store::binding(const QString &pub) const {
  auto r = query("SELECT bt FROM phone WHERE pub=?", {pub});
  return r.isEmpty() ? QString{} : r[0][0];
}
void Store::bind(const QString &pub, const QString &bt) {
  query("UPDATE phone SET bt=? WHERE pub=?", {bt, pub});
}
void Store::rememberProfile(const QString &pub,const QString &profile) {
  // Several authenticated clients can share one GO. Its NM peer profile belongs to the original handset.
  const auto key = "shareProfile/" + pub;
  if (query("SELECT 1 FROM config WHERE k LIKE 'shareProfile/%' AND k!=? AND v=? LIMIT 1", {key,profile}).isEmpty())
    set(key,profile);
}
QString Store::discoveryKey(const QString &pub) {
  const auto saved = query("SELECT secret FROM share_discovery JOIN phone USING(pub) WHERE pub=?", {pub});
  if (!saved.isEmpty()) return saved.first().first();
  require(!query("SELECT 1 FROM phone WHERE pub=?", {pub}).isEmpty(), "Unknown sharing peer");
  QByteArray raw(32, Qt::Uninitialized);
  require(RAND_bytes(reinterpret_cast<unsigned char *>(raw.data()), raw.size()) == 1, "Random source unavailable");
  const auto key = b64(raw);
  query("INSERT INTO share_discovery(pub,secret) VALUES(?,?)", {pub,key});
  return key;
}
Obj Store::discoveryPeers() const {
  Obj peers;
  for (const auto &row : query("SELECT pub,secret FROM share_discovery JOIN phone USING(pub)"))
    peers.insert(b64(digest(row[0].toUtf8())), row[1]);
  return peers;
}
void Store::label(const QString &pub, const QString &label) {
  query("UPDATE phone SET label=? WHERE pub=?", {label.left(80), pub});
}
Arr Store::devices(bool includePublicKey) const {
  Arr a;
  for (const auto &r : query("SELECT pub,label,bt FROM phone ORDER BY rowid")) {
    Obj entry{{"id",b64(digest(r[0].toUtf8()))},{"label",r[1]},{"address",r[2]}};
    if (includePublicKey) entry["publicKey"]=r[0];
    a.append(entry);
  }
  return a;
}
QString Store::resolveDevice(const QString &id) const {
  for (const auto &row : query("SELECT pub FROM phone"))
    if (b64(digest(row[0].toUtf8())) == id)
      return row[0];
  return {};
}
void Store::revoke(const QString &pub) {
  query("BEGIN IMMEDIATE");
  try {
    for (auto sql :
         {"DELETE FROM phone WHERE pub=?", "DELETE FROM records WHERE pub=?",
          "DELETE FROM blobs WHERE pub=?", "DELETE FROM share_discovery WHERE pub=?"})
      query(sql, {pub});
    if (get("selectedPhone") == pub)
      set("selectedPhone", "");
    if (get("lastPhone") == pub)
      set("lastPhone", "");
    for (const QString prefix : {"shareProfile/", "devicePolicy/", "devicePaused/", "deviceSeen/", "lastDial/"})
      query("DELETE FROM config WHERE k=?", {prefix + pub});
    query("DELETE FROM config WHERE k=?", {"clipboardAllowed/" + QString::fromLatin1(digest(pub.toUtf8()))});
    query("COMMIT");
  } catch (...) {
    query("ROLLBACK");
    throw;
  }
  reset(pub);
  QDir assets(home + "/assets");
  for (const auto &h : assets.entryList(QDir::Files))
    if (validHash(h) &&
        query("SELECT 1 FROM blobs WHERE hash=?", {h}).isEmpty()) {
      auto size = QFileInfo(assets.filePath(h)).size();
      if (assets.remove(h))
        assetBytes -= size;
    }
}
void Store::reset(const QString &pub) {
  stages.remove(pub);
}
bool Store::sync(const QString &pub, const QString &kind, const Obj &p) {
  auto &transactions = stages[pub];
  auto tx = p["tx"].toString(), stage = p["stage"].toString();
  if (QUuid(tx).isNull())
    return false;
  if (stage == "begin") {
    transactions.insert(kind, {tx, p["full"].toBool(), {}, {}, 0});
    return true;
  }
  if (!transactions.contains(kind) || transactions[kind].tx != tx)
    return false;
  auto &s = transactions[kind];
  if (stage == "rows" || stage == "delete") {
    auto a = p[stage == "rows" ? "rows" : "ids"];
    if (!a.isArray() || a.toArray().size() > 50)
      return false;
    for (auto v : a.toArray()) {
      auto row = v.toObject();
      auto id = stage == "rows" ? row["id"].toString() : v.toString();
      if (id.isEmpty() || id.size() > 2048) {
        transactions.remove(kind);
        return false;
      }
      if (stage == "rows") {
        s.size += bytes(row).size();
        s.rows[id] = row;
        s.deleted.remove(id);
      } else {
        s.rows.remove(id);
        s.deleted.insert(id);
      }
    }
    if (s.rows.size() + s.deleted.size() > 200000 ||
        s.size > 64 * 1024 * 1024) {
      transactions.remove(kind);
      return false;
    }
    return true;
  }
  if (stage != "commit")
    return false;
  query("BEGIN IMMEDIATE");
  try {
    if (s.full)
      query("DELETE FROM records WHERE pub=? AND kind=?", {pub, kind});
    for (const auto &id : s.deleted)
      query("DELETE FROM records WHERE pub=? AND kind=? AND id=?",
            {pub, kind, id});
    for (auto it = s.rows.cbegin(); it != s.rows.cend(); ++it)
      query("INSERT OR REPLACE INTO records VALUES(?,?,?,?)",
            {pub, kind, it.key(), QString::fromUtf8(bytes(it.value()))});
    query("COMMIT");
  } catch (...) {
    query("ROLLBACK");
    throw;
  }
  transactions.remove(kind);
  return true;
}
void Store::observeEnded(const QString &pub, const Obj &c) {
  const auto id = c["id"].toString();
  if (pub.isEmpty() || id.isEmpty())
    return;
  auto started = c["createdAt"].toInteger(now());
  auto connected = c["connectedAt"].toInteger();
  auto ended = c["endedAt"].toInteger(now());
  Obj row{{"id", id},
          {"callId", id},
          {"number", c["number"]},
          {"name", c["contactName"]},
          {"direction", c["direction"]},
          {"at", started},
          {"duration",
           connected > 0 ? qMax<qint64>(0, (ended - connected) / 1000) : 0},
          {"state", "DISCONNECTED"},
          {"mode", c["videoState"] == "video" ? "video" : "voice"},
          {"sim", c["simId"]},
          {"provider", c["provider"]},
          {"source", "desktop-observed"}};
  query("INSERT OR IGNORE INTO records VALUES(?,'desktop-observed',?,?)",
        {pub, id, QString::fromUtf8(bytes(row))});
}

Arr Store::rows(const QString &pub, const QString &kind) const {
  Arr rows;
  for (const auto &record :
       query("SELECT body FROM records WHERE pub=? AND kind=? ORDER BY id",
             {pub, kind}))
    rows.append(QJsonDocument::fromJson(record[0].toUtf8()).object());
  if (kind != "history")
    return rows;

  QSet<QString> hidden, known;
  for (const auto &record :
       query("SELECT id FROM hidden_history WHERE pub=?", {pub}))
    hidden.insert(record[0]);
  // Pair a system log entry to a locally observed call only when the identity,
  // direction and start time yield one candidate. A withheld number never
  // matches by proximity.
  QHash<QString, QList<int>> index;
  auto identity = [](const Obj &r) {
    auto number = normalized(r["number"].toString());
    auto direction = r["direction"].toString();
    if (direction.isEmpty()) {
      if (r["type"] == "outgoing")
        direction = "outgoing";
      else if (QStringList{"incoming", "missed", "rejected", "blocked",
                           "voicemail"}
                   .contains(r["type"].toString()))
        direction = "incoming";
    }
    if (number.isEmpty() || direction.isEmpty() || r["at"].toInteger() <= 0)
      return QString{};
    return r["provider"].toString("cellular") + "/" + direction + "/" + number +
           "/";
  };
  for (int i = 0; i < rows.size(); ++i) {
    auto row = rows[i].toObject();
    known.insert(row["id"].toString());
    auto key = identity(row);
    if (!key.isEmpty())
      index[key + QString::number(row["at"].toInteger() / 5000)].append(i);
  }
  QMap<int, QList<Obj>> candidates;
  for (const auto &record :
       query("SELECT body FROM records WHERE pub=? AND kind='desktop-observed'",
             {pub})) {
    auto local = QJsonDocument::fromJson(record[0].toUtf8()).object();
    if (known.contains(local["id"].toString()))
      continue;
    auto key = identity(local);
    auto at = local["at"].toInteger();
    QList<int> matches;
    if (!key.isEmpty())
      for (int offset = -1; offset <= 1; ++offset) {
        for (int i : index.value(key + QString::number(at / 5000 + offset))) {
          auto row = rows[i].toObject();
          auto sim = row["sim"].toString(), localSim = local["sim"].toString();
          if (qAbs(row["at"].toInteger() - at) <= 5000 &&
              (sim.isEmpty() || localSim.isEmpty() || sim == localSim))
            matches.append(i);
        }
      }
    if (matches.size() == 1)
      candidates[matches.first()].append(local);
    else
      rows.append(local);
  }
  for (auto i = candidates.begin(); i != candidates.end(); ++i) {
    if (i.value().size() == 1) {
      auto remote = rows[i.key()].toObject();
      remote["callId"] = i.value().first()["id"];
      rows[i.key()] = remote;
    } else
      for (const auto &local : i.value())
        rows.append(local);
  }
  QList<Obj> result;
  for (const auto &v : rows) {
    auto row = v.toObject();
    if (!hidden.contains(row["id"].toString()) &&
        !hidden.contains(row["callId"].toString()))
      result.append(row);
  }
  std::stable_sort(result.begin(), result.end(),
                   [](const Obj &a, const Obj &b) {
                     return a["at"].toInteger() > b["at"].toInteger();
                   });
  Arr visible;
  for (const auto &row : result)
    visible.append(row);
  return visible;
}
bool Store::hasBlob(const QString &pub, const QString &h) const {
  return validHash(h) &&
         !query("SELECT 1 FROM blobs WHERE pub=? AND hash=?", {pub, h})
              .isEmpty() &&
         QFileInfo(home + "/assets/" + h).isFile();
}
void Store::acceptBlob(const QString &pub, const Obj &offer,
                       const QByteArray &v) {
  auto h = offer["hash"].toString();
  require(validHash(h) && v.startsWith("PB1") &&
              v.size() == 35 + offer["size"].toInteger(),
          "Invalid asset");
  auto data = v.sliced(35), sha = digest(data);
  require(v.mid(3, 32) == sha && b64(sha) == h, "Invalid asset digest");
  auto path = privateDir(home + "/assets") + "/" + h;
  auto old = QFileInfo(path).size();
  require(assetBytes - old + data.size() <= 512LL * 1024 * 1024,
          "Asset cache quota");
  saveFile(path, data);
  assetBytes += data.size() - old;
  query("INSERT OR IGNORE INTO blobs VALUES(?,?)", {pub, h});
}
void Store::addMail(const QString &pub, const Obj &row) {
  query("INSERT OR REPLACE INTO mailbox VALUES(?,?,?)",
        {pub, row["id"].toString(), QString::fromUtf8(bytes(row))});
}
Arr Store::mailbox(const QString &pub) const {
  Arr a;
  for (auto &r :
       query("SELECT body FROM mailbox WHERE pub=? ORDER BY id DESC", {pub}))
    a.append(QJsonDocument::fromJson(r[0].toUtf8()).object());
  return a;
}
Obj Store::mail(const QString &pub, const QString &id) const {
  static const QRegularExpression file("^[0-9]+[.]wav$");
  if (!file.match(id).hasMatch())
    return {};
  auto rows = query("SELECT body FROM mailbox WHERE pub=? AND id=?", {pub, id});
  return rows.isEmpty()
             ? Obj{}
             : QJsonDocument::fromJson(rows.first().first().toUtf8()).object();
}
int Store::unreadMail(const QString &pub) const {
  return query("SELECT count(*) FROM mailbox WHERE pub=? AND "
               "coalesce(json_extract(body,'$.read'),0)=0",
               {pub})
      .first()
      .first()
      .toInt();
}
bool Store::markMail(const QString &pub, const QString &id, bool read) {
  auto row = mail(pub, id);
  if (row.isEmpty())
    return false;
  row["read"] = read;
  addMail(pub, row);
  return true;
}
bool Store::exportMail(const QString &pub, const QString &id,
                       const QString &destination) const {
  QFileInfo target(destination), source(home + "/voicemail/" + id);
  if (mail(pub, id).isEmpty() || !target.isAbsolute() ||
      target.suffix().compare("wav", Qt::CaseInsensitive) != 0 ||
      source.isSymLink() || !source.isFile() || target.exists())
    return false;
  QFile input(source.absoluteFilePath());
  QTemporaryFile copy(target.absolutePath() + "/.phonebridge-export-XXXXXX");
  if (!input.open(QIODevice::ReadOnly) || !copy.open())
    return false;
  QByteArray block(64 * 1024, Qt::Uninitialized);
  while (true) {
    auto length = input.read(block.data(), block.size());
    if (length < 0)
      return false;
    if (length == 0)
      break;
    if (copy.write(block.constData(), length) != length)
      return false;
  }
  if (!copy.flush() || ::fsync(copy.handle()) != 0)
    return false;
  // A hard link publishes the complete private file and never replaces an
  // existing one.
  return ::link(QFile::encodeName(copy.fileName()),
                QFile::encodeName(target.absoluteFilePath())) == 0;
}
int Store::pruneMail(const QString &pub, int days, qint64 limitBytes) {
  if (days <= 0 && limitBytes <= 0)
    return 0;
  auto cutoff = now() - qint64(days) * 86400000;
  qint64 kept = 0;
  int deleted = 0;
  auto items = query("SELECT id,coalesce(json_extract(body,'$.at'),0) AS stamp "
                     "FROM mailbox WHERE pub=? ORDER BY stamp DESC,id DESC",
                     {pub});
  for (const auto &row : items) {
    auto stamp = row[1].toLongLong(),
         size = QFileInfo(home + "/voicemail/" + row[0]).size();
    bool expired = days > 0 && stamp > 0 && stamp < cutoff;
    if ((expired || (limitBytes > 0 && kept + size > limitBytes)) &&
        removeMail(pub, row[0]))
      ++deleted;
    else
      kept += size;
  }
  return deleted;
}
bool Store::removeMail(const QString &pub, const QString &id) {
  if (!QRegularExpression("^[0-9]+[.]wav$").match(id).hasMatch() ||
      query("SELECT 1 FROM mailbox WHERE pub=? AND id=?", {pub, id}).isEmpty())
    return false;
  auto path = home + "/voicemail/" + id;
  bool shared =
      !query("SELECT 1 FROM mailbox WHERE pub<>? AND id=? LIMIT 1", {pub, id})
           .isEmpty();
  if (!shared && QFileInfo::exists(path) && !QFile::remove(path))
    return false;
  query("DELETE FROM mailbox WHERE pub=? AND id=?", {pub, id});
  return true;
}
bool Store::hideHistory(const QString &pub, const QString &id) {
  if (id.isEmpty())
    return false;
  for (const auto &v : rows(pub, "history")) {
    auto row = v.toObject();
    if (row["id"] != id)
      continue;
    auto other = row["callId"].toString();
    query("INSERT OR IGNORE INTO hidden_history VALUES(?,?),(?,?)",
          {pub, id, pub, other.isEmpty() ? id : other});
    return true;
  }
  return false;
}

Obj Store::commandResult(const QString &id) const {
  auto r = query("SELECT result FROM commands WHERE id=? AND expires>?",
                 {id, QString::number(now())});
  return r.isEmpty() ? Obj{}
                     : QJsonDocument::fromJson(r[0][0].toUtf8()).object();
}
void Store::rememberCommand(const QString &id, const Obj &r) {
  query("DELETE FROM commands WHERE expires<=?", {QString::number(now())});
  query("INSERT OR REPLACE INTO commands VALUES(?,?,?)",
        {id, QString::number(now() + 300000), QString::fromUtf8(bytes(r))});
}

void Store::draftMail(const QString &pub, const Obj &row) {
  query("INSERT INTO maildraft VALUES(?,?,?)",
        {pub, row["id"].toString(), QString::fromUtf8(bytes(row))});
}
void Store::clearDraft(const QString &pub, const QString &id) {
  query("DELETE FROM maildraft WHERE pub=? AND id=?", {pub, id});
}
void Store::recoverMail() {
  for (const auto &d : query("SELECT pub,id,body FROM maildraft")) {
    const auto &id = d[1];
    if (!QRegularExpression("^[0-9]+[.]wav$").match(id).hasMatch()) {
      clearDraft(d[0], id);
      continue;
    }
    QString final = home + "/voicemail/" + id,
            pending = home + "/voicemail/pending/" + id;
    QString f = QFileInfo::exists(final) ? final : pending;
    SF_INFO meta{};
    auto *sound = sf_open(QFile::encodeName(f), SFM_READ, &meta);
    if (sound)
      sf_close(sound);
    if (meta.frames > 0 && meta.samplerate > 0) {
      if (f == pending && !QFile::rename(f, final))
        continue;
      auto row = QJsonDocument::fromJson(d[2].toUtf8()).object();
      row["seconds"] = qMax<qint64>(1, meta.frames / meta.samplerate);
      row["interrupted"] = true;
      addMail(d[0], row);
    } else if (QFileInfo(pending).size() <= 44) {
      QFile::remove(pending);
    }
    // Keep an unreadable nonempty recording for subsequent manual recovery.
    clearDraft(d[0], id);
  }
}

void Store::pruneClipboard() {
  query("DELETE FROM clipboard_entry WHERE expires>0 AND expires<=?",
        {QString::number(now())});
}
QString Store::rememberClip(const Obj &content, int minutes) {
  const auto json = bytes(content);
  const auto hash = b64(digest(json));
  const auto t = now();
  const auto stamp = QString::number(t);
  query("BEGIN IMMEDIATE");
  try {
    pruneClipboard();
    auto existing =
        query("SELECT id FROM clipboard_entry WHERE digest=?", {hash});
    auto id = existing.isEmpty() ? uid() : existing.first().first();
    if (existing.isEmpty()) {
      query("INSERT INTO "
            "clipboard_entry(id,digest,title,format,content,bytes,created,"
            "expires,pinned) VALUES(?,?,?,?,?,?,?,?,0)",
            {id, hash, Clip::title(content), Clip::format(content),
             QString::fromUtf8(json), QString::number(json.size()), stamp,
             QString::number(minutes ? t + qint64(minutes) * 60000 : 0)});
      auto budget =
          query("SELECT count(*),sum(bytes) FROM clipboard_entry").first();
      int count = budget[0].toInt();
      qint64 size = budget[1].toLongLong();
      for (const auto &r : query("SELECT id,bytes FROM clipboard_entry WHERE "
                                 "pinned=0 AND id<>? ORDER BY created,rowid",
                                 {id})) {
        if (count <= 80 && size <= 32 * 1024 * 1024)
          break;
        query("DELETE FROM clipboard_entry WHERE id=?", {r[0]});
        --count;
        size -= r[1].toLongLong();
      }
      if (count > 80 || size > 32 * 1024 * 1024) {
        query("ROLLBACK");
        return {};
      }
    } else
      query("UPDATE clipboard_entry SET created=? WHERE id=?", {stamp, id});
    query("COMMIT");
    return id;
  } catch (...) {
    query("ROLLBACK");
    throw;
  }
}
Arr Store::clipRows(const QString &search) {
  pruneClipboard();
  Arr rows;
  for (const auto &r : query(
           "SELECT id,substr(title,1,160),format,pinned,expires FROM "
           "clipboard_entry WHERE instr(lower(title||' '||format),lower(?))>0 "
           "ORDER BY pinned DESC,created DESC,rowid DESC",
           {search.left(256)}))
    rows.append(Obj{{"id", r[0]},
                    {"title", r[1]},
                    {"format", r[2]},
                    {"pinned", r[3] == "1"},
                    {"expires", r[4].toLongLong()}});
  return rows;
}
Obj Store::clipEntry(const QString &id) {
  pruneClipboard();
  const auto r = query("SELECT content FROM clipboard_entry WHERE id=?", {id});
  return r.isEmpty() ? Obj{}
                     : QJsonDocument::fromJson(r.first()[0].toUtf8()).object();
}
bool Store::editClip(const QString &id, const Obj &p) {
  pruneClipboard();
  if (query("SELECT 1 FROM clipboard_entry WHERE id=?", {id}).isEmpty())
    return false;
  if (p["pinned"].isBool())
    query("UPDATE clipboard_entry SET pinned=? WHERE id=?",
          {p["pinned"].toBool() ? "1" : "0", id});
  else if (p["minutes"].isDouble() && p["minutes"].toInt(-1) >= 0 &&
           p["minutes"].toInt() <= 525600) {
    int n = p["minutes"].toInt();
    query("UPDATE clipboard_entry SET expires=? WHERE id=?",
          {QString::number(n ? now() + qint64(n) * 60000 : 0), id});
  } else if (p["remove"].toBool())
    query("DELETE FROM clipboard_entry WHERE id=?", {id});
  else
    return false;
  return true;
}
