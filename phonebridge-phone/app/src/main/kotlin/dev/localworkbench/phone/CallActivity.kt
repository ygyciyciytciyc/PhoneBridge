package dev.localworkbench.phone

import android.Manifest.permission.CAMERA
import android.app.PictureInPictureParams
import android.content.*
import android.content.res.Configuration
import android.hardware.camera2.*
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.telecom.*
import android.util.Rational
import android.view.*
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
        setContent { PhoneTheme { CallScreen(this) } }
    }
    private fun choose(i:Intent) {
        val id = i.data?.lastPathSegment
        if (id != null && app.calls.entries.any { it.id == id }) app.calls.selected = id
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
    fun minimize(){if(app.book.prefs.getBoolean("floating",true) && packageManager.hasSystemFeature("android.software.picture_in_picture")){
        if(runCatching{enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(4,3)).build())}.getOrDefault(false))return
    };moveTaskToBack(true)}
    override fun onPictureInPictureModeChanged(value:Boolean,config:Configuration){super.onPictureInPictureModeChanged(value,config);pip=value}
    override fun onUserLeaveHint(){super.onUserLeaveHint();if(app.calls.current()?.state==Call.STATE_ACTIVE && app.book.prefs.getBoolean("floating",true))minimize()}
}
@Composable fun RoundControl(icon:Int,name:String,color:Color=Color.White.copy(alpha=.14f),active:Boolean=true,action:()->Unit){
    Column(Modifier.widthIn(min=65.dp),horizontalAlignment=Alignment.CenterHorizontally){
        Box(Modifier.size(55.dp).clip(CircleShape).background(color).clickable(enabled=active,onClick=action),contentAlignment=Alignment.Center){Glyph(icon,name,Color.White.copy(alpha=if(active)1f else .4f),24)}
        Text(name,Modifier.padding(top=4.dp),fontSize=12.sp,color=Color.White.copy(alpha=if(active).92f else .5f),textAlign=TextAlign.Center,maxLines=2)
    }
}
@Composable fun CallScreen(a:CallActivity){
    val app=a.app;val s=app.calls;val e=s.current()
    if(e==null){LaunchedEffect(Unit){a.finish()};return}
    val rev=s.revision;val d=e.details
    var tray by remember(e.id){mutableStateOf(if(a.initialKeys)"Keypad" else "")}
    var localCamera by remember(e.id){mutableStateOf(false)};var front by remember(e.id){mutableStateOf(true)}
    var desiredCam by remember(e.id){mutableStateOf(false)}
    LaunchedEffect(a.cameraGranted){if(a.cameraGranted && desiredCam){localCamera=true;desiredCam=false}}
    fun camera(){if (app.localCalls?.desktopVideoEnabled == true) {
        s.message="The SIM provider has no PC camera input"; return
    };if(localCamera)localCamera=false else if(a.cameraGranted)localCamera=true else {desiredCam=true;a.camera.launch(CAMERA)}}
    val video=e.isVideo && e.call.videoCall!=null
    var seconds by remember(e.id){mutableLongStateOf(0)}
    LaunchedEffect(e.id,e.state,d.connectTimeMillis){while(e.state==Call.STATE_ACTIVE && d.connectTimeMillis>0){seconds=((System.currentTimeMillis()-d.connectTimeMillis)/1000).coerceAtLeast(0);delay(500)}}
    val prefs=app.book.prefs
    BackHandler(enabled=!a.pip){if(tray.isNotEmpty())tray="" else a.minimize()}
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xff26364d),Color(0xff111e30),Color(0xff0a1828))))){
        if(video){VideoSurfaces(a,e,localCamera && a.cameraGranted && app.localCalls?.desktopVideoEnabled != true,front)}
        else CallBackground(prefs.getString("videoBackground",null),prefs.getString("photoBackground",null))
        if(a.pip){Text(e.name+"  "+if(e.state==Call.STATE_ACTIVE)elapsedLabel(seconds) else phaseLabel(e.state),Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(.6f)).padding(8.dp),color=Color.White);return@Box}
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal=20.dp,vertical=12.dp),horizontalAlignment=Alignment.CenterHorizontally){
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                TextButton(onClick={a.minimize()}){Text("Minimize",color=Color.White)}
                if(s.entries.size>1)TextButton(onClick={tray="Calls"}){Text("Calls (${s.entries.size})",color=Color.White)}
                if(video)TextButton(onClick={tray="More"}){Text("More",color=Color.White)}
            }
            if(!video){
                Spacer(Modifier.weight(.35f))
                if(e.incoming || prefs.getString("callLayout","Portrait")=="Portrait")Photo(d.contactPhotoUri?.toString(),e.name,if(e.incoming)104 else 76)
                Spacer(Modifier.height(18.dp))
                Text(e.name,color=Color.White,fontWeight=FontWeight.SemiBold,fontSize=34.sp,maxLines=2,textAlign=TextAlign.Center)
                val reputation=app.book.reputation(e.number)
                if(reputation!=null)Text(reputation.label+(if(reputation.level>0)" · Spam warning" else ""),color=if(reputation.level>0)Color(0xffffb48c) else Color.White)
                Text(if(e.state==Call.STATE_ACTIVE)elapsedLabel(seconds) else phaseLabel(e.state),color=Color.White.copy(.8f),fontSize=18.sp)
                if(e.name!=e.number && e.number.isNotBlank())Text(e.number,color=Color.White.copy(.7f))
            }else{Text(e.name+" · "+elapsedLabel(seconds),Modifier.align(Alignment.Start).background(Color.Black.copy(.55f),RoundedCornerShape(12.dp)).padding(9.dp),color=Color.White)}
            Spacer(Modifier.weight(1f))
            if(s.message.isNotBlank())TextButton(onClick={s.message=""}){Text(s.message,color=Color.White)}
            if(e.incoming){
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly){
                    RoundControl(R.drawable.i_hang,"Decline",Red){e.call.reject(false,null)}
                    if(prefs.getString("answerGesture","Tap")=="Swipe"){
                        val threshold=with(LocalDensity.current){42.dp.toPx()}
                        var dx by remember{mutableFloatStateOf(0f)}
                        Box(Modifier.height(70.dp).width(138.dp).clip(CircleShape).background(Green).pointerInput(e.id){detectHorizontalDragGestures(onDragStart={dx=0f},onDragEnd={if(dx>threshold && e.incoming)e.call.answer(VideoProfile.STATE_AUDIO_ONLY)}){change,v->dx+=v;change.consume()}},contentAlignment=Alignment.Center){Text("Swipe to answer →",color=Color.White)}
                    }else RoundControl(R.drawable.i_call,"Answer",Green){e.call.answer(VideoProfile.STATE_AUDIO_ONLY)}
                    if(e.isVideo)RoundControl(R.drawable.i_video,"Answer video",Blue){e.call.answer(if(app.localCalls?.desktopVideoEnabled == true) VideoProfile.STATE_RX_ENABLED else VideoProfile.STATE_BIDIRECTIONAL)}
                }
                Row{TextButton(onClick={s.service?.onSilenceRinger()}){Text("Silence",color=Color.White)}
                    if(d.can(Call.Details.CAPABILITY_RESPOND_VIA_TEXT))TextButton(onClick={tray="Quick replies"}){Text("Reply",color=Color.White)}
                    TextButton(onClick={e.call.reject(false,null)}){Text("To voicemail",color=Color.White)}}
            }else{
                if(!video){
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly){
                        RoundControl(R.drawable.i_mic,if(s.muted)"Unmute" else "Mute",if(s.muted)Blue else Color.White.copy(.14f)){s.service?.setMuted(!s.muted)}
                        RoundControl(R.drawable.i_keypad,"Keypad"){tray="Keypad"}
                        RoundControl(R.drawable.i_speaker,"Audio"){tray="Audio"}
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly){
                        RoundControl(R.drawable.i_video,"Video",active=e.call.videoCall!=null && (d.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_TX) || d.can(Call.Details.CAPABILITY_SUPPORTS_VT_LOCAL_RX))){s.requestVideo(e, if(app.localCalls?.desktopVideoEnabled == true) VideoProfile.STATE_RX_ENABLED else VideoProfile.STATE_BIDIRECTIONAL)}
                        RoundControl(R.drawable.i_pause,if(e.state==Call.STATE_HOLDING)"Resume" else "Hold",active=d.can(Call.Details.CAPABILITY_HOLD)){if(e.state==Call.STATE_HOLDING)e.call.unhold()else e.call.hold()}
                        RoundControl(R.drawable.i_more,"More"){tray="More"}
                    }
                }else{Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly){
                    RoundControl(R.drawable.i_video,if(localCamera)"Camera off" else "Camera on"){camera()}
                    RoundControl(R.drawable.i_mic,if(s.muted)"Unmute" else "Mute"){s.service?.setMuted(!s.muted)}
                    RoundControl(R.drawable.i_video,"Flip camera",active=localCamera){front=!front}
                    RoundControl(R.drawable.i_speaker,"Audio"){tray="Audio"}
                }}
                Spacer(Modifier.height(18.dp));RoundControl(R.drawable.i_hang,"End call",Red){e.call.disconnect()}
            }
        }
    }
    when(tray){
        "Audio"->Options("Call audio",s.endpoints.map{endpoint->
            (endpoint.endpointName.toString()+if(s.endpoint?.identifier==endpoint.identifier)" · Current" else "") to {s.route(endpoint)}
        }+listOf("Adjust volume" to {a.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,AudioManager.ADJUST_SAME,AudioManager.FLAG_SHOW_UI)})){tray=""}
        "Calls"->Options("Calls",s.entries.map{call->call.name+" · "+phaseLabel(call.state) to {s.selected=call.id;if(call.state==Call.STATE_HOLDING && call.details.can(Call.Details.CAPABILITY_HOLD))call.call.unhold()}}){tray=""}
        "Quick replies"->Options("Decline with a message",prefs.getString("replies","I can’t talk right now.\nI’ll call you back.").orEmpty().lines().filter{it.isNotBlank()}.map{txt->txt to {if(e.incoming)e.call.reject(true,txt)}}){tray=""}
        "Keypad"->AlertDialog(onDismissRequest={tray=""},title={Text("Call keypad")},text={Column{listOf("123","456","789","*0#").forEach{row->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly){row.forEach{ch->TextButton(onClick={s.dtmf(e,ch)}){Text(ch.toString(),fontSize=25.sp)}}}}}},confirmButton={TextButton(onClick={tray=""}){Text("Done")}})
        "More"->Options("Call controls",buildList{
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
@Composable private fun CallBackground(video:String?,photo:String?){
    val ctx=androidx.compose.ui.platform.LocalContext.current
    if(!video.isNullOrBlank())AndroidView(factory={VideoView(it).apply{setVideoURI(Uri.parse(video));setOnPreparedListener{p->p.isLooping=true;p.setVolume(0f,0f);start()}}},modifier=Modifier.fillMaxSize(),onRelease={it.stopPlayback()})
    else if(!photo.isNullOrBlank())AndroidView(factory={android.widget.ImageView(it).apply{scaleType=android.widget.ImageView.ScaleType.CENTER_CROP;setImageURI(Uri.parse(photo));alpha=.47f}},modifier=Modifier.fillMaxSize())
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
