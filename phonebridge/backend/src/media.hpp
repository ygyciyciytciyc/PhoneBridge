#pragma once
#include "audio.hpp"
#include "store.hpp"
#include <QtDBus>
QString widgetDir();
QString dataDir();
Obj preferences(const QString &name);
void writePreferences(const QString &name, const Obj &p);
Obj resolveGreeting(const Obj &options, const Obj &prefs,
                    const QString &number);
Obj resolveRingtone(Obj prefs, const QString &number, const QString &sim,
                    const Arr &contacts, const Arr &tones,
                    const QString &assetDir, const QString &callType = "voice");
class Media : public QObject {
  Q_OBJECT
public:
  explicit Media(bool enabled);
  ~Media() override;
  void ring(const QString &id, const Obj &config);
  void stopRing();
  void conversation(bool active, const Obj &prefs);
  bool preview(const Obj &config, const Obj &greeting = {});
  QString ringId;
  QString state = "idle";
  std::function<void(QString, Obj)> event;

private:
  bool enabled = false, busy = false, resume = true;
  qint64 generation = 0;
  int token = 0;
  QProcess worker;
  QHash<QString, QString> held;
  void play(const QString &mode, const Obj &cfg, const Obj &greeting = {});
  void players(bool pause);
  void persistPaused();
  QHash<QString, QString> owners;
private Q_SLOTS:
  void playerChanged(const QString &, const QVariantMap &, const QStringList &,
                     const QDBusMessage &);
};
class Voicemail : public QObject {
public:
  Voicemail(Store &s, bool enabled);
  ~Voicemail() override;
  QString phase = "IDLE", id, ref;
  bool prepare(const QString &pub, const Obj &call, const Obj &options,
               Route paths);
  void answered(bool ok);
  void observe(bool exists, bool active, bool transport, const Route &paths);
  void cancel(bool takeover = false);
  std::function<void(QString, Obj)> event;
  std::function<void(QString, QString)> hangup;

private:
  Store &store;
  bool enabled, accepted = false;
  QString owner, greeting, file, temp;
  Obj message, selection;
  Route route;
  QProcess job;
  QTimer deadline;
  qint64 started = 0;
  bool finishing = false, terminateOnFinish = false;
  void step(QString);
  void active();
  void play(const QString &);
  void record();
  void finish(bool terminate);
  void finalized();
};
