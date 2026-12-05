#include "link.hpp"
#include "remote_screen.hpp"
#include <QtNetwork/QNetworkInterface>
#include <openssl/rand.h>
#include <stdexcept>
#include <sys/socket.h>
namespace {
void writeWs(SoupWebsocketConnection *c, const Obj &o) {
  if (c && soup_websocket_connection_get_state(c) == SOUP_WEBSOCKET_STATE_OPEN)
    soup_websocket_connection_send_text(c, bytes(o).constData());
}
void closeWs(SoupWebsocketConnection *c, guint16 code = 1008) {
  if (soup_websocket_connection_get_state(c) == SOUP_WEBSOCKET_STATE_OPEN)
    soup_websocket_connection_close(c, code, "Session closed");
}
bool directClient(const QString &address) {
  bool ok = false;
  auto ip = QHostAddress(address).toIPv4Address(&ok);
  return ok && ip >= QHostAddress("10.77.42.2").toIPv4Address() &&
         ip <= QHostAddress("10.77.42.6").toIPv4Address();
}
} // namespace
Link::Link(Store &s, bool isolated, int requested)
    : store(s), host(isolated ? "127.0.0.1" : "10.77.42.1") {
  GError *err = nullptr;
  auto cert = g_tls_certificate_new_from_files(
      QFile::encodeName(s.home + "/identity.pem"),
      QFile::encodeName(s.home + "/identity.key"), &err);
  if (!cert) {
    g_clear_error(&err);
    throw std::runtime_error("TLS identity unavailable");
  }
  server = soup_server_new("tls-certificate", cert, nullptr);
  g_object_unref(cert);
  soup_server_add_websocket_handler(
      server, "/bridge", nullptr, nullptr,
      [](SoupServer *, SoupServerMessage *msg, const char *path,
         SoupWebsocketConnection *c, gpointer ptr) {
        auto &self = *static_cast<Link *>(ptr);
        const QString remote =
            QString::fromUtf8(soup_server_message_get_remote_host(msg));
        if (QByteArray(path) != "/bridge" || !self.allowedPeer(msg) ||
            self.clients.size() >= 8) {
          closeWs(c);
          return;
        }
        QByteArray entropy(32, Qt::Uninitialized);
        if (RAND_bytes(reinterpret_cast<unsigned char *>(entropy.data()), 32) !=
            1) {
          closeWs(c);
          return;
        }
        auto nonce = b64(entropy);
        g_object_ref(c);
        self.clients.insert(c, {nonce, remote, elapsed(), {}, {}, {}});
        soup_websocket_connection_set_max_incoming_payload_size(
            c, 12 * 1024 * 1024 + 35);
        soup_websocket_connection_set_max_total_message_size(
            c, 12 * 1024 * 1024 + 35);
        g_signal_connect(c, "message",
                         G_CALLBACK(+[](SoupWebsocketConnection *w, gint kind,
                                        GBytes *b, gpointer ctx) {
                           gsize n = 0;
                           auto *ptr = static_cast<const char *>(
                               g_bytes_get_data(b, &n));
                           try {
                             static_cast<Link *>(ctx)->receive(
                                 w, kind, QByteArray::fromRawData(ptr, n));
                           } catch (const std::exception &) {
                             closeWs(w);
                           }
                         }),
                         &self);
        g_signal_connect(
            c, "closed",
            G_CALLBACK(+[](SoupWebsocketConnection *w, gpointer ctx) {
              static_cast<Link *>(ctx)->closed(w);
            }),
            &self);
        writeWs(c,
                envelope("auth.challenge", {{"desktop", self.store.get("id")},
                                            {"challenge", nonce}}));
      },
      this, nullptr);
  requestedPort = port = requested;
  if (isolated) {
    if (!listenOn({})) throw std::runtime_error("Cannot bind loopback test listener");
  } else {
    radio.setProgram("iw");
    radio.setArguments({"dev"});
    connect(&radio, &QProcess::finished, this, [this](int code, QProcess::ExitStatus exit) {
      radioChanged(code == 0 && exit == QProcess::NormalExit ? radio.readAllStandardOutput() : QByteArray{});
    });
    connect(&radio, &QProcess::errorOccurred, this, [this] { radioChanged({}); });
    connect(&radioTimer, &QTimer::timeout, this, [this] {
      if (radio.state() == QProcess::NotRunning) radio.start();
    });
    radio.start();
    radioTimer.start(2500);
  }
  QObject::connect(&watchdog, &QTimer::timeout, this, [this] {
    auto t = elapsed();
    for (auto *c : clients.keys()) {
      auto &cl = clients[c];
      if ((c != active && t - cl.start > 6000) ||
          (c == active && t - (heartbeat ? heartbeat : cl.start) > 16000))
        closeWs(c, 1001);
    }
    for (const auto &id : waiting.keys())
      if (waiting[id].expiry <= t) {
        auto waiter = waiting.take(id);
        waiter.done(false, "phone-timeout");
      }
  });
  watchdog.start(500);
}
bool Link::allowedPeer(SoupServerMessage *msg) const {
  if (soup_message_headers_get_one(soup_server_message_get_request_headers(msg), "Origin")) return false;
  const QString remote = QString::fromUtf8(soup_server_message_get_remote_host(msg));
  return interfaceName.isEmpty() ? QHostAddress(remote).isLoopback()
      : host == "192.168.49.250" ? remote == "192.168.49.1" : directClient(remote);
}
void Link::enableScreens(const QString &runtime) {
  screens = std::make_unique<RemoteScreens>(store, server, runtime,
      [this](SoupServerMessage *msg) { return allowedPeer(msg); });
}
bool Link::listenOn(const QString &iface) {
  GError *err = nullptr;
  auto ip = g_inet_address_new_from_string(host.toLatin1().constData());
  auto addr = g_inet_socket_address_new(ip, requestedPort);
  g_object_unref(ip);
  auto socket = g_socket_new(G_SOCKET_FAMILY_IPV4, G_SOCKET_TYPE_STREAM,
                             G_SOCKET_PROTOCOL_TCP, &err);
  bool ok = socket != nullptr;
  if (ok && !iface.isEmpty()) {
    auto name = iface.toLocal8Bit();
    ok = ::setsockopt(g_socket_get_fd(socket), SOL_SOCKET, SO_BINDTODEVICE,
                      name.constData(), name.size() + 1) == 0;
  }
  ok =
      ok && g_socket_bind(socket, addr, true, &err) &&
      g_socket_listen(socket, &err) &&
      soup_server_listen_socket(server, socket, SOUP_SERVER_LISTEN_HTTPS, &err);
  g_object_unref(addr);
  if (socket)
    g_object_unref(socket);
  if (!ok) {
    g_clear_error(&err);
    return false;
  }
  GSList *uris = soup_server_get_uris(server);
  port = g_uri_get_port(static_cast<GUri *>(uris->data));
  g_slist_free_full(uris, reinterpret_cast<GDestroyNotify>(g_uri_unref));
  return true;
}

