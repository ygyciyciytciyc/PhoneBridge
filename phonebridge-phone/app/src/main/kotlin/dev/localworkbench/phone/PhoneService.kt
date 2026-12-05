package dev.localworkbench.phone

import androidx.core.content.edit

import androidx.core.net.toUri

import android.app.*
import android.content.*
import android.media.*
import android.net.Uri
import android.os.*
import android.telecom.*
import kotlinx.coroutines.*
import android.speech.tts.TextToSpeech

class PhoneService:InCallService(){
    val app get()=application as PhoneApp
    private val cs get()=app.calls
    private val hinge by lazy { FoldControls(app) }
    private val callbacks=mutableMapOf<Call,Call.Callback>()
    private val videos=mutableMapOf<String,Pair<InCallService.VideoCall,InCallService.VideoCall.Callback>>()
    private val last=mutableMapOf<String,Int>()
    private val timer=Handler(Looper.getMainLooper())
    private var auto:Runnable?=null
    private var soundingCall: Call? = null
    private val endTone = Runnable { stopTone() }
    private var prox:PowerManager.WakeLock?=null
    private var desktopCall: String? = null
    private var desktopVisible = false
    private var presentationRound = 0
    private var presentationTimer: Runnable? = null
    private var ringing:String?=null
    private var silenced:String?=null
    private var ringtone:Ringtone?=null
    private var tts:TextToSpeech?=null
    private val nm get()=getSystemService(NotificationManager::class.java)
    private val prefs get()=app.book.prefs
    private val vibrator get()=getSystemService(VibratorManager::class.java).defaultVibrator
    override fun onCreate(){super.onCreate();cs.service=this;channels()}
    private fun channels(){
        listOf(Triple("incoming","Incoming calls",NotificationManager.IMPORTANCE_HIGH),Triple("ongoing","Ongoing calls",NotificationManager.IMPORTANCE_LOW),Triple("missed","Missed calls and voicemail",NotificationManager.IMPORTANCE_DEFAULT)).forEach{(key,title,importance)->
            nm.createNotificationChannel(NotificationChannel(key,title,importance).apply{if(key!="missed"){setSound(null,null);enableVibration(false)};lockscreenVisibility=Notification.VISIBILITY_PRIVATE})
        }
    }
    private fun isRinging(call: Call) = call.details.state == Call.STATE_RINGING || call.details.state == Call.STATE_SIMULATED_RINGING
    private val screeningJobs = mutableMapOf<Call, Job>()
    override fun onCallAdded(call: Call) {
        if (call in callbacks || call in screeningJobs) return
        if (call.details.callDirection != Call.Details.DIRECTION_INCOMING || !isRinging(call)) {
            present(call, null)
            return
        }
        // Android omits withheld calls from CallScreeningService. The default dialer also
        // covers incoming SIM calls when the user has selected a different screening app.
        val job = app.main.launch(start = CoroutineStart.LAZY) {
            try {
                val decision = app.spam.screen(app, call.details, inDialer = true)
                if (decision.reject && isRinging(call) && !Entry("", call).emergency(app)) {
                    if (runCatching { call.reject(Call.REJECT_REASON_DECLINED) }.isSuccess) delay(900)
                }
                if (call.details.state !in listOf(Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING)) present(call, decision)
            } finally { screeningJobs.remove(call) }
        }
        screeningJobs[call] = job
        job.start()
    }
    private fun present(call: Call, decision: SpamDecision?) {
        cs.service=this
        val e=cs.add(call).also { it.screening = decision }
        if (call.details.callDirection == Call.Details.DIRECTION_OUTGOING && e.number.isNotBlank()) {
            app.book.prefs.edit {
                putString("lastDial", dialString(e.number))
                putLong("lastDialAt", e.details.creationTimeMillis)
            }
        }
        val cb=object:Call.Callback(){
            override fun onStateChanged(c:Call,state:Int)=refresh(e)
            override fun onDetailsChanged(c:Call,d:Call.Details)=refresh(e)
            override fun onChildrenChanged(c:Call,children:List<Call>)=refresh(e)
            override fun onParentChanged(c:Call,parent:Call?)=refresh(e)
            override fun onConferenceableCallsChanged(c:Call,others:List<Call>)=refresh(e)
            override fun onVideoCallChanged(c:Call,video:InCallService.VideoCall?){bindVideo(e);refresh(e)}
            override fun onCannedTextResponsesLoaded(c:Call,messages:List<String>)=refresh(e)
            override fun onPostDialWait(c:Call,remaining:String){cs.waits[e.id]=remaining;refresh(e)}
            override fun onRttRequest(c:Call,id:Int){cs.rttRequests[e.id]=id;refresh(e)}
            override fun onRttStatusChanged(c:Call,enabled:Boolean,rtt:Call.RttCall?)=refresh(e)
            override fun onRttInitiationFailure(c:Call,reason:Int){cs.message="RTT unavailable on this call";refresh(e)}
        }
        callbacks[call]=cb;call.registerCallback(cb,timer);bindVideo(e);refresh(e)
        if(!e.incoming && call.details.callDirection==Call.Details.DIRECTION_OUTGOING)onBringToForeground(false)
    }
    private fun bindVideo(e:Entry){
        val v=e.call.videoCall
        if(videos[e.id]?.first===v)return
        videos.remove(e.id)?.let{it.first.unregisterCallback(it.second)}
        if(v==null)return
        val cb=object:InCallService.VideoCall.Callback(){
            override fun onSessionModifyRequestReceived(p:VideoProfile){cs.upgrades[e.id]=p;cs.notifyChange();app.localCalls?.videoEvent(e,true);post(e)}
            override fun onSessionModifyResponseReceived(status:Int,req:VideoProfile?,res:VideoProfile?){cs.videoRequestedAt.remove(e.id);if(status!=Connection.VideoProvider.SESSION_MODIFY_REQUEST_SUCCESS)cs.message="Video change was declined or unavailable";cs.notifyChange();app.localCalls?.videoEvent(e,false)}
            override fun onCallSessionEvent(event:Int){}
            override fun onPeerDimensionsChanged(w:Int,h:Int){if(w>0 && h>0)cs.peerAspects[e.id]=(w.toFloat()/h).coerceIn(.25f,4f)}
            override fun onCallDataUsageChanged(bytes:Long){}
            override fun onCameraCapabilitiesChanged(c:VideoProfile.CameraCapabilities?){}
            override fun onVideoQualityChanged(q:Int){}
        }
        videos[e.id]=v to cb;v.registerCallback(cb,timer)
    }
    private fun refresh(e:Entry){
        val old=last.put(e.id,e.state)
        if (old == Call.STATE_ACTIVE && e.state != Call.STATE_ACTIVE) {
            e.keypadGeneration++
            stopTone(e.call)
        }
        if(old != e.state) android.util.Log.i("PhoneBridgeTelecom","Call state " + e.state)
        if(e.state==Call.STATE_ACTIVE && answeredRoute?.first==e.id){
            val target=answeredRoute?.second;answeredRoute=null
            cs.endpoints.firstOrNull{it.identifier==target}?.let{cs.route(it)}
        }
        if (e.state == Call.STATE_ACTIVE && old in listOf(Call.STATE_RINGING, Call.STATE_SIMULATED_RINGING) && !(desktopCall == e.id && desktopVisible)) {
            cs.select(e.id)
            onBringToForeground(false)
        }
        if (!e.incoming && desktopCall == e.id) clearPresentation()
        if (e.incoming && old != e.state && desktopCall == null && cs.entries.size == 1) {
            desktopCall = e.id
            requestDesktop(e)
        } else if (cs.entries.size > 1 || (desktopCall == e.id && e.emergency(this))) desktopAlertLost()
        if(old!=e.state && e.state==Call.STATE_ACTIVE){if(old==Call.STATE_DIALING || old==Call.STATE_CONNECTING)alert("connect"); app.recording.automatic(e)}
        if(e.state==Call.STATE_DISCONNECTED){if(old!=e.state)alert("end");nm.cancel(e.id.hashCode());app.recording.stop(e.id)}
        else if (desktopCall != e.id || desktopVisible) post(e)
        if (e.isVideo || e.state == Call.STATE_DISCONNECTED || e.call.videoCall == null) cs.videoRequestedAt.remove(e.id)
        val next=cs.entries.firstOrNull{it.incoming}
        if(next==null){stopRing();silenced=null}else if(next.id!=silenced && ringing!=next.id)ring(next)
        cs.canAdd=canAddCall()
        scheduleHeadset();proximity();updateAccessories();cs.notifyChange()
    }
    override fun onCallRemoved(call:Call){
        stopTone(call)
        screeningJobs.remove(call)?.cancel()
        callbacks.remove(call)?.let(call::unregisterCallback)
        val e=cs.entries.find{it.call===call}?:return
        videos.remove(e.id)?.let{it.first.unregisterCallback(it.second)}
        if (desktopCall == e.id) clearPresentation()
        cs.entries.remove(e);cs.videoRequestedAt.remove(e.id);cs.peerAspects.remove(e.id);cs.upgrades.remove(e.id);cs.rttRequests.remove(e.id);cs.waits.remove(e.id)
        if(answeredRoute?.first==e.id)answeredRoute=null
        app.recording.stop(e.id);nm.cancel(e.id.hashCode());if(last.remove(e.id)!=Call.STATE_DISCONNECTED)alert("end")
        if(ringing==e.id)stopRing()
        cs.entries.firstOrNull()?.let(::refresh);scheduleHeadset();proximity();updateAccessories();cs.notifyChange()
    }
    override fun onAvailableCallEndpointsChanged(available:List<CallEndpoint>){cs.endpoints=available;android.util.Log.i("PhoneBridgeTelecom","Available endpoint types "+available.map { it.endpointType }.distinct().sorted());scheduleHeadset();cs.notifyChange()}
    override fun onCallEndpointChanged(endpoint:CallEndpoint){cs.endpoint=endpoint;android.util.Log.i("PhoneBridgeTelecom","Selected endpoint type "+endpoint.endpointType);proximity();scheduleHeadset();cs.notifyChange()}
    override fun onMuteStateChanged(muted:Boolean){cs.muted=muted;cs.notifyChange()}
    override fun onCanAddCallChanged(canAddCall:Boolean){cs.canAdd=canAddCall}
    override fun onBringToForeground(showDialpad:Boolean){runCatching{startActivity(Intent(this,CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("keypad",showDialpad))}}
    override fun onSilenceRinger(){silenced=cs.entries.firstOrNull{it.incoming}?.id;stopRing()}
    private fun ruleAllows(e:Entry):Boolean=when(nm.currentInterruptionFilter){
        NotificationManager.INTERRUPTION_FILTER_ALL->true
        NotificationManager.INTERRUPTION_FILTER_PRIORITY-> e.number.isNotBlank() && runCatching{nm.matchesCallFilter(Uri.fromParts("tel",e.number,null))}.getOrDefault(false)
        else->false
    }
    private fun ring(e:Entry){
        stopRing();ringing=e.id
        val audio=getSystemService(AudioManager::class.java)
        if(!ruleAllows(e) || audio.ringerMode==AudioManager.RINGER_MODE_SILENT)return
        if(prefs.getBoolean("vibrateRing",true)) {
            val seq=if(prefs.getString("vibration","Pulse")=="Double")longArrayOf(0,200,100,200,700) else longArrayOf(0,450,850)
            vibrator.vibrate(VibrationEffect.createWaveform(seq,0),VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
        }
        if(audio.ringerMode!=AudioManager.RINGER_MODE_NORMAL)return
        val custom=prefs.getString("tone/"+e.details.accountHandle?.id,null)?:prefs.getString("tone",null)
        val uri=if(prefs.getBoolean("backgroundAudio",false))prefs.getString("videoBackground",null)?.let(Uri::parse) else null
        val requested=uri?:custom?.let(Uri::parse)?:RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone=runCatching{RingtoneManager.getRingtone(this,requested)}.getOrNull() ?: RingtoneManager.getRingtone(this,RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
        ringtone?.apply{isLooping=true;play()}
        if(prefs.getBoolean("readName",false)){
            tts=TextToSpeech(this){code-> if(code==TextToSpeech.SUCCESS && ringing==e.id)tts?.speak(e.name,TextToSpeech.QUEUE_FLUSH,null,e.id)}
        }
    }
    private fun stopRing(){ringtone?.stop();ringtone=null;if(ringing!=null)vibrator.cancel();ringing=null;tts?.stop();tts?.shutdown();tts=null}
    private fun alert(which:String){
        if(nm.currentInterruptionFilter!=NotificationManager.INTERRUPTION_FILTER_ALL)return
        if(prefs.getBoolean(which+"Vibrate",false))vibrator.vibrate(VibrationEffect.createOneShot(100,VibrationEffect.DEFAULT_AMPLITUDE))
        if(prefs.getBoolean(which+"Tone",false))runCatching{val tone=ToneGenerator(AudioManager.STREAM_VOICE_CALL,35);tone.startTone(ToneGenerator.TONE_PROP_ACK,120);timer.postDelayed({tone.release()},250)}
    }
    private var autoId=""
    private var answeredRoute: Pair<String,android.os.ParcelUuid>?=null
    private fun scheduleHeadset(){
        val e=cs.entries.singleOrNull()?.takeIf{it.incoming && !it.emergency(this)}
        val mode=prefs.getString("autoAnswer","Off")
        val headset=cs.endpoints.firstOrNull{it.endpointType in setOf(CallEndpoint.TYPE_BLUETOOTH,CallEndpoint.TYPE_WIRED_HEADSET)}
        val target=if(mode=="Speaker")cs.endpoints.firstOrNull{it.endpointType==CallEndpoint.TYPE_SPEAKER} else headset
        if(e==null || mode=="Off" || target==null){auto?.let(timer::removeCallbacks);auto=null;autoId="";return}
        if(autoId==e.id)return
        auto?.let(timer::removeCallbacks);autoId=e.id
        auto=Runnable{if(cs.entries.singleOrNull()?.id==e.id && e.incoming && target in cs.endpoints && !e.emergency(this)){
            answeredRoute=e.id to target.identifier
            e.call.answer(VideoProfile.STATE_AUDIO_ONLY)
        }}.also {timer.postDelayed(it,prefs.getInt("autoDelay",5).coerceIn(2,30)*1000L)}
    }
    private fun updateAccessories(){
        hinge.watch(cs.entries.any{it.state!=Call.STATE_DISCONNECTED})
        app.quiet.update(cs.entries.any{it.state==Call.STATE_ACTIVE || it.state==Call.STATE_HOLDING})
        PhoneWidget.refresh(this)
    }
    private val renewProximity = Runnable { acquireProximity() }
    private fun proximity(){
        val want=cs.entries.any{it.state==Call.STATE_ACTIVE && !it.isVideo} && cs.endpoint?.endpointType==CallEndpoint.TYPE_EARPIECE
        if (want && prox == null) acquireProximity() else if (!want) releaseProximity()
    }
    private fun acquireProximity() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
        val lock = prox ?: pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "PhoneBridgePhone:earpiece")
            .also { it.setReferenceCounted(false); prox = it }
        lock.acquire(600_000L)
        timer.removeCallbacks(renewProximity)
        timer.postDelayed(renewProximity, 540_000L)
    }
    private fun releaseProximity() {
        timer.removeCallbacks(renewProximity)
        prox?.let { if (it.isHeld) it.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
        prox = null
    }
    fun tone(e: Entry, digit: Char) {
        stopTone()
        e.call.playDtmfTone(digit)
        soundingCall = e.call
        timer.postDelayed(endTone, DTMF_TONE_MS)
    }
    private fun stopTone(call: Call? = null) {
        val playing = soundingCall ?: return
        if (call != null && call !== playing) return
        timer.removeCallbacks(endTone)
        soundingCall = null
        playing.stopDtmfTone()
    }
    private fun clearPresentation() {
        presentationTimer?.let(timer::removeCallbacks)
        presentationTimer = null
        desktopVisible = false
        desktopCall = null
    }
    fun desktopAlertLost() {
        val id = desktopCall ?: return
        clearPresentation()
        cs.entries.firstOrNull { it.id == id && it.incoming }?.let { e ->
            nm.cancel(e.id.hashCode())
            post(e)
        }
    }
    private fun requestDesktop(e: Entry) {
        if (desktopCall != e.id || !e.incoming) return
        val round = ++presentationRound
        if (app.localCalls?.requestPresentation(e,round) != true) {
            if (desktopVisible) desktopAlertLost() else clearPresentation()
            return
        }
        presentationTimer = Runnable { if (desktopCall == e.id && presentationRound == round) desktopAlertLost() }
            .also { timer.postDelayed(it,850) }
    }
    fun desktopShown(id: String, round: Int, shown: Boolean) {
        if (desktopCall != id || presentationRound != round) return
        val e = cs.entries.firstOrNull { it.id == id && it.incoming } ?: return
        presentationTimer?.let(timer::removeCallbacks)
        if (!shown) { desktopAlertLost(); return }
        if (!desktopVisible) {
            desktopVisible = true
            android.util.Log.i("PhoneBridgeTelecom","Incoming call displayed on desktop")
            post(e)
        }
        presentationTimer = Runnable { requestDesktop(e) }.also { timer.postDelayed(it,1500) }
    }
    private fun post(e:Entry){
        if (desktopCall == e.id && !desktopVisible) return
        val quietScreen = e.incoming && desktopCall == e.id && desktopVisible
        val id=e.id.hashCode()
        val open=PendingIntent.getActivity(this,id,Intent(this,CallActivity::class.java).setData(("phonebridgephone://call/" + e.id).toUri()),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun act(key:String)=PendingIntent.getBroadcast(this,id,Intent(this,CallAction::class.java).setAction(key).setData(("phonebridgephone://call/" + e.id).toUri()),PendingIntent.FLAG_IMMUTABLE)
        val n=Notification.Builder(this,if(e.incoming && !quietScreen)"incoming" else "ongoing").setSmallIcon(R.drawable.i_call)
            .setCategory(Notification.CATEGORY_CALL).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentTitle(e.name).setContentText(phaseLabel(e.state))
        val fullScreen = e.incoming && !quietScreen && (prefs.getString("appearance","Full screen") == "Full screen" ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        if (fullScreen) {
            val person = Person.Builder().setName(e.name).build()
            n.setFullScreenIntent(open,true)
                .setStyle(Notification.CallStyle.forIncomingCall(person,act("decline"),act("answer")))
        } else if (e.incoming) {
            n.setContentText("Incoming call")
                .addAction(Notification.Action.Builder(null,"Decline",act("decline")).build())
                .addAction(Notification.Action.Builder(null,"Answer",act("answer")).build())
        } else {
            // Telecom binds this service. An ongoing CallStyle requires a foreground service.
            n.addAction(Notification.Action.Builder(null,"End call",act("end")).build())
        }
        if(e.state==Call.STATE_ACTIVE && e.details.connectTimeMillis>0)n.setWhen(e.details.connectTimeMillis).setUsesChronometer(true)
        nm.notify(id,n.build())
    }
    override fun onDestroy(){
        stopTone()
        screeningJobs.values.toList().forEach { it.cancel() }
        clearPresentation();timer.removeCallbacksAndMessages(null);stopRing();releaseProximity()
        callbacks.keys.toList().forEach(::onCallRemoved);releaseProximity();timer.removeCallbacksAndMessages(null);stopRing();hinge.watch(false);app.quiet.update(false);cs.service=null;cs.endpoints=emptyList();cs.endpoint=null;cs.muted=false;super.onDestroy()
    }
}
class CallAction:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
    val e=(c.applicationContext as PhoneApp).calls.entries.find{it.id==i.data?.lastPathSegment}?:return
    when(i.action){"answer"->if(e.incoming)e.call.answer(VideoProfile.STATE_AUDIO_ONLY);"decline"->if(e.incoming)e.call.reject(false,null);"end"->if(!e.incoming)e.call.disconnect()}
}}
