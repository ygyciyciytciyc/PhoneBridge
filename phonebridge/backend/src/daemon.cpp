#include "daemon.hpp"
#include <QtNetwork/QHostAddress>
#include <sys/socket.h>
#include <unistd.h>
namespace {
bool incoming(const Obj &c) {
  auto state = c["state"].toString();
  return (state == "INCOMING" || state == "WAITING" || state == "RINGING") &&
         c["direction"] != "outgoing";
}
bool callRow(const Obj &p) {
  static const QStringList states = {
      "INCOMING", "DIALING", "CONNECTING",    "RINGING",     "ACTIVE",
      "HOLDING",  "WAITING", "DISCONNECTING", "DISCONNECTED"};
  return !p["id"].toString().isEmpty() && p["id"].toString().size() <= 128 &&
         states.contains(p["state"].toString());
}
QString owner(const Store &s, const Link &l) {
  return l.phone.isEmpty() ? s.get("lastPhone") : l.phone;
}
void line(QLocalSocket *client, const Obj &o) {
  client->write(bytes(o) + "\n");
}
void playerCommand(QObject *parent, const QString &path, const Arr &command,
                   Reply reply) {
  auto *socket = new QLocalSocket(parent);
  auto finish = [socket, reply](const Obj &response) {
    if (socket->property("finished").toBool())
      return;
    socket->setProperty("finished", true);
    reply(response);
    socket->abort();
    socket->deleteLater();
  };
  QObject::connect(socket, &QLocalSocket::connected, socket, [socket, command] {
    socket->write(bytes({{"command", command}, {"request_id", 1}}) + "\n");
  });
  QObject::connect(socket, &QLocalSocket::readyRead, socket, [socket, finish] {
    while (socket->canReadLine()) {
      auto response = QJsonDocument::fromJson(socket->readLine()).object();
      if (response["request_id"].toInt() != 1)
        continue;
      auto ok = response["error"] == "success";
      auto result = outcome(ok, ok ? QString{} : "player-refused-command");
      result["value"] = response["data"];
      finish(result);
      return;
    }
  });
  QObject::connect(socket, &QLocalSocket::errorOccurred, socket,
                   [finish](QLocalSocket::LocalSocketError) {
                     finish(outcome(false, "player-unavailable"));
                   });
  QTimer::singleShot(1000, socket,
                     [finish] { finish(outcome(false, "player-timeout")); });
  socket->connectToServer(path);
}
bool mediaFile(const QString &s) {
  return QRegularExpression("^[0-9]+[.]wav$").match(s).hasMatch();
}
} // namespace
Daemon::Daemon(Store &s, Link &l, const QString &runtime, bool test, bool defer)
    : store(s), link(l), files(l,test), enhanced(s,test), transferQueue(s,l,files,enhanced), folders(s,l,runtime,test), clipboard(s,l,test), platform(!test), audio(!test), media(!test),
      pear(s.home), automation(s, runtime, !test), isolated(test),
      armed(s.get("callsArmed").isEmpty() ? !defer
                                          : s.get("callsArmed") == "true") {
  settings =
      QJsonDocument::fromJson(s.get("desktopSettings").toUtf8()).object();
  if (!isolated) {
    for (const auto &row : store.devices())
      store.discoveryKey(store.resolveDevice(row.toObject()["id"].toString()));
  }
  connect(&shareRadio, &QProcess::started, this, [this] {
    shareRadio.write(bytes(shareRadioConfig) + "\n");
    shareRadio.closeWriteChannel();
  });
  connect(&shareRadio, &QProcess::readyReadStandardOutput, this, [this] {
    while (shareRadio.canReadLine()) {
      const auto data = QJsonDocument::fromJson(shareRadio.readLine()).object();
      if (data["nearby"].isArray()) shareRadioState(data);
    }
  });
  connect(&shareRadio, &QProcess::finished, this, [this] { shareRadioState({}); });
  automation.event = [this](const QString &kind, const Obj &data) { publish(kind,data); };
  ipc.setSocketOptions(QLocalServer::UserAccessOption);
  auto socket = runtime + "/control.sock";
  // A native lock protects peer instances. Refuse to unlink a live legacy
  // service's socket.
  if (QFileInfo::exists(socket)) {
    QLocalSocket probe;
    probe.connectToServer(socket);
    if (probe.waitForConnected(200))
      throw std::runtime_error("Local companion socket is already serving");
    QLocalServer::removeServer(socket);
  }
  if (!ipc.listen(socket))
    throw std::runtime_error("Cannot listen on private IPC socket");
  connect(&ipc, &QLocalServer::newConnection, this, &Daemon::acceptClient);
  link.connection = [this](bool connected) {
    if (!connected) {
      remoteGone();
      return;
    }
    const auto peer = handsets.value(link.phone);
    status = peer.status;
    caps = peer.capabilities;
    calls = peer.calls;
    transferQueue.phoneStatus(status);
    files.peerMaxFiles = std::clamp(caps["maxFiles"].toInt(FileShares::legacyFileLimit), 1, FileShares::maximumFileLimit);
    if (!isolated) rememberShareProfile(link.phone);
    updateShareRadio();
    applyRetention(link.phone);
    refresh(true);
    publish("device.selected", Obj{{"deviceId",b64(digest(link.phone.toUtf8()))}});
    sendState();
  };
  clipboard.changed = [this]{refresh();sendState();};
  const int savedLimit=store.get("maxShareFiles").toInt();
  if(savedLimit>=1 && savedLimit<=FileShares::maximumFileLimit)files.maxFiles=savedLimit;
  enhanced.updateLimit(files.maxFiles);
  folders.changed = [this]{sendState();};
  transferQueue.changed = [this]{sendState();};
  enhanced.changed = files.changed = [this]{transferQueue.transferChanged();sendState();};
  link.peerConnection = [this](const QString &pub, bool connected) {
    if (connected) {
      if (!returnProfile.isEmpty() && returnProfile == store.get("shareProfile/" + pub)) {
        returnProfile.clear();
        returnReady = false;
        presence.setInterval(4000);
      }
      handsets[pub];
      if (pub != link.phone) sendDesktopStatus(pub);
    } else {
      for(const auto &ref:backupReplies.keys())
        if(backupReplies.value(ref).phone==pub) backupReplies.take(ref).reply(outcome(false,"Backup phone disconnected"));
      handsets.remove(pub);
      pendingDials.remove(pub);
      publish("notices", noticeRows());
    }
    const auto id=b64(digest(pub.toUtf8()));
    publish(connected ? "device.connected" : "device.disconnected",Obj{{"deviceId",id}});
    if (!store.resolveDevice(id).isEmpty())
      store.set("deviceSeen/" + pub, QString::number(now()));
    sendState();
  };
  link.message = [this](const QString &pub, const QString &t, const Obj &p, Done done) {
    receive(pub, t, p, std::move(done));
  };
  platform.changed = [this] { refresh(); };
  audio.changed = [this] { refresh(); };
  audio.failed = [this] { refresh(); };
  audio.meter = [this](Obj p) { publish("audio.levels", p); };
  media.event = [this](QString e, Obj p) { publish(e, p); };
  connect(&presence, &QTimer::timeout, this, [this] {
    if (presence.interval() != 4000 && elapsed() >= returnUntil)
      presence.setInterval(4000);
    updateShareRadio();
    if (!link.phone.isEmpty()) {
      refresh(true);
    } else if (!isolated && !folders.usingRadio() && link.interfaceName.isEmpty() &&
               (elapsed() >= nextWifiAttempt || !requestedWifiProfile.isEmpty() || (!readyWifiProfiles.isEmpty() && elapsed()>=nextReadyWifiAttempt)) &&
               files.state()["phase"] != "Receiving" && files.state()["phase"] != "Sending" &&
               calls.isEmpty() && wifiReconnect.state() == QProcess::NotRunning && wifiPicker.state()==QProcess::NotRunning &&
               store.get("connectionPaused") != "true" && QFileInfo::exists(stateRoot()+"/p2p-profile")) {
      nextWifiAttempt = elapsed()+30000;
      automaticWifiProfile = store.get("shareProfile/" + store.get("selectedPhone"));
      QStringList args{"-B", QCoreApplication::applicationDirPath()+"/wifi_p2p.py"};
      if (QUuid(automaticWifiProfile).isNull()) {
        QFile saved(stateRoot()+"/p2p-profile");
        if (saved.open(QIODevice::ReadOnly)) automaticWifiProfile = QString::fromUtf8(saved.read(64)).trimmed();
      }
      if(automaticWifiProfile==returnProfile && !returnProfile.isEmpty() && elapsed()<returnUntil) {
        nextWifiAttempt=elapsed()+1000;
        if(returnReady && store.get("devicePaused/"+store.get("selectedPhone"))!="true") {
          returnReady=false;
          qInfo("Starting reserved desktop return");
          wifiReconnect.start("/usr/bin/python3",args<<"resume-return"<<returnProfile);
        }
        return;
      }
      const bool requested=!automaticWifiProfile.isEmpty() && requestedWifiProfile==automaticWifiProfile;
      const bool authorized=readyWifiProfiles.contains(automaticWifiProfile) && elapsed()>=nextReadyWifiAttempt;
      requestedWifiProfile.clear();
      if (!readyWifiProfiles.isEmpty() || requested)nextReadyWifiAttempt=elapsed()+30000;
      if (QUuid(automaticWifiProfile).isNull())args<<"resume";
      else args<<(authorized && joiningWifiProfiles.contains(automaticWifiProfile) ? "resume-provisioned" : requested || authorized ? "resume-requested":"resume-selected")<<automaticWifiProfile;
      wifiReconnect.start("/usr/bin/python3", args);
    }
  });
  wifiReconnect.setProcessChannelMode(QProcess::ForwardedErrorChannel);
  presence.start(4000);
  updateShareRadio();
  connect(&retentionTimer, &QTimer::timeout, this,
          [this] { applyRetention(owner(store, link)); });
  retentionTimer.start(60 * 60 * 1000);
  connect(&playback, &QProcess::finished, this,
          [this](int code, QProcess::ExitStatus exit) {
            if (code == 0 && exit == QProcess::NormalExit &&
                !playbackId.isEmpty() &&
                store.markMail(playbackOwner, playbackId, true))
              publishMailbox(playbackOwner);
            playbackOwner.clear();
            playbackId.clear();
          });
  playback.setStandardOutputFile(QProcess::nullDevice());
  playback.setStandardErrorFile(QProcess::nullDevice());
  refresh();
}
Daemon::~Daemon() {
  shutdown();
  link.connection = {};
  link.message = {};
  link.peerConnection = {};
  platform.changed = {};
  audio.changed = {};
}
void Daemon::shutdown() {
  if (shuttingDown)
    return;
  shuttingDown = true;
  automation.shutdown();
  // The bar may stay subscribed until the service exits. Detach its socket
  // callbacks while the subscriber sets and the rest of the daemon still exist.
  QObject::disconnect(&ipc, nullptr, this, nullptr);
  for (auto *client : ipc.findChildren<QLocalSocket *>()) {
    QObject::disconnect(client, nullptr, this, nullptr);
    client->abort();
  }
  ipc.close();
  presenters.clear();
  subscribers.clear();
  folders.shutdown();
  enhanced.shutdown();
  clipboard.reset();
  presence.stop();
  if (shareRadio.state() != QProcess::NotRunning) {
    shareRadio.terminate();
    if (!shareRadio.waitForFinished(700)) { shareRadio.kill(); shareRadio.waitForFinished(500); }
  }
  audio.stop();
  audio.setCallOwner({});
  media.stopRing();
  media.conversation(false, {});
  if (playback.state() != QProcess::NotRunning) {
    playback.terminate();
    playback.waitForFinished(450);
  }
}
void Daemon::acceptClient() {
  while (ipc.hasPendingConnections()) {
    auto *c = ipc.nextPendingConnection();
    struct ucred cred{};
    socklen_t n = sizeof(cred);
    if (getsockopt(c->socketDescriptor(), SOL_SOCKET, SO_PEERCRED, &cred, &n) ||
        cred.uid != getuid()) {
      c->abort();
      c->deleteLater();
      continue;
    }
    // The local file picker may submit up to 2048 absolute paths. Only files.send may use the larger envelope.
    constexpr int pathRequestBytes=16*1024*1024;
    c->setReadBufferSize(pathRequestBytes+1);
    connect(c, &QLocalSocket::disconnected, this, [this, c] {
      subscribers.remove(c);
      bool presenter = presenters.remove(c);
      c->deleteLater();
      if (presenter)
        refresh();
    });
    auto process = [this, c] {
      if (c->property("handled").toBool())
        return;
      if (c->bytesAvailable() > pathRequestBytes) {
        c->abort();
        return;
      }
      if (!c->canReadLine())
        return;
      c->setProperty("handled", true);
      const auto raw=c->readLine();
      auto request = QJsonDocument::fromJson(raw).object();
      if(raw.size()>131072 && request["op"]!="files.send" && request["op"]!="files.queue.add"){c->abort();return;}
      QPointer<QLocalSocket> peer(c);
      Reply reply = [peer](Obj result) {
        if (peer && peer->state() == QLocalSocket::ConnectedState) {
          line(peer, result);
          peer->disconnectFromServer();
        }
      };
      try {
        local(request, c, reply);
      } catch (const std::exception &) {
        reply(outcome(false, "invalid-request"));
      }
    };
    connect(c, &QLocalSocket::readyRead, this, process);
    process();
    QTimer::singleShot(4500, c, [c] {
      if (!c->property("handled").toBool())
        c->abort();
    });
  }
}
void Daemon::publish(const QString &event, QJsonValue data) {
  Obj m = {{"event", event}, {"data", data}};
  for (auto *s :
       QList<QLocalSocket *>(subscribers.begin(), subscribers.end())) {
    if (s->bytesToWrite() > 1024 * 1024)
      s->abort();
    else
      line(s, m);
  }
}
void Daemon::sendState() { publish("state", snapshot()); }
Obj Daemon::snapshot() const {
  auto sharing = transferQueue.state(enhanced.state(files.state()));
  sharing["folder"] = folders.state();
  return {{"devices", deviceRows()}, {"clipboard",clipboard.state()},{"sharing",sharing},{"shareDiscovery",shareDiscovery},{"connected", !link.phone.isEmpty()},
          {"status", status},
          {"capabilities", caps},
          {"desktop", desktop}, {"voice", voice},
          {"calls", values(calls)},
          {"notifications", noticeRows()},
          {"revision", revision},
          {"voicemail", Obj{{"state", "IDLE"}, {"callId", ""}}},
          {"ringtone", media.state}};
}
Obj Daemon::brief() const {
  int activeCalls=0;
  for (const auto &peer : handsets) activeCalls+=peer.calls.size();
  return {{"sharing",transferQueue.state(enhanced.state(files.state()))},{"backend", "cachyos-companiond"},
          {"protocol", 1},
          {"port", link.port},
          {"connected", !link.phone.isEmpty()},
          {"trusted", store.devices().size()}, {"connectedDevices", link.online().size()},
          {"widget", !presenters.empty()},
          {"hfp", desktop["hfp"]},
          {"bluetoothVoiceActive", desktop["voiceActive"]},
          {"transport", "wifi-p2p"},
          {"interface", link.interfaceName},
          {"listenAddress", link.inviteHost()},
          {"peerAddress", link.peerAddress},
          {"wifiStandard", status["wifiStandard"]},
          {"wifiFrequencyMHz", status["wifiFrequencyMHz"]},
          {"phone", status["model"]},
          {"route", status["route"]},
          {"network", status["network"]},
          {"latencyMs", status["latencyMs"]},
          {"heartbeatAgeMs", link.heartbeat
                                 ? QJsonValue(elapsed() - link.heartbeat)
                                 : QJsonValue::Null},
          {"callsArmed", armed},
          {"activeCalls", activeCalls},
          {"voicemail", "IDLE"},
          {"audioGraph", audio.running()},
          {"exclusive", false},
          {"isolated", isolated}};
}
void Daemon::publishMailbox(const QString &pub) {
  ++revision;
  publish("catalog",
          Obj{{"kind", "mailbox"}, {"unread", store.unreadMail(pub)}});
}
void Daemon::rememberShareProfile(const QString &phone) {
  // The last-used profile on disk can still refer to the previous phone during authentication.
  auto *query = new QProcess(this);
  connect(query, &QProcess::errorOccurred, query, [query](QProcess::ProcessError error) {
    if (error == QProcess::FailedToStart) query->deleteLater();
  });
  connect(query, &QProcess::finished, this, [this, query, phone](int code, QProcess::ExitStatus exit) {
    const auto lines = query->readAllStandardOutput().split('\n');
    query->deleteLater();
    if (code != 0 || exit != QProcess::NormalExit || link.phone != phone) return;
    QStringList profiles;
    for (const auto &line : lines) {
      const auto fields = line.trimmed().split(':');
      if (fields.size() == 2 && fields[1] == "wifi-p2p" && !QUuid(QString::fromLatin1(fields[0])).isNull())
        profiles.append(QString::fromLatin1(fields[0]));
    }
    if (profiles.size() == 1) store.rememberProfile(phone, profiles.front());
  });
  query->start("nmcli", {"-t", "-f", "UUID,TYPE", "connection", "show", "--active"});
}
void Daemon::shareRadioState(const Obj &state) {
  const bool enabled = store.get("shareBluetooth") != "off";
  Arr nearby;
  readyWifiProfiles.clear();joiningWifiProfiles.clear();
  if (enabled) {
    const auto heard = state["nearby"].toArray();
    for (const auto &peer : store.devices()) {
      const auto row = peer.toObject();
      if (heard.contains(row["id"])) nearby.append(Obj{{"id",row["id"]},{"name",row["label"]}});
      if (heard.contains(row["id"]) && state["ready"].toArray().contains(row["id"])) {
        const auto profile=store.get("shareProfile/"+store.resolveDevice(row["id"].toString()));
        if(!QUuid(profile).isNull()){
          readyWifiProfiles.insert(profile);
          if (profile == returnProfile && state["returning"].toArray().contains(row["id"])) {
            returnReady = true;
            returnUntil = elapsed() + 90000;
            nextWifiAttempt = 0;
            if (presence.interval() != 1000) presence.setInterval(1000);
          }
          if(state["joining"].toArray().contains(row["id"]))joiningWifiProfiles.insert(profile);
        }
      }
    }
  }
  const Obj next{{"enabled",enabled},{"advertising",enabled && state["advertising"].toBool()},
                 {"scanning",enabled && state["scanning"].toBool()},{"nearby",nearby}};
  if (shareDiscovery != next) { shareDiscovery = next; sendState(); }
}
void Daemon::updateShareRadio() {
  if (isolated || shuttingDown) return;
  const auto peers = store.discoveryPeers();
  Obj config;
  if (store.get("shareBluetooth") != "off" && !peers.isEmpty())
    config = {{"desktop",store.get("id")},{"peers",peers}};
  if (config != shareRadioConfig) {
    shareRadioConfig = config;
    nextShareRadio = 0;
    if (shareRadio.state() != QProcess::NotRunning) shareRadio.terminate();
    shareRadioState({});
  }
  if (shareDiscovery.isEmpty()) shareRadioState({});
  if (!config.isEmpty() && shareRadio.state() == QProcess::NotRunning && elapsed() >= nextShareRadio) {
    nextShareRadio = elapsed() + 12000;
    shareRadio.start("/usr/bin/python3", {"-B",QCoreApplication::applicationDirPath()+"/share_bluetooth.py"});
  }
}
void Daemon::applyRetention(const QString &pub) {
  if (pub.isEmpty())
    return;
  auto cfg = QJsonDocument::fromJson(store.get("mailRetention/" + pub).toUtf8())
                 .object();
  if (store.pruneMail(pub, cfg["days"].toInt(),
                      cfg["maxMiB"].toInteger() * 1024 * 1024))
    publishMailbox(pub);
}
Obj Daemon::directory() const {
  auto pub = owner(store, link);
  return {{"contacts", store.rows(pub, "contacts")},
          {"history", store.rows(pub, "history")},
          {"ringtones", store.rows(pub, "ringtone")},
          {"mailbox", store.mailbox(pub)},
          {"unreadVoicemail", store.unreadMail(pub)}};
}
void Daemon::refresh(bool force) {
  if (shuttingDown)
    return;
  platform.monitorVoice(!link.phone.isEmpty());
  const QString bound = link.phone.isEmpty() || !policy(link.phone)["audio"].toBool() ? QString{} : store.binding(link.phone);
  if (voiceBinding != bound) {
    voiceBinding = bound;
    nextVoiceConnect = 0;
  }
  const auto gateway = platform.voicePhones.value(bound);
  const bool hfp = gateway["connected"].toBool();
  const bool voiceActive = hfp && gateway["active"].toBool();
  if (hfp)
    nextVoiceConnect = 0;
  else if (!gateway.isEmpty() && armed && calls.isEmpty() && status["desktopMode"].toBool() && elapsed() >= nextVoiceConnect) {
    nextVoiceConnect = elapsed() + 30000;
    platform.connectVoice(bound, true, [](bool, QString) {});
  }
  Arr phones;
  for (auto it = platform.voicePhones.cbegin(); it != platform.voicePhones.cend(); ++it)
    phones.append(Obj{{"address", it.key()}, {"name", it.value()["name"]}});
  const Obj voiceInfo{{"phones", phones}, {"bound", bound}, {"name", gateway["name"]}};
  const bool voiceListChanged = voice != voiceInfo;
  voice = voiceInfo;
  audio.select(bound, settings["input"].toString(), settings["output"].toString());
  auto route = audio.routes();
  Obj next = {{"fileBands",files.fileBands},{"maxFiles",files.maxFiles},{"shareName",store.get("sharingName").isEmpty() ? QString("CachyOS") : store.get("sharingName")},{"transport", "wifi-p2p"},
              {"awake", platform.awake()},
              {"unlocked", platform.unlocked()},
              {"notifications", !presenters.empty()},
              {"input", !route.mic.isEmpty()},
              {"output", !route.out.isEmpty()},
              {"hfp", hfp}, {"voiceActive", voiceActive},
              {"voiceEndpointName", hfp ? gateway["adapterName"].toString() : QString{}},
              {"exclusive", false},
              {"capabilities", Arr{}},
              {"callsArmed", armed},
              {"nativeMedia", true},
              {"canConverse", hfp && !route.mic.isEmpty() && !route.out.isEmpty()},
              {"canRecordVoicemail", false},
              {"audioInput", route.mic},
              {"audioOutput", route.out}};
  next.insert("clipboardRich",true);
  next.insert("clipboardAllowed",clipboard.state()["allowed"]);
  bool different = next != desktop;
  desktop = next;
  if (different || force)
    for (const auto &pub : link.online()) sendDesktopStatus(pub);
  if (different || voiceListChanged) {
    publish("audio.route.changed",
            Obj{{"input", route.mic}, {"output", route.out}});
    sendState();
  }
  if (different || force)
    processCalls();
}
void Daemon::remoteGone() {
  automation.disconnected();
  folders.disconnected();
  audio.setCallOwner({});
  clipboard.reset();
  media.stopRing();
  media.conversation(false, {});
  controlBusy = false;
  for (auto fn : std::exchange(presentations, {}))
    fn(false, "disconnected");
  calls.clear();
  status = {};
  caps = {};
  files.peerMaxFiles=FileShares::legacyFileLimit;
  refresh();
  sendState();
}
void Daemon::changedCalls() {
  processCalls();
  sendState();
}
void Daemon::processCalls() {
  Obj next;
  for (const auto &c : std::as_const(calls))
    if (incoming(c) && !c["protected"].toBool()) {
      next = c;
      break;
    }
  bool fresh = link.heartbeat && elapsed() - link.heartbeat <= 15000;
  bool enabled = fresh && !presenters.empty() && !link.phone.isEmpty() &&
                 status["desktopMode"].toBool() && platform.awake() &&
                 platform.unlocked();
  // Only an authenticated cellular call on the user-bound handset may take the PC audio route.
  const bool cellular = std::any_of(calls.cbegin(), calls.cend(), [](const Obj &c) {
    return c["provider"] == "cellular" && !c["protected"].toBool() &&
           c["state"] != "DISCONNECTED" && c["state"] != "DISCONNECTING";
  });
  const bool inVoice = fresh && status["desktopMode"].toBool() && desktop["voiceActive"].toBool();
  audio.setCallOwner(cellular && (enabled || inVoice) ? voiceBinding : QString{});
  if (!enabled || !policy(link.phone)["audio"].toBool())
    next = {};
  auto p = isolated ? Obj{} : preferences("phone-ringtone");
  automation.update(calls, status["desktopMode"].toBool() ? link.phone : QString{});
  const bool pause = automation.pauseMedia();
  const bool legacy = enabled && !calls.isEmpty() && p["pause"].toBool(true);
  if (pause) { p["pause"] = true; p["resume"] = true; }
  media.conversation(legacy || pause, p);
  if (next.isEmpty()) {
    if (!media.ringId.isEmpty())
      media.stopRing();
    return;
  }
  auto id = next["id"].toString();
  if (id != media.ringId) {
    auto cfg = resolveRingtone(
        p, next["number"].toString(), next["simId"].toString(),
        store.rows(link.phone, "contacts"), store.rows(link.phone, "ringtone"),
        store.home + "/assets",
        next["videoState"] == "video" ? "video" : "voice");
    media.ring(id, cfg);
  }
}
void Daemon::receive(const QString &pub, const QString &t, const Obj &p, Done done) {
  const bool focused = pub == link.phone;
  auto &peer = handsets[pub];
  if(t=="backup.record.result") {
    const auto ref=p["ref"].toString();
    if(!backupReplies.contains(ref) || backupReplies.value(ref).phone!=pub){done(false,"stale-record-request");return;}
    auto result=p;result.remove("ref");backupReplies.take(ref).reply(result);done(true,{});return;
  }
  if(t=="device.radio.depart") {
    const auto profile=store.get("shareProfile/"+pub);
    const bool supported=focused && link.online().size()==1 && link.inviteHost()=="10.77.42.1" &&
      store.get("shareBluetooth")!="off" && !QUuid(profile).isNull() && QFileInfo::exists("/run/phonebridge-p2p-"+QString::number(getuid())+".sock");
    if (supported) {
      returnProfile = profile;
      returnUntil = elapsed() + 300000;
      returnReady = false;
      presence.setInterval(1000);
    }
    done(supported,{});return;
  }
  if (t == "device.connected") {
    store.label(pub, p["name"].toString("Android phone"));
    sendState();
    done(true, {});
    return;
  }
  if (t == "device.status" || t == "device.capabilities") {
    if (t == "device.status") {
      peer.status = p;
      if (focused) { status = p; transferQueue.phoneStatus(p); processCalls(); }
    } else {
      peer.capabilities = p;
      if (focused) {
        caps = p;
        const int n=p["maxFiles"].toInt(-1);
        files.peerMaxFiles=n>=1 && n<=FileShares::maximumFileLimit?n:FileShares::legacyFileLimit;
      }
    }
    if (focused) refresh();
    sendState();
    done(true, {});
    return;
  }
  if (t.startsWith("notification.")) { handleNotice(pub,t,p,std::move(done)); return; }
  if (t == "call.snapshot") {
    if (!p["rows"].isArray() || p["rows"].toArray().size() > 32) {
      done(false, "invalid-snapshot");
      return;
    }
    QMap<QString, Obj> fresh;
    for (auto v : p["rows"].toArray()) {
      auto c = v.toObject();
      if (!callRow(c)) {
        done(false, "invalid-call");
        return;
      }
      if (c["state"] != "DISCONNECTED" && !peer.ended.known(c["id"].toString()))
        fresh[c["id"].toString()] = c;
    }
    peer.calls = fresh;
    if (focused) { calls = peer.calls; changedCalls(); } else sendState();
    done(true, {});
    return;
  }
  static const QStringList events = {"call.incoming", "call.outgoing",
                                     "call.updated",  "call.connected",
                                     "call.holding",  "call.ended"};
  if (events.contains(t)) {
    if (!callRow(p)) {
      done(false, "invalid-call");
      return;
    }
    auto id = p["id"].toString();
    if (t == "call.ended" || p["state"] == "DISCONNECTED") {
      if (!peer.ended.known(id)) {
        auto observed = peer.calls.value(id);
        for (auto it = p.begin(); it != p.end(); ++it)
          observed[it.key()] = it.value();
        store.observeEnded(pub, observed);
        ++revision;
        publish("catalog", Obj{{"kind", "history"}});
      }
      peer.calls.remove(id);
      peer.ended.put(id, {});
      if (focused) publish("video", Obj{{"id", id}});
    } else if (!peer.ended.known(id)) {
      if (!peer.calls.contains(id) && peer.calls.size() >= 32) {
        done(false, "call-limit");
        return;
      }
      peer.calls[id] = p;
    }
    if (focused) { calls = peer.calls; changedCalls(); } else sendState();
    auto event = p; event["deviceId"] = b64(digest(pub.toUtf8()));
    publish(t, event);
    done(true, {});
    return;
  }
  static const QStringList sync = {"contacts.snapshot", "contacts.updated",
                                   "contacts.deleted",  "history.snapshot",
                                   "history.updated",   "ringtone.metadata",
                                   "ringtone.changed"};
  if (sync.contains(t)) {
    auto kind = t.section('.', 0, 0);
    bool ok = store.sync(pub, kind, p);
    if (focused && ok && p["stage"] == "commit") {
      revision++;
      publish("catalog", Obj{{"kind", kind}});
    }
    done(ok, {});
    return;
  }
  if (!focused) { done(false, "select-phone-for-this-action"); return; }
  if(t=="fs.export" || t=="fs.result") { folders.receive(t,p); done(true,{}); return; }
  if(t.startsWith("clipboard.")) { clipboard.receive(t,p,std::move(done));return; }
  if(t=="share.p2pOffer" || t=="share.connectedOffer") {
    done(!enhanced.enabled() && files.receive(p["grant"].toObject(),t=="share.connectedOffer"),"file-receiver");
    return;
  }
  if (t == "spam.state" || t == "spam.preview") {
    if (!caps["spamManagement"].toBool()) { done(false, "spam-management-unavailable"); return; }
    publish(t, p);
    done(true, {});
    return;
  }
  if (t == "call.present") {
    auto id = p["callId"].toString();
    if (presenters.isEmpty() || !incoming(calls.value(id)) || calls.value(id)["protected"].toBool() ||
        !platform.awake() || !platform.unlocked() ||
        presentations.contains(id)) {
      done(false, "not-presented");
      return;
    }
    presentations[id] = done;
    publish("present", Obj{{"id", id}});
    QTimer::singleShot(450, this, [this, id] {
      if (presentations.contains(id))
        presentations.take(id)(false, "not-presented");
    });
    return;
  }
  if (t == "call.video.frame" || t == "call.video.stopped") {
    auto id = p["callId"].toString();
    auto c = calls.value(id);
    auto jpeg = p["jpeg"].toString();
    if (id.isEmpty() || id.size() > 128 || (t.endsWith("frame") &&
        (c["provider"] != "cellular" || !caps["video"].toBool() || c["protected"].toBool() ||
         c["state"] != "ACTIVE" || c["videoState"] != "video" || jpeg.size() > 128000 ||
         !jpeg.startsWith("/9j/")))) {
      done(false, {});
      return;
    }
    publish("video",
            Obj{{"id", id}, {"jpeg", t.endsWith("frame") ? jpeg : ""}});
    done(true, {});
    return;
  }
  if (QStringList{"permissions.changed", "device.accessibility",
                  "call.audio.changed", "call.video.changed",
                  "call.video.requested", "sync.error"}
          .contains(t)) {
    publish(t, p);
    done(true, {});
    return;
  }
  done(false, "unsupported-event");
}

