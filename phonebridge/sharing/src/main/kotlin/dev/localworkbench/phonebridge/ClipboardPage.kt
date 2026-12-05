package dev.localworkbench.phonebridge

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable internal fun ClipboardTools(a:ShareExperienceActivity,p:Prefs) {
    val app=a.app;val clip=app.personal.clip;val history=app.clipboardHistory
    val scope=rememberCoroutineScope();val revision by history.revision.collectAsState()
    var query by rememberSaveable {mutableStateOf("")};var open by rememberSaveable {mutableStateOf(false)}
    var devices by rememberSaveable {mutableStateOf(false)};var edit by remember {mutableStateOf<ClipRow?>(null)}
    val rows by produceState(emptyList<ClipRow>(),revision,query,open){
        if(open)value=withContext(Dispatchers.IO){history.list(query)}
    }
    val prefs=p.personal
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Text("Background sync",Modifier.weight(1f))
        Switch(checked=prefs.clipboardBackground,onCheckedChange={enabled->app.set{it.copy(personal=it.personal.copy(clipboardBackground=enabled))}})
    }
    if(prefs.clipboardBackground){
        Text("Receive from your selected device in the background. Select PhoneBridge keyboard to also send copies made in other apps. Biometric-protected sessions require Share to stay open.",style=MaterialTheme.typography.bodySmall,color=ShareMuted)
        Row {TextButton(onClick={a.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))}){Text("Enable keyboard")}
            TextButton(onClick={(a.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()}){Text("Choose keyboard")}}
    }
    TextButton(onClick={devices=!devices}){Text("Device permissions")}
    if(devices){
        (p.peers.map{it.id to it.name}+p.shareContacts.map{it.key to it.name}).forEach{(id,name)->
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){Text(name,Modifier.weight(1f));Switch(checked=id !in prefs.clipboardBlocked,onCheckedChange={on->
                app.set{current->val personal=current.personal;current.copy(personal=personal.copy(clipboardBlocked=if(on)personal.clipboardBlocked-id else personal.clipboardBlocked+id,
                    clipboardPC=if(!on && personal.clipboardPC==id)"" else personal.clipboardPC))}
            })}
        }
    }
    ExpiryChoice("New entries expire",prefs.clipboardMinutes){n->app.set{it.copy(personal=it.personal.copy(clipboardMinutes=n))}}
    Row{
        TextButton(onClick={open=!open}){Text(if(open)"Hide history" else "Clipboard history")}
        TextButton(onClick={scope.launch{app.personal.message.value=if(clip.saveCurrent())"Saved to clipboard history" else "No supported clipboard item to save"}}){Text("Save current copy")}
    }
    if(open){
        OutlinedTextField(query,{query=it.take(256)},label={Text("Search clipboard history")},singleLine=true,modifier=Modifier.fillMaxWidth())
        if(rows.isEmpty())Text(if(query.isEmpty())"Clipboard history is empty." else "No matching entries.",color=ShareMuted)
        rows.forEach{row->
            Panel { Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp)) {
                val expires=remember(row.expires){
                    if(row.expires==0L)"No expiration" else "Expires "+java.text.DateFormat.getDateTimeInstance(
                        java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(row.expires))
                }
                Text((if(row.pinned)"Pinned · " else "")+row.format+" · "+expires,style=MaterialTheme.typography.labelSmall,color=ShareMuted)
                Text(row.title,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Row{TextButton(onClick={scope.launch{app.personal.message.value=if(clip.pasteEntry(row.id))"Copied to clipboard" else "Entry expired"}}){Text("Copy")}
                    TextButton(onClick={scope.launch(Dispatchers.IO){history.edit(row.id,pin=!row.pinned)}}){Text(if(row.pinned)"Unpin" else "Pin")}
                    TextButton(onClick={edit=row}){Text("Edit")}}
            } }
        }
    }
    edit?.let{row->AlertDialog(onDismissRequest={edit=null},title={Text("Clipboard entry")},text={Column{
        Text(row.title,maxLines=2)
        ExpiryChoice("Expire this entry",null){n->scope.launch(Dispatchers.IO){history.edit(row.id,minutes=n)};edit=null}
    }},confirmButton={TextButton(onClick={edit=null}){Text("Done")}},dismissButton={TextButton(onClick={scope.launch(Dispatchers.IO){history.edit(row.id)};edit=null}){Text("Delete")}})}
}

@Composable private fun ExpiryChoice(title:String,current:Int?,set:(Int)->Unit){
    val choices=mapOf(1 to "1 minute",60 to "1 hour",1440 to "1 day",10080 to "7 days",0 to "Never")
    var opened by remember{mutableStateOf(false)}
    Box{
        TextButton(onClick={opened=true}){Text(if(current==null)title else "$title · ${choices[current] ?: "$current minutes"}")}
        DropdownMenu(opened,{opened=false}){choices.forEach{(n,label)->DropdownMenuItem(text={Text(label)},onClick={opened=false;set(n)})}}
    }
}
