#pragma once
#include "link.hpp"

class RemoteMount : public QObject {
public:
  RemoteMount(Store &store, Link &link, QString runtime, bool isolated);
  std::function<void()> changed;
  Obj state() const;
  bool usingRadio() const { return radio.state() != QProcess::NotRunning; }
  void local(const QString &op, const Obj &p, Reply reply);
  void receive(const QString &type, const Obj &p);
  void disconnected();
  void shutdown();

private:
  Store &store;
  Link &link;
  const QString runtime;
  const bool isolated;
  QString grant, source, name, peer, mountedGrant, mountedName, path, lease, error;
  bool editable = false, mounted = false, stopping = false;
  int cacheMiB;
  QStringList browsers, terminal;
  QProcess worker, radio;
  QString radioProfile() const;
  QTimer timer;
  qint64 started = 0;
  Reply starting;
  struct Pending { qint64 until; Reply reply; };
  QHash<QString, Pending> waiting;
  void start(Reply reply);
  void stop();
  void finished();
  void failPending(int number);
  void rpc(Obj request, Reply reply);
  bool online() const;
};
