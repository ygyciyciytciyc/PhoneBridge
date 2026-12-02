#include "media.hpp"
#include <iostream>
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  if (qEnvironmentVariable("PHONEBRIDGE_VIRTUAL_TEST") != "1" ||
      qEnvironmentVariable("DBUS_SYSTEM_BUS_ADDRESS") !=
          qEnvironmentVariable("DBUS_SESSION_BUS_ADDRESS") ||
      qEnvironmentVariableIsEmpty("DBUS_SESSION_BUS_ADDRESS"))
    return 2;
  privateDir(runtimeRoot());
  auto *media = new Media(true);
  Obj prefs = {{"pause", true}, {"resume", true}};
  QTimer::singleShot(100, &app, [&] { media->conversation(true, prefs); });
  QTimer::singleShot(500, &app, [&] { media->conversation(false, prefs); });
  QTimer::singleShot(900, &app, [&] { media->conversation(true, prefs); });
  QTimer::singleShot(1500, &app, [&] { media->conversation(false, prefs); });
  QTimer::singleShot(1950, &app, [&] { media->conversation(true, prefs); });
  const auto pausedState = runtimeRoot() + "/paused-media.json";
  QTimer recoveryCheck;
  recoveryCheck.setInterval(50);
  QObject::connect(&recoveryCheck, &QTimer::timeout, &app, [&] {
    if (!QFileInfo::exists(pausedState))
      app.quit();
  });
  QTimer::singleShot(2450, &app, [&] {
    if (!QFileInfo::exists(pausedState)) {
      app.exit(3);
      return;
    }
    delete media;
    media = new Media(true);
    recoveryCheck.start();
  });
  QTimer::singleShot(17000, &app, [&] { app.exit(4); });
  const int result = app.exec();
  delete media;
  return result;
}
