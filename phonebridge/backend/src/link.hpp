#pragma once
#include "store.hpp"
#include <libsoup/soup.h>
#include <memory>
class RemoteScreens;
class Link : public QObject {
public:
  Link(Store &store, bool isolated, int port);
  ~Link() override;
  QString phone, peerAddress, interfaceName;
  int port = 0;
  qint64 heartbeat = 0;
  QString inviteHost() const;
  Obj pairingGroup() const;
  std::function<void(bool)> connection;
  std::function<void(const QString &, bool)> peerConnection;
  std::function<void(const QString &, const QString &, const Obj &, Done)> message;
  QStringList online() const { return sessions.keys(); }
  bool connected(const QString &pub) const { return sessions.contains(pub); }
  void sendTo(const QString &pub, const QString &type, const Obj &p = {});
  void askTo(const QString &pub, const QString &type, const Obj &p, Done done);
  bool focus(const QString &pub);
  void dropPhone(const QString &pub);
  void send(const QString &type, const Obj &p = {});
  void ask(const QString &type, const Obj &p, Done done);
  void drop();
  void enableScreens(const QString &runtime);

private:
  Store &store;
  SoupServer *server = nullptr;
  std::unique_ptr<RemoteScreens> screens;
  bool allowedPeer(SoupServerMessage *msg) const;
  SoupWebsocketConnection *active = nullptr;
  struct Client {
    QString nonce, remote, pub;
    qint64 start, lastBeat = 0;
    Replay seen;
    QSet<QString> handling;
    Obj offer;
  };
  QHash<SoupWebsocketConnection *, Client> clients;
  QHash<QString, SoupWebsocketConnection *> sessions;
  struct Pending {
    SoupWebsocketConnection *socket;
    qint64 expiry;
    Done done;
    bool focused;
  };
  QHash<QString, Pending> waiting;
  QTimer watchdog, radioTimer;
  QProcess radio;
  int requestedPort = 0;
  int groupIndex = 0;
  bool listenOn(const QString &iface);
  void radioChanged(const QByteArray &report);
  QString host;
  void request(const QString &pub,const QString &type,const Obj &p,Done done,bool focused);
  void clearFocus();
  void receive(SoupWebsocketConnection *, int, const QByteArray &);
  void closed(SoupWebsocketConnection *);
  void remote(SoupWebsocketConnection *, const Obj &);
};
