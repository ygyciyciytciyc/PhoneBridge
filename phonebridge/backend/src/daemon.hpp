#pragma once
#include "link.hpp"
#include "automation.hpp"
#include "files.hpp"
#include "remote_mount.hpp"
#include "transfer_queue.hpp"
#include "clipboard.hpp"
#include "media.hpp"
#include "pear.hpp"
#include "platform.hpp"
#include <QtNetwork/QLocalServer>
class Daemon : public QObject {
public:
  Daemon(Store &s, Link &l, const QString &runtime, bool isolated, bool defer);
  ~Daemon() override;
  void shutdown();

private:
  Store &store;
  Link &link;
  FileShares files;
  EnhancedFiles enhanced;
  DesktopTransferQueue transferQueue;
  RemoteMount folders;
  DesktopClipboard clipboard;
  Platform platform;
  Audio audio;
  Media media;
  Pear pear;
  CallAutomation automation;
  bool isolated, armed, controlBusy = false, shuttingDown = false;
  QLocalServer ipc;
  QSet<QLocalSocket *> subscribers, presenters;
  QMap<QString, Obj> calls, notices;
  QMap<QString, Done> presentations;
  Replay ended;
  Obj status, caps, desktop, settings, voice;
  qint64 nextVoiceConnect = 0;
  QString voiceBinding;
  QTimer presence;
  QProcess playback, wifiPicker, wifiReconnect;
  QProcess shareRadio;
  Obj shareRadioConfig, shareDiscovery;
  qint64 nextShareRadio = 0;
  QString automaticWifiProfile;
  QSet<QString> readyWifiProfiles, joiningWifiProfiles;
  QString requestedWifiProfile;
  qint64 nextReadyWifiAttempt=0;
  void updateShareRadio();
  void shareRadioState(const Obj &state);
  void rememberShareProfile(const QString &phone);
  qint64 nextWifiAttempt = 0;
  qint64 revision = 0;
  QString playbackId, playbackOwner;
  QTimer retentionTimer;
  void publishMailbox(const QString &owner);
  void applyRetention(const QString &owner);
  void acceptClient();
  void local(const Obj &, QLocalSocket *, Reply);
  void receive(const QString &, const Obj &, Done);
  void action(const QString &, Obj, Done);
  void publish(const QString &, QJsonValue);
  void sendState();
  Obj snapshot() const;
  Obj directory() const;
  Obj brief() const;
  void refresh(bool force = false);
  void changedCalls();
  void processCalls();
  void remoteGone();
  void greetingsCommand(const QString &, const Obj &, Reply);
  QProcess greetingWorker;
  void setSettings(const Obj &, Reply);
};
