#pragma once
#include <QtCore>
#include <functional>
using Obj = QJsonObject;
using Arr = QJsonArray;
using Done = std::function<void(bool, QString)>;
using Reply = std::function<void(Obj)>;
QString uid();
qint64 now();
qint64 elapsed();
QByteArray bytes(const Obj &o);
QString b64(const QByteArray &v);
QByteArray digest(const QByteArray &v);
QString normalized(const QString &number, const QString &region = {});
Obj envelope(const QString &type, const Obj &p = {}, bool ack = false);
bool validFrame(const Obj &f);
bool validHash(const QString &s);
QString privateDir(QString path);
void saveFile(const QString &path, const QByteArray &data);
QString stateRoot();
QString runtimeRoot();
Obj outcome(bool ok, const QString &reason = {});
Arr values(const QMap<QString, Obj> &map);
class Replay {
public:
  bool known(const QString &id) const;
  Obj get(const QString &id) const;
  void put(const QString &id, Obj result);

private:
  QHash<QString, QPair<qint64, Obj>> recent;
};
