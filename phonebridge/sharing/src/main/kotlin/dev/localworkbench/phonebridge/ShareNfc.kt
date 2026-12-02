package dev.localworkbench.phonebridge

import android.app.Activity
import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private val appAid=byteArrayOf(0xf0.toByte(),0x50,0x48,0x4f,0x4e,0x45,0x42,0x52,1)
private val selectAid=byteArrayOf(0,0xa4.toByte(),4,0,appAid.size.toByte())+appAid
private val personalAid=selectAid.copyOf().apply { this[lastIndex]=2 }
private val ok=byteArrayOf(0x90.toByte(),0)
private val unavailable=byteArrayOf(0x69,0x85.toByte())
private fun handshake(contact:ShareContact,id:String,pin:String)="offer/$id/$pin/"+contact.name
private fun packet(data:ByteArray)=wire.parseToJsonElement(data.decodeToString()).jsonObject

class ShareCardService:HostApduService() {
    private val app get()=application as SharingApplication
    private var selected=false
    private var personal=false
    private val incoming=ByteArrayOutputStream()
    override fun processCommandApdu(command:ByteArray, extras:Bundle?):ByteArray = try {
        val share=app.sharing
        when {
            command.contentEquals(personalAid) || command.contentEquals(personalAid+byteArrayOf(0)) -> {
                personal=true;selected=app.personal.tapVisible();incoming.reset()
                if(selected) wire.encodeToString(share.me()).toByteArray()+ok else unavailable
            }
            command.contentEquals(selectAid) || command.contentEquals(selectAid+byteArrayOf(0)) -> {
                personal=false;selected=share.canTapReceive()
                incoming.reset()
                if(selected) JsonObject(wire.encodeToJsonElement(share.me()).jsonObject+("fileRadio" to JsonPrimitive("3."+ShareRadio.capabilities(app)))+("fileBluetooth" to JsonPrimitive(if(app.prefs.value.phoneFileTransport==PhoneFileTransport.ALWAYS)"required" else if(share.canTapBluetooth())"available" else "unavailable"))).toString().toByteArray()+ok else unavailable
            }
            !selected || (if(personal) !app.personal.tapVisible() else !share.canTapReceive()) || command.size<5 || command[0]!=0x80.toByte() ||
                    (command[4].toInt() and 255)!=command.size-5 || incoming.size()+command.size>1800 -> unavailable
            command[1].toInt()==0x31 -> { incoming.write(command,5,command.size-5); ok }
            command[1].toInt()==0x32 -> {
                selected=false
                incoming.write(command,5,command.size-5)
                val message=packet(incoming.toByteArray())
                val sender=wire.decodeFromJsonElement<ShareContact>(message.getValue("from"))
                val id=message.s("id"); val pin=message.s("pin")
                val mode=if(personal) PersonalMode.valueOf(message.s("mode")) else null
                val bt=mode==null && message.b("fileBluetooth")
                val label=(mode?.let { "personal/${it.name}/" } ?: if(bt)"bluetooth-tap/" else "")+handshake(sender,id,pin)
                val key=ShareKeys.pair(sender.key)
                require(sender.name.isNotBlank() && sender.name.toByteArray().size<=48 &&
                    ShareKeys.matches(message.s("proof"),ShareKeys.proof(key,label)))
                val grant=ShareKeys.grant(key,id,pin).copy(version=message.l("fileVersion").toInt().coerceIn(1,3),bands=message.l("fileBands").toInt() and ShareRadio.capabilities(app))
                if(mode!=null) { if(app.personal.beginPhone(sender,grant,mode,false,true)) ok else unavailable }
                else if(bt){if(share.acceptBluetoothTap(sender,grant,key))ok else unavailable}
                else if(app.prefs.value.phoneFileTransport!=PhoneFileTransport.ALWAYS && share.receivePhone(sender,grant,"NFC")) ok else unavailable
            }
            else -> unavailable
        }
    } catch (_:Exception) { selected=false; unavailable }
    override fun onDeactivated(reason:Int) { selected=false; incoming.reset() }
}

