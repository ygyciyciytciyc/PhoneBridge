#include "common.hpp"
#include <chrono>
#include <phonenumbers/phonenumberutil.h>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>
QString uid() { return QUuid::createUuid().toString(QUuid::WithoutBraces); }
qint64 now() { return QDateTime::currentMSecsSinceEpoch(); }
qint64 elapsed() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch())
      .count();
}
QByteArray bytes(const Obj &o) {
  return QJsonDocument(o).toJson(QJsonDocument::Compact);
}
QString b64(const QByteArray &v) {
  return QString::fromLatin1(v.toBase64(QByteArray::Base64UrlEncoding |
                                        QByteArray::OmitTrailingEquals));
}
QByteArray digest(const QByteArray &v) {
  return QCryptographicHash::hash(v, QCryptographicHash::Sha256);
}
bool validHash(const QString &s) {
  static const QRegularExpression re("^[A-Za-z0-9_-]{43}$");
  return re.match(s).hasMatch();
}
QString normalized(const QString &raw, const QString &region) {
  using namespace i18n::phonenumbers;
  static const QRegularExpression syntax(R"(^[+]?[0-9 ()/.\-]{1,48}$)");
  if (!syntax.match(raw).hasMatch())
    return {};
  auto u = PhoneNumberUtil::GetInstance();
  PhoneNumber n;
  std::string out;
  if (u->Parse(raw.toStdString(),
               region.isEmpty() ? "ZZ" : region.toStdString(),
               &n) == PhoneNumberUtil::NO_PARSING_ERROR &&
      u->IsPossibleNumber(n)) {
    u->Format(n, PhoneNumberUtil::E164, &out);
    return QString::fromStdString(out);
  }
  QString s = raw;
  s.remove(QRegularExpression("[^+0-9]"));
  return s.size() <= 16 ? s : QString{};
}
Obj envelope(const QString &kind, const Obj &p, bool ack) {
  return {{"v", 1},       {"id", uid()},  {"ts", now()},
          {"type", kind}, {"payload", p}, {"ack", ack}};
}
bool validFrame(const Obj &f) {
  static const QRegularExpression kind("^[a-z][a-zA-Z0-9.]{1,63}$");
  auto id = f["id"].toString();
  auto uuid = QUuid(id);
  return f["v"].toDouble() == 1 && !uuid.isNull() &&
         id == uuid.toString(QUuid::WithoutBraces) && f["ts"].isDouble() &&
         std::abs(double(now()) - f["ts"].toDouble()) <= 30000 &&
         f["payload"].isObject() && kind.match(f["type"].toString()).hasMatch();
}
QString privateDir(QString path) {
  if (!QDir().mkpath(path) || QFileInfo(path).isSymLink() ||
      QFileInfo(path).ownerId() != getuid() ||
      chmod(QFile::encodeName(path).constData(), 0700) != 0)
    throw std::runtime_error("Private directory unavailable");
  return path;
}
void saveFile(const QString &path, const QByteArray &data) {
  QSaveFile f(path);
  if (!f.open(QIODevice::WriteOnly) ||
      !f.setPermissions(QFile::ReadOwner | QFile::WriteOwner) ||
      f.write(data) != data.size() || !f.commit())
    throw std::runtime_error("Private file write failed");
}
QString stateRoot() {
  return qEnvironmentVariable("XDG_STATE_HOME",
                              QDir::homePath() + "/.local/state") +
         "/phonebridge";
}
QString runtimeRoot() {
  return qEnvironmentVariable("XDG_RUNTIME_DIR",
                              QString("/run/user/%1").arg(getuid())) +
         "/phonebridge";
}
Obj outcome(bool ok, const QString &why) {
  return {{"ok", ok},
          {"reason", why.isEmpty() ? (ok ? "accepted" : "unavailable") : why}};
}
Arr values(const QMap<QString, Obj> &map) {
  Arr a;
  for (const auto &v : map)
    a.append(v);
  return a;
}
bool Replay::known(const QString &id) const {
  return recent.contains(id) && elapsed() - recent[id].first < 65000;
}
Obj Replay::get(const QString &id) const { return recent.value(id).second; }
void Replay::put(const QString &id, Obj result) {
  recent.removeIf(
      [](const auto &item) { return elapsed() - item.value().first > 65000; });
  if (recent.size() >= 8192 && !recent.contains(id))
    throw std::runtime_error("Command rate limit");
  recent[id] = {elapsed(), result};
}
