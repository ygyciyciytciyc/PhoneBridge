#include "common.hpp"
#include <QtNetwork/QLocalSocket>
#include <iostream>
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  QCommandLineParser p;
  p.setApplicationDescription("Control the local PhoneBridge daemon. Supply a "
                              "command and an optional JSON object. Use automation.set - to read rules from stdin.");
  p.addHelpOption();
  p.addOption(
      {"runtime-dir", "Companion socket directory", "path", runtimeRoot()});
  p.addPositionalArgument(
      "command",
      "status, watch, automation.get, automation.set, device.list or an IPC method");
  p.addPositionalArgument("payload", "JSON object", "[payload]");
  p.process(app);
  auto args = p.positionalArguments();
  QString op = args.value(0, "status");
  Obj params;
  if (args.size() > 1) {
    QJsonParseError err;
    auto raw = args[1].toUtf8();
    if (op == "automation.set" && raw == "-") {
      QFile input;
      if (!input.open(stdin, QIODevice::ReadOnly)) return 2;
      raw = input.read(120001);
      if (raw.size() > 120000) { std::cerr << "Rule file exceeds 120000 bytes\\n"; return 2; }
    }
    auto d = QJsonDocument::fromJson(raw, &err);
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
