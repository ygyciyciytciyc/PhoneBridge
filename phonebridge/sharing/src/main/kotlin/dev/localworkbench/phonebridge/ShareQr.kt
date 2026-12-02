package dev.localworkbench.phonebridge

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable data class PhoneQr(val step:String,val id:String,val name:String="",val key:String="",val ends:Long=0,val challenge:String="",val proof:String="")
object QrSetup {
    private const val prefix="phonebridge:pair/1/"
    fun invite(me:ShareContact,now:Long=System.currentTimeMillis())=PhoneQr("invite",UUID.randomUUID().toString(),me.name,me.key,now+300_000)
    fun encode(q:PhoneQr)=prefix+b64(wire.encodeToString(q).toByteArray())
    fun decode(raw:String,now:Long=System.currentTimeMillis()):PhoneQr {
        require(raw.startsWith(prefix) && raw.length<=1500)
        val q=wire.decodeFromString<PhoneQr>(ShareKeys.raw(raw.removePrefix(prefix)).decodeToString())
        require(UUID.fromString(q.id).toString()==q.id && q.ends-now in 1..300_000L && q.step in setOf("invite","reply","finish"))
        if(q.step!="finish")require(q.key.length in 100..140 && q.name.isNotBlank() && q.name.toByteArray().size<=48 && q.name.none{it.isISOControl()})
        if(q.step!="invite")require(q.challenge.matches(Regex("[A-Za-z0-9_-]{22}")) && q.proof.matches(Regex("[A-Za-z0-9_-]{22}")))
        return q
    }
    private fun proof(a:PhoneQr,b:PhoneQr,key:ByteArray,role:String)=ShareKeys.proof(key,listOf("qr1",role,a.id,a.ends.toString(),
        a.key,b64(a.name.toByteArray()),b.key,b64(b.name.toByteArray()),b.challenge).joinToString("/"))
    fun reply(a:PhoneQr,me:ShareContact):PhoneQr {
        check(a.step=="invite");val key=ShareKeys.pair(a.key)
        val b=PhoneQr("reply",a.id,me.name,me.key,a.ends,b64(ShareKeys.randomBytes(16)))
        return b.copy(proof=proof(a,b,key,"reply"))
    }
    fun finish(a:PhoneQr,b:PhoneQr):PhoneQr {
        require(a.key==ShareKeys.publicKey && a.step=="invite" && b.step=="reply" && a.id==b.id && a.ends==b.ends)
        val key=ShareKeys.pair(b.key);require(ShareKeys.matches(b.proof,proof(a,b,key,"reply")))
        return PhoneQr("finish",a.id,ends=a.ends,challenge=b.challenge,proof=proof(a,b,key,"finish"))
    }
    fun verify(a:PhoneQr,b:PhoneQr,c:PhoneQr) {
        require(b.key==ShareKeys.publicKey && c.step=="finish" && c.id==a.id && c.ends==a.ends && c.challenge==b.challenge)
        require(ShareKeys.matches(c.proof,proof(a,b,ShareKeys.pair(a.key),"finish")))
    }
    fun bitmap(raw:String):Bitmap {
        val matrix=QRCodeWriter().encode(raw,BarcodeFormat.QR_CODE,760,760,mapOf(EncodeHintType.MARGIN to 4))
        val data=IntArray(matrix.width*matrix.height){if(matrix[it%matrix.width,it/matrix.width])android.graphics.Color.BLACK else android.graphics.Color.WHITE}
        return Bitmap.createBitmap(data,matrix.width,matrix.height,Bitmap.Config.ARGB_8888)
    }
}
@Composable internal fun PhoneQrDialog(app:SharingApplication,close:()->Unit) {
    var aText by rememberSaveable{mutableStateOf("")};var bText by rememberSaveable{mutableStateOf("")}
    var cText by rememberSaveable{mutableStateOf("")};var step by rememberSaveable{mutableStateOf("start")}
    var peer by rememberSaveable{mutableStateOf("")};var error by rememberSaveable{mutableStateOf("")}
    fun save(q:PhoneQr){app.set{it.withShareChoice(ContactSaveChoice.ALWAYS,ShareContact(q.key,q.name))}}
    fun action(block:()->Unit){runCatching{block()}.onSuccess{error=""}.onFailure{error="This code is expired, out of order, or belongs to another pairing. Start again if needed."}}
    val scan=rememberLauncherForActivityResult(ScanContract()){result->result.contents?.let{raw->action {
        val q=QrSetup.decode(raw)
        when(step){
            "start"->{require(q.step=="invite" && q.key!=ShareKeys.publicKey);aText=raw;peer=q.name;step="accept"}
            "invite"->{val a=QrSetup.decode(aText);val c=QrSetup.finish(a,q);bText=raw;cText=QrSetup.encode(c);peer=q.name;step="approve"}
            "reply"->{val a=QrSetup.decode(aText);QrSetup.verify(a,QrSetup.decode(bText),q);save(a);step="done"}
            else->error("Unexpected code")
        }
    }}}
    fun camera(){scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt("Scan the code on the other phone"))}
    val qr=when(step){"invite"->aText;"reply"->bText;"finish"->cText;else->""}
    AlertDialog(onDismissRequest=close,title={Text("Pair phones with QR")},text={Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text(when(step){"start"->"Show a code on one phone and scan it on the other. Keep both phones with you during setup."
            "invite"->"Scan this on the other phone, then scan its reply here."
            "accept"->"Pair with "+peer+"? This saves a device for sharing. Your transfer approval preferences still apply."
            "reply"->"Show this reply to "+peer+", then scan its confirmation."
            "approve"->"Save "+peer+" as a sharing device and show the final confirmation?"
            "finish"->"Saved "+peer+". Have the other phone scan this confirmation to finish."
            else->"Pairing complete. "+peer+" is in your saved devices."})
        if(qr.isNotEmpty())Image(remember(qr){QrSetup.bitmap(qr).asImageBitmap()},"PhoneBridge pairing QR code",Modifier.fillMaxWidth().aspectRatio(1f))
        if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
        when(step){
            "start"->{Button(onClick={action{aText=QrSetup.encode(QrSetup.invite(app.sharing.me()));step="invite"}}){Text("Show my code")};TextButton(onClick=::camera){Text("Scan a phone")}}
            "invite"->Button(onClick=::camera){Text("Scan reply")}
            "accept"->Button(onClick={action{bText=QrSetup.encode(QrSetup.reply(QrSetup.decode(aText),app.sharing.me()));step="reply"}}){Text("Show reply")}
            "approve"->Button(onClick={action{QrSetup.decode(cText);save(QrSetup.decode(bText));step="finish"}}){Text("Save and show confirmation")}
            "reply"->Button(onClick=::camera){Text("Scan confirmation")}
        }
        if(step!="done" && step!="start")TextButton(onClick={aText="";bText="";cText="";error="";step="start"}){Text("Start again")}
    }},confirmButton={TextButton(onClick=close){Text(if(step in setOf("done","finish"))"Done" else "Close")}})
}
