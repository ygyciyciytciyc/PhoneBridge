#include "audio.hpp"
#include "media.hpp"
#include "store.hpp"
#include <iostream>
int main(int argc, char **argv) {
  QCoreApplication app(argc, argv);
  int count = 0;
  auto verify = [&](bool ok, const char *label) {
    if (!ok) {
      std::cerr << "FAIL " << label << "\n";
      std::exit(1);
    }
    count++;
  };
  auto frame = envelope("call.incoming");
  verify(validFrame(frame), "envelope");
  verify(validFrame(envelope("share.p2pOffer")), "Wi-Fi Direct file offer");
  for (auto offset : {-31000, 31000}) {
    auto f = frame;
    f["ts"] = now() + offset;
    verify(!validFrame(f), "freshness");
  }
  auto noid = frame;
  noid["id"] = "bad";
  verify(!validFrame(noid), "uuid");
  verify(normalized("+49 (170) 555-0184") == "+491705550184",
         "normalize formatted number");
  verify(normalized("not a number").isEmpty(), "invalid number");
  Replay replay;
  auto id = uid();
  verify(!replay.known(id), "fresh command");
  replay.put(id, outcome(true));
  verify(replay.known(id) && replay.get(id)["ok"].toBool(), "deduplication");
  QTemporaryDir d;
  Store s(d.path());
  auto tx = uid();
  auto stage = [&](Obj o) {
    o["tx"] = tx;
    return s.sync("fixture", "contacts", o);
  };
  verify(stage({{"stage", "begin"}, {"full", true}}), "begin");
  verify(stage({{"stage", "rows"},
                {"rows", Arr{Obj{{"id", "1"}, {"name", "Fixture"}}}}}),
         "batch");
  verify(s.rows("fixture", "contacts").isEmpty(), "atomic visibility");
  verify(stage({{"stage", "commit"}}) &&
             s.rows("fixture", "contacts").size() == 1,
         "commit");
  tx = uid();
  stage({{"stage", "begin"}, {"full", true}});
  s.reset("fixture");
  verify(!stage({{"stage", "commit"}}) &&
             s.rows("fixture", "contacts").size() == 1,
         "interrupt preserves snapshot");
  QByteArray data = "fixture";
  auto sha = digest(data);
  Obj offer = {{"hash", b64(sha)}, {"size", data.size()}};
  s.acceptBlob("fixture", offer, "PB1" + sha + data);
  verify(s.hasBlob("fixture", b64(sha)) && !s.hasBlob("other", b64(sha)),
         "scoped asset");
  bool caught = false;
  try {
    s.acceptBlob("fixture", offer, "PB1" + sha + "failure");
  } catch (...) {
    caught = true;
  }
  verify(caught, "reject corrupt asset");
  s.rememberCommand(id, outcome(false, "ambiguous"));
  {
    Store again(d.path());
    verify(again.commandResult(id)["reason"] == "ambiguous",
           "command survives restart");
    verify(again.pin == s.pin, "stable TLS pin");
  }
  QList<Endpoint> nodes = {
      {"alsa_input", "Mic", "Audio/Source", {}, {}, false, true, 10},
      {"alsa_output", "Speaker", "Audio/Sink", {}, {}, false, true, 20},
      {"headset", "Headphones", "Audio/Sink", {}, {}, true, true, 10},
      {"remote-in", "Gateway", "Audio/Source", "00:01:02:03:04:05", "hfp",
       false, true},
      {"remote-out", "Gateway", "Audio/Sink", "00:01:02:03:04:05", "hfp", false,
       true}};
  auto r = selectRoute(nodes, "00:01:02:03:04:05", "alsa_input", "alsa_output",
                       {}, {});
  verify(r.conversation() && r.out == "headset" && r.rx == "remote-in",
         "route and headphone preference");
  auto competing = nodes;
  competing.append({"second-phone-in", "Other phone", "Audio/Source", "02:00:00:00:00:02", "headset-audio-gateway", false, true, 9999});
  competing.append({"second-phone-out", "Other phone", "Audio/Sink", "02:00:00:00:00:02", "headset-audio-gateway", true, true, 9999});
  verify(selectRoute(competing, "00:01:02:03:04:05", "", "", "second-phone-in", "second-phone-out") == r,
         "another phone gateway is never a PC microphone or speaker");
  auto manual =
      selectRoute(nodes, "00:01:02:03:04:05", "", "", "", "alsa_output");
  verify(manual.out == "alsa_output", "manual output first");
  nodes.removeFirst();
  r = selectRoute(nodes, "00:01:02:03:04:05", "", "", "", "");
  verify(!r.conversation() && r.voicemail(),
         "voicemail independent of microphone");
  nodes.append(nodes.last());
  verify(!selectRoute(nodes, "00:01:02:03:04:05", "", "", "", "").voicemail(),
         "ambiguous uplink rejected");
  Obj cfg = resolveRingtone({{"source", "silent"}}, "+491705550184", "", {}, {},
                            d.path());
  verify(cfg["source"] == "silent", "silent profile");
  const QString caller = "+12025550183", localFile = d.filePath("local.ogg");
  saveFile(localFile, "fixture");
  auto hash = b64(digest("synced"));
  saveFile(d.filePath(hash), "synced");
  Arr people{Obj{{"numbers", Arr{Obj{{"raw", caller}}}},
                 {"ringtone", "contact-tone"}}};
  Arr tones{Obj{{"id", "contact-tone"}, {"hash", hash}, {"available", true}},
            Obj{{"id", "default"}, {"hash", hash}, {"available", true}}};
  Obj settings{{"source", "silent"},
               {"overrides", Obj{{"+1 (202) 555-0183", localFile}}},
               {"callTypes", Obj{{"video", Obj{{"source", "pear"}}}}}};
  auto tone = [&](const Arr &contacts, const QString &type) {
    return resolveRingtone(settings, caller, {}, contacts, tones, d.path(),
                           type);
  };
  verify(tone(people, "video")["localPath"] == localFile,
         "explicit number override wins");
  settings.remove("overrides");
  verify(tone(people, "video")["localPath"] == d.filePath(hash),
         "contact ringtone wins over call-type profile");
  verify(tone({}, "video")["source"] == "pear" &&
             tone({}, "voice")["source"] == "silent",
         "call type and global preferences");
  settings["source"] = "phone";
  verify(tone({}, "voice")["localPath"] == d.filePath(hash),
         "synchronized phone default");

  qputenv("XDG_CONFIG_HOME", d.path().toUtf8());
  QDir().mkpath(widgetDir() + "/sounds");
  for (auto k : {"generic", "friends", "family", "business", "busy"})
    saveFile(widgetDir() + "/sounds/voicemail-" + k + ".ogg", "fixture");
  Obj greetings{{"greetings", Arr{Obj{{"id", "friends"},
                                      {"asset", "preset:friends"},
                                      {"beep", "off"}}}},
                {"assignments", Obj{{caller, "friends"}}},
                {"groupAssignments", Obj{{"team", "business"}}},
                {"contextAssignments", Obj{{"work", "busy"}}},
                {"globalId", "family"},
                {"seconds", 45},
                {"beep", true}};
  Obj context{{"group", "team"}, {"context", "work"}};
  auto choice = resolveGreeting(context, greetings, caller);
  verify(choice["id"] == "friends" && !choice["beep"].toBool() &&
             choice["seconds"] == 45,
         "assigned greeting, duration and beep");
  verify(resolveGreeting({{"greetingId", "generic"}}, greetings,
                         caller)["id"] == "generic",
         "manual greeting overrides number");
  verify(resolveGreeting(context, greetings, {})["id"] == "business",
         "contact group");
  context.remove("group");
  verify(resolveGreeting(context, greetings, {})["id"] == "busy", "context");
  verify(resolveGreeting({}, greetings, {})["id"] == "family" &&
             resolveGreeting({}, {}, {})["id"] == "generic",
         "global and built-in greeting");

  QDir().mkpath(d.filePath("voicemail"));
  auto makeMail = [&](const QString &id, qint64 at) {
    saveFile(d.filePath("voicemail/" + id), "audio");
    s.addMail("a", {{"id", id}, {"at", at}, {"callId", "call"}});
  };
  makeMail("111.wav", now() - qint64(10) * 86400000);
  makeMail("222.wav", now());
  verify(s.unreadMail("a") == 2 && s.markMail("a", "222.wav", true) &&
             s.unreadMail("a") == 1,
         "legacy unread and persisted review state");
  auto target = d.filePath("export.wav");
  verify(!s.exportMail("other", "222.wav", target) &&
             s.exportMail("a", "222.wav", target) &&
             !s.exportMail("a", "222.wav", target),
         "scoped, exclusive export");
  verify(s.pruneMail("a", 0, 0) == 0 && s.pruneMail("a", 3, 0) == 1 &&
             s.mail("a", "111.wav").isEmpty(),
         "opt-in retention");
  makeMail("333.wav", now() + 1);
  verify(s.pruneMail("a", 0, 5) == 1 && !s.mail("a", "333.wav").isEmpty(),
         "storage budget preserves newest message");
  std::cout << count << " native assertions passed\n";
}
