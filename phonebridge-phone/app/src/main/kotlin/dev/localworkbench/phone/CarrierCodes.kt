package dev.localworkbench.phone

import android.Manifest
import android.os.Handler
import android.telephony.TelephonyManager
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private data class NetworkService(val label:String,val code:String)
@Composable fun CarrierCodes(a: MainActivity, category:String, line:Line?, systemSettings:()->Unit, close:()->Unit) {
    val services=when(category){
        "Call forwarding"->listOf(NetworkService("Always","21"),NetworkService("When busy","67"),NetworkService("When unanswered","61"),NetworkService("When unreachable","62"))
        "Call barring"->listOf(NetworkService("All outgoing","33"),NetworkService("International outgoing","331"),NetworkService("All incoming","35"),NetworkService("Incoming while roaming","351"))
        "Call waiting"->listOf(NetworkService("Call waiting","43"))
        "Outgoing caller ID"->listOf(NetworkService("Caller ID restriction","31"))
        else->emptyList()
    }
    var selected by remember(category){mutableStateOf(services.singleOrNull())}
    var manual by remember(category){mutableStateOf("")}
    var stage by remember(category){mutableStateOf("")}
    fun prepare(code:String){close();a.dial=code;a.page="Keypad";if(line!=null)a.preparedLine=line}
    if(category=="USSD"){
        AlertDialog(onDismissRequest=close,title={Text("Carrier USSD request")},text={Column{
            Text(line?.label?:"Default SIM")
            OutlinedTextField(manual,{manual=dialString(it)},singleLine=true,label={Text("Carrier code")})
        }},confirmButton={TextButton(enabled=manual.length>=3 && manual.endsWith("#"),onClick={
            close();a.allow(Manifest.permission.CALL_PHONE) {
                try {
                    val base=a.getSystemService(TelephonyManager::class.java)
                    val telephony=line?.let{base.createForPhoneAccountHandle(it.handle)}?:base
                    telephony.sendUssdRequest(manual,object:TelephonyManager.UssdResponseCallback(){
                        override fun onReceiveUssdResponse(m:TelephonyManager,request:String,response:CharSequence){a.carrierResponse=response.toString()}
                        override fun onReceiveUssdResponseFailed(m:TelephonyManager,request:String,code:Int){a.notice="Carrier declined the USSD request (code $code)"}
                    },Handler(a.mainLooper))
                } catch (_:SecurityException){a.notice="Call permission is required for USSD"}
                catch (_:RuntimeException){a.notice="USSD is unavailable on this SIM"}
            }
        }){Text("Send")}},dismissButton={TextButton(onClick=close){Text("Cancel")}})
        return
    }
    val op=selected
    if(op==null){CarrierMenu(category,services.map{it.label to {selected=it}}+listOf("Open carrier settings" to {close();systemSettings()}),close);return}
    if(stage=="Forward to"){
        Prompt("Forward calls to","",onClose=close){target->val n=dialString(target);if(n.matches(Regex("[+]?[0-9]{2,15}")))prepare("**"+op.code+"*"+n+"#") else a.notice="Enter a telephone number"}
        return
    }
    CarrierMenu(op.label,buildList {
        add("Check network status" to {prepare("*#"+op.code+"#")})
        when(category){
            "Call forwarding"->{add("Forward to a number" to {stage="Forward to"});add("Disable forwarding" to {prepare("#"+op.code+"#")})}
            "Call waiting"->{add("Enable call waiting" to {prepare("*43#")});add("Disable call waiting" to {prepare("#43#")})}
            "Outgoing caller ID"->{add("Always hide number" to {prepare("*31#")});add("Show number" to {prepare("#31#")})}
        }
        // Barring passwords and PIN2 belong in the SIM/carrier settings UI.
        add("Open carrier settings" to {close();systemSettings()})
    },close)
}

@Composable private fun CarrierMenu(title:String,options:List<Pair<String,()->Unit>>,close:()->Unit) {
    AlertDialog(onDismissRequest=close,title={Text(title)},text={Column{options.forEach{(label,select)->RowAction(label,action=select)}}},
        confirmButton={TextButton(onClick=close){Text("Close")}})
}
