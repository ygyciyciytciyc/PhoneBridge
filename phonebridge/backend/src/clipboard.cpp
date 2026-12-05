#include "clipboard.hpp"
#include "clip_content.hpp"

namespace {
constexpr int wireLimit = 3 * 1024 * 1024 + 4096;
QString worker() {
  return QCoreApplication::applicationDirPath() + "/phonebridge-clipboard";
}
bool validId(const QString &id) {
  return !QUuid(id).isNull() && QUuid(id).toString(QUuid::WithoutBraces) == id;
}
QString permissionKey(const QString &phone) {
  return "clipboardAllowed/" + QString::fromLatin1(digest(phone.toUtf8()));
}
} // namespace

DesktopClipboard::DesktopClipboard(Store &s, Link &l, bool test)
    : store(s), link(l), isolated(test),
      directory(privateDir(s.home + "/clipboard-paste")) {
  bool ok = false;
  const int saved = store.get("clipboard/retention").toInt(&ok);
  if (ok && saved >= 0 && saved <= 525600)
    minutes = saved;
  owner = store.get("clipboard/owner");
  expiry.setSingleShot(true);
  connect(&expiry, &QTimer::timeout, this, &DesktopClipboard::updateHistory);
  connect(&watcher, &QProcess::readyReadStandardOutput, this, [this] {
    while (watcher.canReadLine()) {
      const auto row = watcher.readLine(wireLimit + 2);
      if (row.endsWith('\n'))
        outbound(Clip::parse(QJsonDocument::fromJson(row).object()));
    }
  });
  connect(&watcher, &QProcess::finished, this, [this] {
    if (!session.isEmpty())
      stop(true);
  });
  connect(&watcher, &QProcess::errorOccurred, this,
          [this](QProcess::ProcessError e) {
            if (e == QProcess::FailedToStart && !session.isEmpty())
              stop(true);
          });
  updateHistory();
}
bool DesktopClipboard::allowed() const {
  return !link.phone.isEmpty() && store.get(permissionKey(link.phone)) == "yes";
}
Obj DesktopClipboard::state() const {
  return {{"allowed", allowed()},
          {"sync", allowed() && ready && !session.isEmpty() &&
                       activePhone == link.phone},
          {"revision", revision},
          {"retentionMinutes", minutes}};
}
Arr DesktopClipboard::permissions() const {
  Arr rows;
  for (const auto &entry : store.devices()) {
    const auto device = entry.toObject();
    const auto id = device["id"].toString();
    const auto pub = store.resolveDevice(id);
    rows.append(Obj{{"id", id},
                    {"name", device["label"]},
                    {"connected", link.connected(pub)},
                    {"allowed", store.get(permissionKey(pub)) == "yes"}});
  }
  return rows;
}
Obj DesktopClipboard::allow(bool enabled, const QString &device) {
  const auto pub = device.isEmpty() ? link.phone : store.resolveDevice(device);
  if (pub.isEmpty())
    return outcome(false, "Choose a saved phone");
  store.set(permissionKey(pub), enabled ? "yes" : "no");
  ++revision;
  if (!enabled && pub == link.phone)
    stop(true);
  else if (changed)
    changed();
  return outcome(true);
}
void DesktopClipboard::revoke(const QString &phone) {
  store.set(permissionKey(phone), "no");
  if (activePhone == phone)
    stop(true);
}
void DesktopClipboard::stop(bool tellPhone) {
  const auto old = std::exchange(session, {}),
             phone = std::exchange(activePhone, {});
  ready = false;
  rich = false;
  last.clear();
  if (watcher.state() != QProcess::NotRunning) {
    watcher.kill();
    watcher.waitForFinished(700);
  }
  if (pendingPublisher && pendingPublisher->property("peerWrite").toBool())
    pendingPublisher->kill();
  if (tellPhone && !old.isEmpty() && link.connected(phone))
    link.sendTo(phone,"clipboard.ended", {{"session", old}});
  if (changed)
    changed();
}
void DesktopClipboard::reset() { stop(true); }
void DesktopClipboard::updateHistory() {
  const auto rows = store.clipRows();
  QSet<QString> keep;
  qint64 soonest = 0;
  for (const auto &row : rows) {
    const auto r = row.toObject();
    keep.insert(r["id"].toString());
    const auto due = r["expires"].toInteger();
    if (due && (!soonest || soonest > due))
      soonest = due;
  }
  if (!owner.isEmpty() && !keep.contains(owner)) {
    // Disconnecting our Wayland source only clears the selection if it is still
    // the owner.
    if (!isolated && validId(owner)) {
      auto *clear = new QProcess(this);
      connect(clear, &QProcess::finished, clear, &QObject::deleteLater);
      connect(clear, &QProcess::errorOccurred, clear, [clear] {
        if (clear->state() == QProcess::NotRunning)
          clear->deleteLater();
      });
      QTimer::singleShot(4500, clear, [clear] {
        if (clear->state() != QProcess::NotRunning)
          clear->kill();
      });
      clear->start(worker(), {"clear", owner});
    }
    if (publisher)
      publisher->kill();
    fixture = {};
    owner.clear();
    store.set("clipboard/owner", {});
  }
  if (pendingPublisher &&
      !keep.contains(pendingPublisher->property("entryId").toString()))
    pendingPublisher->kill();
  QDir root(directory);
  for (const auto &d :
       root.entryInfoList(QDir::Dirs | QDir::NoDotAndDotDot | QDir::NoSymLinks))
    if (validId(d.fileName()) && !keep.contains(d.fileName()))
      QDir(d.absoluteFilePath()).removeRecursively();
  expiry.stop();
  if (soonest)
    expiry.start(int(std::clamp<qint64>(soonest - now(), 1, INT_MAX)));
  ++revision;
  if (changed)
    changed();
}
QString DesktopClipboard::remember(const Obj &value) {
  const auto id = store.rememberClip(value, minutes);
  if (!id.isEmpty())
    updateHistory();
  return id;
}
Obj DesktopClipboard::delivery(const Obj &value) const {
  auto body = Clip::packet(value);
  if (!rich) {
    body.remove("clip");
    if (body["text"].toString().isEmpty())
      return {};
  }
  body["session"] = session;
  return body;
}
void DesktopClipboard::outbound(const Obj &value) {
  if (value.isEmpty() || !ready || session.isEmpty() ||
      activePhone != link.phone || !allowed())
    return;
  const auto hash = digest(bytes(value));
  if (hash == last)
    return;
  const auto body = delivery(value);
  if (body.isEmpty() || remember(value).isEmpty())
    return;
  last = hash;
  link.send("clipboard.receive", body);
}
void DesktopClipboard::place(const Obj &value, const QString &id, Done done) {
  if (id.isEmpty()) {
    done(false, "Clipboard history is full");
    return;
  }
  if (isolated) {
    fixture = value;
    owner = id;
    done(true, {});
    return;
  }
  if (pendingPublisher)
    pendingPublisher->kill();
  auto *proc = new QProcess(this);
  pendingPublisher = proc;
  proc->setProperty("entryId", id);
  auto callback = std::make_shared<Done>(std::move(done));
  auto finish = [callback](bool ok) {
    if (*callback)
      std::exchange(*callback, {})(
          ok, ok ? QString{} : "Could not set the Wayland clipboard");
  };
  connect(proc, &QProcess::started, proc, [proc, value] {
    proc->write(bytes(Clip::packet(value)));
    proc->closeWriteChannel();
  });
  connect(proc, &QProcess::readyReadStandardOutput, proc,
          [this, proc, id, finish] {
            if (!proc->canReadLine() ||
                !QJsonDocument::fromJson(proc->readLine(256))
                     .object()["ready"]
                     .toBool())
              return;
            if (pendingPublisher != proc) {
              proc->kill();
              return;
            }
            pendingPublisher.clear();
            if (publisher && publisher != proc)
              publisher->terminate();
            publisher = proc;
            owner = id;
            store.set("clipboard/owner", id);
            finish(true);
          });
  connect(proc, &QProcess::errorOccurred, proc,
          [proc, finish](QProcess::ProcessError e) {
            if (e == QProcess::FailedToStart) {
              finish(false);
              proc->deleteLater();
            }
          });
  connect(proc, &QProcess::finished, proc, [proc, finish] {
    finish(false);
    proc->deleteLater();
  });
  QTimer::singleShot(7000, proc, [proc, callback] {
    if (*callback)
      proc->kill();
  });
  proc->start(worker(), {"copy", id, directory});
}
void DesktopClipboard::read(std::function<void(Obj)> done) {
  if (isolated) {
    done(fixture);
    return;
  }
  auto *proc = new QProcess(this);
  auto callback = std::make_shared<std::function<void(Obj)>>(std::move(done));
  auto finish = [proc, callback](Obj value) {
    if (*callback)
      std::exchange(*callback, {})(value);
    proc->deleteLater();
  };
  connect(proc, &QProcess::errorOccurred, proc,
          [finish](QProcess::ProcessError e) {
            if (e == QProcess::FailedToStart)
              finish({});
          });
  connect(proc, &QProcess::finished, proc,
          [proc, finish](int code, QProcess::ExitStatus status) {
            const auto data = proc->readAllStandardOutput();
            finish(!code && status == QProcess::NormalExit &&
                           data.size() <= wireLimit
                       ? Clip::parse(QJsonDocument::fromJson(data).object())
                       : Obj{});
          });
  QTimer::singleShot(8000, proc, [proc] {
    if (proc->state() != QProcess::NotRunning)
      proc->kill();
  });
  proc->start(worker(), {"read"});
}
void DesktopClipboard::receive(const QString &type, const Obj &body,
                               Done done) {
  if (!allowed()) {
    done(false, "Enable clipboard for this phone in the desktop panel");
    return;
  }
  const auto id = body["session"].toString();
  if (type == "clipboard.sync") {
    if (!validId(id)) {
      done(false, "Invalid session");
      return;
    }
    if (!isolated &&
        (!QFileInfo(worker()).isExecutable() ||
         (qEnvironmentVariableIsEmpty("WAYLAND_DISPLAY") &&
          qEnvironmentVariableIsEmpty("PHONEBRIDGE_CLIPBOARD_DISPLAY")))) {
      done(false, "Wayland clipboard is unavailable");
      return;
    }
    stop(false);
    session = id;
    activePhone = link.phone;
    rich = body["rich"].toBool();
    done(true, {});
    return;
  }
  const bool matches =
      !id.isEmpty() && id == session && activePhone == link.phone;
  if (type == "clipboard.end") {
    if (!matches) {
      done(false, "Session ended");
      return;
    }
    stop(false);
    done(true, {});
    return;
  }
  if (type == "clipboard.ready") {
    if (!matches || ready) {
      done(false, "Session ended");
      return;
    }
    auto start = [this, id, done](bool ok, QString why) {
      if (!ok || session != id || activePhone != link.phone || !allowed()) {
        done(false, why);
        return;
      }
      ready = true;
      if (!isolated)
        watcher.start(worker(), {"watch"});
      if (changed)
        changed();
      done(true, {});
    };
    if (body.contains("initialClip"))
      receive("clipboard.put", {{"session", id}, {"clip", body["initialClip"]}},
              start);
    else if (body.contains("initial"))
      receive("clipboard.put", {{"session", id}, {"text", body["initial"]}},
              start);
    else
      start(true, {});
    return;
  }
  const auto value = Clip::parse(body);
  if (type != "clipboard.put" || (body.contains("session") && !matches) ||
      value.isEmpty()) {
    done(false, "Clipboard share is unavailable");
    return;
  }
  const auto hash = digest(bytes(value));
  place(value, remember(value), [this, hash, done](bool ok, QString why) {
    if (ok)
      last = hash;
    done(ok, why);
  });
  if (pendingPublisher)
    pendingPublisher->setProperty("peerWrite", true);
}
void DesktopClipboard::push(Done done) {
  if (!ready || session.isEmpty() || activePhone != link.phone || !allowed()) {
    done(false, "Start clipboard sync in Share first");
    return;
  }
  const auto id = session, phone = activePhone;
  read([this, id, phone, done](Obj value) {
    if (value.isEmpty() || id != session || !ready || phone != link.phone ||
        !allowed()) {
      done(false, "Clipboard unavailable");
      return;
    }
    const auto body = delivery(value);
    if (body.isEmpty() || remember(value).isEmpty()) {
      done(false, "This item could not be shared");
      return;
    }
    link.ask("clipboard.receive", body, done);
  });
}
void DesktopClipboard::manage(const QString &op, const Obj &args, Reply reply) {
  auto done = [reply](bool ok, QString why) { reply(outcome(ok, why)); };
  const auto id = args["id"].toString();
  if (op == "clipboard.history") {
    reply({{"ok", true},
           {"rows", store.clipRows(args["search"].toString())},
           {"devices", permissions()},
           {"search", args["search"].toString().left(256)}});
    return;
  }
  if (op == "clipboard.retention") {
    const int n = args["minutes"].toInt(-1);
    if (n < 0 || n > 525600) {
      done(false, "Choose a valid expiration time");
      return;
    }
    minutes = n;
    store.set("clipboard/retention", QString::number(n));
    updateHistory();
    done(true, {});
    return;
  }
  if (op == "clipboard.edit" && validId(id) && store.editClip(id, args)) {
    updateHistory();
    done(true, {});
    return;
  }
  if (op == "clipboard.copy" && validId(id)) {
    const auto value = store.clipEntry(id);
    if (!value.isEmpty()) {
      place(value, id, [this, value, done](bool ok, QString why) {
        if (ok)
          outbound(value);
        done(ok, why);
      });
      return;
    }
  }
  if (op == "clipboard.capture") {
    read([this, done](Obj value) {
      bool ok = !value.isEmpty() && !remember(value).isEmpty();
      done(ok, ok ? QString{} : "No supported clipboard item to save");
    });
    return;
  }
  done(false, "Clipboard entry unavailable");
}
