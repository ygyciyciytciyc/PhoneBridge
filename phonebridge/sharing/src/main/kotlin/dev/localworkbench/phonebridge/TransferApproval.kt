package dev.localworkbench.phonebridge

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import kotlin.coroutines.resume

/** One user-authenticated Keystore signature authorizes one operation on this handset. */
class TransferApproval(private val app: SharingApplication) {
    private val foreground=MutableStateFlow<androidx.activity.ComponentActivity?>(null)
    private var presenter:androidx.activity.ComponentActivity?=null
    private var operation:Deferred<Boolean>?=null
    val pending=MutableStateFlow<String?>(null)
    val notificationOperation=MutableStateFlow<String?>(null)
    private val biometrics get()=app.getSystemService(BiometricManager::class.java)
    private val notifications get()=app.getSystemService(NotificationManager::class.java)

    fun available()=biometrics.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)==BiometricManager.BIOMETRIC_SUCCESS
    fun resumed(activity:androidx.activity.ComponentActivity){foreground.value=activity}
    fun isResumed(activity:androidx.activity.ComponentActivity)=foreground.value===activity
    fun paused(activity:androidx.activity.ComponentActivity){if(foreground.value===activity)foreground.value=null}
    fun stopped(activity:androidx.activity.ComponentActivity){if(presenter===activity)cancel()}
    fun cancel(){operation?.cancel()}

    private fun signingOperation():Pair<Signature,PublicKey> {
        val alias="phonebridge.files.biometric.v1"
        val store=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
        fun make():Pair<Signature,PublicKey>{
            if(!store.containsAlias(alias)) {
                val spec=KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256)
                    .setUserAuthenticationRequired(true).setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG)
                    .setInvalidatedByBiometricEnrollment(true).build()
                KeyPairGenerator.getInstance("EC","AndroidKeyStore").apply {initialize(spec)}.generateKeyPair()
            }
            val key=store.getEntry(alias,null) as KeyStore.PrivateKeyEntry
            return Signature.getInstance("SHA256withECDSA").apply {initSign(key.privateKey)} to key.certificate.publicKey
        }
        return try {make()} catch(_:KeyPermanentlyInvalidatedException){store.deleteEntry(alias);make()}
    }
    private fun requestOpen(operation:String?,title:String) {
        if(app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        val channel=if(operation==null)"file-verification" else BackgroundFileNotices.APPROVAL
        if(operation!=null)BackgroundFileNotices.channels(app)
        else notifications.createNotificationChannel(NotificationChannel(channel,"File verification",NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null,null);enableVibration(false)
        })
        val open=if(operation!=null)FileApprovalActivity.action(app,operation) else PendingIntent.getActivity(app,108,
            Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if(operation!=null)android.util.Log.i("PhoneBridgeFiles","Posting biometric-only approval notification")
        notifications.notify(108,Notification.Builder(app,channel).setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link).setContentTitle(if(operation==null)"Verify sharing in PhoneBridge" else title)
            .setContentText(if(operation==null)"Open PhoneBridge to continue." else "Tap to verify with your biometric.").setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setContentIntent(open).setAutoCancel(true).apply { if(operation!=null)addAction(Notification.Action.Builder(null,"Verify",open).build()) }.build())
    }

    suspend fun verify(title:String,details:String,binding:String,fromNotification:Boolean=false):Boolean=withContext(Dispatchers.Main.immediate) {
        if(operation!=null || !available())return@withContext false
        val challenge=("PhoneBridge file approval\n"+UUID.randomUUID()+"\n"+binding).toByteArray()
        val ticket=if(fromNotification)UUID.randomUUID().toString() else null
        val work=async(start=CoroutineStart.LAZY) {
            try { withTimeoutOrNull(60_000) {
                if(ticket!=null || foreground.value==null)requestOpen(ticket,title)
                val activity=foreground.filterNotNull().first { if(ticket==null)it !is FileApprovalActivity else it is FileApprovalActivity && it.intent.getStringExtra("operation")==ticket }
                val (signer,public)=withContext(Dispatchers.IO){signingOperation()}
                if(activity!==foreground.value || activity.isFinishing || activity.isDestroyed)return@withTimeoutOrNull false
                presenter=activity
                suspendCancellableCoroutine { wait ->
                    val signal=CancellationSignal()
                    fun finish(ok:Boolean) { if(wait.isActive)wait.resume(ok) }
                    val prompt=BiometricPrompt.Builder(activity).setTitle(title).setSubtitle(details.take(110))
                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                        .setNegativeButton("Cancel",activity.mainExecutor){_,_->finish(false)}.build()
                    wait.invokeOnCancellation { signal.cancel() }
                    android.util.Log.i("PhoneBridgeFiles","Showing system biometric prompt")
                    prompt.authenticate(BiometricPrompt.CryptoObject(signer),signal,activity.mainExecutor,object:BiometricPrompt.AuthenticationCallback(){
                        override fun onAuthenticationError(code:Int,message:CharSequence){finish(false)}
                        override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){
                            if(!wait.isActive)return
                            val valid=runCatching {
                                val authenticated=result.cryptoObject?.signature ?:return@runCatching false
                                if(authenticated!==signer)return@runCatching false
                                authenticated.update(challenge)
                                val proof=authenticated.sign()
                                Signature.getInstance("SHA256withECDSA").run {initVerify(public);update(challenge);verify(proof)}
                            }.getOrDefault(false)
                            if(valid)android.util.Log.i("PhoneBridgeFiles","Verified one transfer-operation signature")
                            finish(valid)
                        }
                    })
                }
            }==true } catch(e:CancellationException){throw e} catch(_:Exception){false}
        }
        operation=work;pending.value=title;notificationOperation.value=ticket
        try {work.await()} catch(e:CancellationException){currentCoroutineContext().ensureActive();false}
        catch(_:Exception){false}
        finally {presenter=null;operation=null;pending.value=null;notificationOperation.value=null;notifications.cancel(108)}
    }
}
