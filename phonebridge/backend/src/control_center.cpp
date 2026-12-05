#include "daemon.hpp"

namespace {
QString deviceId(const QString &pub) { return b64(digest(pub.toUtf8())); }
QString noticeId(const QString &pub, const QString &raw) {
  return deviceId(pub) + "/" + raw;
}
}

Obj Daemon::policy(const QString &pub) const {
  const auto data = QJsonDocument::fromJson(store.get("devicePolicy/" + pub).toUtf8()).object();
  return {{"notifications",data["notifications"].toBool(true)}, {"audio",data["audio"].toBool(true)}};
}

Arr Daemon::deviceRows() const {
  Arr rows;
  for (const auto &entry : store.devices(true)) {
    auto row = entry.toObject();
    const auto pub = row.take("publicKey").toString();
    const auto it = handsets.constFind(pub);
    row["connected"] = link.connected(pub);
    row["selected"] = pub == link.phone;
    row["paused"] = store.get("devicePaused/" + pub) == "true";
    row["lastSeen"] = store.get("deviceSeen/" + pub).toLongLong();
    row["policy"] = policy(pub);
    if (it != handsets.cend()) {
      for (const auto key : {"battery","charging","network","transport","wifiStandard","wifiFrequencyMHz","latencyMs","sim","model"})
        if (it->status.contains(key)) row[key] = it->status[key];
      if(it->capabilities.contains("dial"))row["canDial"] = it->capabilities["dial"].toBool() && it->status["desktopMode"].toBool();
      row["callCount"] = it->calls.size();
      row["desktopMode"] = it->status["desktopMode"].toBool();
    }
    rows.append(row);
  }
  return rows;
}

bool Daemon::canFocus() const {
  return calls.isEmpty() && !controlBusy && !pendingDials.contains(link.phone) &&
         files.canChangeEngine() && !enhanced.busy() && !folders.usingRadio() && !folders.state()["mounted"].toBool();
}

void Daemon::sendDesktopStatus(const QString &pub) {
  auto data = desktop;
  const auto preferences = policy(pub);
  data["mirrorNotifications"] = preferences["notifications"];
  data["notifications"] = desktop["notifications"].toBool() && preferences["notifications"].toBool();
  if (pub != link.phone || !preferences["audio"].toBool()) {
    for (const auto key : {"input","output","hfp","voiceActive","canConverse"}) data[key] = false;
    for (const auto key : {"voiceEndpointName","audioInput","audioOutput"}) data[key] = "";
  }
  if (pub != link.phone) {
    data["clipboardAllowed"] = false;
    data["nativeMedia"] = false;
    data["notifications"] = false; // Only the selected phone can ask the call presenter to take over ringing.
  }
  link.sendTo(pub,"desktop.status",data);
}

void Daemon::manageDevice(const QString &op, const Obj &p, Reply reply) {
  if (op == "device.list") { reply({{"devices",deviceRows()}}); return; }
  if (!p.contains("id") && (op == "device.connect" || op == "device.disconnect")) {
    const bool pause = op == "device.disconnect";
    if (pause && (!canFocus() || link.online().isEmpty())) { reply(outcome(false,"busy-or-offline")); return; }
    store.set("connectionPaused",pause ? "true" : "false");
    if (pause) for (const auto &peer : link.online()) link.dropPhone(peer);
    reply(outcome(true)); return;
  }
  const auto pub = store.resolveDevice(p["id"].toString());
  if (pub.isEmpty()) { reply(outcome(false,"unknown-device")); return; }
  if (op == "device.policy") {
    auto next = policy(pub);
    bool changed = false;
    for (const auto key : {"audio","notifications"}) {
      if (!p.contains(key)) continue;
      if (!p[key].isBool()) { reply(outcome(false,"invalid-policy")); return; }
      next[key] = p[key]; changed = true;
    }
    if (!changed) { reply(outcome(false,"empty-policy")); return; }
    store.set("devicePolicy/" + pub, QString::fromUtf8(bytes(next)));
    if (!next["notifications"].toBool() && handsets.contains(pub)) handsets[pub].notices.clear();
    publish("notices",noticeRows());
    refresh(true);
  } else if (op == "device.select") {
    if (pub != link.phone && !canFocus()) { reply(outcome(false,"current-phone-busy")); return; }
    store.set("selectedPhone",pub);
    store.set("connectionPaused","false");
    store.set("devicePaused/" + pub,"false");
    if (link.connected(pub)) link.focus(pub);
  } else if (op == "device.connect") {
    store.set("connectionPaused","false");
    store.set("devicePaused/" + pub,"false");
    if (link.phone.isEmpty()) store.set("selectedPhone",pub);
  } else {
    if ((pub == link.phone && !canFocus()) || !handsets.value(pub).calls.isEmpty() || pendingDials.contains(pub)) {
      reply(outcome(false,"device-busy")); return;
    }
    if (op == "device.forget") {
      link.sendTo(pub,"desktop.revoke");
      clipboard.revoke(pub);
      store.revoke(pub);
    } else store.set("devicePaused/" + pub,"true");
    link.dropPhone(pub);
  }
  sendState();
  reply(outcome(true));
}

