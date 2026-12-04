#include "automation.hpp"
#include <algorithm>

namespace {
const QStringList phases = {"call.incoming", "call.active", "call.ended", "call.lost"};
bool matches(const Obj &rule, const Obj &call) {
  auto match = rule["match"].toObject();
  for (auto it = match.begin(); it != match.end(); ++it)
    if (it.value() != call.value(it.key())) return false;
  return true;
}
bool textField(const QJsonValue &v, qsizetype limit = 255) {
  const auto s = v.toString();
  return !s.trimmed().isEmpty() && s.size() <= limit && !s.contains(QChar::Null);
}
bool only(const Obj &o, const QStringList &names) {
  for (auto it = o.begin(); it != o.end(); ++it)
    if (!names.contains(it.key())) return false;
  return true;
}
QString validate(const Obj &cfg) {
  if (!only(cfg, {"rules"}) || !cfg["rules"].isArray() || cfg["rules"].toArray().size() > 64)
    return "Expected an array of up to 64 rules";
  for (auto value : cfg["rules"].toArray()) {
    const auto r = value.toObject();
    if (!only(r, {"on","match","actions"}) || !phases.contains(r["on"].toString()) ||
        !r["actions"].isArray() || r["actions"].toArray().isEmpty() || r["actions"].toArray().size() > 16)
      return "Choose a call event and 1 to 16 actions";
    const auto m = r["match"].toObject();
    if ((r.contains("match") && !r["match"].isObject()) || !only(m, {"provider","direction","number","simId"}))
      return "Unknown call filter";
    for (auto it = m.begin(); it != m.end(); ++it)
      if (!textField(it.value())) return "Invalid call filter";
    for (const auto value : r["actions"].toArray()) {
      const auto a = value.toObject();
      const auto type = a["type"].toString();
      if (type == "lua" || type == "fish") {
        const auto file = a["file"].toString();
        if (!only(a, {"type","file"}) || !QRegularExpression("^[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,95}$").match(file).hasMatch() ||
            !file.endsWith("." + type)) return "Choose a local script filename with its language extension";
        continue;
      }
      if (r["on"] == "call.ended" || r["on"] == "call.lost") return "Audio actions require an incoming or active call";
      if (type == "media.pause" && only(a, {"type"})) continue;
      if (type == "audio.switch" && only(a, {"type","input","output"}) && (a.contains("input") || a.contains("output")) &&
          (!a.contains("input") || textField(a["input"])) && (!a.contains("output") || textField(a["output"]))) continue;
      if (type == "audio.duck" && only(a, {"type","application","percent"}) && textField(a["application"]) &&
          a["percent"].toInt(-1) >= 0 && a["percent"].toInt(-1) <= 100) continue;
      return "Invalid automation action or volume percentage";
    }
  }
  return {};
}
} // namespace

