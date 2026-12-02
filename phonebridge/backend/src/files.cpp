#include "files.hpp"
#include <QMimeDatabase>
#include <QNetworkInterface>

FileShares::FileShares(Link &l,bool test):link(l),isolated(test) {
  connect(&worker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus) {
    auto result=QJsonDocument::fromJson(worker.readAllStandardOutput()).object();
    if(code==0 && result["saved"].toInt()>0) {
      verifiedBytes=result["bytes"].toInteger();
      route={{"interface",result["interface"]},{"senderHost",result["senderHost"]},{"client",result["client"]}};
      publish("Received",QString("Saved %1 file(s) to Downloads/PhoneBridge").arg(result["saved"].toInt()));
    } else fail(result["error"].toString("Could not receive the phone-hosted transfer"));
  });
  connect(&worker,&QProcess::errorOccurred,this,[this](QProcess::ProcessError error) {
    if(error==QProcess::FailedToStart)fail("Could not start the Wi-Fi receiver");
  });
  connect(&picker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus) {
    if(code!=0)return;
    const auto selected=QString::fromUtf8(picker.readAllStandardOutput()).trimmed().split('\n',Qt::SkipEmptyParts);
    auto result=send(selected);
    if(!result["ok"].toBool())publish("Unavailable",result["reason"].toString());
  });
}
Obj FileShares::state() const { return {{"phase",phase},{"message",detail},{"bytes",verifiedBytes},{"route",route}}; }
bool FileShares::busy() const { return phase=="Sending" || phase=="Receiving"; }
void FileShares::publish(QString next,QString text) {
  phase=std::move(next);detail=std::move(text);if(changed)changed();
}
void FileShares::fail(const QString &reason) { file.close();paths.clear();id.clear();publish("Failed",reason); }
Obj FileShares::pick() {
  if(isolated || link.phone.isEmpty() || busy() || picker.state()!=QProcess::NotRunning)return outcome(false,"Phone or file picker unavailable");
  picker.start("zenity",{"--file-selection","--multiple","--separator=\n","--title=Send files with PhoneBridge"});
  return outcome(true);
}
Obj FileShares::send(const QStringList &selected) {
  if(link.phone.isEmpty() || busy() || selected.isEmpty() || selected.size()>32)return outcome(false,"Select a connected phone and 1–32 files");
  Arr rows; qint64 total=0;
  for(const QString &path:selected) {
    const QFileInfo f(path);
    if(!f.isAbsolute() || !f.isFile() || !f.isReadable() || f.fileName().size()>255 || f.size()>8LL*1024*1024*1024-total)
      return outcome(false,"Unreadable file or selection exceeds 8 GiB");
    total+=f.size();
    rows.append(Obj{{"name",f.fileName()},{"size",f.size()},{"mime",QMimeDatabase().mimeTypeForFile(f,QMimeDatabase::MatchExtension).name()}});
  }
  route={{"interface",link.interfaceName},{"senderHost",link.inviteHost()},{"client",link.peerAddress}};
  paths=selected;metadata=rows;phone=link.phone;id=uid();index=0;verifiedBytes=0;
  publish("Sending","Sending over Wi-Fi Direct");
  ask("share.begin",{{"files",rows}},[this]{next();});
  return outcome(true);
}
void FileShares::ask(const QString &type,Obj data,std::function<void()> then) {
  if(phone!=link.phone || id.isEmpty()){fail("Phone disconnected");return;}
  const auto transfer=id;data["id"]=id;
  link.ask(type,data,[this,transfer,then=std::move(then)](bool ok,QString) {
    if(id!=transfer)return;
    if(!ok){fail("Phone could not verify the transfer");return;}
    then();
  });
}
void FileShares::next() {
  if(index==paths.size()) {
    ask("share.commit",{},[this]{paths.clear();id.clear();publish("Sent","Phone confirmed the saved files");});
    return;
  }
  file.setFileName(paths[index]);offset=0;sha.reset();
  if(!file.open(QIODevice::ReadOnly) || file.size()!=metadata[index].toObject()["size"].toInteger()) {
    link.send("share.abort",{{"id",id}});fail("The selected file changed or is unreadable");return;
  }
  chunk();
}
void FileShares::chunk() {
  auto data=file.read(144*1024);
  if(data.isEmpty()) {
    if(file.error()!=QFile::NoError || offset!=metadata[index].toObject()["size"].toInteger()) {
      link.send("share.abort",{{"id",id}});fail("File changed during transfer");return;
    }
    file.close();
    ask("share.endFile",{{"index",index},{"hash",QString::fromLatin1(sha.result().toHex())}},[this]{++index;next();});
    return;
  }
  if(offset+data.size()>metadata[index].toObject()["size"].toInteger()) {
    link.send("share.abort",{{"id",id}});fail("File grew during transfer");return;
  }
  sha.addData(data);
  ask("share.chunk",{{"index",index},{"offset",offset},{"data",QString::fromLatin1(data.toBase64())}},
      [this,size=data.size()]{offset+=size;verifiedBytes+=size;chunk();});
}
bool FileShares::receive(const Obj &grant, bool useCallLink) {
  if(isolated || link.phone.isEmpty() || busy() || grant.size()>10 || bytes(grant).size()>2048)return false;
  static const QRegularExpression ssid("^DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}$"), key("^[A-Za-z0-9_-]{43}$"),psk("^[A-Za-z0-9_-]{20,63}$");
  if(QUuid(grant["id"].toString()).isNull() || !ssid.match(grant["ssid"].toString()).hasMatch() ||
     !key.match(grant["pin"].toString()).hasMatch() || !key.match(grant["token"].toString()).hasMatch() ||
     !psk.match(grant["psk"].toString()).hasMatch() || grant["port"].toInt()!=43891)return false;
  if (link.interfaceName.isEmpty() || link.peerAddress.isEmpty()) return false;
  route={};verifiedBytes=0;
  publish("Receiving", useCallLink ? "Receiving on the desktop call connection" : "Joining the sending phone’s Wi-Fi Direct group");
  auto request=grant;
  request.remove("pairedClient");
  request["interface"]=link.interfaceName;
  if (useCallLink) request["pairedClient"]=link.peerAddress;
  // The phone starts its pinned file server after acknowledgement.
  QTimer::singleShot(useCallLink ? 50 : 850,this,[this,request] {
    worker.start("/usr/bin/python3",{"-B",QCoreApplication::applicationDirPath()+"/receive_share.py"});
    worker.write(bytes(request));worker.closeWriteChannel();
  });
  return true;
}
