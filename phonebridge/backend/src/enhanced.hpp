#pragma once
#include "store.hpp"

class EnhancedFiles : public QObject {
public:
  EnhancedFiles(Store &store, bool isolated);
  bool enabled() const;
  bool busy() const;
  Obj state(Obj classic) const;
  Obj select(bool useEnhanced);
  Obj send(const QStringList &paths, const QString &phone, const QString &queueId={});
  Obj pick(const QString &phone);
  Obj cancel();
  Obj usb();
  void updateLimit(int limit);
  void shutdown();
  std::function<void()> changed;
private:
  Store &store;
  bool isolated;
  int limit = 256;
  QProcess server, picker, accessory;
  Obj status;
  QString picking, usbStatus;
  void launch();
  Obj command(const Obj &request);
  QString receiver(const QString &phone) const;
};
