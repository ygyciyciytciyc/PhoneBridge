#pragma once
#include "link.hpp"

class FileShares : public QObject {
public:
  FileShares(Link &link, bool isolated);
  Obj state() const;
  Obj send(const QStringList &paths);
  Obj pick();
  bool receive(const Obj &grant, bool useCallLink);
  std::function<void()> changed;
private:
  Link &link;
  bool isolated;
  QString phase = "Idle", detail, id, phone;
  QStringList paths;
  Arr metadata;
  Obj route;
  qsizetype index=0;
  qint64 offset=0, verifiedBytes=0;
  QFile file;
  QCryptographicHash sha{QCryptographicHash::Sha256};
  QProcess worker, picker;
  bool busy() const;
  void publish(QString next, QString text);
  void fail(const QString &reason);
  void next();
  void chunk();
  void ask(const QString &type,Obj data,std::function<void()> then);
};
