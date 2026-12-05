#include "transfer_queue.hpp"
#include <sys/stat.h>

namespace {
bool validSchedule(const Obj &p) {
  const auto mode=p["timing"].toString(), priority=p["priority"].toString();
  return (mode=="ready" || mode=="overnight" || (mode=="at" && p["at"].toInteger()>0)) &&
         (priority=="high" || priority=="normal" || priority=="low");
}
int rank(const Obj &p) {return p["priority"]=="high"?2:p["priority"]=="normal"?1:0;}

// Bind deferred reads to the selected file. Replacing or editing it requires a new selection.
Obj identity(const QString &path) {
  const QFileInfo info(path);
  struct stat s{};
  if(!info.isAbsolute() || !info.isReadable() || info.fileName().size()>255 ||
     ::stat(QFile::encodeName(path).constData(),&s)!=0 || !S_ISREG(s.st_mode))return {};
  return {{"path",path},{"size",static_cast<qint64>(s.st_size)},{"dev",QString::number(s.st_dev)},
          {"inode",QString::number(s.st_ino)},{"ctime",QString::number(s.st_ctim.tv_sec)+"."+QString::number(s.st_ctim.tv_nsec)}};
}
QString targetId(const Link &link) {return link.phone.isEmpty()?QString{}:b64(digest(link.phone.toUtf8()));}
}

