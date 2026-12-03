#include "media.hpp"
#include <csignal>
#include <sndfile.h>
namespace {
QString prefsFile(const QString &name) {
  return dataDir() + "/" + name + ".ini";
}
QString readable(const QString &p) {
  auto f = p.startsWith("file:") ? QUrl(p).toLocalFile() : p;
  if (!QFileInfo(f).isFile() || !QFileInfo(f).isReadable())
    return {};
  return f;
}
QString asset(const QString &key) {
  static const QStringList built = {"generic", "business", "friends", "family",
                                    "busy"};
  if (key.startsWith("preset:") && built.contains(key.mid(7)))
    return readable(widgetDir() + "/sounds/voicemail-" + key.mid(7) + ".ogg");
  if (QRegularExpression("^[a-f0-9]{32}$").match(key).hasMatch())
    return readable(dataDir() + "/voicemail/" + key + ".ogg");
  return {};
}
const QString flags =
    R"({"node.dont-fallback":true,"node.dont-reconnect":true})";
constexpr auto mpris = "/org/mpris/MediaPlayer2",
               player = "org.mpris.MediaPlayer2.Player";
void playerState(QObject *parent, const QString &service,
                 std::function<void(QVariantMap)> callback) {
  auto bus = QDBusConnection::sessionBus();
  auto owner = QDBusMessage::createMethodCall(
      "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
      "GetNameOwner");
  owner << service;
  auto *lookup =
      new QDBusPendingCallWatcher(bus.asyncCall(owner, 1200), parent);
  QObject::connect(
      lookup, &QDBusPendingCallWatcher::finished, parent,
      [lookup, bus, parent, callback] {
        QDBusPendingReply<QString> resolved = *lookup;
        lookup->deleteLater();
        if (resolved.isError() || !resolved.value().startsWith(':')) {
          callback({});
          return;
        }
        auto uniqueOwner = resolved.value();
        auto msg = QDBusMessage::createMethodCall(
            uniqueOwner, mpris, "org.freedesktop.DBus.Properties", "GetAll");
        msg << QString(player);
        auto *w = new QDBusPendingCallWatcher(bus.asyncCall(msg, 1200), parent);
        QObject::connect(w, &QDBusPendingCallWatcher::finished, parent,
                         [w, uniqueOwner, callback] {
                           QDBusPendingReply<QVariantMap> r = *w;
                           w->deleteLater();
                           if (r.isError()) {
                             callback({});
                             return;
                           }
                           auto props = r.value();
                           props.insert("PhoneBridgeOwner", uniqueOwner);
                           callback(props);
                         });
      });
}
QString track(const QVariantMap &p) {
  auto meta = qdbus_cast<QVariantMap>(p.value("Metadata"));
  return meta.value("mpris:trackid").value<QDBusObjectPath>().path() + "|" +
         meta.value("xesam:url").toString() + "|" +
         meta.value("xesam:title").toString();
}
} // namespace
QString widgetDir() {
  return qEnvironmentVariable("XDG_CONFIG_HOME",
                              QDir::homePath() + "/.config") +
         "/quickshell/CallApp";
}
QString dataDir() {
  return qEnvironmentVariable("XDG_DATA_HOME",
                              QDir::homePath() + "/.local/share") +
         "/quickshell";
}
Obj preferences(const QString &name) {
  QSettings s(prefsFile(name), QSettings::IniFormat);
  return QJsonDocument::fromJson(s.value("preferences").toString().toUtf8())
      .object();
}
void writePreferences(const QString &name, const Obj &p) {
  QSettings s(prefsFile(name), QSettings::IniFormat);
  s.setValue("preferences", QString::fromUtf8(bytes(p)));
  s.sync();
  if (s.status() != QSettings::NoError)
    throw std::runtime_error("Preferences write failed");
}
Obj resolveGreeting(const Obj &opt, const Obj &p, const QString &n) {
  const auto list = p["greetings"].toArray();
  auto assigned = p["assignments"].toObject();
  QString number = normalized(n);
  QString assignment = assigned[number].toString();
  if (assignment.isEmpty())
    for (auto i = assigned.begin(); i != assigned.end(); ++i)
      if (!number.isEmpty() && normalized(i.key()) == number) {
        assignment = i.value().toString();
        break;
      }
  QStringList choices = {
      opt["greetingId"].toString(),
      assignment,
      p["groupAssignments"].toObject()[opt["group"].toString()].toString(),
      p["contextAssignments"].toObject()[opt["context"].toString()].toString(),
      p["globalId"].toString(),
      "generic"};
  Obj selected;
  QString explicitAsset = opt["asset"].toString();
  if (!explicitAsset.isEmpty() && !asset(explicitAsset).isEmpty())
    selected = {{"asset", explicitAsset}, {"beep", opt.value("beep")}};
  for (auto &id : choices) {
    if (!selected.isEmpty())
      break;
    if (id.isEmpty())
      continue;
    for (auto v : list)
      if (v.toObject()["id"] == id &&
          !asset(v.toObject()["asset"].toString()).isEmpty()) {
        selected = v.toObject();
        break;
      }
    if (selected.isEmpty() && !asset("preset:" + id).isEmpty())
      selected = {{"id", id}, {"asset", "preset:" + id}};
  }
  auto beep = selected["beep"];
  selected["beep"] =
      beep.isBool() ? beep.toBool()
                    : beep == "on" || (beep != "off" && p["beep"].toBool(true));
  selected["seconds"] = qBound(
      1,
      opt["seconds"].toInt(selected["seconds"].toInt(p["seconds"].toInt(60))),
      600);
  return selected;
}
Obj resolveRingtone(Obj p, const QString &n, const QString &sim,
                    const Arr &contacts, const Arr &tones,
                    const QString &folder, const QString &callType) {
  if (!p.contains("source"))
    p["source"] = "builtin";
  QString number = normalized(n), toneId;
  auto overrides = p["overrides"].toObject();
  if (p["contacts"].toBool(true) && !number.isEmpty()) {
    for (auto it = overrides.begin(); it != overrides.end(); ++it)
      if (normalized(it.key()) == number && it.value() == "silent") {
        p["source"] = "silent";
        return p;
      } else if (normalized(it.key()) == number &&
                 !readable(it.value().toString()).isEmpty()) {
        p["source"] = "local";
        p["localPath"] = it.value();
        return p;
      }
    for (auto c : contacts) {
      auto row = c.toObject();
      for (auto v : row["numbers"].toArray()) {
        auto e = v.toObject();
        if (normalized(e["normalized"].toString(e["raw"].toString())) ==
            number) {
          toneId = row["ringtone"].toString();
          break;
        }
      }
      if (!toneId.isEmpty())
        break;
    }
  }
  auto shared = [&](const QString &id) {
    if (id.isEmpty())
      return false;
    for (auto t : tones) {
      auto r = t.toObject();
      auto hash = r["hash"].toString();
      if (r["id"] == id && r["available"].toBool() && validHash(hash) &&
          !readable(folder + "/" + hash).isEmpty()) {
        p["source"] = "local";
        p["localPath"] = folder + "/" + hash;
        return true;
      }
    }
    return false;
  };
  if (shared(toneId))
    return p;
  auto type = p["callTypes"].toObject()[callType].toObject();
  if (!type.isEmpty())
    for (auto i = type.begin(); i != type.end(); ++i)
      p[i.key()] = i.value();
  if (p["source"] == "phone" &&
      !shared(sim.isEmpty() ? QString{} : "sim:" + sim) && !shared("default"))
    p["source"] = "builtin";
  return p;
}
Media::Media(bool allowed) : enabled(allowed) {
  if (enabled) {
    QFile file(runtimeRoot() + "/paused-media.json");
    if (file.open(QIODevice::ReadOnly)) {
      auto j = QJsonDocument::fromJson(file.read(64000)).object();
      if (now() - j["at"].toInteger() < 3 * 60 * 60 * 1000) {
        auto records = j["players"].toObject();
        for (auto it = records.begin(); it != records.end(); ++it) {
          auto v = it.value().toObject();
          held[it.key()] = v["track"].toString();
          owners[it.key()] = v["owner"].toString();
        }
      }
      QTimer::singleShot(10000, this, [this] {
        if (!busy && !held.isEmpty())
          players(false);
      });
    }
    QDBusConnection::sessionBus().connect(
        "", mpris, "org.freedesktop.DBus.Properties", "PropertiesChanged", this,
        SLOT(playerChanged(QString, QVariantMap, QStringList, QDBusMessage)));
  }
  worker.setProgram("python3");
  worker.setArguments({"-B", widgetDir() + "/ringtone_audio.py"});
  worker.setStandardErrorFile(QProcess::nullDevice());
  connect(&worker,&QProcess::errorOccurred,this,[this](QProcess::ProcessError error){
    if (error!=QProcess::FailedToStart && error!=QProcess::Crashed) return;
    state="failed";
    if(event)event("ringtone.stopped",{{"state",state},{"reason","playback-worker"}});
  });
  connect(&worker, &QProcess::readyReadStandardOutput, this, [this] {
    while (worker.canReadLine()) {
      auto o = QJsonDocument::fromJson(worker.readLine()).object();
      if (o["token"].toInt() != token)
        continue;
      auto e = o["event"].toString();
      if (e == "playing" || e == "started" || e == "ready") {
        state = "playing";
        if (event)
          event("ringtone.started", {{"id", ringId}});
      } else if (e == "error" || (e == "finished" && state!="failed")) {
        state = e == "error" ? "failed" : "idle";
        if (event)
          event("ringtone.stopped", {{"state", state}});
      }
    }
  });
}
Media::~Media() {
  stopRing();
  if (worker.state() != QProcess::NotRunning) {
    worker.closeWriteChannel();
    if (!worker.waitForFinished(700)) {
      worker.kill();
      worker.waitForFinished(500);
    }
  }
}
void Media::play(const QString &mode, const Obj &cfg, const Obj &greeting) {
  if (!enabled)
    return;
  if (worker.state() == QProcess::NotRunning)
    worker.start();
  state = "starting";
  worker.write(bytes({{"op", "play"},
                      {"mode", mode},
                      {"token", ++token},
                      {"config", cfg},
                      {"greeting", greeting}}) +
               "\n");
}
void Media::ring(const QString &id, const Obj &cfg) {
  if (id == ringId)
    return;
  stopRing();
  ringId = id;
  if(event)event("ringtone.requested",{{"source",cfg["source"]},{"output",cfg["output"].toString("auto")},{"volume",cfg["volume"].toInt(65)}});
  if (cfg["source"] != "silent" && cfg["source"] != "phone")
    play("ring", cfg);
}
bool Media::preview(const Obj &cfg, const Obj &g) {
  if (!enabled || !ringId.isEmpty())
    return false;
  play(g.isEmpty() ? "preview" : "greeting-preview", cfg, g);
  return true;
}
void Media::stopRing() {
  if (worker.state() != QProcess::NotRunning) {
    ++token;
    worker.write("{\"op\":\"stop\"}\n");
  }
  ringId.clear();
  state = "idle";
}
void Media::conversation(bool active, const Obj &p) {
  if (!enabled || busy == active)
    return;
  busy = active;
  generation++;
  if (active) {
    resume = p["resume"].toBool(true);
    if (p["pause"].toBool(true))
      players(true);
  } else if (resume)
    players(false);
  else {
    held.clear();
    owners.clear();
    persistPaused();
  }
}
void Media::persistPaused() {
  if (!enabled)
    return;
  auto file = runtimeRoot() + "/paused-media.json";
  if (held.isEmpty()) {
    QFile::remove(file);
    return;
  }
  Obj rows;
  for (auto i = held.begin(); i != held.end(); ++i)
    rows[i.key()] = Obj{{"track", i.value()}, {"owner", owners.value(i.key())}};
  try {
    saveFile(file, bytes({{"at", now()}, {"players", rows}}));
  } catch (const std::exception &) {
    qWarning("Media recovery state could not be saved");
  }
}
void Media::playerChanged(const QString &iface, const QVariantMap &p,
                          const QStringList &, const QDBusMessage &msg) {
  if (iface != player || held.empty())
    return;
  for (const auto &n : held.keys()) {
    if (owners.value(n) != msg.service())
      continue;
    if ((p.contains("PlaybackStatus") &&
         p.value("PlaybackStatus") != "Paused") ||
        (p.contains("Metadata") &&
         b64(digest(track(p).toUtf8())) != held.value(n))) {
      held.remove(n);
      owners.remove(n);
      persistPaused();
    }
  }
}
void Media::players(bool pause) {
  auto epoch = generation;
  auto bus = QDBusConnection::sessionBus();
  auto check = [this, bus, pause, epoch](QString name) {
    playerState(this, name, [this, bus, name, pause, epoch](QVariantMap p) {
      if (epoch != generation)
        return;
      auto nameOfTrack = track(p);
      auto owner = p.value("PhoneBridgeOwner").toString();
      auto id = b64(digest(nameOfTrack.toUtf8()));
      auto playback = p["PlaybackStatus"].toString();
      if (pause) {
        if (nameOfTrack == "||" || owner.isEmpty() || playback != "Playing" ||
            !p["CanPause"].toBool())
          return;
      } else {
        bool canRestore = held.value(name) == id &&
                          owners.value(name) == owner && playback == "Paused";
        if (!canRestore) {
          held.remove(name);
          owners.remove(name);
          persistPaused();
          return;
        }
      }
      auto m = QDBusMessage::createMethodCall(owner, mpris, player,
                                              pause ? "Pause" : "Play");
      auto *w = new QDBusPendingCallWatcher(bus.asyncCall(m, 1200), this);
      connect(w, &QDBusPendingCallWatcher::finished, this,
              [this, w, name, id, owner, pause, epoch] {
                QDBusPendingReply<> reply = *w;
                w->deleteLater();
                if (!pause && !reply.isError()) {
                  held.remove(name);
                  owners.remove(name);
                  persistPaused();
                }
                if (!reply.isError() && pause) {
                  held[name] = id;
                  owners[name] = owner;
                  persistPaused();
                  if (epoch != generation && !busy && resume)
                    players(false);
                }
              });
    });
  };
  if (!pause) {
    for (const auto &n : held.keys())
      check(n);
    return;
  }
  auto msg = QDBusMessage::createMethodCall(
      "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
      "ListNames");
  auto *w = new QDBusPendingCallWatcher(bus.asyncCall(msg, 1200), this);
  connect(w, &QDBusPendingCallWatcher::finished, this, [w, check] {
    QDBusPendingReply<QStringList> r = *w;
    w->deleteLater();
    if (!r.isError())
      for (auto &name : r.value())
        if (name.startsWith("org.mpris.MediaPlayer2."))
          check(name);
  });
}
Voicemail::Voicemail(Store &s, bool allowed) : store(s), enabled(allowed) {
  deadline.setSingleShot(true);
  connect(&deadline, &QTimer::timeout, this, [this] { finish(true); });
  job.setStandardOutputFile(QProcess::nullDevice());
  job.setStandardErrorFile(QProcess::nullDevice());
  connect(&job, &QProcess::errorOccurred, this,
          [this](QProcess::ProcessError e) {
            if (e == QProcess::FailedToStart)
              finish(true);
          });
  connect(&job, &QProcess::finished, this,
          [this](int rc, QProcess::ExitStatus exit) {
            if (id.isEmpty())
              return;
            if (finishing) {
              finalized();
              return;
            }
            if (rc != 0 || exit != QProcess::NormalExit) {
              finish(true);
              return;
            }
            if (phase == "GREETING" && selection["beep"].toBool()) {
              step("BEEP");
              play(widgetDir() + "/sounds/beep.ogg");
            } else if (phase == "GREETING" || phase == "BEEP")
              record();
            else
              finish(true);
          });
}
Voicemail::~Voicemail() {
  if (!id.isEmpty()) {
    finish(true);
    if (job.state() != QProcess::NotRunning)
      job.waitForFinished(800);
  }
}
void Voicemail::step(QString s) {
  phase = s;
  if (event)
    event("voicemail.state", {{"callId", id}, {"state", phase}});
}
bool Voicemail::prepare(const QString &pub, const Obj &c, const Obj &opts,
                        Route paths) {
  if (!enabled || !id.isEmpty() || !paths.voicemail() ||
      c["protected"].toBool() || c["hfpRef"].toString().isEmpty())
    return false;
  selection = resolveGreeting(opts, preferences("phone-voicemail"),
                              c["number"].toString());
  greeting = asset(selection["asset"].toString());
  SF_INFO info{};
  auto *f = sf_open(QFile::encodeName(greeting), SFM_READ, &info);
  if (!f)
    return false;
  sf_close(f);
  if (info.frames <= 0 || info.samplerate <= 0)
    return false;
  file = QString::number(now() * 1000 +
                         QRandomGenerator::global()->bounded(1000)) +
         ".wav";
  auto dir = privateDir(store.home + "/voicemail");
  temp = privateDir(dir + "/pending") + "/" + file;
  QFile reserved(temp);
  if (!reserved.open(QIODevice::WriteOnly | QIODevice::NewOnly))
    return false;
  message = {{"id", file},
             {"callId", c["id"]},
             {"at", now()},
             {"number", c["number"]},
             {"name", c["contactName"]},
             {"contactId", c["contactId"]},
             {"greetingId", selection["id"]},
             {"greetingAsset", selection["asset"]},
             {"read", false}};
  store.draftMail(pub, message);
  owner = pub;
  id = c["id"].toString();
  ref = c["hfpRef"].toString();
  route = paths;
  accepted = false;
  started = 0;
  finishing = false;
  terminateOnFinish = false;
  step("ANSWERING");
  deadline.start(8000);
  return true;
}
void Voicemail::answered(bool ok) {
  if (id.isEmpty())
    return;
  if (!ok) {
    finish(false);
    return;
  }
  accepted = true;
  step("CONNECTING");
}
void Voicemail::observe(bool exists, bool connected, bool transport,
                        const Route &r) {
  if (id.isEmpty() || finishing)
    return;
  if (!exists) {
    finish(false);
    return;
  }
  if (!r.voicemail() || r.rx != route.rx || r.tx != route.tx) {
    finish(accepted);
    return;
  }
  if (accepted && connected && transport && phase == "CONNECTING")
    active();
  else if ((phase == "GREETING" || phase == "BEEP" || phase == "RECORDING") &&
           (!connected || !transport))
    finish(true);
}
void Voicemail::active() {
  deadline.start(120000);
  step("GREETING");
  play(greeting);
}
void Voicemail::play(const QString &f) {
  job.start("pw-play", {"--properties", flags, "--target", route.tx, f});
}
void Voicemail::record() {
  step("RECORDING");
  started = elapsed();
  deadline.start(selection["seconds"].toInt() * 1000);
  job.start("pw-record", {"--properties", flags, "--target", route.rx,
                          "--channels", "1", "--format", "s16", temp});
}
void Voicemail::cancel(bool takeover) { finish(!takeover && accepted); }
void Voicemail::finish(bool terminate) {
  if (id.isEmpty() || finishing)
    return;
  finishing = true;
  terminateOnFinish = terminate && accepted;
  deadline.stop();
  step("FINALIZING");
  if (terminateOnFinish && hangup) {
    terminateOnFinish = false;
    hangup(id, ref);
  }
  if (job.state() != QProcess::NotRunning) {
    if (job.processId() > 0)
      ::kill(job.processId(), SIGINT);
    else
      job.terminate();
    auto session = id;
    QTimer::singleShot(900, this, [this, session] {
      if (finishing && id == session && job.state() != QProcess::NotRunning)
        job.kill();
    });
  } else
    finalized();
}
void Voicemail::finalized() {
  bool recorded = false;
  if (started && QFileInfo(temp).size() > 44) {
    SF_INFO i{};
    auto *f = sf_open(QFile::encodeName(temp), SFM_READ, &i);
    if (f)
      sf_close(f);
    if (i.frames > 0 && i.samplerate > 0 &&
        QFile::rename(temp, store.home + "/voicemail/" + file)) {
      message["seconds"] = qMax<qint64>(1, i.frames / i.samplerate);
      store.addMail(owner, message);
      recorded = true;
      if (event)
        event("voicemail.received", message);
    }
  }
  if (!recorded)
    QFile::remove(temp);
  store.clearDraft(owner, file);
  QString cid = id, oldRef = ref;
  bool end = terminateOnFinish;
  step(recorded ? "COMPLETED" : "CANCELLED");
  id.clear();
  ref.clear();
  phase = "IDLE";
  started = 0;
  finishing = false;
  accepted = false;
  if (end && hangup)
    hangup(cid, oldRef);
}
