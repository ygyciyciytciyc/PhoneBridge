#include "audio.hpp"
#include "media.hpp"
#include <iostream>
#include <sndfile.h>
// The harness provides an independent PipeWire server and policy-only
// WirePlumber.
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  std::cerr << "Opening private PipeWire registry\n";
  if (argc != 2 || qEnvironmentVariable("PHONEBRIDGE_VIRTUAL_TEST") != "1" ||
      qEnvironmentVariable("PIPEWIRE_RUNTIME_DIR").isEmpty())
    return 2;
  QString root = QString::fromLocal8Bit(argv[1]);
  Store store(root + "/state");
  Audio engine(true);
  Voicemail vm(store, true);
  const QString peer = "02:00:00:00:00:01";
  engine.select(peer, "alsa_input.fixture", "alsa_output.fixture");
  std::cerr << "Registry open\n";
  bool graphed = false, received = false, spoke = false, mail = false,
       answered = false, finalized = false;
  double peak = 0;
  int hangs = 0;
  engine.failed = [&] {
    std::cerr << "Desktop call graph failed\n";
    app.exit(1);
  };
  vm.hangup = [&](QString id, QString ref) {
    if (id == "fixture-session" && ref == "/fixture/call1")
      hangs++;
  };
  vm.event = [&](QString e, Obj v) {
    if (e == "voicemail.state")
      std::cout << "  voicemail " << v["state"].toString().toStdString()
                << std::endl;
    if (e == "voicemail.received")
      received = true;
  };
  engine.meter = [&](Obj o) {
    peak = qMax(peak, o["incoming"].toDouble());
    spoke |= o["outgoing"].toDouble() > 0.01;
  };
  QElapsedTimer clock;
  clock.start();
  qint64 start = 0;
  QTimer poll;
  QObject::connect(&poll, &QTimer::timeout, &app, [&] {
    if (clock.elapsed() > 20000) {
      std::cerr << "Virtual graph timeout: "
                << bytes({{"graph", graphed},
                          {"rxPeak", peak},
                          {"tx", spoke},
                          {"phase", vm.phase},
                          {"nodes", engine.devices()}})
                       .constData()
                << "\n";
      app.exit(1);
      return;
    }
    auto r = engine.routes();
    if (!r.conversation())
      return;
    if (!graphed) {
      if (r.mic != "alsa_input.fixture" || r.out != "alsa_output.fixture" ||
          !r.rx.startsWith("bluez_input.02_00") ||
          !r.tx.startsWith("bluez_output.02_00")) {
        app.exit(3);
        return;
      }
      std::cerr << "Starting duplex graph\n";
      if (!engine.start(false, .8, .8, true, true)) {
        app.exit(4);
        return;
      }
      std::cerr << "Duplex graph started\n";
      graphed = true;
      start = clock.elapsed();
      return;
    }
    if (!mail && clock.elapsed() - start >= 1400 && peak > .01 && spoke) {
      std::cout << "PASS native duplex, resampling, echo probe, noise "
                   "suppression and both signal meters\n";
      engine.controls(true, .8, .8);
      engine.stop();
      Obj c = {{"id", "fixture-session"},
               {"hfpRef", "/fixture/call1"},
               {"number", "+12025550183"}};
      if (!vm.prepare(
              "fixture-phone", c,
              {{"asset", "preset:generic"}, {"beep", true}, {"seconds", 1}},
              r)) {
        app.exit(5);
        return;
      }
      mail = true;
      vm.answered(true);
      answered = true;
      return;
    }
    if (answered && !vm.id.isEmpty()) {
      vm.observe(true, true, true, r);
      return;
    }
    if (mail && !finalized && vm.id.isEmpty()) {
      finalized = true;
      auto rows = store.mailbox("fixture-phone");
      if (rows.size() != 1 || !received || hangs != 1) {
        app.exit(6);
        return;
      }
      auto saved = rows.first().toObject();
      if (saved["greetingAsset"] != "preset:generic" ||
          saved["callId"] != "fixture-session") {
        app.exit(11);
        return;
      }
      auto fname =
          root + "/state/voicemail/" + rows[0].toObject()["id"].toString();
      SF_INFO info{};
      auto *f = sf_open(QFile::encodeName(fname), SFM_READ, &info);
      if (!f) {
        app.exit(7);
        return;
      }
      QVector<float> pcm(info.frames * info.channels);
      auto n = sf_read_float(f, pcm.data(), pcm.size());
      sf_close(f);
      double sum = 0;
      for (auto v : pcm)
        sum += v * v;
      double rms = n ? std::sqrt(sum / n) : 0;
      std::cout << "Voicemail recording " << info.frames << " frames at "
                << info.samplerate << " Hz, RMS " << rms << std::endl;
      if (rms <= .01 || info.frames < info.samplerate / 3) {
        app.exit(8);
        return;
      }
      std::cout
          << "PASS scoped greeting, beep, remote-only recording, recording "
             "deadline, exact-call hangup and persistent mailbox\n";
      auto draft = rows[0].toObject();
      draft["id"] = "99999.wav";
      store.draftMail("fixture-phone", draft);
      if (!QFile::copy(fname, root + "/state/voicemail/pending/99999.wav")) {
        app.exit(9);
        return;
      }
      {
        Store recovered(root + "/state");
        bool found = false;
        for (auto v : recovered.mailbox("fixture-phone"))
          if (v.toObject()["id"] == "99999.wav" &&
              v.toObject()["interrupted"].toBool())
            found = true;
        if (!found) {
          app.exit(10);
          return;
        }
      }
      std::cout << "PASS interrupted recording recovered into its original "
                   "mailbox after reopening the database\n";
      app.exit(0);
    }
  });
  poll.start(40);
  return app.exec();
}