DesktopTransferQueue::DesktopTransferQueue(Store &s,Link &l,FileShares &f,EnhancedFiles &e)
    :store(s),link(l),files(f),enhanced(e) {
  items=QJsonDocument::fromJson(store.get("scheduledTransfers").toUtf8()).array();
  bool recovered=false;
  for(qsizetype i=0;i<items.size();++i){
    auto row=items[i].toObject();
    if(row["started"].toBool()){
      row.remove("started");row["review"]="Delivery was interrupted. Check the receiver before retrying.";
      items[i]=row;recovered=true;
    }
  }
  if(recovered)save();
  connect(&timer,&QTimer::timeout,this,[this]{tick();});
  timer.start(1000);
  connect(&picker,&QProcess::finished,this,[this](int code,QProcess::ExitStatus){
    auto request=std::exchange(pickRequest,{});
    if(code==0){
      const auto paths=QString::fromUtf8(picker.readAllStandardOutput()).split('\n',Qt::SkipEmptyParts);
      auto result=add(request,paths);
      if(!result["ok"].toBool())picker.setProperty("queueError",result["reason"].toString());
      if(changed)changed();
    }
  });
}
void DesktopTransferQueue::save() {
  store.set("scheduledTransfers",QString::fromUtf8(QJsonDocument(items).toJson(QJsonDocument::Compact)));
}
Obj DesktopTransferQueue::state(Obj sharing) const {
  Arr rows;
  for(const auto &entry:items){
    auto row=entry.toObject();row.remove("files");const auto id=row["id"].toString();
    if(reasons.contains(id))row["waiting"]=reasons.value(id);
    rows.append(row);
  }
  sharing["connectedPhoneId"]=targetId(link);sharing["queue"]=rows;sharing["queueDevices"]=store.devices();sharing["queuePickerError"]=picker.property("queueError").toString();
  return sharing;
}
void DesktopTransferQueue::phoneStatus(const Obj &status) {
  conditions=status["queueConditions"].toObject();statusOwner=targetId(link);statusAt=elapsed();
}
Obj DesktopTransferQueue::add(const Obj &request,const QStringList &paths) {
  if(!validSchedule(request) || store.resolveDevice(request["phone"].toString()).isEmpty())
    return outcome(false,"Choose a saved phone, time and priority");
  if(paths.isEmpty() || paths.size()>files.maxFiles)return outcome(false,"Choose files within the configured file limit");
  Arr sources;qint64 total=0;
  for(const auto &path:paths){
    auto source=identity(path);
    if(source.isEmpty() || source["size"].toInteger()>FileShares::maximumTransferBytes-total)
      return outcome(false,"A source is unreadable or the batch exceeds 1 TiB");
    sources.append(source);total+=source["size"].toInteger();
  }
  const auto id=uid();
  items.append(Obj{{"id",id},{"phone",request["phone"]},{"priority",request["priority"]},{"timing",request["timing"]},
                   {"at",request["at"].toInteger()},{"files",sources},{"size",total},{"count",paths.size()},
                   {"title",QFileInfo(paths.first()).fileName()},{"created",now()}});
  save();if(changed)changed();
  auto result=outcome(true);result["id"]=id;return result;
}
Obj DesktopTransferQueue::command(const QString &op,const Obj &p,bool isolated) {
  if(op=="files.queue.add"){
    QStringList paths;for(auto v:p["paths"].toArray())paths<<v.toString();
    return add(p,paths);
  }
  if(op=="files.queue.pick"){
    if(isolated || picker.state()!=QProcess::NotRunning || QStandardPaths::findExecutable("zenity").isEmpty() ||
       !validSchedule(p) || store.resolveDevice(p["phone"].toString()).isEmpty())
      return outcome(false,"Choose a saved phone and an available file picker");
    picker.setProperty("queueError",QString{});pickRequest=p;
    picker.start("zenity",{"--file-selection","--multiple","--separator=\n","--title=Queue files with PhoneBridge"});
    return outcome(true);
  }
  for(qsizetype i=0;i<items.size();++i){
    auto row=items[i].toObject();const auto id=row["id"].toString();
    if(p["id"]!=id)continue;
    if(active==id){
      if(op!="files.queue.cancel")return outcome(false,"This transfer is active");
      pausing="cancel";
      auto result=enhanced.enabled()?enhanced.cancel():files.cancelSend();
      if(!result["ok"].toBool())pausing.clear();
      return result;
    }
    if(op=="files.queue.cancel")items.removeAt(i);
    else if(op=="files.queue.retry"){row.remove("review");row.remove("retryAt");items[i]=row;}
    else if(op=="files.queue.edit" && validSchedule(p)){
      for(const auto &k:{"priority","timing","at"})row[k]=p[k];
      items[i]=row;
    } else return outcome(false,"Invalid queue operation or schedule");
    reasons.remove(id);save();if(changed)changed();return outcome(true);
  }
  return outcome(false,"Queued transfer not found");
}
QString DesktopTransferQueue::hold(const Obj &row,const Obj &device,qint64 needed) const {
  if(device.isEmpty() || !device["free"].isDouble() || !device["hold"].isString())return "Waiting for phone transfer policies";
  if(!device["hold"].toString().isEmpty())return device["hold"].toString();
  if(row["timing"]=="overnight" && !device["overnight"].toBool())return "Waiting for the phone's overnight window";
  const auto threshold=device["chargeFrom"].toInteger();
  if(threshold>0 && row["size"].toInteger()>=threshold)return "Waiting for phone charging";
  if(needed>device["free"].toInteger())return "Waiting for free phone storage";
  return {};
}
void DesktopTransferQueue::transferChanged() {
  if(active.isEmpty())return;
  const auto state=enhanced.state(files.state());
  const auto phase=state["phase"].toString();
  if(state["queueId"]!=active)return;
  if(phase!="Sent" && phase!="Failed" && phase!="Stopped" && phase!="Cancelled" && phase!="Unavailable")return;
  for(qsizetype i=0;i<items.size();++i){
    auto row=items[i].toObject();
    if(row["id"]!=active)continue;
    const auto id=std::exchange(active,{});
    const auto why=std::exchange(pausing,{});
    reasons.remove(id);
    if(phase=="Sent" || why=="cancel")items.removeAt(i);
    else {
      row.remove("started");
      const auto message=state["message"].toString("Check the receiver before retrying");
      if(!why.isEmpty() || message.contains("unmetered",Qt::CaseInsensitive)){
        row["retryAt"]=now()+5000;reasons[id]=why.isEmpty()?message:why;
      }else row["review"]=message;
      items[i]=row;
    }
    save();break;
  }
}
void DesktopTransferQueue::tick() {
  if(items.isEmpty())return;
  const bool modern=enhanced.enabled();
  const auto state=enhanced.state(files.state());
  const auto connected=targetId(link);
  if(!modern && !connected.isEmpty() && elapsed()>=nextRequest){
    nextRequest=elapsed()+5000;link.send("device.status.request",{});
  }
  const auto devices=state["queueConditions"].toObject();
  const auto phase=state["phase"].toString();
  const bool busy=phase=="Sending" || phase=="Preparing" || phase=="Receiving";
  auto latest=reasons;
  qsizetype selected=-1;
  Obj selectedConditions;
  for(qsizetype i=0;i<items.size();++i){
    auto row=items[i].toObject();
    const auto id=row["id"].toString(),phone=row["phone"].toString();
    if(!row["review"].toString().isEmpty() || (!active.isEmpty() && active!=id))continue;
    const bool running=active==id;
    const auto device=modern?devices[phone].toObject():
        (connected==phone && statusOwner==phone && elapsed()-statusAt<20000?conditions:Obj{});
    QString why;
    if(store.resolveDevice(phone).isEmpty())why="The receiver is no longer paired";
    else if(row["timing"]=="at" && row["at"].toInteger()>now())why="Scheduled";
    else if(!modern && connected!=phone)why="Waiting for the selected phone";
    else why=hold(row,device,qMax<qint64>(0,row["size"].toInteger()-(running?state["transferredBytes"].toInteger():0)));
    if(running){
      // Pairing or policy telemetry can disappear during an authorized internet handoff.
      // Storage/thermal windows require fresh evidence before the transfer can continue.
      if(!why.isEmpty() && pausing.isEmpty() && state["canCancel"].toBool()){
        pausing=why;
        auto result=modern?enhanced.cancel():files.cancelSend();
        if(!result["ok"].toBool())pausing.clear();
      }
      return;
    }
    if(!why.isEmpty()){latest[id]=why;continue;}
    if(row["retryAt"].toInteger()>now() || busy)continue;
    latest.remove(id);
    if(selected<0 || rank(row)>rank(items[selected].toObject())){selected=i;selectedConditions=device;}
  }
  if(reasons!=latest){reasons=latest;if(changed)changed();}
  if(selected<0 || busy || !active.isEmpty())return;
  auto row=items[selected].toObject();
  QStringList paths;
  for(const auto &v:row["files"].toArray()){
    const auto path=v.toObject()["path"].toString();
    if(identity(path)!=v.toObject()){
      row["review"]="A selected file changed or was removed. Queue the new selection.";
      items[selected]=row;save();if(changed)changed();return;
    }
    paths<<path;
  }
  active=row["id"].toString();row["started"]=true;items[selected]=row;save();
  auto result=modern?enhanced.send(paths,row["phone"].toString(),active):files.send(paths,selectedConditions["unmetered"].toBool(true),active);
  if(!result["ok"].toBool()){
    active.clear();row.remove("started");row["retryAt"]=now()+60000;items[selected]=row;
    reasons[row["id"].toString()]=result["reason"].toString();save();
  }
  if(changed)changed();
}
