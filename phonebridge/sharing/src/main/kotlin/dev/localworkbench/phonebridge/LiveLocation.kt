package dev.localworkbench.phonebridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.location.*
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.util.UUID

data class SharedFix(val lat:Double,val lon:Double,val accuracy:Int)
data class LocationView(val id:String="",val peer:String="",val sending:Boolean=false,val connected:Boolean=false,
    val seconds:Long=0,val fix:SharedFix?=null,val status:String="",val invitation:String="",val pinOnly:Boolean=false)

class LiveLocation(private val app:SharingApplication) {
    val view=MutableStateFlow(LocationView())
    private var rtc:LocationPeer?=null
    private val lease=LocationLease { SystemClock.elapsedRealtime() }
    private var connectBy=0L
    private var receivedAt=0L
    private var lastPointAt=0L
    private var watch:Job?=null
    private var listener:LocationListener?=null
    private var target=""
    private var offerSdp=""
    private var outgoingPin=""
    private val now get()=SystemClock.elapsedRealtime()
    private val manager get()=app.getSystemService(LocationManager::class.java)
    fun permitted()=app.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION) || app.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    fun prepare(minutes:Int) {
        check(PersonalLimits.minutes(minutes) && permitted() && manager.isLocationEnabled) { "Enable phone location and grant location access first." }
        check(view.value.id.isEmpty()) { "Stop the current location session first." }
        start(UUID.randomUUID().toString(), minutes*60_000L,true,"")
    }
    fun preparePin(link:String) {
        require(MapPin.valid(link));check(view.value.id.isEmpty()) { "Finish the current location session first." }
        outgoingPin=link;start(UUID.randomUUID().toString(),5*60_000L,true,"",true)
    }
    private fun start(id:String, duration:Long, sending:Boolean, name:String,pinOnly:Boolean=false) {
        lease.start(duration);receivedAt=0;lastPointAt=0;connectBy=0
        view.value=LocationView(id,name,sending,pinOnly=pinOnly,seconds=(duration+999)/1000,status=if(sending)"Choose one recipient" else "Connecting directly")
        try {
            app.startForegroundService(Intent(app,PersonalLocationService::class.java).putExtra("id",id))
            rtc=LocationPeer(app,app.scope,{ if(view.value.id==id) connected() },{
                if(view.value.id==id) receive(it)
            },{ if(view.value.id==id)stop("No direct Internet path to the other phone",false) },{
                if(view.value.id==id && view.value.connected) {
                    listener?.let { runCatching { manager.removeUpdates(it) } };listener=null
                    connectBy=now+30_000
                    view.update { it.copy(connected=false,fix=null,status="Reconnecting directly") }
                }
            })
        } catch(e:Exception) { stop("Location sharing could not start",false);throw e }
        watch=app.scope.launch {
            var tick=0
            while(view.value.id==id) {
                val left=lease.remaining()
                if(left<=0) { stop("Location sharing expired");break }
                if(connectBy>0 && now>=connectBy && !view.value.connected) { stop("No direct Internet path. Try a different network or send a new invitation.",false);break }
                if(view.value.connected && receivedAt>0 && now-receivedAt>PersonalLimits.FRESH_MS) {
                    stop("The peer is offline. Live location ended.",false);break
                }
                view.update { it.copy(seconds=(left+999)/1000,fix=it.fix?.takeIf { now-lastPointAt<PersonalLimits.FRESH_MS }) }
                if(view.value.connected && tick++%4==0) rtc?.send(obj("op" to "alive","ms" to left))
                delay(1000)
            }
        }
    }
    suspend fun offer(to:ShareContact,route:ShareRoute?=null):JsonObject {
        val id=view.value.id
        check(id.isNotEmpty() && view.value.sending && (target.isEmpty() || target==to.key))
        target=to.key
        view.update { it.copy(peer=to.name,status="Preparing direct connection") }
        val link=rtc ?: error("Location session ended")
        route?.let(link::exclude)
        if(offerSdp.isEmpty())offerSdp=link.offer()
        check(view.value.id==id && lease.remaining()>0)
        return obj("kind" to "offer","content" to if(view.value.pinOnly)"pin" else "live","id" to id,"expires" to System.currentTimeMillis()+lease.remaining(),"sdp" to offerSdp)
    }
    suspend fun answer(peer:ShareContact, request:JsonObject,route:ShareRoute?=null):JsonObject {
        val id=request.s("id");val ttl=request.l("expires")-System.currentTimeMillis()
        require(request.s("kind")=="offer" && PersonalLimits.id(id) && ttl in 1..PersonalLimits.MAX_MINUTES*60_000L)
        LocationPeer.checkSdp(request.s("sdp"))
        check(view.value.id.isEmpty()) { "Stop your current live location first." }
        require(request.s("content") in setOf("","live","pin"))
        target=peer.key; start(id,ttl,false,peer.name,request.s("content")=="pin")
        return try {
            val link=requireNotNull(rtc);route?.let(link::exclude)
            val answer=link.answer(request.s("sdp"));connectBy=now+if(route==null)180_000 else 45_000
            check(view.value.id==id)
            obj("kind" to "answer","id" to id,"expires" to request.l("expires"),"sdp" to answer)
        } catch(e:Exception) { if(view.value.id==id)stop("Connection setup failed",false);throw e }
    }
    suspend fun finish(peer:ShareContact, reply:JsonObject) {
        require(view.value.sending && view.value.id.isNotEmpty() && reply.s("id")==view.value.id &&
            target==peer.key && reply.s("kind")=="answer" && lease.remaining()>0)
        val link=rtc ?:error("Location session ended")
        view.update { it.copy(status="Connecting directly",invitation="") };connectBy=now+45_000;link.finish(reply.s("sdp"))
    }
    fun invitation(text:String) {view.update { it.copy(invitation=text,status="Waiting for your peer to open the invitation") }}
    @SuppressLint("MissingPermission")
    private fun connected() {
        if(view.value.connected || view.value.id.isEmpty())return
        connectBy=0;receivedAt=now;view.update { it.copy(connected=true,invitation="",status=if(it.sending)"Sharing live location" else "Waiting for a fresh location") }
        if(view.value.pinOnly) {
            view.update {it.copy(status=if(it.sending)"Sending the selected map pin" else "Receiving a map pin")}
            if(view.value.sending && !rtc!!.send(obj("op" to "pin","link" to outgoingPin)))stop("The map pin could not be sent")
            return
        }
        if(!view.value.sending)return
        if(!permitted() || !app.prefs.value.personal.location) { stop("Location access was turned off");return }
        val callback=LocationListener { location ->
            if(!view.value.sending || !view.value.connected || lease.remaining()==0L || !app.prefs.value.personal.location)return@LocationListener
            if(SystemClock.elapsedRealtimeNanos()-location.elapsedRealtimeNanos !in 0L..30_000_000_000L)return@LocationListener
            if(PersonalLimits.point(location.latitude,location.longitude))
                rtc?.send(obj("op" to "point","lat" to location.latitude,"lon" to location.longitude,
                    "accuracy" to location.accuracy.toInt().coerceIn(0,100_000),"ms" to lease.remaining()))
        }
        listener=callback
        val providers=listOf(LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER)
        val registered=providers.filter { manager.isProviderEnabled(it) }.count {
            runCatching { manager.requestLocationUpdates(it,4000L,0f,callback,Looper.getMainLooper()) }.isSuccess
        }
        if(registered==0)stop("Location is unavailable")
    }
    private fun receive(msg:JsonObject) {
        if(view.value.id.isEmpty() || lease.remaining()==0L || !app.prefs.value.personal.location)return
        when(msg.s("op")) {
            "stop"->stop("Sharing stopped by the other phone",false)
            "pin"-> {
                val state=view.value;val link=msg.s("link")
                if(!state.pinOnly || state.sending || !MapPin.valid(link))return
                app.scope.launch {
                    if(view.value.id!=state.id || lease.remaining()==0L)return@launch
                    app.settings.edit { if(!it.personal.location || view.value.id!=state.id)it else it.copy(personal=it.personal.copy(lastPin=link,lastSender=state.peer)) }
                    if(view.value.id==state.id && app.prefs.value.personal.location) {
                        rtc?.send(obj("op" to "pin-received"));stop("Map pin received from "+state.peer,false)
                    }
                }
            }
            "pin-received"->if(view.value.pinOnly && view.value.sending)stop("Map pin delivered to "+view.value.peer,false)
            "alive","point"->{
                receivedAt=now
                if(view.value.sending)return
                val left=msg.l("ms")
                if(left<=0){stop("Location sharing expired",false);return}
                lease.limitTo(left)
                if(msg.s("op")!="point" || view.value.pinOnly)return
                val lat=msg.s("lat").toDoubleOrNull() ?: return;val lon=msg.s("lon").toDoubleOrNull() ?: return
                if(PersonalLimits.point(lat,lon)) { lastPointAt=now;view.update { it.copy(fix=SharedFix(lat,lon,msg.l("accuracy").coerceIn(0,100_000).toInt()),status="Live location") } }
            }
        }
    }
    fun stop(reason:String="Location sharing stopped",notify:Boolean=true) {
        if(view.value.id.isEmpty())return
        lease.revoke();view.value=LocationView(status=reason)
        watch?.cancel();watch=null;listener?.let { runCatching { manager.removeUpdates(it) } };listener=null
        val old=rtc;rtc=null;target="";offerSdp="";outgoingPin=""
        if(notify)old?.send(obj("op" to "stop"))
        // Give the reliable channel a chance to deliver the stop frame. Sampling has already stopped.
        app.scope.launch { delay(160);old?.close() }
        app.stopService(Intent(app,PersonalLocationService::class.java))
    }
}

