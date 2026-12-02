#include "pear.hpp"
#include <unistd.h>
namespace {
void tracks(const QJsonValue &v, Arr &out, QSet<QString> &seen, int depth = 0) {
  if (depth > 32 || out.size() >= 24)
    return;
  if (v.isArray()) {
    for (auto e : v.toArray())
      tracks(e, out, seen, depth + 1);
    return;
  }
  if (!v.isObject())
    return;
  auto o = v.toObject();
  auto id = o["videoId"].toString();
  if (id.isEmpty()) {
    auto ep = o["navigationEndpoint"].toObject()["watchEndpoint"].toObject();
    id = ep["videoId"].toString();
  }
  QString title = o["title"].toString();
  if (title.isEmpty())
    for (auto run : o["title"].toObject()["runs"].toArray())
      title += run.toObject()["text"].toString();
  if (title.isEmpty()) {
    auto cols = o["flexColumns"].toArray();
    if (!cols.isEmpty()) {
      auto runs = cols[0]
                      .toObject()["musicResponsiveListItemFlexColumnRenderer"]
                      .toObject()["text"]
                      .toObject()["runs"]
                      .toArray();
      for (auto run : runs) {
        auto r = run.toObject();
        title += r["text"].toString();
        if (id.isEmpty())
          id = r["navigationEndpoint"]
                   .toObject()["watchEndpoint"]
                   .toObject()["videoId"]
                   .toString();
      }
    }
  }
  if (QRegularExpression("^[A-Za-z0-9_-]{11}$").match(id).hasMatch() &&
      !title.isEmpty() && !seen.contains(id)) {
    seen.insert(id);
    out.append(Obj{{"title", title.left(240)},
                   {"url", "https://music.youtube.com/watch?v=" + id},
                   {"videoId", id}});
  }
  for (auto i = o.begin(); i != o.end(); ++i)
    tracks(i.value(), out, seen, depth + 1);
}
} // namespace
Pear::Pear(QString stateDir) : tokenFile(stateDir + "/pear.token") {
  net.setProxy(QNetworkProxy::NoProxy);
}
void Pear::request(const QString &verb, const QString &path, Obj body,
                   Result cb) {
  QNetworkRequest req(QUrl("http://127.0.0.1:26538" + path));
  req.setTransferTimeout(1500);
  req.setAttribute(QNetworkRequest::RedirectPolicyAttribute,
                   QNetworkRequest::ManualRedirectPolicy);
  req.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
  QFileInfo fi(tokenFile);
  if (fi.isFile() && !fi.isSymLink() && fi.ownerId() == getuid() &&
      !(fi.permissions() & (QFile::ReadGroup | QFile::WriteGroup |
                            QFile::ReadOther | QFile::WriteOther))) {
    QFile f(tokenFile);
    if (f.open(QIODevice::ReadOnly)) {
      auto token = f.read(4096).trimmed();
      if (!token.isEmpty() && !token.contains('\n') && !token.contains('\r'))
        req.setRawHeader("Authorization", "Bearer " + token);
    }
  }
  auto *r =
      verb == "get"
          ? net.get(req)
          : net.sendCustomRequest(req, verb.toUpper().toLatin1(), bytes(body));
  r->setReadBufferSize(3 * 1024 * 1024 + 1);
  connect(r, &QNetworkReply::readyRead, r, [r] {
    if (r->bytesAvailable() > 3 * 1024 * 1024)
      r->abort();
  });
  connect(r, &QNetworkReply::finished, this, [r, cb] {
    auto code = r->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    auto b = r->readAll();
    r->deleteLater();
    if (r->error() != QNetworkReply::NoError || code < 200 || code >= 300 ||
        b.size() > 3 * 1024 * 1024) {
      cb(false, {},
         code == 401 || code == 403 ? "pear-authentication-required"
                                    : "pear-unavailable");
      return;
    }
    auto d = QJsonDocument::fromJson(b);
    cb(true, d.isArray() ? QJsonValue(d.array()) : QJsonValue(d.object()), {});
  });
}
void Pear::ready(std::function<void(bool)> done) {
  if (checked && elapsed() - checked < (paths.empty() ? 3000 : 60000)) {
    done(!paths.empty());
    return;
  }
  discovering << std::move(done);
  if (discovering.size() > 1)
    return;
  request("get", "/doc", {}, [this](bool ok, QJsonValue v, QString) {
    paths = ok ? v.toObject()["paths"].toObject() : Obj{};
    checked = elapsed();
    for (auto f : std::exchange(discovering, {}))
      f(!paths.empty());
  });
}
void Pear::command(QString op, Obj p, Reply reply) {
  ready([this, op, p, reply](bool ok) {
    if (!ok) {
      reply(outcome(false, "pear-api-unavailable"));
      return;
    }
    if (op == "status") {
      reply({{"ok", true},
             {"search", paths.contains("/api/v1/search")},
             {"queue", paths.contains("/api/v1/queue")},
             {"seek", paths.contains("/api/v1/seek-to")}});
      return;
    }
    QString path, verb = "get";
    Obj body;
    if (op == "current")
      path = "/api/v1/song";
    else if (op == "queue")
      path = "/api/v1/queue";
    else if (op == "search") {
      auto q = p["query"].toString().trimmed();
      if (q.isEmpty() || q.size() > 256) {
        reply(outcome(false, "invalid-query"));
        return;
      }
      path = "/api/v1/search";
      verb = "post";
      body = {{"query", q}};
    } else if (op == "enqueue") {
      auto id = p["videoId"].toString();
      if (!QRegularExpression("^[A-Za-z0-9_-]{11}$").match(id).hasMatch()) {
        reply(outcome(false, "invalid-track"));
        return;
      }
      path = "/api/v1/queue";
      verb = "post";
      body = {{"videoId", id}, {"insertPosition", "INSERT_AT_END"}};
    } else if (op == "select" && p["index"].toInt(-1) >= 0) {
      verb = "patch";
      path = "/api/v1/queue";
      body = {{"index", p["index"]}};
    } else if (op == "volume.get") {
      path = "/api/v1/volume";
    } else if (op == "volume.set" && p["value"].isDouble()) {
      verb = "post";
      path = "/api/v1/volume";
      body = {{"volume", qBound(0., p["value"].toDouble(), 100.)}};
    } else if (op == "seek") {
      verb = "post";
      path = "/api/v1/seek-to";
      body = {{"seconds", qBound(0., p["seconds"].toDouble(),
                                 p["restore"].toBool() ? 86400. : 240.)}};
    } else if (op == "play" || op == "pause") {
      verb = "post";
      path = "/api/v1/" + op;
    } else {
      reply(outcome(false, "unsupported-pear-control"));
      return;
    }
    if (!paths[path].toObject().contains(verb)) {
      reply(outcome(false, "unsupported-pear-version"));
      return;
    }
    request(verb, path, body,
            [op, reply](bool success, QJsonValue v, QString why) {
              if (!success) {
                reply(outcome(false, why));
                return;
              }
              if (op == "search") {
                Arr found;
                QSet<QString> seen;
                tracks(v, found, seen);
                reply({{"ok", true}, {"tracks", found}});
              } else
                reply({{"ok", true}, {"data", v}});
            });
  });
}
