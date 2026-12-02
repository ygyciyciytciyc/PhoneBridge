#include "platform.hpp"
#include <memory>
#include <unistd.h>
namespace {
constexpr auto props = "org.freedesktop.DBus.Properties",
               login = "org.freedesktop.login1";
constexpr auto bluez = "org.bluez", telephony = "org.pipewire.Telephony",
               objects = "org.freedesktop.DBus.ObjectManager",
               gatewayUuid = "0000111f-0000-1000-8000-00805f9b34fb";
using Result = std::function<void(GVariant *)>;
void invoke(GDBusConnection *bus, const QString &dest, const QString &path,
            const QString &iface, const QString &method, GVariant *args,
            Result cb) {
  if (!bus || path.isEmpty()) {
    if (args)
      g_variant_unref(g_variant_ref_sink(args));
    cb(nullptr);
    return;
  }
  g_dbus_connection_call(
      bus, dest.toUtf8(), path.toUtf8(), iface.toUtf8(), method.toUtf8(), args,
      nullptr, G_DBUS_CALL_FLAGS_NO_AUTO_START, 2500, nullptr,
      [](GObject *o, GAsyncResult *r, gpointer ptr) {
        std::unique_ptr<Result> cb(static_cast<Result *>(ptr));
        GError *err = nullptr;
        auto *v = g_dbus_connection_call_finish(G_DBUS_CONNECTION(o), r, &err);
        g_clear_error(&err);
        (*cb)(v);
        if (v)
          g_variant_unref(v);
      },
      new Result(std::move(cb)));
}
QJsonValue json(GVariant *v) {
  if (!v)
    return {};
  switch (g_variant_classify(v)) {
  case G_VARIANT_CLASS_VARIANT: {
    auto *inner = g_variant_get_variant(v);
    auto j = json(inner);
    g_variant_unref(inner);
    return j;
  }
  case G_VARIANT_CLASS_STRING:
  case G_VARIANT_CLASS_OBJECT_PATH:
    return QString::fromUtf8(g_variant_get_string(v, nullptr));
  case G_VARIANT_CLASS_BOOLEAN:
    return bool(g_variant_get_boolean(v));
  case G_VARIANT_CLASS_INT16:
    return int(g_variant_get_int16(v));
  case G_VARIANT_CLASS_UINT32:
    return qint64(g_variant_get_uint32(v));
  case G_VARIANT_CLASS_BYTE:
    return int(g_variant_get_byte(v));
  case G_VARIANT_CLASS_ARRAY: {
    if (g_variant_type_is_dict_entry(
            g_variant_type_element(g_variant_get_type(v)))) {
      Obj o;
      GVariantIter it;
      g_variant_iter_init(&it, v);
      GVariant *entry;
      while ((entry = g_variant_iter_next_value(&it))) {
        auto *k = g_variant_get_child_value(entry, 0),
             *val = g_variant_get_child_value(entry, 1);
        o[json(k).toString()] = json(val);
        g_variant_unref(k);
        g_variant_unref(val);
        g_variant_unref(entry);
      }
      return o;
    }
    [[fallthrough]];
  }
  case G_VARIANT_CLASS_TUPLE: {
    Arr a;
    for (gsize i = 0; i < g_variant_n_children(v); i++) {
      auto *e = g_variant_get_child_value(v, i);
      a.append(json(e));
      g_variant_unref(e);
    }
    return a;
  }
  default:
    return {};
  }
}
QJsonValue first(GVariant *v) {
  if (!v || !g_variant_n_children(v))
    return {};
  auto *c = g_variant_get_child_value(v, 0);
  auto j = json(c);
  g_variant_unref(c);
  return j;
}
} // namespace
Platform::Platform(bool useHardware) {
  if (!useHardware) {
    // The isolated desktop fixtures have a simulated active, unlocked session.
    sessionActive = hyprUnlocked = true;
    sessionLocked = false;
    return;
  }
  system = g_bus_get_sync(G_BUS_TYPE_SYSTEM, nullptr, nullptr);
  session = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, nullptr);
  voicePoll.setInterval(2000);
  connect(&voicePoll, &QTimer::timeout, this, &Platform::readVoice);
  watch(system, "org.freedesktop.DBus", "org.freedesktop.DBus",
        "NameOwnerChanged");
  watch(system, login, props, "PropertiesChanged");
  watch(system, login, "org.freedesktop.login1.Manager", "PrepareForSleep");
  connect(&hypr, &QLocalSocket::readyRead, this, [this] {
    while (hypr.canReadLine()) {
      auto event = hypr.readLine(65536);
      if (event.startsWith("lock") || event.startsWith("sessionlock"))
        checkLock();
    }
  });
  connect(&hypr, &QLocalSocket::disconnected, this, [this] {
    hyprUnlocked = false;
    if (changed)
      changed();
  });
  lockQuery.setProgram("hyprctl");
  lockQuery.setArguments({"-j", "locked"});
  connect(&lockQuery, &QProcess::finished, this,
          [this](int rc, QProcess::ExitStatus) {
            auto v = QJsonDocument::fromJson(lockQuery.readAllStandardOutput())
                         .object()["locked"];
            bool fresh = rc == 0 && v.isBool() && !v.toBool() &&
                         hypr.state() == QLocalSocket::ConnectedState;
            if (fresh != hyprUnlocked) {
              hyprUnlocked = fresh;
              if (changed)
                changed();
            }
          });
  connect(&sessionRetry, &QTimer::timeout, this, [this] {
    updateSession();
    checkLock();
  });
  sessionRetry.start(8000);
  updateSession();
  checkLock();
}
Platform::~Platform() {
  for (auto [b, id] : watches)
    g_dbus_connection_signal_unsubscribe(b, id);
  if (system)
    g_object_unref(system);
  if (session)
    g_object_unref(session);
}
void Platform::refreshDesktopEnvironment() {
  // A lingering user service may have started before the compositor logged in.
  QPointer<Platform> self(this);
  invoke(session, "org.freedesktop.systemd1", "/org/freedesktop/systemd1", props, "Get",
         g_variant_new("(ss)", "org.freedesktop.systemd1.Manager", "Environment"),
         [this, self](GVariant *reply) {
    if (!self || !reply) return;
    const auto env = first(reply).toArray();
    const QRegularExpression name("^[A-Za-z0-9_:.\\-]{1,192}$");
    const QSet<QByteArray> allowed{"WAYLAND_DISPLAY", "DISPLAY", "HYPRLAND_INSTANCE_SIGNATURE",
                                    "XDG_CURRENT_DESKTOP", "XDG_SESSION_TYPE"};
    for (const auto &entry : env) {
      auto value = entry.toString();
      auto pos = value.indexOf('=');
      if (pos <= 0) continue;
      auto key = value.left(pos).toLatin1();
      value = value.mid(pos+1);
      if (allowed.contains(key) && name.match(value).hasMatch()) {
        auto updated = value.toLatin1();
        if (qgetenv(key.constData()) != updated) qputenv(key.constData(), updated);
      }
    }
    checkLock();
  });
}
void Platform::monitorVoice(bool enabled) {
  if (!system || !session || enabled == voicePoll.isActive())
    return;
  ++voiceGeneration;
  readingVoice = false;
  voicePhones.clear();
  if (enabled) {
    voicePoll.start();
    readVoice();
  } else {
    voicePoll.stop();
  }
}

