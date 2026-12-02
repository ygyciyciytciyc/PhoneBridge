package dev.localworkbench.phonebridge

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.localworkbench.sharing.R

@Composable internal fun ReceiveSettings(a:ShareExperienceActivity,p:Prefs){
    var open by rememberSaveable{mutableStateOf(false)}
    var ext by rememberSaveable{mutableStateOf("")};var folder by rememberSaveable{mutableStateOf("Documents")}
    var error by rememberSaveable{mutableStateOf("")}
    val tree=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->if(uri!=null)runCatching {
        a.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        folder=uri.toString();error=""
    }.onFailure{error="Android did not grant access to this folder."}.let{}}
    Panel { Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically){
        Text("Skip identical files already received",Modifier.weight(1f));ShareSwitch(p.skipIdenticalFiles,onCheckedChange={v->a.app.set{it.copy(skipIdenticalFiles=v)}})
    } }
    Panel { ItemLine(R.drawable.share_receive,"Receiving folders",action={open=true}) }
    if(open)AlertDialog(onDismissRequest={open=false},title={Text("Receiving folders")},text={Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("Photos go to DCIM, documents to Documents, videos to Movies and audio to Music. Other files go to Downloads. Unfinished files stay in Downloads/PhoneBridge until verified.")
        p.fileRoutes.toSortedMap().forEach{(key,value)->Row(verticalAlignment=Alignment.CenterVertically){Text("."+key+" → "+ReceiveFolders.label(value),Modifier.weight(1f));TextButton(onClick={a.app.set{it.copy(fileRoutes=it.fileRoutes-key)}}){Text("Reset")}}}
        OutlinedTextField(ext,{ext=it},label={Text("Extension, for example pdf")},singleLine=true)
        Text("Save in "+ReceiveFolders.label(folder))
        Row{listOf("Documents","Download","DCIM").forEach{d->TextButton(onClick={
            val k=ReceiveFolders.ext(ext)
            if(d=="DCIM" && ReceiveFolders.folder("file."+k,emptyMap()) !in setOf("DCIM","Movies")){
                error="Select DCIM in the folder picker to let Android save this file type there.";tree.launch(null)
            }else{error="";folder=d}
        }){Text(ReceiveFolders.label(d))}}}
        TextButton(onClick={tree.launch(null)}){Text("Choose another folder…")}
        if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        Button(enabled=ReceiveFolders.validExt(ReceiveFolders.ext(ext)),onClick={
            val k=ReceiveFolders.ext(ext)
            if(folder=="DCIM" && ReceiveFolders.folder("file."+k,emptyMap()) !in setOf("DCIM","Movies")){
                error="Select DCIM in the folder picker to allow this file type.";tree.launch(null)
            }else{a.app.set{it.copy(fileRoutes=it.fileRoutes+(k to folder))};ext="";error=""}
        }){Text("Save rule")}
    }},confirmButton={TextButton(onClick={open=false}){Text("Done")}})
}