Arr Daemon::noticeRows() const {
  Arr rows;
  for (auto peer = handsets.cbegin(); peer != handsets.cend(); ++peer) {
    for (auto item = peer->notices.cbegin(); item != peer->notices.cend(); ++item) {
      auto row = item.value();
      row["id"] = noticeId(peer.key(),item.key());
      row["deviceId"] = deviceId(peer.key());
      row["deviceName"] = peer->status["model"];
      rows.append(row);
    }
  }
  return rows;
}

void Daemon::handleNotice(const QString &pub, const QString &type, const Obj &p, Done done) {
  auto &items = handsets[pub].notices;
  const auto id = p["id"].toString();
  if (type == "notification.reset") items.clear();
  else if (id.isEmpty() || id.size() > 2048) { done(false,"invalid-notice"); return; }
  else if (type == "notification.removed") items.remove(id);
  else if (type == "notification.posted" || type == "notification.updated") {
    if (!policy(pub)["notifications"].toBool()) { done(true,{}); return; }
    if (items.size() >= 128 && !items.contains(id)) items.erase(items.begin());
    items[id] = p;
  } else { done(false,"unsupported-event"); return; }
  publish("notices",noticeRows());
  done(true,{});
}

void Daemon::noticeAction(const QString &type, Obj p, Done done) {
  auto id = p["id"].toString();
  auto pub = link.phone;
  if (id.size() > 44 && id[43] == '/') {
    pub = store.resolveDevice(id.left(43));
    id = id.mid(44);
  }
  if (!link.connected(pub) || !handsets.value(pub).notices.contains(id) || !policy(pub)["notifications"].toBool()) {
    done(false,"notification-unavailable"); return;
  }
  p["id"] = id;
  link.askTo(pub,type,p,std::move(done));
}

void Daemon::dial(const QString &type, Obj p, Done done) {
  const auto pub = p.contains("deviceId") ? store.resolveDevice(p.take("deviceId").toString()) : link.phone;
  if (!link.connected(pub)) { done(false,"selected-phone-offline"); return; }
  const auto &handset=handsets[pub];
  if (handset.capabilities.contains("dial") && (!handset.capabilities["dial"].toBool() || !handset.status["desktopMode"].toBool())) {
    done(false,"calling-unavailable-on-selected-phone"); return;
  }
  const auto number = normalized(p["number"].toString());
  if (!QRegularExpression("^[+]?[0-9]{3,15}$").match(number).hasMatch()) { done(false,"invalid-number"); return; }
  p["number"] = number;
  if (p.contains("simId")) {
    const auto sim = p["simId"].toString();
    const auto sims = handsets.value(pub).status["sim"].toArray();
    if (sim.isEmpty() || std::none_of(sims.begin(),sims.end(),[&sim](const QJsonValue &row){
          return row.toObject()["id"].toVariant().toString() == sim;
        })) { done(false,"selected-sim-unavailable"); return; }
  }
  if (type == "call.validateDial") { link.askTo(pub,type,p,std::move(done)); return; }
  if (!armed) { done(false,"live-calls-deferred"); return; }
  if (pendingDials.contains(pub) || (pub == link.phone && controlBusy)) { done(false,"another-command-pending"); return; }
  const auto key = "lastDial/" + pub;
  const auto target = b64(digest(bytes(p)));
  const auto last = QJsonDocument::fromJson(store.get(key).toUtf8()).object();
  if (last["target"] == target && now()-last["at"].toInteger() < 5000) { done(false,"duplicate-dial"); return; }
  store.set(key,QString::fromUtf8(bytes({{"target",target},{"at",now()}})));
  pendingDials.insert(pub);
  link.askTo(pub,type,p,[this,pub,done](bool ok,QString reason){pendingDials.remove(pub);done(ok,reason);});
}
