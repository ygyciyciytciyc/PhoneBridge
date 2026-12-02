#include "clipboard.hpp"
#include <QStandardPaths>

namespace {
constexpr int limit = 24 * 1024;
bool validText(const QString &text) { return !text.isEmpty() && text.toUtf8().size() <= limit; }
QString permissionKey(const QString &phone) { return "clipboardAllowed/" + QString::fromLatin1(digest(phone.toUtf8())); }
}

DesktopClipboard::DesktopClipboard(Store &s, Link &l, bool test) : store(s), link(l), isolated(test) {
    connect(&watcher,&QProcess::readyReadStandardOutput,this,[this] {
        while(watcher.canReadLine()) {
            const auto body=QJsonDocument::fromJson(watcher.readLine()).object();
            outbound(body["text"].toString());
        }
    });
    connect(&watcher,&QProcess::finished,this,[this] { if(!session.isEmpty())stop(true); });
    connect(&watcher,&QProcess::errorOccurred,this,[this](QProcess::ProcessError error) {
        if(error==QProcess::FailedToStart && !session.isEmpty())stop(true);
    });
}
bool DesktopClipboard::allowed() const {
    return !link.phone.isEmpty() && store.get(permissionKey(link.phone))=="yes";
}
Obj DesktopClipboard::state() const {
    return {{"allowed",allowed()},{"sync",allowed() && ready && !session.isEmpty() && activePhone==link.phone}};
}
Obj DesktopClipboard::allow(bool enable) {
    if(link.phone.isEmpty())return outcome(false,"Connect the saved phone first");
    store.set(permissionKey(link.phone),enable?"yes":"no");
    if(!enable)stop(true);
    if(changed)changed();
    return outcome(true);
}
void DesktopClipboard::revoke(const QString &phone) {
    store.set(permissionKey(phone),"no");
    if(activePhone==phone)stop(true);
}
void DesktopClipboard::stop(bool tellPhone) {
    const auto old=std::exchange(session,{}), phone=std::exchange(activePhone,{});
    ready=false;last.clear();
    if(watcher.state()!=QProcess::NotRunning) { watcher.kill();watcher.waitForFinished(600); }
    if(tellPhone && !old.isEmpty() && phone==link.phone)link.send("clipboard.ended",{{"session",old}});
    if(changed)changed();
}
void DesktopClipboard::reset() { stop(false); }
void DesktopClipboard::outbound(const QString &value) {
    if(!ready || session.isEmpty() || activePhone!=link.phone || !allowed() || !validText(value))return;
    const auto hash=digest(value.toUtf8());
    if(last==hash)return;
    last=hash;
    link.send("clipboard.receive",{{"session",session},{"text",value}});
}
void DesktopClipboard::receive(const QString &type,const Obj &body,Done done) {
    if(!allowed()) {done(false,"Enable clipboard for this phone in the desktop panel");return;}
    const auto id=body["session"].toString();
    if(type=="clipboard.sync") {
        if(QUuid(id).isNull() || QUuid(id).toString(QUuid::WithoutBraces)!=id) {done(false,"Invalid session");return;}
        if(!isolated && (QStandardPaths::findExecutable("wl-paste").isEmpty() || QStandardPaths::findExecutable("wl-copy").isEmpty() || qEnvironmentVariableIsEmpty("WAYLAND_DISPLAY"))) {
            done(false,"Wayland clipboard is unavailable");return;
        }
        stop(false);session=id;activePhone=link.phone;

        if(changed)changed();
        done(true,{});return;
    }
    if(type=="clipboard.ready") {
        if(id.isEmpty() || session!=id || activePhone!=link.phone || ready){done(false,"Session ended");return;}
        const QString phone=activePhone;
        auto start=[this,id,phone,done](bool ok,QString why) {
            if(!ok || id!=session || phone!=link.phone || !allowed()){done(false,why);return;}
            ready=true;
            if(!isolated)watcher.start("wl-paste",{"--no-newline","--type","text","--watch","/usr/bin/python3","-B",QCoreApplication::applicationDirPath()+"/clipboard_wayland.py"});
            if(changed)changed();
            done(true,{});
        };
        if(body.contains("initial"))receive("clipboard.put",{{"session",id},{"text",body["initial"]}},start);
        else start(true,{});
        return;
    }
    if(type=="clipboard.end") {
        if(id!=session || activePhone!=link.phone){done(false,"Session ended");return;}
        stop(false);done(true,{});return;
    }
    const auto value=body["text"].toString();
    if(type!="clipboard.put" || (!id.isEmpty() && (session!=id || activePhone!=link.phone)) || !validText(value)) {
        done(false,"Clipboard share is unavailable");return;
    }
    last=digest(value.toUtf8());
    if(isolated) {fixture=value;done(true,{});return;}
    auto proc=new QProcess(this);
    auto completed=std::make_shared<bool>(false);
    auto finish=[proc,completed,done](bool ok) {
        if(std::exchange(*completed,true))return;
        done(ok,ok?QString{}:"Could not set the Wayland clipboard");proc->deleteLater();
    };
    connect(proc,&QProcess::started,proc,[proc,value]{proc->write(value.toUtf8());proc->closeWriteChannel();});
    connect(proc,&QProcess::errorOccurred,proc,[finish](QProcess::ProcessError){finish(false);});
    connect(proc,&QProcess::finished,proc,[finish](int code,QProcess::ExitStatus exit){finish(code==0 && exit==QProcess::NormalExit);});
    QTimer::singleShot(4000,proc,[proc]{if(proc->state()!=QProcess::NotRunning)proc->kill();});
    proc->start("wl-copy",{"--type","text/plain;charset=utf-8"});
}
void DesktopClipboard::push(Done done) {
    if(!ready || session.isEmpty() || activePhone!=link.phone || !allowed()){done(false,"Start clipboard sync in Share first");return;}
    const auto id=session, phone=activePhone;
    if(isolated) {if(validText(fixture))link.ask("clipboard.receive",{{"session",id},{"text",fixture}},done);else done(false,"Empty clipboard");return;}
    auto proc=new QProcess(this);
    auto content=std::make_shared<QByteArray>();
    auto drain=[proc,content] {
        content->append(proc->readAllStandardOutput());
        if(content->size()>limit && proc->state()!=QProcess::NotRunning)proc->kill();
    };
    connect(proc,&QProcess::readyReadStandardOutput,proc,drain);
    connect(proc,&QProcess::errorOccurred,proc,[proc,done](QProcess::ProcessError e){if(e==QProcess::FailedToStart){done(false,"wl-paste unavailable");proc->deleteLater();}});
    connect(proc,&QProcess::finished,proc,[this,proc,id,phone,done,content,drain](int code,QProcess::ExitStatus exit){
        drain();proc->deleteLater();const QString text=QString::fromUtf8(*content);
        if(code || exit!=QProcess::NormalExit || id!=session || phone!=link.phone || !allowed() || !validText(text) || text.toUtf8()!=*content){done(false,"Clipboard unavailable");return;}
        link.ask("clipboard.receive",{{"session",id},{"text",text}},done);
    });
    QTimer::singleShot(3000,proc,[proc]{ if(proc->state()!=QProcess::NotRunning)proc->kill(); });
    proc->start("wl-paste",{"--no-newline","--type","text"});
}
