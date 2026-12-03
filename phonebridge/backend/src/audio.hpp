#pragma once
#include "common.hpp"
#include <gst/gst.h>
#include <pipewire/extensions/metadata.h>
#include <pipewire/pipewire.h>
#include <pulse/glib-mainloop.h>
#include <pulse/pulseaudio.h>
struct Endpoint {
  QString name, label, kind, address, profile;
  bool headset = false, physical = false;
  quint32 priority = 0;
  bool available = true;
};
struct Route {
  QString mic, out, rx, tx;
  bool operator==(const Route &) const = default;
  bool conversation() const {
    return !mic.isEmpty() && !out.isEmpty() && !rx.isEmpty() && !tx.isEmpty();
  }
  bool voicemail() const { return !rx.isEmpty() && !tx.isEmpty(); }
};
Route selectRoute(const QList<Endpoint> &, const QString &phone,
                  const QString &defaultMic, const QString &defaultOut,
                  const QString &prefMic, const QString &prefOut);
class Audio : public QObject {
public:
  explicit Audio(bool useHardware);
  ~Audio() override;
  void select(QString phone, QString input, QString output);
  // A dedicated PipeWire client exists only while this handset has a desktop call.
  void setCallOwner(QString address);
  Route routes() const;
  Arr devices() const;
  bool start(bool muted, double micGain, double outputGain, bool ns, bool aec);
  void controls(bool muted, double micGain, double outputGain);
  void stop();
  bool running() const { return graph != nullptr; }
  std::function<void()> changed;
  std::function<void()> failed;
  std::function<void(Obj)> meter;

private:
  pw_main_loop *loop = nullptr;
  pw_context *ctx = nullptr;
  pw_core *core = nullptr;
  pw_registry *registry = nullptr;
  pw_metadata *metadata = nullptr;
  pw_core *callOwnerClient = nullptr;
  QString callOwner;
  void publishCallOwner();
  void releaseCallOwner();
  spa_hook regHook{}, coreHook{}, metaHook{};
  QSocketNotifier *notifier = nullptr;
  QTimer refresh, retry;
  uint32_t metaId = 0;
  QMap<uint32_t, Endpoint> nodes;
  QString phone, preferredMic, preferredOutput, defaultMic, defaultOutput;
  QList<QProcess *> adapters;
  QList<int> streamFds;
  bool bindStream(const char *element, const QString &target, bool capture);
  GstElement *graph = nullptr;
  guint busId = 0;
  Obj levels;
  pa_glib_mainloop *pulseLoop = nullptr;
  pa_context *pulse = nullptr;
  QSet<QString> unavailable;
  QHash<QString, QString> profiles;
  QTimer pulseRetry;
  void connectPorts();
  void scanPorts();
  void port(QString, QString, bool);
  QList<Endpoint> inventory() const;
  void open();
  void close();
  void schedule();
  void added(uint32_t, const char *, const spa_dict *);
  void removed(uint32_t);
  void metadataChanged(uint32_t, const char *, const char *);
};
