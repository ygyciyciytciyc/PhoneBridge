#include "common.hpp"
#include <QtNetwork/QLocalSocket>
#include <iostream>
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  QCommandLineParser p;
  p.setApplicationDescription("Control the local PhoneBridge daemon. Supply a "
                              "command and an optional JSON object.");
  p.addHelpOption();
  p.addOption(
      {"runtime-dir", "Companion socket directory", "path", runtimeRoot()});
  p.addPositionalArgument(
      "command",
      "status, watch, diagnostics, device.list, calls.arm or an IPC method");
  p.addPositionalArgument("payload", "JSON object", "[payload]");
  p.process(app);
  auto args = p.positionalArguments();
  QString op = args.value(0, "status");
  Obj params;
  if (args.size() > 1) {
    QJsonParseError err;
    auto d = QJsonDocument::fromJson(args[1].toUtf8(), &err);
    if (!d.isObject() || err.error != QJsonParseError::NoError) {
      std::cerr << "Invalid JSON object\n";
      return 2;
    }
    params = d.object();
  }
  QLocalSocket s;
  s.connectToServer(p.value("runtime-dir") + "/control.sock");
  if (!s.waitForConnected(1200)) {
    std::cerr << "Companion unavailable\n";
    return 1;
  }
  bool watch = op == "watch";
  s.write(bytes({{"op", watch ? "subscribe" : op},
                 {"id", uid()},
                 {"payload", params}}) +
          "\n");
  s.flush();
  for (;;) {
    while (!s.canReadLine()) {
      if (s.state() == QLocalSocket::UnconnectedState)
        return 1;
      if (!s.waitForReadyRead(watch                    ? -1
                              : op == "files.mount.start" ? 16000
                              : op == "bluetooth.pair" ? 50000
                                                       : 9000) &&
          !s.canReadLine())
        return 1;
    }
    auto line = s.readLine();
    std::cout << line.constData() << std::flush;
    if (!watch)
      return QJsonDocument::fromJson(line).object()["ok"] == false ? 1 : 0;
  }
}
