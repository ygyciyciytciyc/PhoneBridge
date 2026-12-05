#include "files.hpp"
#include <QMimeDatabase>
#include <QNetworkInterface>
#include <QSaveFile>
#include <QLibrary>

namespace {
QString policyFile(){return QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation)+"/phonebridge/file-network.json";}
bool validPolicy(const Obj &p){auto mobile=p["mobile"].toString();return p["enabled"].isBool() && (mobile=="ask" || mobile=="always" || mobile=="block");}
bool rtcAvailable(){QLibrary rtc("datachannel");return rtc.load() && rtc.resolve("rtcCreatePeerConnection");}
}
Obj FileShares::networkPolicy() const {
  if(isolated)return testPolicy;
  QFile f(policyFile());
  if(!f.exists())return {{"enabled",true},{"mobile","ask"}};
  if(f.open(QIODevice::ReadOnly)){auto p=QJsonDocument::fromJson(f.read(2048)).object();if(validPolicy(p))return p;}
  return {{"enabled",false},{"mobile","block"}};
}
Obj FileShares::setNetworkPolicy(const Obj &value){
  if(!validPolicy(value))return outcome(false,"Choose a valid internet and mobile-data setting");
  Obj p{{"enabled",value["enabled"]},{"mobile",value["mobile"]}};
  if(isolated)testPolicy=p;else{
    auto path=policyFile();if(!QDir().mkpath(QFileInfo(path).absolutePath()))return outcome(false,"Cannot save file settings");
    QSaveFile f(path);if(!f.open(QIODevice::WriteOnly))return outcome(false,"Cannot save file settings");
    f.setPermissions(QFileDevice::ReadOwner|QFileDevice::WriteOwner);auto data=bytes(p);
    if(f.write(data)!=data.size() || !f.commit())return outcome(false,"Cannot save file settings");
  }
  if(changed)changed();
  return outcome(true);
}

