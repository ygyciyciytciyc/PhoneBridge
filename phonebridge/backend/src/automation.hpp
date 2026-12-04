#pragma once
#include "store.hpp"

class CallAutomation : public QObject {
public:
  CallAutomation(Store &store, const QString &runtime, bool hardware);
  Obj settings() const;
  Obj configure(const Obj &config);
  void update(const QMap<QString, Obj> &calls, const QString &peer);
  void disconnected();
  void shutdown();
  bool pauseMedia() const { return pause; }
  std::function<void(QString, Obj)> event;

private:
  struct Session {
    Obj call;
    QString peer;
    QStringList phases;
    quint64 order = 0;
  };
  Store &store;
  const QString scripts, journal;
  bool hardware, pause = false, stopping = false;
  quint64 sequence = 0;
  QMap<QString, Session> current;
  Replay fired;
  Arr rules;
  Obj audioPolicy;
  QProcess audioWorker;
  QSet<QProcess *> jobs;
  void trigger(const Session &session, const QString &phase);
  void script(const Obj &action, const Obj &call, const QString &phase);
  void reconcile();
  void audio(const Obj &policy);
};