void Daemon::action(const QString &type, Obj p, Done done) {
  const QStringList remote = {"contacts.sync",       "history.sync",
                              "ringtone.sync",       "device.status.request", "device.dialer.probe",
                              "notification.action", "notification.dismiss",
                              "notification.reply",  "desktop.mode.set"};
  if (type == "device.status.request" && p.contains("deviceId")) {
    auto target=store.resolveDevice(p.take("deviceId").toString());
    link.askTo(target,type,p,std::move(done)); return;
  }
  if (type == "call.dial" || type == "call.validateDial") { dial(type,p,std::move(done)); return; }
  if (type == "notification.action" || type == "notification.dismiss" || type == "notification.reply") {
    noticeAction(type,p,std::move(done)); return;
  }
  if (link.phone.isEmpty()) {
    done(false, "phone-disconnected");
    return;
  }
  static const QStringList spamCommands = {"spam.get", "spam.option", "spam.rule", "spam.removeSource", "spam.check",
                                          "spam.import.begin", "spam.import.chunk", "spam.import.commit", "spam.import.cancel"};
  if (spamCommands.contains(type)) {
    if (!caps["spamManagement"].toBool()) { done(false, "Spam management is unavailable on the phone"); return; }
    link.ask(type, p, done);
    return;
  }
  if (type == "sms.compose") {
    if (!caps["smsDrafts"].toBool()) { done(false,"Enable desktop SMS drafts and notifications on the phone"); return; }
    link.ask(type,p,done); return;
  }
  if (type == "contacts.edit") {
    if (!caps["contactEditing"].toBool()) { done(false,"Enable contact editing on the phone"); return; }
    link.ask(type,p,done); return;
  }
  if (remote.contains(type)) {
    link.ask(type, p, done);
    return;
  }
  if (!type.startsWith("call.")) {
    done(false, "unsupported-command");
    return;
  }
  if (!armed) {
    done(false, "live-calls-deferred");
    return;
  }
  if (controlBusy || pendingDials.contains(link.phone)) {
    done(false, "another-command-pending");
    return;
  }
  const auto phone = link.phone;
  controlBusy = true;
  auto end = [this, phone, done](bool ok, QString why) {
    if (link.phone == phone)
      controlBusy = false;
    done(ok, why);
  };
  auto op = type.mid(5), id = p.value("callId").toString();
  auto c = calls.value(id);
  if (c.isEmpty() || c["protected"].toBool()) {
    end(false, "stale-or-protected-call");
    return;
  }
  if (op == "transfer.desktop" && (!desktop["hfp"].toBool() || c["provider"] != "cellular")) {
    end(false, "Paired desktop call audio unavailable");
    return;
  }
  if (op == "voicemail" || op == "takeover") {
    end(false, "cellular-audio-stays-on-phone");
    return;
  }
  if (!c["capabilities"].toArray().contains(op) && op != "open") {
    end(false, "unsupported-call-control");
    return;
  }
  link.ask(type, p, end);
}
void Daemon::setSettings(const Obj &changes, Reply reply) {
  for (auto i = changes.begin(); i != changes.end(); ++i) {
    auto k = i.key();
    auto v = i.value();
    if (k == "input" || k == "output") {
      if (!v.isString() || v.toString().size() > 512) {
        reply(outcome(false, "invalid-device"));
        return;
      }
    } else if (k == "gain" || k == "volume") {
      if (!v.isDouble() || v.toDouble() < 0 || v.toDouble() > 2) {
        reply(outcome(false, "invalid-gain"));
        return;
      }
    } else if (k == "echoCancellation" || k == "noiseSuppression") {
      if (!v.isBool()) {
        reply(outcome(false, "invalid-option"));
        return;
      }
    } else {
      reply(outcome(false, "unknown-setting"));
      return;
    }
  }
  for (auto i = changes.begin(); i != changes.end(); ++i)
    settings[i.key()] = i.value();
  store.set("desktopSettings", QString::fromUtf8(bytes(settings)));
  if (audio.running())
    audio.stop();
  refresh();
  reply(outcome(true));
}
void Daemon::local(const Obj &request, QLocalSocket *client, Reply reply) {
  auto op = request["op"].toString();
  auto p = request["payload"].toObject();
  QString pub = owner(store, link);
  if(op=="backup.records") {
    const auto target=store.resolveDevice(p.take("deviceId").toString());
    if(!link.connected(target) || backupReplies.size()>=16){reply(outcome(false,"Backup phone is unavailable"));return;}
    const auto ref = uid();
    p["ref"] = ref;
    backupReplies.insert(ref, {target, std::move(reply)});
    link.sendTo(target, "backup.record.request", p);
    QTimer::singleShot(20000, this, [this, ref] {
      if (backupReplies.contains(ref))
        backupReplies.take(ref).reply(outcome(false, "Phone backup request timed out"));
    });
    return;
  }
  if(op == "files.mount.connect") {
    if (!calls.isEmpty() || !link.phone.isEmpty() || !files.canChangeEngine() ||
        wifiPicker.state() != QProcess::NotRunning || enhanced.state(files.state())["canCancel"].toBool()) {
      reply(outcome(false, "Finish the current connection or transfer first.")); return;
    }
    if (wifiReconnect.state() != QProcess::NotRunning) {
      wifiReconnect.terminate();
      wifiReconnect.waitForFinished(500);
    }
    if (store.get("selectedPhone").isEmpty() && store.devices().size()==1)
      store.set("selectedPhone", store.get("lastPhone"));
  }
  if(op.startsWith("files.mount.")) { folders.local(op,p,std::move(reply)); return; }
  if(op=="clipboard.history" || op=="clipboard.edit" || op=="clipboard.copy" || op=="clipboard.capture" || op=="clipboard.retention"){clipboard.manage(op,p,reply);return;}
  if(op=="clipboard.status") {reply(clipboard.state());return;}
  if(op=="clipboard.allow") {reply(p["enabled"].isBool() && (!p.contains("device") || (p["device"].isString() && !p["device"].toString().isEmpty()))?clipboard.allow(p["enabled"].toBool(),p["device"].toString()):outcome(false,"Choose a setting"));return;}
  if(op=="clipboard.push") {clipboard.push([reply](bool ok,QString why){reply(outcome(ok,why));});return;}
  if (op == "files.discovery") { reply(shareDiscovery); return; }
  if (op == "files.discovery.set") {
    if (!p["enabled"].isBool()) { reply(outcome(false,"Choose a discovery setting")); return; }
    if (p["enabled"].toBool() != (store.get("shareBluetooth") != "off")) {
      store.set("shareBluetooth",p["enabled"].toBool() ? "on" : "off");
      updateShareRadio(); shareRadioState({});
    }
    reply(outcome(true)); return;
  }
  if (op == "files.connect") {
    const auto id = p["id"].toString();
    const auto selected = store.resolveDevice(id);
    if (link.connected(selected)) {
      manageDevice("device.select",p,std::move(reply)); return;
    }
    const auto profile = store.get("shareProfile/" + selected);
    bool nearby = false;
    for (const auto &phone : shareDiscovery["nearby"].toArray())
      if (phone.toObject()["id"] == id) nearby = true;
    const auto phase = files.state()["phase"].toString();
    if (isolated || folders.usingRadio() || selected.isEmpty() || QUuid(profile).isNull() || !nearby || !link.phone.isEmpty() ||
        !calls.isEmpty() || phase == "Sending" || phase == "Receiving" || wifiPicker.state() != QProcess::NotRunning) {
      reply(outcome(false,"The saved Wi-Fi Direct connection is unavailable or in use")); return;
    }
    const bool reconnecting = wifiReconnect.state() != QProcess::NotRunning;
    if (reconnecting && automaticWifiProfile != profile) {
      reply(outcome(false,"Another Wi-Fi Direct connection is in progress. Try again shortly.")); return;
    }
    store.set("selectedPhone",selected); store.set("connectionPaused","false");
    if (reconnecting)requestedWifiProfile=profile;
    else wifiPicker.start("/usr/bin/python3",{"-B",QCoreApplication::applicationDirPath()+"/wifi_p2p.py","resume-requested",profile});
    reply(outcome(true)); return;
  }
  if(op=="files.name") {
    auto name=p["name"].toString().trimmed();if(name.isEmpty() || name.toUtf8().size()>48){reply(outcome(false,"Invalid sharing name"));return;}
    store.set("sharingName",name);refresh(true);reply(outcome(true));return;
  }
  if(op=="files.limit.set"){
    const auto n=p["maxFiles"].toInt(-1);
    if(n<1 || n>FileShares::maximumFileLimit){reply(outcome(false,QString("Enter a whole number from 1 to %1").arg(FileShares::maximumFileLimit)));return;}
    store.set("maxShareFiles",QString::number(n));files.maxFiles=n;enhanced.updateLimit(n);refresh(true);sendState();reply(outcome(true));return;
  }
  if(op=="files.network.set"){reply(files.setNetworkPolicy(p));return;}
  if(op=="files.network"){reply(files.networkPolicy());return;}
  if(op.startsWith("files.queue.")){reply(transferQueue.command(op,p,isolated));return;}
  if(transferQueue.sending() && (op=="files.send" || op=="files.pick" || op=="files.engine.set")){reply(outcome(false,"A queued transfer is active"));return;}
  if(op=="files.engine.set"){
    auto name=p["engine"].toString();
    if((name!="classic" && name!="enhanced") || !files.canChangeEngine())reply(outcome(false,"Select an engine while file sharing is idle"));
    else reply(enhanced.select(name=="enhanced"));
    return;
  }
  if(op=="files.usb"){reply(enhanced.usb());return;}
  if(op=="files.pick") {reply(enhanced.enabled()?enhanced.pick(p["phone"].toString()):files.pick());return;}
  if(op=="files.folder") {reply(files.openFolder());return;}
  if(op=="files.cancelSend") {reply(enhanced.enabled()?enhanced.cancel():files.cancelSend());return;}
  if(op=="files.status") {reply(transferQueue.state(enhanced.state(files.state())));return;}
  if(op=="files.send") {
    QStringList paths;for(auto item:p["paths"].toArray())paths<<item.toString();
    if(p.contains("urls")){
      if(!enhanced.enabled() || !paths.isEmpty()){reply(outcome(false,"Select Enhanced to drop files"));return;}
      for(auto item:p["urls"].toArray()){
        QUrl url(item.toString(),QUrl::StrictMode);
        if(!url.isLocalFile() || !url.host().isEmpty()){reply(outcome(false,"Drop local files"));return;}
        paths<<url.toLocalFile();
      }
    }
    reply(enhanced.enabled()?enhanced.send(paths,p["phone"].toString()):files.send(paths));return;
  }
  if (op == "p2p.choose") {
    const auto phase = files.state()["phase"].toString();
    if (isolated || !calls.isEmpty() || phase == "Sending" || phase == "Receiving" || wifiPicker.state() != QProcess::NotRunning) {
      reply(outcome(false, "Wi-Fi Direct setup is unavailable")); return;
    }
    wifiPicker.start("/usr/bin/python3", {"-B", QCoreApplication::applicationDirPath()+"/wifi_p2p.py", "choose"});
    reply(outcome(true)); return;
  }
  if (op == "automation.get") { reply(automation.settings()); return; }
  if (op == "automation.set") {
    const auto result = automation.configure(p);
    if (result["ok"].toBool()) processCalls();
    reply(result); return;
  }
  if (op == "subscribe") {
    subscribers.insert(client);
    if (request["role"] == "widget") {
      if (presenters.isEmpty() && !isolated) platform.refreshDesktopEnvironment();
      presenters.insert(client);
    }
    line(client, {{"event", "state"}, {"data", snapshot()}});
    refresh();
    return;
  }
  if (op == "presented") {
    auto id = p["callId"].toString();
    bool ok = presentations.contains(id) && !presenters.isEmpty() && platform.awake() && platform.unlocked() &&
              incoming(calls.value(id)) && !calls.value(id)["protected"].toBool();
    if (ok)
      presentations.take(id)(true, {});
    reply(outcome(ok));
    return;
  }
  if (op == "status" || op == "diagnostics") {
    reply(brief());
    return;
  }
  if (op == "backend.get_state") {
    reply(snapshot());
    return;
  }
  if (op == "backend.get_capabilities") {
    reply({{"phone", caps}, {"desktop", desktop}});
    return;
  }
  if (op == "audio.devices.list") {
    reply({{"devices", audio.devices()},
           {"input", audio.routes().mic},
           {"output", audio.routes().out}});
    return;
  }
  if (op == "settings.get") {
    reply(settings);
    return;
  }
  if (op == "settings.set") {
    setSettings(p, reply);
    return;
  }
  if (op == "audio.input.set" || op == "audio.output.set" ||
      op == "audio.volume.set") {
    auto key = op.section('.', 1, 1);
    setSettings({{key, p.value("value")}}, reply);
    return;
  }
  if (op == "calls.arm") {
    if (!p["enabled"].isBool()) {
      reply(outcome(false, "supply-enabled-boolean"));
      return;
    }
    armed = p["enabled"].toBool();
    store.set("callsArmed", armed ? "true" : "false");
    if (!armed) {
      media.stopRing();
    }
    refresh(true);
    reply(outcome(true));
    return;
  }
  if (op == "voice.bind") {
    const auto address = p["address"].toString().toUpper();
    if (link.phone.isEmpty() || !calls.isEmpty() || !p["address"].isString() ||
        (!address.isEmpty() && !platform.voicePhones.contains(address))) {
      reply(outcome(false, "Select a paired hands-free phone while idle"));
      return;
    }
    const auto previous = store.binding(link.phone);
    if (previous != address && platform.voicePhones.value(previous)["connected"].toBool())
      platform.connectVoice(previous, false, [](bool, QString) {});
    store.bind(link.phone, address);
    nextVoiceConnect = 0;
    refresh(true);
    reply(outcome(true));
    return;
  }
  if (op == "bind" || op.startsWith("bluetooth.")) {
    reply(outcome(false, "direct-wifi-only"));
    return;
  }
  if (op == "device.list" || op == "device.select" || op == "device.connect" ||
      op == "device.disconnect" || op == "device.policy" || op == "device.forget") {
    manageDevice(op,p,std::move(reply)); return;
  }
  if (op == "invite" || op == "device.pair") {
    QUrl u("phonebridge://pair");
    QUrlQuery q;
    for (auto item : {qMakePair(QString("v"), QString("1")),
                      qMakePair(QString("id"), store.get("id")),
                      qMakePair(QString("name"), QString("CachyOS")),
                      qMakePair(QString("host"), link.inviteHost()),
                      qMakePair(QString("port"), QString::number(link.port)),
                      qMakePair(QString("pin"), store.pin),
                      qMakePair(QString("key"), store.invitation())})
      q.addQueryItem(item.first, item.second);
    const auto group = link.pairingGroup();
    if (!group.isEmpty()) {
      q.addQueryItem("group",group["ssid"].toString());
      q.addQueryItem("passphrase",group["passphrase"].toString());
    }
    u.setQuery(q);
    reply({{"url", u.toString(QUrl::FullyEncoded)}});
    return;
  }
  if (op == "revoke") {
    if (pub.isEmpty()) {
      reply(outcome(false));
      return;
    }
    manageDevice("device.forget", {{"id",b64(digest(pub.toUtf8()))}}, std::move(reply));
    return;
  }
  if (op == "directory") {
    reply(directory());
    return;
  }
  if (op == "notices" || op == "notification.list") {
    reply({{"notifications", op == "notices" ? values(handsets.value(link.phone).notices) : noticeRows()}});
    return;
  }
  if (op == "contacts.list" || op == "history.list" ||
      op == "contacts.search" || op == "history.search") {
    auto kind = op.section('.', 0, 0), q = p["query"].toString().trimmed();
    Arr rows;
    for (auto v : store.rows(pub, kind))
      if (q.isEmpty() || QString::fromUtf8(bytes(v.toObject()))
                             .contains(q, Qt::CaseInsensitive))
        rows.append(v);
    reply({{kind, rows}});
    return;
  }
  if (op == "contacts.preferences.get" || op == "contacts.preferences.set") {
    auto n = normalized(p["number"].toString());
    if (n.isEmpty()) {
      reply(outcome(false));
      return;
    }
    auto key = "contact-pref/" + b64(digest((pub + "\n" + n).toUtf8()));
    if (op.endsWith("set")) {
      if (!p["preferences"].isObject()) {
        reply(outcome(false));
        return;
      }
      store.set(key, QString::fromUtf8(bytes(p["preferences"].toObject())));
      reply(outcome(true));
    } else
      reply(QJsonDocument::fromJson(store.get(key).toUtf8()).object());
    return;
  }
  if (op == "history.delete") {
    bool ok = store.hideHistory(pub, p["id"].toString());
    if (ok)
      publish("catalog", Obj{{"kind", "history"}});
    reply(outcome(ok));
    return;
  }
  if (op == "voicemail.list") {
    reply({{"mailbox", store.mailbox(pub)}, {"unread", store.unreadMail(pub)}});
    return;
  }
  if (op == "voicemail.markRead" || op == "voicemail.export") {
    auto id = p["id"].toString();
    if (op == "voicemail.export") {
      bool ok = store.exportMail(pub, id, p["path"].toString());
      reply(outcome(ok, ok ? QString{} : "export-failed"));
    } else {
      bool ok =
          p["read"].isBool() && store.markMail(pub, id, p["read"].toBool());
      if (ok)
        publishMailbox(pub);
      reply(outcome(ok));
    }
    return;
  }
  if (op == "voicemail.retention.get" || op == "voicemail.retention.set") {
    if (pub.isEmpty()) {
      reply(outcome(false, "no-selected-phone"));
      return;
    }
    auto key = "mailRetention/" + pub;
    auto cfg = QJsonDocument::fromJson(store.get(key).toUtf8()).object();
    if (op.endsWith("set")) {
      for (auto i = p.begin(); i != p.end(); ++i) {
        auto value = i.value().toInteger(-1);
        auto max = i.key() == "days"     ? 3650
                   : i.key() == "maxMiB" ? 1048576
                                         : -1;
        if (!i.value().isDouble() || value < 0 || value > max) {
          reply(outcome(false, "invalid-retention"));
          return;
        }
        cfg[i.key()] = value;
      }
      store.set(key, QString::fromUtf8(bytes(cfg)));
      applyRetention(pub);
    }
    reply({{"ok", true},
           {"days", cfg["days"].toInt()},
           {"maxMiB", cfg["maxMiB"].toInt()}});
    return;
  }
  if (op == "voicemail.delete") {
    bool ok = store.removeMail(pub, p["id"].toString());
    if (ok)
      publishMailbox(pub);
    reply(outcome(ok));
    return;
  }
  if (op == "mailbox.stop" || op == "voicemail.stop") {
    playback.terminate();
    playbackId.clear();
    reply(outcome(true));
    return;
  }
  if (op == "voicemail.pause" || op == "voicemail.seek") {
    if (playback.state() != QProcess::Running || playbackId.isEmpty()) {
      reply(outcome(false));
      return;
    }
    Arr cmd =
        op.endsWith("seek")
            ? Arr{"seek", qBound(0., p["seconds"].toDouble(), 600.), "absolute"}
            : Arr{"set_property", "pause", p["paused"].toBool(true)};
    playerCommand(this, ipc.fullServerName() + ".player", cmd, reply);
    return;
  }
  if (op == "mailbox.play" || op == "voicemail.play") {
    auto id = p["id"].toString();
    bool owns = !store.mail(pub, id).isEmpty();
    if (!owns || !mediaFile(id) || isolated || !calls.isEmpty()) {
      reply(outcome(false));
      return;
    }
    auto path = store.home + "/voicemail/" + id;
    if (!QFileInfo(path).isFile()) {
      reply(outcome(false));
      return;
    }
    if (playback.state() != QProcess::NotRunning) {
      playback.terminate();
      playback.waitForFinished(250);
    }
    if (playback.state() != QProcess::NotRunning) {
      reply(outcome(false, "playback-busy"));
      return;
    }
    playbackId = id;
    playbackOwner = pub;
    playback.start("mpv",
                   {"--no-config", "--no-video", "--really-quiet",
                    "--input-ipc-server=" + ipc.fullServerName() + ".player",
                    "--", path});
    bool started = playback.waitForStarted(250);
    if (started)
      QTimer::singleShot(700, this, [this, pub, id] {
        if (playbackId != id || playbackOwner != pub)
          return;
        playerCommand(
            this, ipc.fullServerName() + ".player",
            {"get_property", "time-pos"}, [this, pub, id](Obj result) {
              if (playbackId == id && playbackOwner == pub &&
                  result["ok"].toBool() && result["value"].toDouble() > 0 &&
                  store.markMail(pub, id, true))
                publishMailbox(pub);
            });
      });
    reply(outcome(started));
    return;
  }
  if (op.startsWith("pear.")) {
    if (isolated) {
      reply(outcome(false, "isolated-mode"));
      return;
    }
    pear.command(op.mid(5), p, reply);
    return;
  }
  if (op == "ringtone.settings.get") {
    reply(isolated ? Obj{} : preferences("phone-ringtone"));
    return;
  }
  if (op == "ringtone.settings.set") {
    if (isolated) {
      reply(outcome(false));
      return;
    }
    auto cfg = preferences("phone-ringtone");
    for (auto i = p.begin(); i != p.end(); ++i)
      cfg[i.key()] = i.value();
    cfg["start"] = qBound(0, cfg["start"].toInt(30), 240);
    cfg["volume"] = qBound(0, cfg["volume"].toInt(65), 100);
    writePreferences("phone-ringtone", cfg);
    publish("preferences.changed", Obj{{"name", "phone-ringtone"}});
    reply(outcome(true));
    return;
  }
  if (op == "ringtone.preview" || op == "voicemail.greetings.preview") {
    auto cfg = isolated ? Obj{} : preferences("phone-ringtone");
    reply(outcome(media.preview(
        cfg, op.startsWith("voicemail")
                 ? resolveGreeting(p, preferences("phone-voicemail"),
                                   p["number"].toString())
                 : Obj{})));
    return;
  }
  if (op == "ringtone.stop") {
    if (media.ringId.isEmpty())
      media.stopRing();
    reply(outcome(true));
    return;
  }
  if (op.startsWith("voicemail.greetings.")) {
    greetingsCommand(op, p, reply);
    return;
  }
  QString type = op == "action" ? request["type"].toString() : op;
  if (type == "voicemail.send")
    type = "call.voicemail";
  if (type == "call.merge")
    type = "call.conference";
  auto requestId = request["id"].toString();
  QString dialTarget;
  if (!requestId.isEmpty()) {
    if (QUuid(requestId).isNull()) {
      reply(outcome(false, "invalid-command-id"));
      return;
    }
    if (type == "call.dial") {
      const auto target = p.contains("deviceId") ? p["deviceId"].toString() : b64(digest(pub.toUtf8()));
      dialTarget = b64(digest(bytes({{"phone",target},{"number",normalized(p["number"].toString())},
                                    {"sim",p.value("simId")},{"video",p.value("video").toBool()}})));
    }
    auto cached = store.commandResult(requestId);
    if (!cached.isEmpty()) {
      const auto previous = cached.take("dialTarget").toString();
      reply(!previous.isEmpty() && previous != dialTarget ? outcome(false,"command-id-used-for-different-call") : cached);
      return;
    }
    auto reserved = outcome(false,"command-already-submitted");
    if (!dialTarget.isEmpty()) reserved["dialTarget"] = dialTarget;
    store.rememberCommand(requestId,reserved);
  }
  action(type, p, [this, requestId, dialTarget, reply](bool ok, QString why) {
    auto result = outcome(ok, why);
    if (!requestId.isEmpty()) {
      auto cached = result;
      if (!dialTarget.isEmpty()) cached["dialTarget"] = dialTarget;
      store.rememberCommand(requestId,cached);
    }
    reply(result);
  });
}

