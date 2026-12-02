package dev.localworkbench.phonebridge

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class CompanionAccessibilityService: AccessibilityService() {
    private val app get()=application as Bridge
    private var takeoverUntil=0L
    private var pkg=""
    private var actions=emptySet<String>()
    private var observed:String?=null
    private val handler=android.os.Handler(android.os.Looper.getMainLooper())
    private val samsungTimer by lazy { SamsungCallTimer(app) { rootInActiveWindow } }
    private var callChanges: Job? = null
    private val expire=Runnable { observed?.let(app.calls::removeObservation);observed=null }
    private val supported=mapOf("com.samsung.android.incallui" to "cellular","com.samsung.android.dialer" to "cellular")+VoipCallManager.providers
    private val controls=mapOf("call.answer" to setOf("answer_button","accept_call_button","accept_call","accept_button"),
        "call.reject" to setOf("reject_button","decline_call_button","decline_call","decline_button"),
        "call.hangup" to setOf("end_call_button","hangup_button","end_call","end_call_btn"))
    override fun onServiceConnected() {
        app.access=this
        callChanges?.cancel()
        callChanges=app.scope.launch { app.calls.live.collect { samsungTimer.changed() } }
        app.refresh()
    }
    override fun onInterrupt() { actions=emptySet(); samsungTimer.stop() }
    override fun onDestroy() {callChanges?.cancel();samsungTimer.stop();handler.removeCallbacks(expire);expire.run();app.access=null;super.onDestroy()}
    override fun onAccessibilityEvent(e:AccessibilityEvent) {
        if(!app.prefs.value.accessibility || !app.link.authenticated) return
        val current=e.packageName?.toString()?:return
        if(current !in supported) return
        if (current == SamsungCallTimer.PACKAGE) samsungTimer.changed()
        if(e.eventType==AccessibilityEvent.TYPE_TOUCH_INTERACTION_START || e.eventType==AccessibilityEvent.TYPE_VIEW_CLICKED) {
            takeoverUntil=SystemClock.elapsedRealtime()+30_000; actions=emptySet(); return
        }
        pkg=current
        if(getSystemService(KeyguardManager::class.java).isDeviceLocked) { actions=emptySet(); return }
        val root=rootInActiveWindow?:return
        if(root.packageName?.toString()!=pkg) return
        actions=controls.keys.filter { find(root,it)!=null }.toSet()
        val provider=supported[pkg]?:return
        if(provider=="cellular" && (app.localDialer.selected || !app.prefs.value.calls) || provider!="cellular" && !app.prefs.value.voip)return
        if(actions.isEmpty()) { if(observed!=null) {handler.removeCallbacks(expire);handler.postDelayed(expire,1500)};return }
        handler.removeCallbacks(expire)
        val incoming="call.answer" in actions && "call.reject" in actions
        if(!incoming && "call.hangup" !in actions)return
        fun label(vararg names:String)=names.asSequence().flatMap { root.findAccessibilityNodeInfosByViewId("$pkg:id/$it").asSequence() }
            .firstOrNull { it.isVisibleToUser && !it.text.isNullOrBlank() }?.text?.toString()?.take(100)
        val number=label("phone_number","caller_number")?.takeIf { it.matches(Regex("[+0-9 ()-]{3,48}")) }
        val name=label("contact_name","caller_name","call_participant_name")
        val existing=app.calls.live.value.values.filter { it.provider==provider }.singleOrNull()
        if (provider=="cellular" && !incoming && existing==null) return
        // Samsung also exposes End call while dialing. Keep the network phase until its timer runs.
        val phase = when {
            incoming -> Phase.INCOMING
            provider == "cellular" -> existing!!.state
            else -> Phase.ACTIVE
        }
        val key="ui:"+pkg
        if(observed!=null && observed!=key) expire.run()
        if(existing!=null && number!=null && existing.number!=null && !android.telephony.PhoneNumberUtils.compare(number,existing.number))return
        if(existing==null && app.calls.live.value.values.any { it.provider==provider })return
        if(existing==null && number==null && name==null)return
        val session=(existing?:CallSession(number=number,provider=provider,direction=if(incoming)"incoming" else "unknown",state=phase))
            .copy(state=phase,contactName=existing?.contactName?:name,number=existing?.number?:number,
                capabilities=(existing?.capabilities.orEmpty()+actions.map { it.removePrefix("call.") }).distinct())
        app.calls.observe(key,session,provider=="cellular" && app.controller.emergencyOrUnknown(session.number))
        observed=key
        app.link.send(Frame("device.accessibility",obj("provider" to provider,"actions" to ids(actions))))
    }
    private fun find(root:AccessibilityNodeInfo,type:String):AccessibilityNodeInfo? =
        controls[type].orEmpty().flatMap { root.findAccessibilityNodeInfosByViewId("$pkg:id/$it") }
            .filter { it.isEnabled && it.isVisibleToUser && it.isClickable }.distinct().singleOrNull()
    fun act(type:String,s:CallSession):Boolean {
        if(!app.prefs.value.accessibility || !app.link.authenticated || SystemClock.elapsedRealtime()<takeoverUntil ||
            getSystemService(KeyguardManager::class.java).isDeviceLocked || supported[pkg]!=s.provider ||
            app.calls.live.value.values.count { it.provider==s.provider }!=1 || type !in actions || app.calls.protected(s.id)) return false
        val root=rootInActiveWindow?:return false
        return root.packageName?.toString()==pkg && find(root,type)?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true
    }
}
