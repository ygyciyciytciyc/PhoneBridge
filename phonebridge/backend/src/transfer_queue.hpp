#pragma once
#include "enhanced.hpp"
#include "files.hpp"

class DesktopTransferQueue : public QObject {
public:
  DesktopTransferQueue(Store &, Link &, FileShares &, EnhancedFiles &);
  Obj command(const QString &op, const Obj &request, bool isolated);
  Obj state(Obj sharing) const;
  void phoneStatus(const Obj &status);
  void transferChanged();
  bool sending() const { return !active.isEmpty(); }
  std::function<void()> changed;
private:
  Store &store;
  Link &link;
  FileShares &files;
  EnhancedFiles &enhanced;
  Arr items;
  QTimer timer;
  QProcess picker;
  Obj pickRequest, conditions;
  QString statusOwner, active, pausing;
  qint64 statusAt=0, nextRequest=0;
  QHash<QString,QString> reasons;
  void save();
  void tick();
  Obj add(const Obj &request, const QStringList &paths);
  QString hold(const Obj &row, const Obj &device, qint64 needed) const;
};
