package dev.localworkbench.phone

import android.Manifest.permission.CAMERA
import android.app.PictureInPictureParams
import android.content.*
import android.content.res.Configuration
import android.hardware.camera2.*
import android.graphics.Rect
import android.media.AudioManager
import android.os.*
import android.telecom.*
import android.util.Rational
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*

class CallActivity:ComponentActivity(){
    val app get()=application as PhoneApp
    var cameraGranted by mutableStateOf(false)
    var pip by mutableStateOf(false)
    var initialKeys by mutableStateOf(false)
    val camera=registerForActivityResult(ActivityResultContracts.RequestPermission()){cameraGranted=it}
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState)
        enableEdgeToEdge();volumeControlStream=AudioManager.STREAM_VOICE_CALL;cameraGranted=granted(CAMERA)
        initialKeys=intent.getBooleanExtra("keypad",false);choose(intent)
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePip() }
        setContent { PhoneTheme { CallScreen(this) } }
    }
    private fun choose(i:Intent) {
        val id = i.data?.lastPathSegment
        if (id != null && app.calls.entries.any { it.id == id }) app.calls.select(id)
        else if (i.component?.className == dev.localworkbench.telecomipc.CallWire.CALL_SCREEN) finish()
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);choose(intent);initialKeys=intent.getBooleanExtra("keypad",false)}
    override fun onKeyDown(k:Int,e:KeyEvent):Boolean{
        val call=app.calls.current()
        if(call?.incoming==true && k in listOf(KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.KEYCODE_VOLUME_DOWN)){
            if(k==KeyEvent.KEYCODE_VOLUME_UP && app.book.prefs.getBoolean("volumeAnswer",false))call.call.answer(VideoProfile.STATE_AUDIO_ONLY)
            else app.calls.service?.onSilenceRinger()
            return true
        }
        return super.onKeyDown(k,e)
    }
    private fun pipParams(): PictureInPictureParams {
        val active = app.calls.current()?.state == Call.STATE_ACTIVE
        val bounds = Rect()
        return PictureInPictureParams.Builder().apply {
            setAspectRatio(Rational(4, 3))
            setAutoEnterEnabled(active && app.book.prefs.getBoolean("floating", true))
            if (window.decorView.getGlobalVisibleRect(bounds)) setSourceRectHint(bounds)
        }.build()
    }
    fun updatePip() {
        if (packageManager.hasSystemFeature("android.software.picture_in_picture") && !isFinishing)
            setPictureInPictureParams(pipParams())
    }
    fun minimize() {
        if (app.book.prefs.getBoolean("floating",true) && packageManager.hasSystemFeature("android.software.picture_in_picture") &&
            runCatching { enterPictureInPictureMode(pipParams()) }.getOrDefault(false)) return
        moveTaskToBack(true)
    }
    override fun onPictureInPictureModeChanged(value:Boolean,config:Configuration){super.onPictureInPictureModeChanged(value,config);pip=value}
}
@Composable fun CallScreen(a: CallActivity) {
    val entry = a.app.calls.current()
    LaunchedEffect(entry?.id, entry?.state) { a.updatePip() }
    if (entry == null) { LaunchedEffect(Unit) { a.finish() }; return }
    val style = rememberPhoneStyle(a.app.book.prefs, calls = true)
    val video = entry.isVideo && entry.call.videoCall != null
    PhoneStyleSurface(a, style, showBackdrop = !video && !a.pip, carrierVideo = video,
        unavailable = { a.app.calls.message = "Background unavailable. Choose another file in Call screen style." }) {
        key(entry.id) { LiveCallContent(a, entry, style, video) }
    }
}

