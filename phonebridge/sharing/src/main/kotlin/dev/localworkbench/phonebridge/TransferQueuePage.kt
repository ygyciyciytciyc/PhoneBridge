package dev.localworkbench.phonebridge

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.localworkbench.sharing.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private fun clockLabel(minutes:Int)=String.format(Locale.ROOT,"%02d:%02d",minutes/60,minutes%60)
private fun dateLabel(at:Long)=Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
private fun pickDate(a:ShareExperienceActivity,at:Long,save:(Long)->Unit) {
    val time=Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
    DatePickerDialog(a,{_,year,month,day->
        TimePickerDialog(a,{_,hour,minute->
            save(ZonedDateTime.of(year,month+1,day,hour,minute,0,0,ZoneId.systemDefault()).toInstant().toEpochMilli())
        },time.hour,time.minute,android.text.format.DateFormat.is24HourFormat(a)).show()
    },time.year,time.monthValue-1,time.dayOfMonth).apply{datePicker.minDate=System.currentTimeMillis()-60_000}.show()
}

@Composable private fun Choice(label:String,value:String,options:List<String>,choose:(Int)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick={expanded=true},enabled=options.isNotEmpty()){Text("$label · $value")}
        DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
            options.forEachIndexed{index,option->DropdownMenuItem(text={Text(option)},onClick={expanded=false;choose(index)})}
        }
    }
}

