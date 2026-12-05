#include "remote_screen.hpp"
#include <QtEndian>
#include <openssl/rand.h>
#include <stdexcept>

namespace {
constexpr int maxPacket = 2 * 1024 * 1024;
void phoneMessage(SoupWebsocketConnection *w, const Obj &value) {
  if (soup_websocket_connection_get_state(w) == SOUP_WEBSOCKET_STATE_OPEN)
    soup_websocket_connection_send_text(w, bytes(value).constData());
}
void closePhone(SoupWebsocketConnection *w) {
  if (soup_websocket_connection_get_state(w) == SOUP_WEBSOCKET_STATE_OPEN)
    soup_websocket_connection_close(w, 1000, "Screen sharing ended");
}
void packet(QLocalSocket *s, QByteArrayView data) {
  const auto size = qToBigEndian(quint32(data.size()));
  s->write(reinterpret_cast<const char *>(&size), sizeof(size));
  s->write(data.data(), data.size());
}
}
RemoteScreens::RemoteScreens(Store &storage, SoupServer *http, const QString &runtime,
                             std::function<bool(SoupServerMessage *)> admit)
    : store(storage), server(http), allowed(std::move(admit)) {
  soup_server_add_websocket_handler(server, "/screen", nullptr, nullptr,
      [](SoupServer *, SoupServerMessage *msg, const char *path, SoupWebsocketConnection *w, gpointer ctx) {
        auto &self = *static_cast<RemoteScreens *>(ctx);
        if (QByteArrayView(path) != "/screen" || !self.allowed(msg) || self.sessions.size() >= 8 ||
            self.store.get("connectionPaused") == "true") closePhone(w);
        else self.accept(w);
      }, this, nullptr);
  local.setSocketOptions(QLocalServer::UserAccessOption);
  // main holds an exclusive lock on this private runtime directory.
  const auto path = runtime + "/screens.sock";
  QLocalServer::removeServer(path);
  if (!local.listen(path)) throw std::runtime_error("Cannot listen on private screen socket");
  connect(&local, &QLocalServer::newConnection, this, &RemoteScreens::acceptLocal);
  connect(&timer, &QTimer::timeout, this, [this] {
    if (sessions.isEmpty()) return;
    const bool paused = store.get("connectionPaused") == "true";
    for (auto *w : sessions.keys()) {
      const auto &s = sessions[w];
      if (paused || (s.device.isEmpty() ? elapsed() - s.started > 6000 :
          store.resolveDevice(s.device).isEmpty() || (!s.viewer && elapsed() - s.started > 90000))) end(w);
    }
  });
  timer.start(1000);
}
RemoteScreens::~RemoteScreens() {
  soup_server_remove_handler(server, "/screen");
  reset();
}
void RemoteScreens::reset() { for (auto *w : sessions.keys()) end(w); }
void RemoteScreens::end(SoupWebsocketConnection *w) {
  if (!sessions.contains(w)) return;
  const auto s = sessions.take(w);
  g_signal_handlers_disconnect_by_data(w, this);
  if (s.viewer) s.viewer->abort();
  closePhone(w);
  g_object_unref(w);
}
void RemoteScreens::accept(SoupWebsocketConnection *w) {
  QByteArray nonce(32, Qt::Uninitialized);
  if (RAND_bytes(reinterpret_cast<unsigned char *>(nonce.data()), nonce.size()) != 1) { closePhone(w); return; }
  auto &s = sessions[w];
  s.nonce = b64(nonce);
  s.started = elapsed();
  g_object_ref(w);
  soup_websocket_connection_set_max_incoming_payload_size(w, maxPacket);
  soup_websocket_connection_set_max_total_message_size(w, maxPacket);
  soup_websocket_connection_set_keepalive_interval(w, 5);
  soup_websocket_connection_set_keepalive_pong_timeout(w, 8);
  g_signal_connect(w, "message", G_CALLBACK(+[](SoupWebsocketConnection *ws, int kind, GBytes *b, void *ctx) {
    auto *self = static_cast<RemoteScreens *>(ctx);
    try { self->receive(ws, kind, b); } catch (const std::exception &) { self->end(ws); }
  }), this);
  g_signal_connect(w, "closed", G_CALLBACK(+[](SoupWebsocketConnection *ws, void *ctx) {
    static_cast<RemoteScreens *>(ctx)->end(ws);
  }), this);
  phoneMessage(w, {{"op", "challenge"}, {"desktop", store.get("id")}, {"challenge", s.nonce}});
}
void RemoteScreens::receive(SoupWebsocketConnection *w, int kind, GBytes *b) {
  auto it = sessions.find(w);
  if (it == sessions.end()) return;
  auto &s = it.value();
  gsize len = 0;
  auto data = static_cast<const char *>(g_bytes_get_data(b, &len));
  if (len == 0 || len > maxPacket) { end(w); return; }
  if (kind == SOUP_WEBSOCKET_DATA_BINARY) {
    if (!s.viewer || !s.nonce.isEmpty() || len < 2 || !QByteArrayView("KVA").contains(data[0])) { end(w); return; }
    if (s.viewer->bytesToWrite() > 512 * 1024) { s.needsKey = true; return; }
    if (data[0] == 'K') s.needsKey = false;
    if (data[0] != 'V' || !s.needsKey) packet(s.viewer, QByteArrayView(data, len));
    return;
  }
  if (kind != SOUP_WEBSOCKET_DATA_TEXT || len > 8192) { end(w); return; }
  const auto p = QJsonDocument::fromJson(QByteArray::fromRawData(data, int(len))).object();
  if (!s.nonce.isEmpty()) {
    const auto pub = p["publicKey"].toString();
    const auto device = b64(digest(pub.toUtf8()));
    if (p["op"] != "proof" || pub.isEmpty() || store.resolveDevice(device) != pub ||
        p.contains("invite") || store.prove(p, s.nonce) != pub) { end(w); return; }
    for (const auto &other : std::as_const(sessions))
      if (other.device == device) { end(w); return; }
    s.nonce.clear();
    s.device = device;
    s.model = p["name"].toString().simplified().left(60);
    s.name = s.model.isEmpty() ? QStringLiteral("Android phone") : s.model;
    for (const auto &row : store.devices()) {
      const auto saved = row.toObject();
      const auto label = saved["label"].toString().simplified();
      if (saved["id"] == device && !label.isEmpty() && label != "Android phone")
        s.name = label.left(60);
    }
    s.id = uid();
    phoneMessage(w, {{"op","ready"}});
    return;
  }
  if (p["op"] != "info" || !s.viewer || s.viewer->bytesToWrite() > maxPacket) { end(w); return; }
  s.input = p["input"].toBool();
  s.needsKey = true;
  packet(s.viewer, "J" + bytes(p));
}
void RemoteScreens::acceptLocal() {
  while (auto *socket = local.nextPendingConnection()) {
    socket->setReadBufferSize(32768);
    connect(socket, &QLocalSocket::disconnected, this, [this, socket] {
      for (auto *w : sessions.keys()) if (sessions[w].viewer == socket) end(w);
      socket->deleteLater();
    });
    connect(socket, &QLocalSocket::readyRead, this, [this, socket] {
      while (socket->canReadLine()) {
        auto line = socket->readLine(16385);
        if (line.size() > 16384) { socket->abort(); return; }
        command(socket, QJsonDocument::fromJson(line).object());
      }
      if (socket->bytesAvailable() > 16384) socket->abort();
    });
    QTimer::singleShot(5000, socket, [socket] {
      if (!socket->property("attached").toBool()) socket->disconnectFromServer();
    });
  }
}
void RemoteScreens::command(QLocalSocket *socket, const Obj &p) {
  const auto op = p["op"].toString();
  if (!socket->property("attached").toBool()) {
    if (op == "list") {
      Arr devices;
      QHash<QString, int> names;
      for (const auto &s : std::as_const(sessions)) if (!s.id.isEmpty()) ++names[s.name];
      for (const auto &s : std::as_const(sessions)) if (!s.id.isEmpty()) {
        const auto label = names.value(s.name) > 1 ? s.name + " · " + s.device.left(6) : s.name;
        devices.append(Obj{{"id", s.id}, {"name", label}, {"model", s.model}, {"open", bool(s.viewer)}});
      }
      socket->write(bytes({{"phones", devices}}) + "\n");
      socket->disconnectFromServer();
      return;
    }
    for (auto it = sessions.begin(); it != sessions.end(); ++it) {
      if (op != "attach" || it->id.isEmpty() || p["id"] != it->id || it->viewer) continue;
      it->viewer = socket;
      socket->setProperty("attached", true);
      phoneMessage(it.key(), {{"op", "start"}});
      return;
    }
  } else {
    for (auto it = sessions.begin(); it != sessions.end(); ++it) {
      if (it->viewer != socket) continue;
      if (op == "sync" || (it->input && (op == "gesture" || op == "key" || op == "text" || op == "nav")))
        phoneMessage(it.key(), p);
      return;
    }
  }
  socket->disconnectFromServer();
}