FileShares::FileShares(Link &l,bool test):link(l),isolated(test) {
  if(!isolated){
    connect(&radioProbe,&QProcess::finished,this,[this](int code,QProcess::ExitStatus){bool ok=false;auto n=radioProbe.readAllStandardOutput().trimmed().toInt(&ok);
      if(!code && ok && n>=0 && n<=3){fileBands=n;if(changed)changed();}});
    radioProbe.start("/usr/bin/python3",{"-B",QCoreApplication::applicationDirPath()+"/receive_share.py","--bands"});
  }
  meter.setInterval(500);
  connect(&meter, &QTimer::timeout, this, &FileShares::sampleProgress);
  connect(&worker, &QProcess::readyReadStandardError, this, [this] {
    worker.setReadChannel(QProcess::StandardError);
    while (worker.canReadLine()) {
      const auto line = worker.readLine();
      if (!busy() || line.size()>200)continue;
      if(line.startsWith("PB_ROUTE ")){
        const auto m=QJsonDocument::fromJson(line.mid(9)).object()["method"].toString();
        if(m=="Preparing internet P2P" || m=="Internet P2P · metered" || m=="Internet P2P · unmetered"){method=m;detail=m;if(changed)changed();}
        continue;
      }
      if (!line.startsWith("PB_PROGRESS "))continue;
      const auto row = QJsonDocument::fromJson(line.mid(12)).object();
      const auto done = row.value("bytes").toInteger(-1), total = row.value("total").toInteger(-1);
      const int count = row.value("count").toInt();
      if (count < 1 || count > maximumFileLimit || done < transferBytes+reused || done > total || total > maximumTransferBytes ||
          (totalBytes >= 0 && (total != totalBytes || count != fileCount))) continue;
      const bool first = totalBytes < 0;
      if(first)reused=done;
      totalBytes = total; transferBytes = done-reused; fileCount = count;
      if (first && changed) changed();
    }
  });
  connect(&worker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus) {
    auto result=QJsonDocument::fromJson(worker.readAllStandardOutput()).object();
    const bool sending=std::exchange(workerSending,false);if(std::exchange(workerCancelled,false))return;
    if(code==0 && result["saved"].toInt()>0) {
      totalBytes=verifiedBytes=result["bytes"].toInteger();reused=result["reused"].toInteger(0);transferBytes=verifiedBytes-reused; fileCount=result["saved"].toInt();
      route={{"interface",result["interface"]},{"senderHost",result["senderHost"]},{"client",result["client"]}};
      method=result["method"].toString(method);paths.clear();id.clear();
      publish(sending?"Sent":"Received",sending?"Phone confirmed the saved files":QString("Verified %1 file(s) in your receiving folders").arg(result["saved"].toInt()));
    } else fail(result["error"].toString("File transfer interrupted. Retry to resume."));
  });
  connect(&worker,&QProcess::errorOccurred,this,[this](QProcess::ProcessError error) {
    if(error==QProcess::FailedToStart)fail("Could not start the Wi-Fi receiver");
  });
  connect(&picker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus) {
    const auto chosenPhone = std::exchange(pickerPhone, {});
    if(code!=0)return;
    if (chosenPhone.isEmpty() || link.phone != chosenPhone || busy()) {
      if (!busy()) publish("Unavailable","The connected phone changed. Choose the files again.");
      return;
    }
    const auto selected=QString::fromUtf8(picker.readAllStandardOutput()).trimmed().split('\n',Qt::SkipEmptyParts);
    auto result=send(selected);
    if(!result["ok"].toBool())publish("Unavailable",result["reason"].toString());
  });
}
void FileShares::startProgress(qint64 total, int count) {
  totalBytes=total; fileCount=count; reused=0; transferBytes=verifiedBytes=sampleAt=sampleBytes=speed=0;
  committing=false; method="Wi-Fi Direct";clock.start(); meter.start();
}
void FileShares::sampleProgress() {
  const auto t=clock.elapsed(), delta=t-sampleAt;
  if (!busy() || delta<=0) return;
  const auto bps=(transferBytes-sampleBytes)*8000/delta;
  const bool update=transferBytes!=sampleBytes || speed!=bps;
  sampleAt=t; sampleBytes=transferBytes; speed=bps;
  if (update && changed) changed();
}
Obj FileShares::state() const {
  return {{"queueId",queueId},{"phase",phase},{"message",detail},{"bytes",verifiedBytes},{"route",route},{"method",method},{"network",networkPolicy()},{"maxFiles",maxFiles},{"maxFileLimit",maximumFileLimit},{"maxTransferBytes",maximumTransferBytes},
          {"transferredBytes",transferBytes+reused},{"totalBytes",totalBytes},{"bitsPerSecond",speed},{"fileCount",fileCount},{"canCancel",phase=="Sending" && !committing}};
}
Obj FileShares::openFolder() {
  if (isolated) return outcome(false,"Opening folders is disabled in the test session");
  auto root = QStandardPaths::writableLocation(QStandardPaths::DownloadLocation);
  if (!QDir::isAbsolutePath(root) || QDir(root)==QDir::home()) root=QDir::home().filePath("Downloads");
  const auto path = root;
  if (!QDir().mkpath(path) || !QProcess::startDetached("xdg-open",{path}))
    return outcome(false,"Could not open the received files folder");
  return outcome(true);
}
Obj FileShares::cancelSend() {
  if (phase!="Sending" || id.isEmpty() || committing) return outcome(false,"This transfer can no longer be cancelled");
  const auto transfer=std::exchange(id,{});
  if (phone==link.phone) link.send("share.abort",{{"id",transfer}});
  if(workerSending && worker.state()!=QProcess::NotRunning){workerCancelled=true;worker.terminate();}
  file.close(); paths.clear(); publish("Cancelled","Outgoing transfer cancelled");
  return outcome(true);
}
bool FileShares::busy() const { return phase=="Sending" || phase=="Receiving"; }
bool FileShares::canChangeEngine() const { return !busy() && picker.state()==QProcess::NotRunning; }
void FileShares::publish(QString next,QString text) {
  phase=std::move(next);detail=std::move(text);
  if (!busy()) { meter.stop(); speed=0; }
  if(changed)changed();
}
void FileShares::fail(const QString &reason) { file.close();paths.clear();id.clear();publish("Failed",reason); }
Obj FileShares::pick() {
  if(isolated || link.phone.isEmpty() || busy() || picker.state()!=QProcess::NotRunning)return outcome(false,"Phone or file picker unavailable");
  if (QStandardPaths::findExecutable("zenity").isEmpty()) return outcome(false,"Install zenity to use the file picker");
  pickerPhone=link.phone;
  picker.start("zenity",{"--file-selection","--multiple","--separator=\n","--title=Send files with PhoneBridge"});
  return outcome(true);
}
Obj FileShares::send(const QStringList &selected,bool unmetered,const QString &queued) {
  if(link.phone.isEmpty() || busy() || worker.state()!=QProcess::NotRunning || selected.isEmpty())return outcome(false,"Choose files and an available connected phone");
  if(selected.size()>maxFiles)return outcome(false,QString("You selected %1 files. This PC allows %2 per transfer. Change Files per transfer in Sharing.").arg(selected.size()).arg(maxFiles));
  if(selected.size()>peerMaxFiles)return outcome(false,QString("The phone allows %1 files per transfer. Update it or raise Files per transfer in its Sharing settings.").arg(peerMaxFiles));
  Arr rows; qint64 total=0;
  for(const QString &path:selected) {
    const QFileInfo f(path);
    if(!f.isAbsolute() || !f.isFile() || !f.isReadable() || f.fileName().size()>255 || f.size()>maximumTransferBytes-total)
      return outcome(false,"Unreadable file or selection exceeds 1 TiB");
    total+=f.size();
    rows.append(Obj{{"name",f.fileName()},{"size",f.size()},{"mime",QMimeDatabase().mimeTypeForFile(f,QMimeDatabase::MatchExtension).name()}});
  }
  route={{"interface",link.interfaceName},{"senderHost",link.inviteHost()},{"client",link.peerAddress}};
  queueId=queued;queuedUnmetered=unmetered;paths=selected;metadata=rows;phone=link.phone;id=uid();index=0;startProgress(total,int(rows.size()));
  cursors={};publish("Sending","Checking file contents");prepareFile(id);
  return outcome(true);
}
// Hash in bounded turns so call controls and cancellation stay available during large selections.
void FileShares::prepareFile(const QString &transfer) {
  if(id!=transfer || id.isEmpty())return;
  if(phone!=link.phone){fail("Phone disconnected");return;}
  if(index==paths.size()){
    index=0;
    link.ask("share.begin",{{"files",metadata},{"id",id},{"version",2},{"queuedUnmetered",queuedUnmetered},{"webStream",!isolated && networkPolicy()["enabled"].toBool() && rtcAvailable()}},[this,transfer](bool ok,QString reason){
      if(id!=transfer)return;
      if(!ok){auto n=reason.startsWith("limit/")?reason.mid(6).toInt():0;
        fail(n>=1 && n<=maximumFileLimit?QString("The phone allows %1 files per transfer. Raise its file limit or select fewer files.").arg(n):"Phone declined the transfer");return;}
      if(reason.startsWith("upload3/")){
        auto grant=QJsonDocument::fromJson(reason.mid(8).toUtf8()).object();
        if(isolated || reason.size()>2056 || grant["id"].toString()!=id || grant["version"].toInt()!=3 || !validGrant(grant)
           || phone!=link.phone || link.interfaceName.isEmpty() || link.peerAddress.isEmpty()){fail("Invalid phone file invitation");return;}
        grant["interface"]=link.interfaceName;grant["pairedClient"]=link.peerAddress;grant["localUpload"]=QJsonArray::fromStringList(paths);grant["localFiles"]=metadata;
        publish("Sending","Sending over Wi-Fi Direct");startWorker(grant,true);return;
      }
      if(reason.startsWith("resume2/")){
        auto doc=QJsonDocument::fromJson(reason.mid(8).toUtf8());
        const auto plan=doc.array();bool valid=doc.isArray() && plan.size()==metadata.size();
        for(qsizetype i=0;valid && i<plan.size();i++){
          const auto c=plan[i].toObject();const auto n=c["offset"].toInteger(-1),size=metadata[i].toObject()["size"].toInteger();
          valid = n>=0 && n<=size && c["skip"].isBool() && (!c["skip"].toBool() || n==size);
        }
        if(!valid){link.send("share.abort",{{"id",id}});fail("Invalid resume request");return;}
        cursors=plan;
      }
      publish("Sending","Sending over Wi-Fi Direct");next();
    });return;
  }
  if(!file.isOpen()){
    file.setFileName(paths[index]);sha.reset();
    if(!file.open(QIODevice::ReadOnly)){fail("Cannot read the selected file");return;}
  }
  const auto data=file.read(4*1024*1024);
  if(data.isEmpty()){
    if(file.error()!=QFile::NoError || file.pos()!=metadata[index].toObject()["size"].toInteger()){fail("The selected file changed");return;}
    auto row=metadata[index].toObject();row["hash"]=QString::fromLatin1(sha.result().toHex());metadata[index]=row;file.close();++index;
  }else sha.addData(data);
  QTimer::singleShot(0,this,[this,transfer]{prepareFile(transfer);});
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
    committing=true; if(changed)changed();
    ask("share.commit",{},[this]{paths.clear();id.clear();publish("Sent","Phone confirmed the saved files");});
    return;
  }
  file.setFileName(paths[index]);offset=0;sha.reset();
  if(!file.open(QIODevice::ReadOnly) || file.size()!=metadata[index].toObject()["size"].toInteger()) {
    link.send("share.abort",{{"id",id}});fail("The selected file changed or is unreadable");return;
  }
  const auto n=cursors.isEmpty()?0:cursors[index].toObject()["offset"].toInteger();
  if(n && !file.seek(n)){link.send("share.abort",{{"id",id}});fail("Cannot resume the selected file");return;}
  offset=n;verifiedBytes+=n;reused+=n;
  chunk();
}
void FileShares::chunk() {
  auto data=file.read(144*1024);
  if(data.isEmpty()) {
    if(file.error()!=QFile::NoError || offset!=metadata[index].toObject()["size"].toInteger()) {
      link.send("share.abort",{{"id",id}});fail("File changed during transfer");return;
    }
    file.close();
    ask("share.endFile",{{"index",index},{"hash",metadata[index].toObject()["hash"]}},[this]{++index;next();});
    return;
  }
  if(offset+data.size()>metadata[index].toObject()["size"].toInteger()) {
    link.send("share.abort",{{"id",id}});fail("File grew during transfer");return;
  }
  ask("share.chunk",{{"index",index},{"offset",offset},{"data",QString::fromLatin1(data.toBase64())}},
      [this,size=data.size()]{offset+=size;verifiedBytes+=size;transferBytes=verifiedBytes-reused;chunk();});
}
void FileShares::startWorker(const Obj &request,bool sending){
  workerSending=sending;workerCancelled=false;
  worker.start("/usr/bin/python3",{"-B",QCoreApplication::applicationDirPath()+"/receive_share.py"});
  auto local=request;local["localMaxFiles"]=maxFiles;local["localUnmetered"]=sending && queuedUnmetered;
  worker.write(bytes(local));worker.closeWriteChannel();
}
bool FileShares::validGrant(const Obj &grant){
  if(grant.size()>10 || bytes(grant).size()>2048)return false;
  static const QStringList permitted{"id","version","ssid","psk","token","pin","port","bands","frequency"};
  for(auto it=grant.begin();it!=grant.end();++it)if(!permitted.contains(it.key()))return false;
  static const QRegularExpression ssid("^DIRECT-[A-Za-z0-9]{2}-PB[A-F0-9]{8}$"), key("^[A-Za-z0-9_-]{43}$"),psk("^[A-Za-z0-9_-]{20,63}$");
  if(QUuid(grant["id"].toString()).isNull() || !ssid.match(grant["ssid"].toString()).hasMatch() ||
     !key.match(grant["pin"].toString()).hasMatch() || !key.match(grant["token"].toString()).hasMatch() ||
     !psk.match(grant["psk"].toString()).hasMatch() || grant["port"].toInt()!=43891)return false;
  return true;
}
bool FileShares::receive(const Obj &grant, bool useCallLink) {
  if(isolated || link.phone.isEmpty() || busy() || worker.state()!=QProcess::NotRunning || !validGrant(grant))return false;
  if (link.interfaceName.isEmpty() || link.peerAddress.isEmpty()) return false;
  queueId.clear();route={};startProgress(-1,0);
  publish("Receiving", useCallLink ? "Receiving on the desktop call connection" : "Joining the sending phone’s Wi-Fi Direct group");
  auto request=grant;
  request.remove("pairedClient");
  request["interface"]=link.interfaceName;
  if (useCallLink) request["pairedClient"]=link.peerAddress;
  // The phone starts its pinned file server after acknowledgement.
  QTimer::singleShot(useCallLink ? 50 : 850,this,[this,request] {
    startWorker(request,false);
  });
  return true;
}
