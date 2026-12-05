#include "daemon.hpp"
#include <fcntl.h>
#include <iostream>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>
namespace {
volatile sig_atomic_t signalWrite = -1;
void stopSignal(int) {
  const char b = 1;
  if (signalWrite >= 0) {
    auto result = ::write(signalWrite, &b, 1);
    (void)result;
  }
}
} // namespace
int main(int argc, char **argv) {
  int pipefd[2];
  if (pipe2(pipefd, O_CLOEXEC | O_NONBLOCK) != 0)
    return 1;
  signalWrite = pipefd[1];
  struct sigaction sa{};
  sa.sa_handler = stopSignal;
  sigemptyset(&sa.sa_mask);
  sigaction(SIGINT, &sa, nullptr);
  sigaction(SIGTERM, &sa, nullptr);
  umask(0077);
  qputenv("G_TLS_GNUTLS_PRIORITY", "NORMAL:-VERS-ALL:+VERS-TLS1.3");
  QCoreApplication app(argc, argv);
  app.setApplicationName("cachyos-companiond");
  QCommandLineParser p;
  p.setApplicationDescription("PhoneBridge desktop companion");
  p.addHelpOption();
  p.addOptions(
      {{"state-dir", "Private persistent directory", "path", stateRoot()},
       {"runtime-dir", "Private socket directory", "path", runtimeRoot()},

       {"port", "TLS WebSocket port", "port", "41846"},

       {"isolated",
        "Use loopback, private storage and no hardware integrations"},
       {"defer-calls", "Defer live call controls until explicitly armed"}});
  p.process(app);
  bool ok = false;
  int port = p.value("port").toInt(&ok);
  if (!ok || port < 0 || port > 65535)
    return 2;
  bool isolated = p.isSet("isolated");
  if (isolated && (p.value("state-dir") == stateRoot() ||
                   p.value("runtime-dir") == runtimeRoot())) {
    std::cerr << "Isolated mode needs private test directories\n";
    return 2;
  }
  try {
    auto runtime = privateDir(p.value("runtime-dir"));
    QLockFile lock(runtime + "/native.lock");
    if (!lock.tryLock(0))
      throw std::runtime_error("Companion already running");
    auto persistent = privateDir(p.value("state-dir"));
    QLockFile stateLock(persistent + "/native.lock");
    if (!stateLock.tryLock(0))
      throw std::runtime_error("State directory is in use");
    Store store(persistent);
    Link link(store, isolated, port);
    link.enableScreens(runtime);
    Daemon daemon(store, link, runtime, isolated, p.isSet("defer-calls"));

    int fd = pipefd[0];
    QSocketNotifier notifier(fd, QSocketNotifier::Read);
    QObject::connect(&notifier, &QSocketNotifier::activated, &app, [&] {
      daemon.shutdown();
      app.quit();
    });
    qInfo("Native companion ready on TLS port %d", link.port);
    auto rc = app.exec();
    signalWrite = -1;
    ::close(fd);
    ::close(pipefd[1]);
    return rc;
  } catch (const std::exception &e) {
    qCritical("%s", e.what());
    return 1;
  }
}