void Platform::readVoice() {
  if (readingVoice || !voicePoll.isActive())
    return;
  readingVoice = true;
  const auto generation = voiceGeneration;
  QPointer<Platform> self(this);
  invoke(system, bluez, "/", objects, "GetManagedObjects", nullptr,
         [this, self, generation](GVariant *reply) {
    if (!self || generation != voiceGeneration)
      return;
    const auto objectsByPath = first(reply).toObject();
    QMap<QString, Obj> phones;
    for (auto it = objectsByPath.begin(); it != objectsByPath.end(); ++it) {
      const auto dev = it.value().toObject()["org.bluez.Device1"].toObject();
      if (!dev["Paired"].toBool() || !dev["UUIDs"].toArray().contains(gatewayUuid))
        continue;
      const auto adapter = objectsByPath.value(dev["Adapter"].toString()).toObject()
                               .value("org.bluez.Adapter1").toObject();
      phones.insert(dev["Address"].toString().toUpper(),
                    {{"name", dev["Alias"]}, {"adapterName", adapter["Alias"]},
                     {"path", it.key()}, {"connected", false}, {"active", false}});
    }
    invoke(session, telephony, "/org/pipewire/Telephony", objects, "GetManagedObjects", nullptr,
           [this, self, generation, phones](GVariant *reply) mutable {
      if (!self || generation != voiceGeneration)
        return;
      readingVoice = false;
      const auto gateways = first(reply).toObject();
      for (const auto &entry : gateways) {
        const auto interfaces = entry.toObject();
        const auto address = interfaces["org.pipewire.Telephony.AudioGateway1"].toObject()["Address"].toString().toUpper();
        auto phone = phones.find(address);
        if (phone == phones.end())
          continue;
        const auto transport = interfaces["org.pipewire.Telephony.AudioGatewayTransport1"].toObject();
        (*phone)["connected"] = true;
        (*phone)["active"] = transport["State"] == "active";
      }
      if (voicePhones != phones) {
        voicePhones = phones;
        if (changed)
          changed();
      }
    });
  });
}

