#pragma once
#include "link.hpp"

class DesktopClipboard : public QObject {
public:
    DesktopClipboard(Store &store, Link &link, bool isolated);
    Obj state() const;
    Obj allow(bool enabled);
    void reset();
    void revoke(const QString &phone);
    void receive(const QString &type, const Obj &body, Done done);
    void push(Done done);
    std::function<void()> changed;
private:
    Store &store;
    Link &link;
    bool isolated;
    bool ready=false;
    QString session, activePhone;
    QByteArray last;
    QString fixture;
    QProcess watcher;
    bool allowed() const;
    void stop(bool tellPhone);
    void outbound(const QString &value);
};
