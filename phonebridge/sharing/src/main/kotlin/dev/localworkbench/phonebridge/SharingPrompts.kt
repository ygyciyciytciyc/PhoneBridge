package dev.localworkbench.phonebridge

import android.Manifest
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

@Composable fun SharingPrompts(app:SharingApplication,prefs:Prefs) {
    val share=app.sharing
    val prompt by share.prompt.collectAsState()
    if(prefs.shareName.isBlank()) {
        val suggested=when(android.os.Build.MODEL) { "SM-S948B"->"Galaxy S26 Ultra"; "SM-S721B"->"Galaxy S24 FE";else->android.os.Build.MODEL }
        var name by rememberSaveable { mutableStateOf(suggested) }
        AlertDialog(onDismissRequest={},title={Text("Name this device")},text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text("Your name is shared when you tap phones or connect to a trusted device.")
            OutlinedTextField(name,{name=it},singleLine=true,label={Text("Sharing name")})
        }},confirmButton={TextButton(enabled=name.isNotBlank() && name.trim().toByteArray().size<=48,onClick={share.name(name)}){Text("Save name")}})
    } else prompt?.let { contact ->
        AlertDialog(onDismissRequest={share.saveChoice(ContactSaveChoice.ONCE)},title={Text("Save "+contact.name+"?")},
            text={Column(verticalArrangement=Arrangement.spacedBy(6.dp)){
                Text("The file transfer continues while you choose.")
                ContactSaveChoice.entries.forEach { choice ->
                    OutlinedButton(onClick={share.saveChoice(choice)},modifier=Modifier.fillMaxWidth()){Text(choice.label)}
                }
            }},confirmButton={})
    }
}
