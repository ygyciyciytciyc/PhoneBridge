#pragma once
#include "link.hpp"

class DesktopClipboard : public QObject {
public:
  DesktopClipboard(Store &store, Link &link, bool isolated);
  Obj state() const;
  Obj allow(bool enabled, const QString &device = {});
  Arr permissions() const;
  void reset();
  void revoke(const QString &phone);
  void receive(const QString &type, const Obj &body, Done done);
  void push(Done done);
  void manage(const QString &op, const Obj &args, Reply reply);
  std::function<void()> changed;

private:
  Store &store;
  Link &link;
  const bool isolated;
  const QString directory;
  bool ready = false, rich = false;
  int revision = 0, minutes = 1440;
  QString session, activePhone, owner;
  QByteArray last;
  Obj fixture;
  QProcess watcher;
  QPointer<QProcess> publisher, pendingPublisher;
  QTimer expiry;
  bool allowed() const;
  void stop(bool tellPhone);
  void outbound(const Obj &value);
  void read(std::function<void(Obj)> done);
  QString remember(const Obj &value);
  void updateHistory();
  void place(const Obj &value, const QString &id, Done done);
  Obj delivery(const Obj &value) const;
};
