#include "audio.hpp"
#include <cmath>
#include <fcntl.h>
#include <signal.h>
#include <spa/utils/dict.h>
#include <unistd.h>
namespace {
QString prop(const spa_dict *p, const char *k) {
  auto *v = p ? spa_dict_lookup(p, k) : nullptr;
  return QString::fromUtf8(v ? v : "");
}
QString field(const QString &name) { return name.toUpper().replace('_', ':'); }

} // namespace
Route selectRoute(const QList<Endpoint> &nodes, const QString &phone,
                  const QString &defMic, const QString &defOut,
                  const QString &prefMic, const QString &prefOut) {
  Route r;
  QStringList rx, tx;
  QPair<qint64, QString> src{-1, {}}, sink{-1, {}};
  for (auto &n : nodes) {
    bool input = n.kind == "Audio/Source", output = n.kind == "Audio/Sink";
    if (!n.available || (!input && !output) || n.name.endsWith(".monitor"))
      continue;
    if (!phone.isEmpty() &&
        (n.address.compare(phone, Qt::CaseInsensitive) == 0 ||
         field(n.name).contains(phone.toUpper()))) {
      auto profile = n.profile.toLower();
      if (profile.contains("a2dp") || profile.contains("bap") ||
          !(profile.contains("hfp") || profile.contains("hsp") ||
            profile.contains("headset") || profile.contains("handsfree") ||
            profile.contains("head-unit")))
        continue;
      (input ? rx : tx).append(n.name);
      continue;
    }
    if (!n.physical || n.profile.contains("audio-gateway", Qt::CaseInsensitive))
      continue;
    qint64 rank = qMin(n.priority, 9999u);
    if (n.name == (input ? prefMic : prefOut))
      rank += 100000;
    if (!input && n.headset)
      rank += 40000;
    if (n.name == (input ? defMic : defOut))
      rank += 20000;
    auto &best = input ? src : sink;
    auto candidate = qMakePair(rank, n.name);
    if (candidate > best)
      best = candidate;
  }
  r.mic = src.second;
  r.out = sink.second;
  if (rx.size() == 1)
    r.rx = rx[0];
  if (tx.size() == 1)
    r.tx = tx[0];
  return r;
}
Audio::Audio(bool hardware) {
  signal(SIGPIPE, SIG_IGN);
  gst_init(nullptr, nullptr);
  refresh.setSingleShot(true);
  refresh.setInterval(35);
  connect(&refresh, &QTimer::timeout, this, [this] {
    if (changed)
      changed();
  });
  retry.setSingleShot(true);
  retry.setInterval(1600);
  connect(&retry, &QTimer::timeout, this, [this] {
    close();
    open();
  });
  if (hardware) {
    pw_init(nullptr, nullptr);
    open();
    pulseLoop = pa_glib_mainloop_new(nullptr);
    pulseRetry.setSingleShot(true);
    connect(&pulseRetry, &QTimer::timeout, this, [this] { connectPorts(); });
    connectPorts();
  }
}
Audio::~Audio() {
  pulseRetry.stop();
  if (pulse) {
    pa_context_set_state_callback(pulse, nullptr, nullptr);
    pa_context_disconnect(pulse);
    pa_context_unref(pulse);
  }
  if (pulseLoop)
    pa_glib_mainloop_free(pulseLoop);
  retry.stop();
  stop();
  close();
}
void Audio::connectPorts() {
  if (!pulseLoop)
    return;
  if (pulse) {
    pa_context_set_state_callback(pulse, nullptr, nullptr);
    pa_context_disconnect(pulse);
    pa_context_unref(pulse);
  }
  pulse = pa_context_new(pa_glib_mainloop_get_api(pulseLoop),
                         "PhoneBridge device availability");
  pa_context_set_state_callback(
      pulse,
      [](pa_context *c, void *d) {
        auto *self = static_cast<Audio *>(d);
        auto state = pa_context_get_state(c);
        if (state == PA_CONTEXT_READY) {
          pa_context_set_subscribe_callback(
              c,
              [](pa_context *, pa_subscription_event_type_t, uint32_t,
                 void *u) { static_cast<Audio *>(u)->scanPorts(); },
              self);
          if (auto *op = pa_context_subscribe(
                  c,
                  pa_subscription_mask_t(PA_SUBSCRIPTION_MASK_SINK |
                                         PA_SUBSCRIPTION_MASK_SOURCE),
                  nullptr, nullptr))
            pa_operation_unref(op);
          self->scanPorts();
        } else if (state == PA_CONTEXT_FAILED || state == PA_CONTEXT_TERMINATED)
          self->pulseRetry.start(12000);
      },
      this);
  if (pa_context_connect(pulse, nullptr, PA_CONTEXT_NOAUTOSPAWN, nullptr) < 0)
    pulseRetry.start(12000);
}
void Audio::port(QString n, QString profile, bool available) {
  bool changed = available ? unavailable.remove(n) : !unavailable.contains(n);
  if (!available)
    unavailable.insert(n);
  if (profiles.value(n) != profile) {
    profiles[n] = profile;
    changed = true;
  }
  if (changed)
    schedule();
}
void Audio::scanPorts() {
  if (!pulse || pa_context_get_state(pulse) != PA_CONTEXT_READY)
    return;
  auto sink = [](pa_context *, const pa_sink_info *v, int end, void *d) {
    if (!end && v) {
      auto p = pa_proplist_gets(v->proplist, "api.bluez5.profile");
      static_cast<Audio *>(d)->port(
          QString::fromUtf8(v->name), QString::fromUtf8(p ? p : ""),
          !v->active_port || v->active_port->available != PA_PORT_AVAILABLE_NO);
    }
  };
  auto src = [](pa_context *, const pa_source_info *v, int end, void *d) {
    if (!end && v) {
      auto p = pa_proplist_gets(v->proplist, "api.bluez5.profile");
      static_cast<Audio *>(d)->port(
          QString::fromUtf8(v->name), QString::fromUtf8(p ? p : ""),
          !v->active_port || v->active_port->available != PA_PORT_AVAILABLE_NO);
    }
  };
  if (auto *op = pa_context_get_sink_info_list(pulse, sink, this))
    pa_operation_unref(op);
  if (auto *op = pa_context_get_source_info_list(pulse, src, this))
    pa_operation_unref(op);
}
QList<Endpoint> Audio::inventory() const {
  auto result = nodes.values();
  for (auto &n : result) {
    n.available = !unavailable.contains(n.name);
    n.profile += " " + profiles.value(n.name);
  }
  return result;
}
void Audio::open() {
  loop = pw_main_loop_new(nullptr);
  if (!loop) {
    retry.start();
    return;
  }
  auto *l = pw_main_loop_get_loop(loop);
  ctx = pw_context_new(l, nullptr, 0);
  if (!ctx) {
    retry.start();
    return;
  }
  core = pw_context_connect(ctx, nullptr, 0);
  if (!core) {
    retry.start();
    return;
  }
  static const pw_core_events ce = [] {
    pw_core_events e{};
    e.version = PW_VERSION_CORE_EVENTS;
    e.error = [](void *data, uint32_t id, int, int res, const char *) {
      if (id == PW_ID_CORE && res < 0)
        static_cast<Audio *>(data)->retry.start();
    };
    return e;
  }();
  pw_core_add_listener(core, &coreHook, &ce, this);
  registry = pw_core_get_registry(core, PW_VERSION_REGISTRY, 0);
  static const pw_registry_events re = [] {
    pw_registry_events e{};
    e.version = PW_VERSION_REGISTRY_EVENTS;
    e.global = [](void *d, uint32_t id, uint32_t, const char *type, uint32_t,
                  const spa_dict *props) {
      static_cast<Audio *>(d)->added(id, type, props);
    };
    e.global_remove = [](void *d, uint32_t id) {
      static_cast<Audio *>(d)->removed(id);
    };
    return e;
  }();
  pw_registry_add_listener(registry, &regHook, &re, this);
  publishCallOwner();
  notifier =
      new QSocketNotifier(pw_loop_get_fd(l), QSocketNotifier::Read, this);
  connect(notifier, &QSocketNotifier::activated, this, [this, l] {
    if (pw_loop_iterate(l, 0) < 0)
      retry.start();
  });
  pw_loop_iterate(l, 0);
}
void Audio::close() {
  delete notifier;
  notifier = nullptr;
  releaseCallOwner();
  if (metadata) {
    spa_hook_remove(&metaHook);
    pw_proxy_destroy(reinterpret_cast<pw_proxy *>(metadata));
    metadata = nullptr;
  }
  if (registry) {
    spa_hook_remove(&regHook);
    pw_proxy_destroy(reinterpret_cast<pw_proxy *>(registry));
    registry = nullptr;
  }
  if (core) {
    spa_hook_remove(&coreHook);
    pw_core_disconnect(core);
    core = nullptr;
  }
  if (ctx) {
    pw_context_destroy(ctx);
    ctx = nullptr;
  }
  if (loop) {
    pw_main_loop_destroy(loop);
    loop = nullptr;
  }
  nodes.clear();
  defaultMic.clear();
  defaultOutput.clear();
  schedule();
}
void Audio::schedule() {
  if (!refresh.isActive())
    refresh.start();
}
void Audio::added(uint32_t id, const char *t, const spa_dict *p) {
  QByteArray type(t);
  if (type == PW_TYPE_INTERFACE_Metadata &&
      prop(p, "metadata.name") == "default" && !metadata) {
    metadata = static_cast<pw_metadata *>(pw_registry_bind(
        registry, id, PW_TYPE_INTERFACE_Metadata, PW_VERSION_METADATA, 0));
    metaId = id;
    static const pw_metadata_events me = [] {
      pw_metadata_events e{};
      e.version = PW_VERSION_METADATA_EVENTS;
      e.property = [](void *d, uint32_t subject, const char *key, const char *,
                      const char *v) {
        static_cast<Audio *>(d)->metadataChanged(subject, key, v);
        return 0;
      };
      return e;
    }();
    if (metadata)
      pw_metadata_add_listener(metadata, &metaHook, &me, this);
  }
  if (type != PW_TYPE_INTERFACE_Node)
    return;
  Endpoint n;
  n.name = prop(p, "node.name");
  n.kind = prop(p, "media.class");
  if (n.kind != "Audio/Source" && n.kind != "Audio/Sink")
    return;
  n.label = prop(p, "node.description");
  n.address = prop(p, "api.bluez5.address");
  n.profile = prop(p, "api.bluez5.profile") + " " + n.name;
  n.priority = prop(p, "priority.session").toUInt();
  n.physical = n.name.startsWith("alsa_") || n.name.startsWith("bluez_") ||
               prop(p, "device.api") == "alsa";
  n.headset = n.name.startsWith("bluez_output") ||
              n.name.contains("headphone", Qt::CaseInsensitive);
  nodes[id] = n;
  schedule();
}
void Audio::removed(uint32_t id) {
  if (id == metaId && metadata) {
    spa_hook_remove(&metaHook);
    pw_proxy_destroy(reinterpret_cast<pw_proxy *>(metadata));
    metadata = nullptr;
    defaultMic.clear();
    defaultOutput.clear();
  }
  if (nodes.remove(id) || id == metaId)
    schedule();
}
void Audio::metadataChanged(uint32_t subject, const char *k, const char *v) {
  if (subject || !k)
    return;
  auto name = QJsonDocument::fromJson(v ? QByteArray(v) : QByteArray())
                  .object()["name"]
                  .toString();
  if (QByteArray(k) == "default.audio.sink")
    defaultOutput = name;
  else if (QByteArray(k) == "default.audio.source")
    defaultMic = name;
  else
    return;
  schedule();
}
void Audio::select(QString a, QString i, QString o) {
  if (phone == a && preferredMic == i && preferredOutput == o)
    return;
  phone = a;
  preferredMic = i;
  preferredOutput = o;
  schedule();
}
void Audio::setCallOwner(QString address) {
  static const QRegularExpression mac("^(?:[0-9A-F]{2}:){5}[0-9A-F]{2}$");
  address = address.toUpper();
  if (!mac.match(address).hasMatch()) address.clear();
  if (address != callOwner) {
    releaseCallOwner();
    callOwner = address;
  }
  publishCallOwner();
}
void Audio::publishCallOwner() {
  if (!core || callOwner.isEmpty() || callOwnerClient) return;
  const auto name = "phonebridge.call-owner." + callOwner.toLatin1().replace(":", "");
  callOwnerClient = pw_context_connect(ctx, pw_properties_new(PW_KEY_APP_NAME, name.constData(),
      PW_KEY_APP_ID, "dev.localworkbench.PhoneBridge.CallOwner", nullptr), 0);
  if (!callOwnerClient) qWarning("Cannot reserve the selected phone's audio (%d)", errno);
}
void Audio::releaseCallOwner() {
  if (callOwnerClient) pw_core_disconnect(std::exchange(callOwnerClient, nullptr));
}
Route Audio::routes() const {
  return selectRoute(inventory(), phone, defaultMic, defaultOutput,
                     preferredMic, preferredOutput);
}
Arr Audio::devices() const {
  Arr a;
  for (auto &n : inventory())
    a.append(Obj{{"available", n.available},
                 {"name", n.name},
                 {"label", n.label},
                 {"kind", n.kind},
                 {"default", n.name == defaultMic || n.name == defaultOutput}});
  return a;
}
bool Audio::start(bool muted, double mic, double out, bool ns, bool aec) {
  stop();
  auto r = routes();
  if (!r.conversation())
    return false;
  const char *description =
      "fdsrc name=remote is-live=true do-timestamp=true ! rawaudioparse "
      "pcm-format=s16le sample-rate=48000 num-channels=1 ! queue "
      "max-size-time=100000000 ! volume name=outputgain ! webrtcechoprobe "
      "name=reference ! level name=rxlevel interval=80000000 ! fdsink "
      "name=headphones sync=false async=false "
      "fdsrc name=microphone is-live=true do-timestamp=true ! rawaudioparse "
      "pcm-format=s16le sample-rate=48000 num-channels=1 ! queue "
      "max-size-time=100000000 ! webrtcdsp name=dsp probe=reference ! volume "
      "name=inputgain ! level name=txlevel interval=80000000 ! fdsink "
      "name=uplink sync=false async=false";
  GError *error = nullptr;
  graph = gst_parse_launch(description, &error);
  if (error || !graph) {
    g_clear_error(&error);
    stop();
    return false;
  }
  if (!bindStream("remote", r.rx, true) ||
      !bindStream("headphones", r.out, false) ||
      !bindStream("microphone", r.mic, true) ||
      !bindStream("uplink", r.tx, false)) {
    stop();
    return false;
  }
  auto *dsp = gst_bin_get_by_name(GST_BIN(graph), "dsp");
  g_object_set(dsp, "echo-cancel", aec, "noise-suppression", ns, nullptr);
  gst_object_unref(dsp);
  controls(muted, mic, out);
  auto *bus = gst_element_get_bus(graph);
  busId = gst_bus_add_watch(
      bus,
      [](GstBus *, GstMessage *m, gpointer d) -> gboolean {
        auto *self = static_cast<Audio *>(d);
        if (GST_MESSAGE_TYPE(m) == GST_MESSAGE_ERROR ||
            GST_MESSAGE_TYPE(m) == GST_MESSAGE_EOS) {
          QTimer::singleShot(0, self, [self] {
            if (self->graph) {
              self->stop();
              if (self->failed)
                self->failed();
            }
          });
        } else if (GST_MESSAGE_TYPE(m) == GST_MESSAGE_ELEMENT) {
          const auto *s = gst_message_get_structure(m);
          if (!s || !gst_structure_has_name(s, "level"))
            return TRUE;
          auto *peak = gst_structure_get_value(s, "peak");
          double v = -100;
          if (peak && GST_VALUE_HOLDS_LIST(peak) &&
              gst_value_list_get_size(peak))
            v = g_value_get_double(gst_value_list_get_value(peak, 0));
          else if (peak && GST_VALUE_HOLDS_ARRAY(peak) &&
                   gst_value_array_get_size(peak))
            v = g_value_get_double(gst_value_array_get_value(peak, 0));
          else if (peak &&
                   G_VALUE_TYPE(peak) == g_type_from_name("GValueArray")) {
            auto *arr = static_cast<GValueArray *>(g_value_get_boxed(peak));
            if (arr && arr->n_values)
              v = g_value_get_double(arr->values);
          }
          self->levels[QByteArray(GST_OBJECT_NAME(m->src)) == "rxlevel"
                           ? "incoming"
                           : "outgoing"] =
              qBound(0., std::pow(10., v / 20), 1.);
          if (self->meter)
            self->meter(self->levels);
        }
        return TRUE;
      },
      this);
  gst_object_unref(bus);
  if (gst_element_set_state(graph, GST_STATE_PLAYING) ==
      GST_STATE_CHANGE_FAILURE) {
    stop();
    return false;
  }
  return true;
}
bool Audio::bindStream(const char *element, const QString &target,
                       bool capture) {
  int fds[2];
  if (pipe2(fds, O_CLOEXEC) < 0)
    return false;
  int parentFd = fds[capture ? 0 : 1], childFd = fds[capture ? 1 : 0];
  auto *child = new QProcess(this);
  child->setStandardOutputFile(QProcess::nullDevice());
  child->setStandardErrorFile(QProcess::nullDevice());
  child->setChildProcessModifier([childFd, capture] {
    if (dup2(childFd, capture ? STDOUT_FILENO : STDIN_FILENO) < 0)
      _exit(126);
  });
  const QString props =
      R"({"node.dont-fallback":true,"node.dont-reconnect":true,"media.role":"Communication"})";
  child->start("pw-cat",
               {capture ? "--record" : "--playback", "--raw", "--rate", "48000",
                "--channels", "1", "--format", "s16", "--latency", "20ms",
                "--properties", props, "--target", target, "-"});
  bool ok = child->waitForStarted(250);
  ::close(childFd);
  if (!ok) {
    ::close(parentFd);
    delete child;
    return false;
  }
  auto *e = gst_bin_get_by_name(GST_BIN(graph), element);
  g_object_set(e, "fd", parentFd, nullptr);
  gst_object_unref(e);
  adapters << child;
  streamFds << parentFd;
  connect(
      child, &QProcess::finished, this,
      [this, child] {
        if (adapters.contains(child)) {
          stop();
          if (failed)
            failed();
        }
      },
      Qt::QueuedConnection);
  return true;
}
void Audio::controls(bool mute, double mic, double out) {
  if (!graph)
    return;
  for (auto item :
       {std::pair{"inputgain", mic}, std::pair{"outputgain", out}}) {
    auto *e = gst_bin_get_by_name(GST_BIN(graph), item.first);
    g_object_set(e, "volume", qBound(0., item.second, 2.), "mute",
                 qstrcmp(item.first, "inputgain") == 0 && mute, nullptr);
    gst_object_unref(e);
  }
}
void Audio::stop() {
  if (busId) {
    g_source_remove(busId);
    busId = 0;
  }
  auto workers = std::exchange(adapters, {});
  for (auto *child : workers) {
    child->disconnect(this);
    if (child->state() != QProcess::NotRunning)
      child->kill();
  }
  if (graph) {
    gst_element_set_state(graph, GST_STATE_NULL);
    gst_object_unref(graph);
    graph = nullptr;
  }
  for (auto fd : std::exchange(streamFds, {}))
    ::close(fd);
  for (auto *child : workers) {
    if (child->state() != QProcess::NotRunning)
      child->waitForFinished(200);
    child->deleteLater();
  }
  levels = {};
}