class PersonalLocationService:Service() {
    private val app get()=application as SharingApplication
    private var id=""
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val state=app.personal.location.view.value
        if(intent?.action=="stop") { if(state.id==intent.getStringExtra("id"))app.personal.endLocation();return START_NOT_STICKY }
        if(state.id.isEmpty() || state.id!=intent?.getStringExtra("id")) { stopSelfResult(startId);return START_NOT_STICKY }
        id=state.id
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("personal-location","Live location",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,121,Intent(this,ShareExperienceActivity::class.java).putExtra("personalPage","LOCATION"),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop=PendingIntent.getService(this,122,Intent(this,PersonalLocationService::class.java).setAction("stop").putExtra("id",id),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=Notification.Builder(this,"personal-location").setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link)
            .setContentTitle(if(state.pinOnly)"Map pin transfer" else if(state.sending)"Live location sharing" else "Viewing live location").setContentText("Open Share for the recipient and time remaining")
            .setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open)
            .addAction(Notification.Action.Builder(null,"Stop",stop).build()).build()
        try { startForeground(121,notice,if(state.sending && !state.pinOnly)ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
        catch(e:SecurityException) { app.personal.endLocation();stopSelfResult(startId) }
        return START_NOT_STICKY
    }
    override fun onDestroy() { if(id.isNotEmpty() && app.personal.location.view.value.id==id)app.personal.endLocation(); super.onDestroy() }
    override fun onBind(intent:Intent?):IBinder?=null
}
