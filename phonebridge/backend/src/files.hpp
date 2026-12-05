#pragma once
#include "link.hpp"

class FileShares : public QObject {
public:
  FileShares(Link &link, bool isolated);
  Obj state() const;
  bool canChangeEngine() const;
  int fileBands=0;
  static constexpr int defaultFileLimit=256, maximumFileLimit=2048, legacyFileLimit=32;
  static constexpr qint64 maximumTransferBytes=qint64{1} << 40;
  int maxFiles=defaultFileLimit, peerMaxFiles=legacyFileLimit;
  Obj networkPolicy() const;
  Obj setNetworkPolicy(const Obj &value);
  Obj send(const QStringList &paths, bool unmetered=false, const QString &queueId={});
  Obj pick();
  Obj openFolder();
  Obj cancelSend();
  bool receive(const Obj &grant, bool useCallLink);
  std::function<void()> changed;
private:
  Link &link;
  bool isolated;
  QString phase = "Idle", detail, id, phone, queueId;
  QStringList paths;
  Arr metadata, cursors;
  void prepareFile(const QString &transfer);
  Obj route;
  qsizetype index=0;
  qint64 offset=0, verifiedBytes=0, reused=0;
  QFile file;
  QCryptographicHash sha{QCryptographicHash::Sha256};
  QProcess worker, picker, radioProbe;
  QString pickerPhone;
  QElapsedTimer clock;
  QTimer meter;
  qint64 transferBytes = 0, totalBytes = -1, sampleAt = 0, sampleBytes = 0, speed = 0;
  int fileCount = 0;
  bool queuedUnmetered = false, committing = false, workerSending = false, workerCancelled = false;
  QString method = "Wi-Fi Direct";
  Obj testPolicy{{"enabled",true},{"mobile","ask"}};
  void startWorker(const Obj &request,bool sending);
  static bool validGrant(const Obj &grant);
  void startProgress(qint64 total, int count);
  void sampleProgress();
  bool busy() const;
  void publish(QString next, QString text);
  void fail(const QString &reason);
  void next();
  void chunk();
  void ask(const QString &type,Obj data,std::function<void()> then);
};