void Platform::connectVoice(const QString &address, bool connect, Done done) {
  const auto path = voicePhones.value(address)["path"].toString();
  if (path.isEmpty()) {
    done(false, "Pair this phone in Bluetooth settings first");
    return;
  }
  invoke(system, bluez, path, "org.bluez.Device1",
         connect ? "ConnectProfile" : "DisconnectProfile",
         g_variant_new("(s)", gatewayUuid),
         [done](GVariant *result) { done(result != nullptr, result ? QString{} : QStringLiteral("Bluetooth call profile unavailable")); });
}
void Platform::watch(GDBusConnection *b, const char *sender, const char *iface,
                     const char *member) {
  if (!b)
    return;
  auto id = g_dbus_connection_signal_subscribe(
      b, sender, iface, member, nullptr, nullptr, G_DBUS_SIGNAL_FLAGS_NONE,
      [](GDBusConnection *, const gchar *, const gchar *, const gchar *iface,
         const gchar *name, GVariant *parameters, gpointer d) {
        auto *s = static_cast<Platform *>(d);
        if (qstrcmp(name, "NameOwnerChanged") == 0) {
          auto a = json(parameters).toArray();
          auto n = a.at(0).toString();
          if (n != login)
            return;
          s->sessionPath.clear();
          s->userPath.clear();
          s->sessionActive = false;
          s->sessionLocked = true;
          s->updateSession();
        }
        if (qstrcmp(name, "PrepareForSleep") == 0) {
          s->sleeping = first(parameters).toBool();
          if (s->changed)
            s->changed();
        }
        if (qstrcmp(iface, props) == 0 &&
            first(parameters).toString().startsWith(login)) {
          s->updateSession();
          s->checkLock();
          return;
        }
        if (s->changed)
          s->changed();
      },
      this, nullptr);
  watches << qMakePair(b, id);
}
void Platform::updateSession() {
  QPointer<Platform> self(this);
  if (userPath.isEmpty()) {
    invoke(system, login, "/org/freedesktop/login1",
           "org.freedesktop.login1.Manager", "GetUser",
           g_variant_new("(u)", getuid()), [this, self](GVariant *v) {
             if (!self)
               return;
             userPath = first(v).toString();
             if (!userPath.isEmpty())
               updateSession();
           });
    return;
  }
  if (sessionPath.isEmpty()) {
    invoke(system, login, userPath, props, "Get",
           g_variant_new("(ss)", "org.freedesktop.login1.User", "Display"),
           [this, self](GVariant *v) {
             if (!self)
               return;
             auto a = first(v).toArray();
             if (a.size() > 1 && a[1].toString().startsWith(
                                     "/org/freedesktop/login1/session/")) {
               sessionPath = a[1].toString();
               updateSession();
             }
           });
    return;
  }
  invoke(system, login, sessionPath, props, "GetAll",
         g_variant_new("(s)", "org.freedesktop.login1.Session"),
         [this, self](GVariant *v) {
           if (!self)
             return;
           auto p = first(v).toObject();
           sessionActive = p["Active"].toBool();
           sessionLocked =
               !p.contains("LockedHint") || p["LockedHint"].toBool();
           if (!v)
             sessionPath.clear();
           if (changed)
             changed();
         });
}
void Platform::checkLock() {
  if (hypr.state() == QLocalSocket::UnconnectedState) {
    auto sig = qEnvironmentVariable("HYPRLAND_INSTANCE_SIGNATURE");
    if (!sig.isEmpty())
      hypr.connectToServer(qEnvironmentVariable("XDG_RUNTIME_DIR") + "/hypr/" +
                           sig + "/.socket2.sock");
  }
  if (lockQuery.state() == QProcess::NotRunning)
    lockQuery.start();
}
