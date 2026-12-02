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
    private fun requestOpen() {
        if(app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)return
        val channel="file-verification"
        notifications.createNotificationChannel(NotificationChannel(channel,"File verification",NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null,null);enableVibration(false)
        })
        val intent=Intent(app,ShareExperienceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open=PendingIntent.getActivity(app,108,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notifications.notify(108,Notification.Builder(app,channel).setSmallIcon(dev.localworkbench.sharing.R.drawable.share_link).setContentTitle("Verify sharing in PhoneBridge")
            .setContentText("Open PhoneBridge to continue.").setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setContentIntent(open).setAutoCancel(true).build())
    }

    suspend fun verify(title:String,details:String,binding:String):Boolean=withContext(Dispatchers.Main.immediate) {
        if(operation!=null || !available())return@withContext false
        val challenge=("PhoneBridge file approval\n"+UUID.randomUUID()+"\n"+binding).toByteArray()
        val work=async(start=CoroutineStart.LAZY) {
            try { withTimeoutOrNull(60_000) {
                if(foreground.value==null)requestOpen()
                val activity=foreground.filterNotNull().first()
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
        operation=work;pending.value=title
        try {work.await()} catch(e:CancellationException){currentCoroutineContext().ensureActive();false}
        catch(_:Exception){false}
        finally {presenter=null;operation=null;pending.value=null;notifications.cancel(108)}
    }
}
