#pragma once
#include "store.hpp"
#include <QtNetwork/QLocalServer>
#include <QtNetwork/QLocalSocket>
#include <libsoup/soup.h>

// Each projection has a fresh window ID even when the same paired phone reconnects.
class RemoteScreens : public QObject {
public:
  RemoteScreens(Store &, SoupServer *, const QString &runtime, std::function<bool(SoupServerMessage *)>);
  ~RemoteScreens() override;
  void reset();
private:
  struct Session {
    QString nonce, device, id, model, name;
    qint64 started = 0;
    QPointer<QLocalSocket> viewer;
    bool input = false, needsKey = true;
  };
  Store &store;
  SoupServer *server;
  QLocalServer local;
  QTimer timer;
  std::function<bool(SoupServerMessage *)> allowed;
  QHash<SoupWebsocketConnection *, Session> sessions;
  void accept(SoupWebsocketConnection *);
  void receive(SoupWebsocketConnection *, int, GBytes *);
  void end(SoupWebsocketConnection *);
  void command(QLocalSocket *, const Obj &);
  void acceptLocal();
};