// For a single-station adapter, NetworkManager can join the actual Android GO
// with the enrolled group's WPA key. The fixed /32, signed phone identity and
// an exact associated SSID are required before this station can carry a mount.
static bool pairedGroupStation(const QString &iface, Store &store) {
  const auto selected = store.get("selectedPhone");
  const auto key = store.discoveryPeers()[b64(digest(selected.toUtf8()))].toString().toLatin1();
  if (selected.isEmpty() || key.isEmpty()) return false;
  const auto secret = QByteArray::fromBase64(key, QByteArray::Base64UrlEncoding);
  const auto tag = QMessageAuthenticationCode::hash("PhoneBridge files v1\ndesktop/phone-group/ssid",
      secret, QCryptographicHash::Sha256).toHex().left(14).toUpper();
  const QByteArray ssid = "SSID: DIRECT-" + tag.left(2) + "-PBPH" + tag.mid(2);
  QProcess iw;
  iw.start("iw", {"dev", iface, "link"});
  if (!iw.waitForFinished(600) || iw.exitCode()) return false;
  for (const auto &line : iw.readAllStandardOutput().split('\n'))
    if (line.trimmed() == ssid) return true;
  return false;
}
void Link::radioChanged(const QByteArray &report) {
  QString candidate, wireless, address;
  int index = 0;
  for (const auto &raw : report.split('\n')) {
    const auto line = raw.trimmed();
    if (line.startsWith("phy#") || line.startsWith("Unnamed/")) wireless.clear();
    if (line.startsWith("Interface ")) wireless = QString::fromUtf8(line.mid(10));
    const bool station = line == "type managed";
    if ((!station && line != "type P2P-GO") || wireless.isEmpty()) continue;
    const auto expected = station ? QStringLiteral("192.168.49.250") : QStringLiteral("10.77.42.1");
    const auto iface = QNetworkInterface::interfaceFromName(wireless);
    if (!iface.flags().testFlag(QNetworkInterface::IsUp)) continue;
    for (const auto &entry : iface.addressEntries()) {
      if (entry.ip() == QHostAddress(expected) && entry.prefixLength() == (station ? 32 : 29) &&
          (candidate.isEmpty() || wireless == interfaceName || (station && candidate!=interfaceName)) &&
          (!station || wireless == "pb-share0" || pairedGroupStation(wireless, store))) {
        candidate = wireless; index = iface.index(); address = expected;
      }
    }
  }
  if (candidate == interfaceName && index == groupIndex) return;
  if (screens) screens->reset();
  for (auto *client : clients.keys()) {
    closeWs(client, 1001);
    closed(client);
  }
  soup_server_disconnect(server);
  interfaceName.clear(); groupIndex = 0;
  host = address.isEmpty() ? QStringLiteral("10.77.42.1") : address;
  if (!candidate.isEmpty() && listenOn(candidate)) {
    interfaceName = candidate; groupIndex = index;
  }
}
Link::~Link() {
  screens.reset();
  radioTimer.stop();
  if (radio.state() != QProcess::NotRunning) { radio.kill(); radio.waitForFinished(1000); }
  watchdog.stop();
  for (auto *c : clients.keys()) {
    g_signal_handlers_disconnect_by_data(c, this);
    closeWs(c, 1001);
    g_object_unref(c);
  }
  soup_server_disconnect(server);
  g_object_unref(server);
}
QString Link::inviteHost() const { return host; }
void Link::send(const QString &t, const Obj &p) {
  writeWs(active, envelope(t, p));
}
void Link::ask(const QString &t, const Obj &p, Done done) {
  if (!active || waiting.size() >= 128) {
    done(false, "phone-unavailable");
    return;
  }
  auto f = envelope(t, p, true);
  const qint64 timeout = (t == "share.begin" || t == "share.commit" || t == "share.endFile") ? 600000 : (t=="share.chunk" ? 180000 : t=="spam.import.commit" ? 60000 : 6000);
  waiting.insert(f["id"].toString(), {elapsed() + timeout, std::move(done)});
  writeWs(active, f);
}
void Link::drop() {
  if (active)
    closeWs(active, 1001);
}
void Link::closed(SoupWebsocketConnection *w) {
  if (w == active) {
    active = nullptr;
    phone.clear();
    peerAddress.clear();
    heartbeat = 0;
    store.reset();
    for (const auto &id : waiting.keys()) {
      auto waiter = waiting.take(id);
      waiter.done(false, "disconnected");
    }
    if (connection)
      connection(false);
  }
  clients.remove(w);
  g_signal_handlers_disconnect_by_data(w, this);
  g_object_unref(w);
}
void Link::receive(SoupWebsocketConnection *c, int kind, const QByteArray &v) {
  if (!clients.contains(c))
    return;
  if (kind == SOUP_WEBSOCKET_DATA_BINARY) {
    if (c != active)
      throw std::runtime_error("Authentication required");
    store.acceptBlob(phone, std::exchange(clients[c].offer, {}), v);
    return;
  }
  if (v.size() > (c == active ? 3*1024*1024+4096 : 512000))
    throw std::runtime_error("Frame limit");
  auto f = QJsonDocument::fromJson(v).object();
  if (!validFrame(f))
    throw std::runtime_error("Invalid frame");
  auto t = f["type"].toString();
  auto p = f["payload"].toObject();
  if (v.size() > 512000 && t != "clipboard.put" && t != "clipboard.ready")
    throw std::runtime_error("Frame limit");
  if (c != active) {
    if (active || t != "auth.proof")
      throw std::runtime_error("Session unavailable");
    if (store.get("connectionPaused") == "true")
      throw std::runtime_error("Connection is paused");
    auto selected = store.get("selectedPhone");
    if (host=="192.168.49.250" && (selected.isEmpty() || p["publicKey"].toString()!=selected || !p["invite"].toString().isEmpty()))
      throw std::runtime_error("The phone-owned group requires the selected saved phone");
    auto candidate = store.prove(p, clients[c].nonce);
    if (!selected.isEmpty() && candidate != selected)
      throw std::runtime_error("Another desktop device is selected");
    phone = candidate;
    active = c;
    peerAddress = clients[c].remote;
    clients[c].nonce.clear();
    store.set("lastPhone", phone);
    writeWs(c, envelope("auth.ok", {{"desktop", store.get("id")}, {"shareDiscoveryKey", store.discoveryKey(phone)}}));
    if (connection)
      connection(true);
    return;
  }
  if (t == "ack") {
    auto id = p["ref"].toString();
    if (waiting.contains(id)) {
      auto waiter = waiting.take(id);
      waiter.done(p["ok"].toBool(), p["reason"].toString());
    }
    return;
  }
  remote(c, f);
}
void Link::remote(SoupWebsocketConnection *c, const Obj &f) {
  auto &session = clients[c];
  auto id = f["id"].toString(), t = f["type"].toString();
  auto p = f["payload"].toObject();
  if (session.seen.known(id)) {
    if (f["ack"].toBool())
      writeWs(c, envelope("ack", session.seen.get(id)));
    return;
  }
  if (session.handling.contains(id))
    return;
  if (session.handling.size() >= 128) {
    closeWs(c);
    return;
  }
  session.handling.insert(id);
  const auto sessionStart = session.start;
  Done done = [this, c, id, sessionStart,
               need = f["ack"].toBool()](bool ok, QString why) {
    if (c != active || !clients.contains(c) || clients[c].start != sessionStart)
      return;
    auto &s = clients[c];
    s.handling.remove(id);
    Obj a = outcome(ok, why);
    a["ref"] = id;
    s.seen.put(id, a);
    if (need)
      writeWs(c, envelope("ack", a));
  };
  if (t == "device.heartbeat") {
    heartbeat = elapsed();
    send("desktop.heartbeat", {{"echo", p["ping"]}});
    done(true, {});
    return;
  }
  if (t == "blob.offer" || t == "ringtone.file") {
    session.offer = {};
    auto h = p["hash"].toString(), kind = p["kind"].toString();
    auto n = p["size"].toInteger();
    bool ok = validHash(h) && (kind == "ringtone" || kind == "contact-photo") &&
              n > 0 && n <= 12 * 1024 * 1024 && !store.hasBlob(phone, h);
    if (ok)
      session.offer = p;
    done(ok, {});
    return;
  }
  if (t == "blob.commit" || t == "blob.check") {
    done(store.hasBlob(phone, p["hash"].toString()), {});
    return;
  }
  if (t == "device.revoke") {
    store.revoke(phone);
    done(true, {});
    drop();
    return;
  }
  if (message)
    message(t, p, done);
  else
    done(false, {});
}
