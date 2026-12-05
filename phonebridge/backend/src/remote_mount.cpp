#include "remote_mount.hpp"
#include <cerrno>
#include <unistd.h>
#include <sys/prctl.h>

RemoteMount::RemoteMount(Store &s, Link &l, QString dir, bool test)
    : store(s), link(l), runtime(std::move(dir)), isolated(test) {
  for (const QString &app : {QStringLiteral("dolphin"), QStringLiteral("thunar")})
    if (!QStandardPaths::findExecutable(app).isEmpty()) browsers << app;
  for (const QStringList &entry : QList<QStringList>{{"xdg-terminal-exec", "--"}, {"kitty"}, {"konsole", "-e"},
      {"foot"}, {"alacritty", "-e"}, {"xfce4-terminal", "-x"}, {"gnome-terminal", "--"}, {"xterm", "-e"}}) {
    if (!QStandardPaths::findExecutable(entry.first()).isEmpty()) { terminal = entry; break; }
  }
  if (!terminal.isEmpty() && !QStandardPaths::findExecutable("yazi").isEmpty()) browsers << "yazi";
  bool ok;
  int saved = store.get("folderCacheMiB").toInt(&ok);
  cacheMiB = ok ? qBound(0, saved, 256) : 16;
  connect(&radio, &QProcess::finished, this, [this](int code) {
    if (code) {
      const auto detail = QString::fromUtf8(radio.readAllStandardError()).trimmed().left(220);
      if (!detail.isEmpty()) error = detail;
    }
    if (changed) changed();
  });
  connect(&radio, &QProcess::errorOccurred, this, [this](QProcess::ProcessError e) {
    if (e == QProcess::FailedToStart) { error = "Could not start Wi-Fi Direct."; if (changed) changed(); }
  });
  connect(&worker, &QProcess::finished, this, [this] { finished(); });
  connect(&worker, &QProcess::errorOccurred, this, [this](QProcess::ProcessError e) {
    if (e == QProcess::FailedToStart) finished();
  });
  connect(&timer, &QTimer::timeout, this, [this] {
    for (const auto &id : waiting.keys())
      if (waiting.value(id).until <= elapsed()) waiting.take(id).reply({{"errno", ETIMEDOUT}});
    if (starting && elapsed() - started > 12000) {
      error = "The filesystem mount timed out.";
      stop();
    }
  });
  timer.start(500);
}
bool RemoteMount::online() const {
  return !grant.isEmpty() && peer == link.phone && mountedGrant == grant && !stopping;
}
QString RemoteMount::radioProfile() const {
  auto phone = store.get("selectedPhone");
  if (phone.isEmpty() && store.devices().size() == 1) phone = store.get("lastPhone");
  return phone.isEmpty() ? QString() : store.get("shareProfile/" + phone);
}
Obj RemoteMount::state() const {
  return {{"available", !grant.isEmpty()}, {"usingRadio", usingRadio()},
          {"canConnect", !isolated && link.phone.isEmpty() && !QUuid(radioProfile()).isNull()}, {"mounted", mounted}, {"source",source}, {"grant",grant}, {"deviceId",link.phone.isEmpty()?QString{}:b64(digest(link.phone.toUtf8()))}, {"busy", bool(starting) || stopping},
          {"online", mounted && online()}, {"browsers", Arr::fromStringList(browsers)}, {"name", lease.isEmpty() ? name : mountedName},
          {"edit", editable}, {"path", mounted ? path : QString()}, {"cacheMiB", cacheMiB}, {"error", error}};
}
void RemoteMount::failPending(int n) {
  for (const auto &p : std::exchange(waiting, {})) p.reply({{"errno", n}});
}
void RemoteMount::disconnected() {
  grant.clear(); source.clear(); name.clear(); editable = false;
  failPending(ENOTCONN);
}
void RemoteMount::receive(const QString &type, const Obj &p) {
  if (type == "fs.result") {
    const auto ref = p["ref"].toString();
    if (!waiting.contains(ref) || !online()) return;
    Obj result = p;
    result.remove("ref");
    result["cacheMiB"] = cacheMiB;
    waiting.take(ref).reply(result);
    return;
  }
  if (type != "fs.export" || link.phone.isEmpty()) return;
  const auto next = p["grant"].toString();
  grant = QUuid(next).isNull() ? QString() : next;
  source=p["source"].toString();
  name = p["name"].toString().left(255);
  editable = !grant.isEmpty() && p["edit"].toBool();
  if (!lease.isEmpty() && peer == link.phone && mountedGrant != grant) stop();
  if (changed) changed();
}
void RemoteMount::start(Reply reply) {
  if (mounted && online()) { reply({{"ok", true}, {"path", path}}); return; }
  if (!lease.isEmpty() || grant.isEmpty() || link.phone.isEmpty()) {
    reply(outcome(false, "Connect the paired phone over Wi-Fi Direct and choose a folder in Share."));
    return;
  }
  const auto root = privateDir(runtime + "/mounts");
  path = root + "/Android-" + QString::fromLatin1(digest(link.phone.toUtf8()).toHex().left(12));
  QDir dir(path);
  if (!QDir().mkdir(path) && (QFileInfo(path).isSymLink() || !QFileInfo(path).isDir() ||
      QFileInfo(path).ownerId() != getuid() || !dir.isEmpty(QDir::AllEntries | QDir::Hidden | QDir::System | QDir::NoDotAndDotDot))) {
    path.clear(); reply(outcome(false, "The mount directory is already in use.")); return;
  }
  privateDir(path);
  error.clear(); lease = uid(); peer = link.phone; mountedGrant = grant; mountedName = name;
  starting = std::move(reply); started = elapsed(); stopping = false;
  const QString helper = QCoreApplication::applicationDirPath() + "/phonebridge-fs";
  const QStringList args{runtime + "/control.sock", lease, path};
  // The daemon has NoNewPrivileges. The user manager launches the ordinary FUSE client
  // so fusermount3 retains its system-provided mount privileges.
  if (isolated && prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0) == 0) worker.start(helper, args);
  else worker.start("systemd-run", QStringList{"--user", "--pipe", "--wait", "--collect", "--quiet",
      "--service-type=exec", "--unit=phonebridge-fs-" + lease, "--", helper} + args);
  if (changed) changed();
}
void RemoteMount::stop() {
  if (usingRadio()) radio.closeWriteChannel();
  if (lease.isEmpty() || stopping) return;
  if (online()) link.send("fs.release");
  stopping = true;
  failPending(ESTALE);
  worker.closeWriteChannel(); // EOF also tears down the mount after an unexpected daemon exit.
  if (changed) changed();
}
void RemoteMount::finished() {
  if (lease.isEmpty()) return;
  if (!stopping) {
    if (online()) link.send("fs.release");
    const auto detail = QString::fromLocal8Bit(worker.readAllStandardError()).trimmed().left(300);
    error = detail.isEmpty() ? "The FUSE mount helper stopped." : detail;
  }
  failPending(ESTALE);
  if (usingRadio()) radio.closeWriteChannel();
  if (!path.isEmpty()) QDir().rmdir(path);
  lease.clear(); path.clear(); peer.clear(); mountedGrant.clear(); mountedName.clear(); mounted = stopping = false;
  if (starting) std::exchange(starting, {})(outcome(false, error.isEmpty() ? "Mount cancelled" : error));
  if (changed) changed();
}
void RemoteMount::shutdown() {
  changed = {}; timer.stop(); stop();
  if (usingRadio()) { radio.terminate(); radio.waitForFinished(2200); }
  if (worker.state() != QProcess::NotRunning && !worker.waitForFinished(1800)) {
    worker.terminate(); worker.waitForFinished(700);
  }
}
void RemoteMount::rpc(Obj p, Reply reply) {
  if (lease.isEmpty() || p.take("lease").toString() != lease || stopping) { reply({{"errno", ESTALE}}); return; }
  if (!online()) { reply({{"errno", ENOTCONN}}); return; }
  if (waiting.size() >= 16) { reply({{"errno", EBUSY}}); return; }
  if (!cacheMiB) p.remove("version");
  const auto ref = uid();
  p["grant"] = grant; p["ref"] = ref;
  waiting.insert(ref, {elapsed() + 10000, std::move(reply)});
  link.send("fs.request", p);
}
void RemoteMount::local(const QString &op, const Obj &p, Reply reply) {
  if (op == "files.mount.connect") {
    const auto profile = radioProfile();
    if (isolated || usingRadio() || !link.phone.isEmpty() || QUuid(profile).isNull()) {
      reply(outcome(false, "Select a saved phone in Devices first.")); return;
    }
    error.clear();
    store.set("connectionPaused", "false");
    radio.start("/usr/bin/python3", {"-B", QCoreApplication::applicationDirPath() + "/wifi_p2p.py", "mount-station", profile});
    if (changed) changed();
    reply(outcome(true)); return;
  }
  if (op == "files.mount.status") { reply(state()); return; }
  if (op == "files.mount.start") { start(std::move(reply)); return; }
  if (op == "files.mount.stop") { stop(); reply(outcome(true)); return; }
  if (op == "files.mount.cache") {
    const int value = p["mib"].toInt(-1);
    if (value < 0 || value > 256) { reply(outcome(false, "Choose 0 to 256 MiB.")); return; }
    cacheMiB = value; store.set("folderCacheMiB", QString::number(value));
    if (changed) changed();
    reply(outcome(true)); return;
  }
  if (op == "files.mount.open") {
    const auto browser = p["browser"].toString();
    if (!browser.isEmpty() && !browsers.contains(browser)) { reply(outcome(false, "File manager unavailable.")); return; }
    QStringList command{browser.isEmpty() ? QStringLiteral("xdg-open") : browser, path};
    if (browser == "yazi") command = terminal + command;
    const auto program = command.takeFirst();
    const bool ok = mounted && online() && !isolated && QProcess::startDetached(program, command);
    reply(outcome(ok, ok ? "" : "The shared folder is unavailable.")); return;
  }
  if (op == "files.mount.ready") {
    const bool ok = !lease.isEmpty() && !stopping && p["lease"] == lease;
    if (ok) {
      mounted = true;
      if (starting) std::exchange(starting, {})(Obj{{"ok", true}, {"path", path}});
      if (changed) changed();
    }
    reply(outcome(ok)); return;
  }
  if (op == "files.mount.rpc") { rpc(p, std::move(reply)); return; }
  reply(outcome(false, "Unknown mount operation"));
}