@Composable private fun LiveCallContent(a: CallActivity, e: Entry, style: DialerStyle, video: Boolean) {
    val app = a.app
    val s = app.calls
    val revision = s.revision
    val d = e.details
    var tray by remember { mutableStateOf("") }
    LaunchedEffect(a.initialKeys) { if (a.initialKeys) { tray = "Keypad"; a.initialKeys = false } }
    var localCamera by remember(e.id){mutableStateOf(false)};var front by remember(e.id){mutableStateOf(true)}
    var desiredCam by remember(e.id){mutableStateOf(false)}
    LaunchedEffect(a.cameraGranted){if(a.cameraGranted && desiredCam){localCamera=true;desiredCam=false}}
    fun camera(){if (app.localCalls?.desktopVideoEnabled == true) {
        s.message="The SIM provider has no PC camera input"; return
    };if(localCamera)localCamera=false else if(a.cameraGranted)localCamera=true else {desiredCam=true;a.camera.launch(CAMERA)}}
    var seconds by remember(e.id){mutableLongStateOf(0)}
    LaunchedEffect(e.id,e.state,d.connectTimeMillis){while(e.state==Call.STATE_ACTIVE && d.connectTimeMillis>0){seconds=((System.currentTimeMillis()-d.connectTimeMillis)/1000).coerceAtLeast(0);delay(500)}}
    val keyguard = a.getSystemService(android.app.KeyguardManager::class.java)
    var unlocked by remember { mutableStateOf(!keyguard.isDeviceLocked) }
    DisposableEffect(a) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { unlocked = !keyguard.isDeviceLocked && intent.action != Intent.ACTION_SCREEN_OFF }
        }
        a.registerReceiver(receiver, IntentFilter().apply { addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }, Context.RECEIVER_NOT_EXPORTED)
        onDispose { a.unregisterReceiver(receiver) }
    }
    val callerNumber = e.number
    val showNote = unlocked && e.incoming && callerNumber.isNotBlank() && !e.emergency(a)
    val contactNote by key(callerNumber,showNote) { produceState("", callerNumber, showNote) {
        if (showNote) value = withContext(Dispatchers.IO) {
            runCatching { app.book.journal.incoming(app.book.relatedNumbers(callerNumber)) }.getOrDefault("")
        }
    } }
    val prefs=app.book.prefs
    BackHandler(enabled=!a.pip){if(tray.isNotEmpty())tray="" else a.minimize()}
    if (video) VideoSurfaces(a, e, localCamera && a.cameraGranted && app.localCalls?.desktopVideoEnabled != true, front)
    if (a.pip) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Text(e.name + "  " + if (e.state == Call.STATE_ACTIVE) elapsedLabel(seconds) else phaseLabel(e.state),
                Modifier.background(Color.Black.copy(alpha = .7f), RoundedCornerShape(10.dp)).padding(6.dp),
                color = Color.White, maxLines = 1)
        }
        return
    }
    val state = CallFaceState(name = e.name, number = e.number, state = e.state, photo = d.contactPhotoUri?.toString(),
        reputation = remember(e.number, e.screening) {
            val screened = e.screening
            if (screened == null) app.book.reputation(e.number)
            else screened.reason.takeIf { it.isNotBlank() }?.let {
                Reputation(if (screened.score > 0) "$it · Risk ${screened.score}/100" else it, if (screened.score >= 65) 1 else 0)
            }
        }, contactNote = if (showNote) contactNote else "", seconds = seconds, muted = s.muted,
        video = video, offeredVideo = e.isVideo, cameraOn = localCamera, canHold = d.can(Call.Details.CAPABILITY_HOLD),
        canVideo = e.call.videoCall != null && (d.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_TX) || d.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX)),
        canReply = d.can(Call.Details.CAPABILITY_RESPOND_VIA_TEXT), calls = s.entries.size,
        compact = prefs.getString("callLayout", "Portrait") == "Compact",
        swipeAnswer = prefs.getString("answerGesture", "Tap") == "Swipe", message = s.message)
    CallFace(state, style) { action ->
        val videoState = if (app.localCalls?.desktopVideoEnabled == true) VideoProfile.STATE_RX_ENABLED else VideoProfile.STATE_BIDIRECTIONAL
        when (action) {
            CallControl.MINIMIZE -> a.minimize()
            CallControl.CALLS -> tray = "Calls"
            CallControl.ANSWER -> if (e.incoming) e.call.answer(VideoProfile.STATE_AUDIO_ONLY)
            CallControl.ANSWER_VIDEO -> if (e.incoming) e.call.answer(videoState)
            CallControl.DECLINE, CallControl.VOICEMAIL -> if (e.incoming) e.call.reject(false, null)
            CallControl.SILENCE -> s.service?.onSilenceRinger()
            CallControl.REPLY -> tray = "Quick replies"
            CallControl.END -> e.call.disconnect()
            CallControl.MUTE -> s.service?.setMuted(!s.muted)
            CallControl.KEYPAD -> tray = "Keypad"
            CallControl.AUDIO -> tray = "Audio"
            CallControl.VIDEO -> s.requestVideo(e, videoState)
            CallControl.HOLD -> if (e.state == Call.STATE_HOLDING) e.call.unhold() else e.call.hold()
            CallControl.MORE -> tray = "More"
            CallControl.CAMERA -> camera()
            CallControl.FLIP -> front = !front
            CallControl.CLEAR_MESSAGE -> s.message = ""
        }
    }
    when(tray){
        "Audio"->Options("Call audio",s.endpoints.map{endpoint->
            (endpoint.endpointName.toString()+if(s.endpoint?.identifier==endpoint.identifier)" · Current" else "") to {s.route(endpoint)}
        }+listOf("Adjust volume" to {a.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,AudioManager.ADJUST_SAME,AudioManager.FLAG_SHOW_UI)})){tray=""}
        "Calls"->Options("Calls",s.entries.map{call->call.name+" · "+phaseLabel(call.state) to {s.select(call.id);if(call.state==Call.STATE_HOLDING && call.details.can(Call.Details.CAPABILITY_HOLD))call.call.unhold()}}){tray=""}
        "Quick replies"->Options("Decline with a message",prefs.getString("replies","I can’t talk right now.\nI’ll call you back.").orEmpty().lines().filter{it.isNotBlank()}.map{txt->txt to {if(e.incoming)e.call.reject(true,txt)}}){tray=""}
        "Keypad" -> {
            val generation = e.keypadGeneration
            key(generation, unlocked) {
                CallKeypad(style, tone = { digit ->
                    s.current() === e && e.keypadGeneration == generation && s.dtmf(e, digit)
                }, close = { tray = "" }, profiles = if (unlocked) app.dtmfProfiles else null,
                    active = e.state == Call.STATE_ACTIVE && s.service != null)
            }
        }
        "More"->Options("Call controls",buildList{
            if (video) add("Call keypad" to { tray = "Keypad" })
            if(s.canAdd)add("Add call" to {a.startActivity(Intent(a,MainActivity::class.java).setAction(Intent.ACTION_DIAL))})
            if(s.entries.size>1)add("Switch calls" to {tray="Calls"})
            if(d.can(Call.Details.CAPABILITY_SWAP_CONFERENCE))add("Swap conference calls" to {e.call.swapConference()})
            if(e.call.conferenceableCalls.isNotEmpty())e.call.conferenceableCalls.forEach{other->add("Merge with "+(other.details.contactDisplayName?:"other call") to {e.call.conference(other)})}
            else if(d.can(Call.Details.CAPABILITY_MERGE_CONFERENCE))add("Merge conference" to {e.call.mergeConference()})
            e.call.children.forEach{child->val label=child.details.contactDisplayName?:child.details.handle?.schemeSpecificPart?:"Participant"
                if(child.details.can(Call.Details.CAPABILITY_SEPARATE_FROM_CONFERENCE))add("Separate $label" to {child.splitFromConference()})
                if(child.details.can(Call.Details.CAPABILITY_DISCONNECT_FROM_CONFERENCE))add("End $label" to {child.disconnect()})}
            if(e.call.isRttActive)add("Open real-time text" to {tray="RTT"})
            else if(d.can(Call.Details.CAPABILITY_REMOTE_PARTY_SUPPORTS_RTT))add("Request real-time text" to {e.call.sendRttRequest()})
            if(video)add("Switch to voice" to {e.call.videoCall?.sendSessionModifyRequest(VideoProfile(VideoProfile.STATE_AUDIO_ONLY))})
            if(app.recording.available)add((if(app.recording.callId==e.id)"Stop recording" else "Record this call") to {if(app.recording.callId==e.id)app.recording.stop(e.id) else if(!app.recording.start(e))s.message="Carrier audio recording unavailable"})
            add("Call volume" to {a.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,AudioManager.ADJUST_SAME,AudioManager.FLAG_SHOW_UI)})
            add("Minimize call" to {a.minimize()})
        }){tray=""}
        "RTT"->RttPanel(e){tray=""}
    }
    s.upgrades[e.id]?.let{requested->Options("Change call video",listOf("Accept requested video" to {e.call.videoCall?.sendSessionModifyResponse(if(app.localCalls?.desktopVideoEnabled == true) VideoProfile(requested.videoState and VideoProfile.STATE_RX_ENABLED) else requested);s.upgrades.remove(e.id)},"Keep current call" to {e.call.videoCall?.sendSessionModifyResponse(VideoProfile(e.details.videoState));s.upgrades.remove(e.id)})){ }}
    s.rttRequests[e.id]?.let{id->Options("Real-time text request",listOf("Accept" to {e.call.respondToRttRequest(id,true);s.rttRequests.remove(e.id);tray="RTT"},"Decline" to {e.call.respondToRttRequest(id,false);s.rttRequests.remove(e.id)})){ }}
    s.waits[e.id]?.let{digits->Options("Send remaining digits?",listOf("Send $digits" to {e.call.postDialContinue(true);s.waits.remove(e.id)},"Cancel" to {e.call.postDialContinue(false);s.waits.remove(e.id)})){ }}
    if(e.state==Call.STATE_SELECT_PHONE_ACCOUNT)Options("Choose a calling SIM",a.lines().map{line->line.label to {e.call.phoneAccountSelected(line.handle,false)}}){ }
}
@Composable private fun RttPanel(e:Entry,close:()->Unit){
    var read by remember(e.id){mutableStateOf("")};var input by remember{mutableStateOf("")};val rtt=e.call.rttCall
    LaunchedEffect(rtt){if(rtt!=null)while(isActive){val text=withContext(Dispatchers.IO){runCatching{rtt.readImmediately()}.getOrNull()};if(text!=null)read=(read+text).takeLast(8000);delay(180)}}
    AlertDialog(onDismissRequest=close,title={Text("Real-time text")},text={Column{Text(read);OutlinedTextField(input,{new->
        val prefix=input.commonPrefixWith(new);val delta="\b".repeat(input.length-prefix.length)+new.substring(prefix.length)
        if(runCatching{rtt?.write(delta)}.isSuccess)input=new
    },label={Text("Type to the other caller")})}},confirmButton={TextButton(onClick=close){Text("Done")}})
}
@Composable fun VideoSurfaces(a:CallActivity,e:Entry,transmit:Boolean,front:Boolean){
    val video=e.call.videoCall?:return
    val owner=androidx.lifecycle.compose.LocalLifecycleOwner.current
    var resumed by remember{mutableStateOf(owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))}
    DisposableEffect(owner){val ob=androidx.lifecycle.LifecycleEventObserver{_,_->resumed=owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)}
        owner.lifecycle.addObserver(ob);onDispose{owner.lifecycle.removeObserver(ob)}}
    val camera=remember(front,transmit,resumed){
        if(!transmit || !resumed || !a.granted(CAMERA))null else runCatching{
            val m=a.getSystemService(CameraManager::class.java)
            val want=if(front)CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            m.cameraIdList.firstOrNull{m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==want}
        }.getOrNull()
    }
    DisposableEffect(video,camera){video.setCamera(camera);if(camera!=null)video.requestCameraCapabilities();onDispose{runCatching{video.setCamera(null)}}}
    Box(Modifier.fillMaxSize()){
        key(video){CarrierSurface(false,Modifier.fillMaxSize()){a.app.display.phoneSurface(e.id,video,it)}}
        if(a.app.previewCallId==e.id) Text("Incoming video on desktop",Modifier.align(Alignment.Center),color=Color.White)
        if(camera!=null)key(video){CarrierSurface(true,Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars).padding(top=54.dp,end=12.dp).size(95.dp,144.dp)){video.setPreviewSurface(it)}}
    }
}
@Composable private fun CarrierSurface(overlay:Boolean,modifier:Modifier,assign:(Surface?)->Unit){
    val current by rememberUpdatedState(assign)
    AndroidView(factory={ctx->SurfaceView(ctx).apply {setZOrderMediaOverlay(overlay);holder.addCallback(object:SurfaceHolder.Callback{
        override fun surfaceCreated(h:SurfaceHolder){current(h.surface)}
        override fun surfaceChanged(h:SurfaceHolder,f:Int,w:Int,height:Int){current(h.surface)}
        override fun surfaceDestroyed(h:SurfaceHolder){current(null)}
    })}},modifier=modifier,onRelease={current(null)})
}
