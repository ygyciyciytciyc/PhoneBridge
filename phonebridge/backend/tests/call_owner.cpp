#include "audio.hpp"
#include <unistd.h>

int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  if (argc != 2 || qEnvironmentVariable("PHONEBRIDGE_VIRTUAL_TEST") != "1" ||
      qEnvironmentVariable("PIPEWIRE_RUNTIME_DIR").isEmpty()) return 2;
  Audio audio(true);
  QSocketNotifier input(STDIN_FILENO, QSocketNotifier::Read);
  QObject::connect(&input, &QSocketNotifier::activated, &app, [&] {
    char command;
    if (::read(STDIN_FILENO, &command, 1) != 1) { app.quit(); return; }
    if (command == '+') audio.setCallOwner(QString::fromLatin1(argv[1]));
    else if (command == '-') audio.setCallOwner({});
  });
  return app.exec();
}
