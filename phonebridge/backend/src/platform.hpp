#pragma once
#include "common.hpp"
#include <QtNetwork/QLocalSocket>
#include <gio/gio.h>
class Platform : public QObject {
public:
  explicit Platform(bool useHardware);
  ~Platform() override;
  bool awake() const { return sessionActive && !sleeping; }
  bool unlocked() const { return !sessionLocked && hyprUnlocked; }
  void refreshDesktopEnvironment();
  void monitorVoice(bool enabled);
  void connectVoice(const QString &address, bool connect, Done done);
  QMap<QString, Obj> voicePhones;
  std::function<void()> changed;

private:
  bool sleeping = false, sessionActive = false, sessionLocked = true,
       hyprUnlocked = false;
  GDBusConnection *system = nullptr;
  GDBusConnection *session = nullptr;
  QTimer voicePoll;
  quint64 voiceGeneration = 0;
  bool readingVoice = false;
  void readVoice();
  QString sessionPath, userPath;
  QTimer sessionRetry;
  QLocalSocket hypr;
  QProcess lockQuery;
  void updateSession();
  void checkLock();
  void watch(GDBusConnection *, const char *, const char *, const char *);
  QList<QPair<GDBusConnection *, guint>> watches;
};