class ShareNfc(private val activity:androidx.activity.ComponentActivity) {
    private val app get() = activity.application as SharingApplication
    private val adapter=NfcAdapter.getDefaultAdapter(activity)
    private val card=ComponentName(activity,ShareCardService::class.java)
    private val reading=AtomicBoolean(false)
    private var mode=-1
    fun update(next:Int) {
        if(adapter==null || next==mode)return
        mode=next
        runCatching {
            when(next) {
                2,3 -> adapter.enableReaderMode(activity,{ tag ->
                    if(reading.compareAndSet(false,true)) try { exchange(IsoDep.get(tag) ?: return@enableReaderMode) }
                    catch (_:Exception) { app.sharing.nfcRetry() } finally { reading.set(false) }
                },NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,null)
                1 -> { adapter.disableReaderMode(activity);CardEmulation.getInstance(adapter).setPreferredService(activity,card) }
                else -> { adapter.disableReaderMode(activity);CardEmulation.getInstance(adapter).unsetPreferredService(activity) }
            }
        }
    }
    private fun exchange(tag:IsoDep) {
        val share=app.sharing
        val personalMode=if(mode==3) app.personal.armed.value ?: return else null
        if(personalMode==null && (!share.readyToSend() || share.ui.value.retryNfc))return
        tag.use {
            tag.connect(); tag.timeout=3500
            fun ask(apdu:ByteArray):ByteArray {
                val reply=tag.transceive(apdu)
                require(reply.size>=2 && reply.takeLast(2).toByteArray().contentEquals(ok))
                return reply.copyOf(reply.size-2)
            }
            val identity=packet(ask(if(personalMode!=null) personalAid else selectAid))
            val peer=wire.decodeFromJsonElement<ShareContact>(identity)
            val bt=personalMode==null && (app.prefs.value.phoneFileTransport==PhoneFileTransport.ALWAYS || identity.s("fileBluetooth")=="required")
            if(bt && (!share.canTapBluetooth() || identity.s("fileBluetooth") !in setOf("available","required"))){
                app.scope.launch { share.ui.value=share.ui.value.copy(status="Both phones need Bluetooth file access. Wi-Fi was left alone.") };return
            }
            require(peer.name.isNotBlank() && peer.name.toByteArray().size<=48)
            val key=ShareKeys.pair(peer.key)
            val caps=identity.s("fileRadio").split(".");val v=if(personalMode==null && caps.firstOrNull()=="3")3 else 2
            val grant=ShareKeys.grant(key).copy(version=v,bands=if(v==3)ShareRadio.capabilities(app) and (caps.getOrNull(1)?.toIntOrNull() ?: 0) else 0)
            val me=share.me()
            val label=(personalMode?.let { "personal/${it.name}/" } ?: if(bt)"bluetooth-tap/" else "")+handshake(me,grant.id,grant.pin)
            val body=obj("from" to wire.encodeToJsonElement(me),"id" to grant.id,"pin" to grant.pin,"mode" to personalMode?.name,"fileBluetooth" to bt,"fileVersion" to grant.version,"fileBands" to grant.bands,
                "proof" to ShareKeys.proof(key,label)).toString().toByteArray()
            val size=minOf(174,tag.maxTransceiveLength-5)
            require(size>=32)
            var offset=0
            while(offset<body.size) {
                val end=minOf(offset+size,body.size)
                ask(byteArrayOf(0x80.toByte(),if(end==body.size)0x32 else 0x31,0,0,(end-offset).toByte())+body.copyOfRange(offset,end))
                offset=end
            }
            app.scope.launch { if(personalMode!=null) app.personal.beginPhone(peer,grant,personalMode,true,true) else if(bt)share.sendBluetoothTap(peer,grant,key) else share.sendPhone(peer,grant,"NFC") }
        }
    }
}