void Daemon::greetingsCommand(const QString &op, const Obj &p, Reply reply) {
  if (isolated) {
    reply(outcome(false, "desktop-preferences-unavailable-in-isolation"));
    return;
  }
  auto cfg = preferences("phone-voicemail");
  auto list = cfg["greetings"].toArray();
  if (list.isEmpty())
    for (auto id :
         QStringList{"generic", "friends", "family", "business", "busy"})
      list.append(Obj{{"id", id},
                      {"name", id.at(0).toUpper() + id.mid(1)},
                      {"asset", "preset:" + id},
                      {"beep", "inherit"},
                      {"source", "tts"}});
  if (op.endsWith(".list")) {
    cfg["greetings"] = list;
    reply(cfg);
    return;
  }
  if (op.endsWith(".record") || op.endsWith(".import") ||
      op.endsWith(".generate")) {
    if (greetingWorker.state() != QProcess::NotRunning) {
      reply(outcome(false, "greeting-editor-busy"));
      return;
    }
    auto source = op.endsWith(".record")   ? "mic"
                  : op.endsWith(".import") ? "file"
                                           : "tts";
    greetingWorker.disconnect(this);
    connect(&greetingWorker, &QProcess::readyReadStandardOutput, this, [this] {
      while (greetingWorker.canReadLine()) {
        auto msg = QJsonDocument::fromJson(greetingWorker.readLine()).object();
        auto e = msg["event"].toString();
        if (e == "recording" || e == "asset" || e == "error")
          publish("voicemail.greetings." + e, msg);
        if (e == "asset" || e == "error")
          greetingWorker.closeWriteChannel();
      }
    });
    greetingWorker.start("python3",
                         {"-B", widgetDir() + "/voicemail_media.py"});
    if (!greetingWorker.waitForStarted(250)) {
      reply(outcome(false, "greeting-editor-unavailable"));
      return;
    }
    greetingWorker.write(
        bytes({{"op", "prepare"},
               {"token", 1},
               {"source", source},
               {"path", p["path"]},
               {"text", p["text"]},
               {"seconds", qBound(1, p["seconds"].toInt(60), 600)}}) +
        "\n");
    reply(outcome(true));
    return;
  }
  if (op.endsWith(".stop")) {
    if (greetingWorker.state() != QProcess::Running) {
      reply(outcome(false));
      return;
    }
    greetingWorker.write("{\"op\":\"stop\",\"token\":1}\n");
    reply(outcome(true));
    return;
  }
  auto id = p["id"].toString();
  qsizetype idx = -1;
  for (qsizetype i = 0; i < list.size(); i++)
    if (list[i].toObject()["id"] == id)
      idx = i;
  auto assignments = cfg["assignments"].toObject();
  if (op.endsWith(".assign")) {
    if (idx < 0 && !id.isEmpty()) {
      reply(outcome(false, "unknown-greeting"));
      return;
    }
    auto num = normalized(p["number"].toString());
    if (p["global"].toBool())
      cfg["globalId"] = id.isEmpty() ? "generic" : id;
    else if (!num.isEmpty()) {
      if (id.isEmpty())
        assignments.remove(num);
      else
        assignments[num] = id;
      cfg["assignments"] = assignments;
    } else {
      reply(outcome(false, "invalid-number"));
      return;
    }
  } else if (op.endsWith(".delete")) {
    if (idx < 0 || id == "generic") {
      reply(outcome(false));
      return;
    }
    list.removeAt(idx);
    for (auto k : assignments.keys())
      if (assignments[k] == id)
        assignments.remove(k);
    cfg["assignments"] = assignments;
    if (cfg["globalId"] == id)
      cfg["globalId"] = "generic";
  } else if (op.endsWith(".create") || op.endsWith(".update") ||
             op.endsWith(".duplicate")) {
    if (!op.endsWith(".create") && idx < 0) {
      reply(outcome(false));
      return;
    }
    auto row = idx >= 0 ? list[idx].toObject() : Obj{};
    for (auto k :
         {"name", "asset", "beep", "source", "text", "duration", "seconds"})
      if (p.contains(k))
        row[k] = p[k];
    auto a = row["asset"].toString();
    if (row["name"].toString().trimmed().isEmpty() ||
        !QRegularExpression(
             "^(preset:(generic|friends|family|business|busy)|[a-f0-9]{32})$")
             .match(a)
             .hasMatch()) {
      reply(outcome(false, "invalid-greeting"));
      return;
    }
    if (!op.endsWith(".update")) {
      id = uid();
      row["id"] = id;
      list.append(row);
    } else
      list[idx] = row;
  } else {
    reply(outcome(false, "unsupported-command"));
    return;
  }
  cfg["greetings"] = list;
  writePreferences("phone-voicemail", cfg);
  publish("voicemail.greetings.changed", Obj{});
  reply({{"ok", true}, {"id", id}});
}
