#pragma once
#include "common.hpp"
#include <QtNetwork>
class Pear : public QObject {
public:
  explicit Pear(QString stateDir);
  void command(QString operation, Obj payload, Reply reply);

private:
  QNetworkAccessManager net;
  QString tokenFile;
  Obj paths;
  qint64 checked = 0;
  using Result = std::function<void(bool, QJsonValue, QString)>;
  void request(const QString &verb, const QString &path, Obj body, Result cb);
  void ready(std::function<void(bool)> done);
  QList<std::function<void(bool)>> discovering;
};
