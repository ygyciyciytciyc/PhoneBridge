#pragma once
#include "common.hpp"
#include <sqlite3.h>
class Store {
public:
  explicit Store(const QString &path);
  ~Store();
  Store(const Store &) = delete;
  const QString home;
  QString get(const QString &key) const;
  void set(const QString &key, const QString &v);
  QString invitation();
  QString prove(const Obj &proof, const QString &challenge);
  QString pin;
  QString binding(const QString &pub) const;
  void bind(const QString &pub, const QString &bt);
  void rememberProfile(const QString &pub,const QString &profile);
  QString discoveryKey(const QString &pub);
  Obj discoveryPeers() const;
  void label(const QString &pub, const QString &name);
  void revoke(const QString &pub);
  Arr devices(bool includePublicKey=false) const;
  QString resolveDevice(const QString &id) const;
  Obj commandResult(const QString &id) const;
  void rememberCommand(const QString &id, const Obj &result);
  void reset(const QString &pub);
  void pruneClipboard();
  QString rememberClip(const Obj &content,int minutes);
  Arr clipRows(const QString &search={});
  Obj clipEntry(const QString &id);
  bool editClip(const QString &id,const Obj &changes);
  bool sync(const QString &pub, const QString &kind, const Obj &p);
  Arr rows(const QString &pub, const QString &kind) const;
  void observeEnded(const QString &pub, const Obj &call);
  bool hasBlob(const QString &pub, const QString &hash) const;
  void acceptBlob(const QString &pub, const Obj &offer, const QByteArray &data);
  void draftMail(const QString &pub, const Obj &row);
  void clearDraft(const QString &pub, const QString &id);
  void addMail(const QString &pub, const Obj &row);
  Arr mailbox(const QString &pub) const;
  Obj mail(const QString &pub, const QString &id) const;
  int unreadMail(const QString &pub) const;
  bool markMail(const QString &pub, const QString &id, bool read);
  bool exportMail(const QString &pub, const QString &id,
                  const QString &destination) const;
  int pruneMail(const QString &pub, int days, qint64 limitBytes);
  bool hideHistory(const QString &pub, const QString &id);
  bool removeMail(const QString &pub, const QString &id);

private:
  qint64 assetBytes = 0;
  void recoverMail();
  sqlite3 *db = nullptr;
  using Rows = QList<QStringList>;
  Rows query(const char *sql, const QStringList &args = {}) const;
  struct Stage {
    QString tx;
    bool full;
    QMap<QString, Obj> rows;
    QSet<QString> deleted;
    qsizetype size = 0;
  };
  QMap<QString, QMap<QString, Stage>> stages;
  QByteArray tokenHash;
  qint64 tokenExpiry = 0;
};
