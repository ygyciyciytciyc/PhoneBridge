#include "enhanced.hpp"
#include <QNetworkInterface>

namespace {
QString helper(const QString &file) {
  return QCoreApplication::applicationDirPath()+"/"+file;
}
}

EnhancedFiles::EnhancedFiles(Store &storage, bool test):store(storage),isolated(test) {
  connect(&server,&QProcess::readyReadStandardOutput,this,[this] {
    while (server.canReadLine()) {
      auto next=QJsonDocument::fromJson(server.readLine()).object();
      if (next.contains("phase")) {status=next;if(changed)changed();}
    }
  });
  connect(&server,&QProcess::started,this,[this]{updateLimit(limit);});
  auto stopped=[this] {
    status={{"queueId",status["queueId"].toString()},{"phase","Failed"},{"message","Enhanced listener stopped. Select Enhanced again to restart it."}};
    if(changed) changed();
  };
  connect(&server,&QProcess::finished,this,stopped);
  connect(&server,&QProcess::errorOccurred,this,[stopped](QProcess::ProcessError e){if(e==QProcess::FailedToStart)stopped();});
  connect(&picker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus) {
    auto phone=std::exchange(picking,{});
    if(code || !enabled()) return;
    auto paths=QString::fromUtf8(picker.readAllStandardOutput()).split('\n',Qt::SkipEmptyParts);
    auto result=send(paths,phone);
    if(!result["ok"].toBool() && !busy()) {
      status["message"]=result["reason"]; if(changed)changed();
    }
  });
  connect(&accessory,&QProcess::readyReadStandardOutput,this,[this]{
    while(accessory.canReadLine())usbStatus=QString::fromUtf8(accessory.readLine()).trimmed().left(160);
    if(changed)changed();
  });
  connect(&accessory,&QProcess::finished,this,[this](int code,QProcess::ExitStatus){
    if(!code)usbStatus="USB cable disconnected";
    if(changed)changed();
  });
  if(enabled())launch();
}
bool EnhancedFiles::enabled() const { return store.get("fileEngine")=="enhanced"; }
bool EnhancedFiles::busy() const {
  auto phase=status["phase"].toString();
  return phase=="Sending" || phase=="Receiving" || phase=="Preparing";
}
Obj EnhancedFiles::state(Obj classic) const {
  classic["engine"]=enabled()?"enhanced":"classic";
  if(!enabled())return classic;
  for(auto it=status.begin();it!=status.end();++it)classic[it.key()]=it.value();
  QStringList addresses;
  for(const auto &iface:QNetworkInterface::allInterfaces()) {
    const auto flags=iface.flags();
    if(!flags.testFlag(QNetworkInterface::IsRunning) || flags.testFlag(QNetworkInterface::IsLoopBack))continue;
    for(const auto &entry:iface.addressEntries()){
      if(entry.ip().protocol()==QAbstractSocket::IPv4Protocol)
        addresses<<entry.ip().toString()+" ("+iface.name()+")";
    }
  }
  classic["addresses"]=QJsonArray::fromStringList(addresses);
  classic["usbStatus"]=usbStatus;
  classic["method"]="Enhanced";
  return classic;
}
void EnhancedFiles::launch(){
  status={{"phase","Idle"},{"message","Starting Enhanced file sharing"}};
  auto downloads=QStandardPaths::writableLocation(QStandardPaths::DownloadLocation);
  QStringList args={"-B",helper("enhanced_files.py"),store.home,downloads};
  if(isolated)args<<"--isolated";
  server.start("/usr/bin/python3",args);
}
Obj EnhancedFiles::select(bool on) {
  if(busy() || !picking.isEmpty())return outcome(false,"Finish or cancel the current transfer first");
  store.set("fileEngine",on?"enhanced":"classic");
  if(on && server.state()==QProcess::NotRunning)launch();
  if(!on) {
    if(accessory.state()!=QProcess::NotRunning)accessory.terminate();
    if(server.state()!=QProcess::NotRunning){server.closeWriteChannel();if(!server.waitForFinished(1500)){server.kill();server.waitForFinished(500);}}
    usbStatus.clear();status={};
  }
  if(changed)changed();
  return outcome(true);
}
void EnhancedFiles::updateLimit(int n){limit=n;if(server.state()==QProcess::Running)command({{"op","limit"},{"maxFiles",n}});}
Obj EnhancedFiles::command(const Obj &req){
  if(!enabled() || server.state()!=QProcess::Running)return outcome(false,"Enhanced file sharing is offline");
  auto line=bytes(req)+'\n';
  return outcome(server.write(line)==line.size());
}
QString EnhancedFiles::receiver(const QString &phone) const {
  const auto phones=status["phones"].toArray();
  if(phone.isEmpty() && phones.size()==1)return phones.first().toObject()["id"].toString();
  for(const auto &row:phones)if(row.toObject()["id"]==phone)return phone;
  return {};
}
Obj EnhancedFiles::send(const QStringList &paths,const QString &phone,const QString &queueId) {
  auto target=receiver(phone);
  if(busy() || target.isEmpty())return outcome(false,"Choose an available receiving phone");
  if(paths.isEmpty() || paths.size()>limit)return outcome(false,"Selection exceeds your file limit or is empty");
  auto result=command({{"op","send"},{"queueId",queueId},{"target",target},{"paths",QJsonArray::fromStringList(paths)}});
  if(result["ok"].toBool()){status["queueId"]=queueId;status["phase"]="Preparing";status["message"]="Checking selected files";if(changed)changed();}
  return result;
}
Obj EnhancedFiles::pick(const QString &phone) {
  auto target=receiver(phone);
  if(isolated || busy() || target.isEmpty() || picker.state()!=QProcess::NotRunning)return outcome(false,"Choose an available receiving phone");
  if(QStandardPaths::findExecutable("zenity").isEmpty())return outcome(false,"Install zenity to choose files");
  picking=target;picker.start("zenity",{"--file-selection","--multiple","--separator=\n","--title=Send files with PhoneBridge"});return outcome(true);
}
Obj EnhancedFiles::cancel(){return command({{"op","cancel"}});}
void EnhancedFiles::shutdown() {
  changed={};
  for(auto *child:{&picker,&accessory,&server}){
    disconnect(child,nullptr,this,nullptr);
    if(child->state()==QProcess::NotRunning)continue;
    if(child==&server)child->closeWriteChannel();else child->terminate();
    if(!child->waitForFinished(1500)){child->kill();child->waitForFinished(500);}
  }
}
Obj EnhancedFiles::usb(){
  if(isolated || !enabled() || server.state()!=QProcess::Running || accessory.state()!=QProcess::NotRunning)
    return outcome(false,"USB accessory connection unavailable");
  usbStatus="Connecting the USB cable…";
  accessory.start("/usr/bin/python3",{"-B",helper("file_accessory.py")});
  if(changed)changed();
  return outcome(true);
}