CallAutomation::CallAutomation(Store &s, const QString &runtime, bool live)
    : store(s), scripts(privateDir(s.home + "/automation")), journal(runtime + "/automation-audio.json"), hardware(live) {
  const auto config = QJsonDocument::fromJson(s.get("automationRules").toUtf8()).object();
  if (validate(config).isEmpty()) rules = config["rules"].toArray();
  connect(&audioWorker, &QProcess::readyReadStandardOutput, this, [this] {
    while (audioWorker.canReadLine()) {
      const auto result = QJsonDocument::fromJson(audioWorker.readLine()).object();
      if (event && !result.isEmpty()) event("automation.audio", result);
    }
  });
  connect(&audioWorker, &QProcess::finished, this, [this] {
    if (!stopping && hardware && (!audioPolicy.isEmpty() || QFileInfo::exists(journal)))
      QTimer::singleShot(1200, this, [this] { audio(audioPolicy); });
  });
  if (hardware && QFileInfo::exists(journal)) audio({});
}
Obj CallAutomation::settings() const { return {{"rules",rules},{"scripts",scripts},{"audioPolicy",audioPolicy},{"mediaPauseRequested",pause}}; }
Obj CallAutomation::configure(const Obj &cfg) {
  const auto reason = validate(cfg);
  if (!reason.isEmpty()) return outcome(false, reason);
  store.set("automationRules", QString::fromUtf8(bytes(cfg)));
  rules = cfg["rules"].toArray();
  reconcile();
  return outcome(true);
}
void CallAutomation::script(const Obj &action, const Obj &call, const QString &phase) {
  const auto language = action["type"].toString(), file = action["file"].toString();
  auto report = [this, file, phase](bool ok, const QString &why) {
    if (event) event("automation.script", {{"ok",ok},{"file",file},{"trigger",phase},{"reason",why}});
  };
  const QFileInfo path(scripts + "/" + file);
  if (!path.isFile() || path.isSymLink() || !path.isReadable()) { report(false,"Script is unavailable"); return; }
  if (jobs.size() >= 16) { report(false,"Script concurrency limit reached"); return; }
  auto *p = new QProcess(this);
  jobs.insert(p);
  const Obj payload{{"event",phase},{"call",call}};
  auto env = QProcessEnvironment::systemEnvironment();
  env.insert("PHONEBRIDGE_EVENT",phase);
  env.insert("PHONEBRIDGE_CALL_ID",call["id"].toString());
  env.insert("PHONEBRIDGE_NUMBER",call["number"].toString());
  env.insert("PHONEBRIDGE_SCRIPTS",scripts);
  p->setProcessEnvironment(env);
  p->setWorkingDirectory(scripts);
  p->setStandardOutputFile(QProcess::nullDevice());
  p->setStandardErrorFile(QProcess::nullDevice());
  connect(p, &QProcess::started, p, [p,payload] { p->write(bytes(payload) + "\n"); p->closeWriteChannel(); });
  auto finish = [this,p,report](bool ok, const QString &why) {
    if (jobs.remove(p)) { report(ok,why); p->deleteLater(); }
  };
  connect(p, &QProcess::finished, p, [finish](int code, QProcess::ExitStatus status) {
    const bool ok = code == 0 && status == QProcess::NormalExit;
    finish(ok, ok ? QString{} : QStringLiteral("Script failed or timed out"));
  });
  connect(p, &QProcess::errorOccurred, p, [finish](QProcess::ProcessError error) {
    if (error == QProcess::FailedToStart) finish(false,"Interpreter is unavailable");
  });
  QTimer::singleShot(10000, p, [p] { if (p->state() != QProcess::NotRunning) p->kill(); });
  QStringList args;
  if (language == "fish") args << "--no-config";
  args << path.absoluteFilePath();
  p->start("/usr/bin/" + language, args);
}
void CallAutomation::trigger(const Session &session, const QString &phase) {
  const auto key = session.peer + "/" + session.call["id"].toString() + "/" + phase;
  if (fired.known(key)) return;
  fired.put(key, {});
  for (const auto &value : rules) {
    const auto rule = value.toObject();
    if (rule["on"] != phase || !matches(rule,session.call)) continue;
    for (const auto &a : rule["actions"].toArray()) {
      const auto action = a.toObject();
      if (action["type"] == "lua" || action["type"] == "fish") script(action,session.call,phase);
    }
  }
}
void CallAutomation::update(const QMap<QString, Obj> &calls, const QString &peer) {
  if (stopping) return;
  for (auto it = current.begin(); it != current.end();) {
    auto found = calls.constFind(it.key());
    if (found == calls.cend() || found->value("protected").toBool() || peer.isEmpty()) {
      if (found == calls.cend() && !peer.isEmpty()) trigger(it.value(), "call.ended");
      it = current.erase(it);
    } else ++it;
  }
  if (!peer.isEmpty()) for (auto it = calls.begin(); it != calls.end(); ++it) {
    const auto &c = it.value();
    if (c["protected"].toBool()) continue;
    auto &s = current[it.key()];
    if (!s.order) s.order = ++sequence;
    s.call = c; s.peer = peer;
    const auto state = c["state"].toString();
    QString phase;
    if ((state == "RINGING" || state == "WAITING" || state == "INCOMING") && c["direction"] != "outgoing") phase = "call.incoming";
    if (state == "ACTIVE" || state == "HOLDING") phase = "call.active";
    if (!phase.isEmpty() && !s.phases.contains(phase)) { s.phases << phase; trigger(s,phase); }
  }
  reconcile();
}
void CallAutomation::disconnected() {
  for (const auto &s : std::as_const(current)) trigger(s,"call.lost");
  current.clear();
  reconcile();
}
void CallAutomation::reconcile() {
  pause = false;
  Obj desired, duck;
  auto sessions = current.values();
  std::sort(sessions.begin(), sessions.end(), [](const auto &a, const auto &b) { return a.order < b.order; });
  for (const auto &session : sessions) for (const auto &v : rules) {
    const auto rule = v.toObject();
    if (!session.phases.contains(rule["on"].toString()) || !matches(rule,session.call)) continue;
    for (auto v : rule["actions"].toArray()) {
      const auto a = v.toObject();
      if (a["type"] == "media.pause") pause = true;
      if (a["type"] == "audio.switch") for (const auto &key : {QStringLiteral("input"),QStringLiteral("output")})
        if (a.contains(key)) desired[key] = a[key];
      if (a["type"] == "audio.duck") {
        const auto app = a["application"].toString();
        duck[app] = std::min(duck.value(app).toInt(100),a["percent"].toInt());
      }
    }
  }
  if (!duck.isEmpty()) desired["duck"] = duck;
  if (desired != audioPolicy) { audioPolicy = desired; audio(desired); }
}
void CallAutomation::audio(const Obj &policy) {
  if (!hardware || stopping) return;
  if (audioWorker.state() == QProcess::NotRunning)
    audioWorker.start("/usr/bin/python3", {"-I","-B",QCoreApplication::applicationDirPath() + "/automation_audio.py",journal});
  audioWorker.write(bytes(policy) + "\n");
}
void CallAutomation::shutdown() {
  stopping = true;
  if (audioWorker.state() != QProcess::NotRunning) {
    audioWorker.closeWriteChannel();
    if (!audioWorker.waitForFinished(4000)) { audioWorker.kill(); audioWorker.waitForFinished(500); }
  }
  for (auto *p : std::as_const(jobs).values()) { p->kill(); p->waitForFinished(500); }
}