@Composable internal fun TransferQueuePage(a:ShareExperienceActivity,p:Prefs,policies:()->Unit){
    val app=a.app;val queue=app.transferQueue
    val rows by queue.rows.collectAsState()
    val reasons by queue.reasons.collectAsState()
    val active by queue.active.collectAsState()
    val staging by queue.staging.collectAsState()
    val ui by app.sharing.ui.collectAsState()
    val inbox by app.enhanced.inbox.collectAsState()
    val targets=buildList {
        p.peers.forEach{add(QueueTarget(QueueDestination.DESKTOP,it.id,it.name,it.id,it.pin))}
        p.shareContacts.forEach{add(QueueTarget(QueueDestination.PHONE,it.key,it.name))}
        val pc=p.filePeer
        if(p.enhancedFiles && pc!=null)inbox?.phones?.forEach{add(QueueTarget(QueueDestination.RELAY,it.id,it.name,pc.id,pc.pin))}
    }
    var choice by rememberSaveable { mutableStateOf("") }
    val target=targets.find{wire.encodeToString(it)==choice} ?: targets.firstOrNull().takeIf{choice.isEmpty()}
    var priority by rememberSaveable {mutableStateOf(QueuePriority.NORMAL)}
    var timing by rememberSaveable {mutableStateOf(QueueTiming.READY)}
    var at by rememberSaveable {mutableLongStateOf(System.currentTimeMillis()+3_600_000)}
    var pending by rememberSaveable {mutableStateOf("")}
    var edit by rememberSaveable {mutableStateOf("")}
    fun add(to:QueueTarget,uris:List<android.net.Uri>,selected:List<ShareSource>) {
        app.scope.launch{
            runCatching{queue.enqueue(to,priority,timing,at,uris,selected)}.onSuccess{
                if(selected.isNotEmpty() && app.sharing.selectedForQueue()==selected)app.sharing.clear()
                android.widget.Toast.makeText(app,"Transfer queued",android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure{app.notice.value=it.message ?: "Could not queue the files"}
        }
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){uris->
        val to=runCatching{wire.decodeFromString<QueueTarget>(pending)}.getOrNull()
        pending=""
        if(uris.isNotEmpty() && to!=null)add(to,uris,emptyList())
    }
    val editing=rows.find{it.id==edit}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
        OutlinedButton(onClick=policies){Text("Transfer policies")}
        Text(if(editing==null)"Schedule files" else "Edit queued transfer",style=MaterialTheme.typography.titleMedium)
        if(editing==null){
            Choice("Receiver",target?.name ?: "Choose a saved device",targets.map{it.name+if(it.kind==QueueDestination.RELAY)" via desktop" else ""}){choice=wire.encodeToString(targets[it])}
            if(targets.isEmpty())Text("Pair a desktop or save a phone to schedule a transfer.",color=ShareMuted)
        } else Text(editing.title+" → "+editing.target.name)
        Choice("Send",timing.label,QueueTiming.entries.map{it.label}){timing=QueueTiming.entries[it]}
        if(timing==QueueTiming.AT)OutlinedButton(onClick={pickDate(a,at){at=it}}){Text(dateLabel(at))}
        if(timing==QueueTiming.OVERNIGHT)Text(clockLabel(p.transferPolicy.overnightStart)+" – "+clockLabel(p.transferPolicy.overnightEnd)+" local time",color=ShareMuted)
        Choice("Priority",priority.label,QueuePriority.entries.map{it.label}){priority=QueuePriority.entries[it]}
        val validTime=timing!=QueueTiming.AT || at>System.currentTimeMillis()
        if(!validTime)Text("Choose a future time.",color=MaterialTheme.colorScheme.error)
        if(editing!=null){
            Row{TextButton(onClick={queue.edit(edit,priority,timing,at);edit=""},enabled=validTime){Text("Save changes")}
                TextButton(onClick={edit=""}){Text("Cancel edit")}}
        } else {
            ShareButton("Choose files to queue",R.drawable.share_folder,enabled=target!=null && validTime && staging==0){
                target?.let{pending=wire.encodeToString(it);picker.launch(arrayOf("*/*"))}
            }
            if(ui.files.isNotEmpty() && !app.sharing.hasQueuedSelection)ShareButton("Queue selected files",R.drawable.share_send,false,enabled=target!=null && validTime && staging==0 && app.sharing.readyToSend()){
                target?.let{add(it,emptyList(),app.sharing.selectedForQueue())}
            }
        }
        if(staging>0)Text("Saving files for delivery…",color=ShareMuted)
        HorizontalDivider()
        Text("Queued transfers · "+rows.size,style=MaterialTheme.typography.titleMedium)
        if(rows.isEmpty())Text("Scheduled and waiting transfers will appear here.",color=ShareMuted)
        rows.forEach{row->key(row.id){Panel{
            Column(Modifier.padding(12.dp)){
                Text(row.title,fontWeight=FontWeight.SemiBold)
                Text(row.target.name+" · "+row.priority.label+" · "+when(row.timing){
                    QueueTiming.AT->dateLabel(row.at);else->row.timing.label
                },color=ShareMuted)
                val state=when {
                    row.id==active->"Sending"
                    row.review.isNotEmpty()->row.review
                    reasons[row.id]!=null->reasons[row.id].orEmpty()
                    row.retryAt>System.currentTimeMillis()->"Waiting to retry"
                    row.timing==QueueTiming.OVERNIGHT->"Waiting for the overnight window"
                    else->"Queued"
                }
                Text(state)
                Row{
                    if(row.id!=active){
                        TextButton(onClick={edit=row.id;priority=row.priority;timing=row.timing;at=row.at.takeIf{it>0} ?: System.currentTimeMillis()+3_600_000}){Text("Edit")}
                        if(row.review.isNotEmpty() || row.retryAt>0)TextButton(onClick={queue.retry(row.id)}){Text("Retry")}
                    }
                    TextButton(onClick={queue.remove(row.id);if(edit==row.id)edit=""}){Text("Cancel")}
                }
            }
        }}}
    }
}

@Composable internal fun TransferPoliciesPage(a:ShareExperienceActivity,p:Prefs,done:()->Unit){
    val policy=p.transferPolicy
    var battery by rememberSaveable {mutableStateOf(policy.minBattery.toString())}
    var charge by rememberSaveable {mutableStateOf(policy.chargeFromMiB.toString())}
    var space by rememberSaveable {mutableStateOf(policy.reserveMiB.toString())}
    var start by rememberSaveable {mutableIntStateOf(policy.overnightStart)}
    var end by rememberSaveable {mutableIntStateOf(policy.overnightEnd)}
    var regular by rememberSaveable {mutableStateOf(policy.queueSavedSends)}
    var hot by rememberSaveable {mutableStateOf(policy.pauseHot)}
    var wired by rememberSaveable {mutableStateOf(policy.preferWired)}
    var unmetered by rememberSaveable {mutableStateOf(policy.unmetered)}
    val next=TransferPolicy(battery.toIntOrNull() ?: -1,charge.toLongOrNull() ?: -1,space.toLongOrNull() ?: -1,hot,unmetered,wired,start,end,regular)
    val scope=rememberCoroutineScope()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)){
        Text("These conditions apply to queued sends. The storage reserve also applies to incoming files.",color=ShareMuted)
        @Composable fun number(title:String,value:String,change:(String)->Unit) {
            OutlinedTextField(value=value,onValueChange=change,label={Text(title)},singleLine=true,modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
        }
        number("Minimum battery (%)",battery){battery=it}
        number("Require charging from (MiB)",charge){charge=it}
        number("Keep free on phone (MiB)",space){space=it}
        Text("Set a threshold to 0 to turn it off.",color=ShareMuted)
        @Composable fun toggle(label:String,value:Boolean,change:(Boolean)->Unit) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text(label,Modifier.weight(1f));ShareSwitch(value,onCheckedChange=change)
            }
        }
        toggle("Queue regular sends to saved devices",regular){regular=it}
        toggle("Pause during thermal throttling",hot){hot=it}
        toggle("Use unmetered connections only",unmetered){unmetered=it}
        toggle("Prefer wired for Enhanced transfers",wired){wired=it}
        Text("Overnight window",style=MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            for(first in listOf(true,false)){
                val minute=if(first)start else end
                OutlinedButton(onClick={TimePickerDialog(a,{_,h,m->if(first)start=h*60+m else end=h*60+m},minute/60,minute%60,android.text.format.DateFormat.is24HourFormat(a)).show()}){
                    Text((if(first)"From " else "To ")+clockLabel(minute))
                }
            }
        }
        if(!next.valid())Text("Enter 0–100% battery, 0–1,048,576 MiB and different start and end times.",color=MaterialTheme.colorScheme.error)
        ShareButton("Save policies",enabled=next.valid()){
            scope.launch{a.app.settings.edit{it.copy(transferPolicy=next)};a.app.prefs.first{it.transferPolicy==next};a.app.transferQueue.policyChanged();done()}
        }
    }
}
