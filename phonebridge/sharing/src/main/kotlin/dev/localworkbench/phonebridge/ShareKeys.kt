package dev.localworkbench.phonebridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object ShareKeys {
    private const val alias="phonebridge.files.agreement.v1"
    private val random=SecureRandom()
    fun randomBytes(n:Int)=ByteArray(n).also(random::nextBytes)
    fun raw(s:String):ByteArray=Base64.getUrlDecoder().decode(s)
    private val entry:KeyStore.PrivateKeyEntry by lazy {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if(!ks.containsAlias(alias)) KeyPairGenerator.getInstance("EC","AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).build())
        }.generateKeyPair()
        ks.getEntry(alias,null) as KeyStore.PrivateKeyEntry
    }
    val publicKey:String by lazy { b64(entry.certificate.publicKey.encoded) }
    val tls by lazy { BridgeSecurity.sharingTls() }
    fun mac(key:ByteArray,label:String):ByteArray=Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key,"HmacSHA256")); doFinal(("PhoneBridge files v1\n"+label).toByteArray())
    }
    @Synchronized fun pair(peer:String):ByteArray {
        require(peer.length in 100..140 && peer!=publicKey)
        val public=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(raw(peer))) as java.security.interfaces.ECPublicKey
        require(public.params.curve.field.fieldSize==256)
        val secret=KeyAgreement.getInstance("ECDH","AndroidKeyStore").run { init(entry.privateKey); doPhase(public,true); generateSecret() }
        return mac(secret,listOf(publicKey,peer).sorted().joinToString("\n"))
    }
    fun proof(key:ByteArray,label:String)=b64(mac(key,label).copyOf(16))
    fun matches(a:String,b:String)=MessageDigest.isEqual(a.toByteArray(),b.toByteArray())
    fun grant(key:ByteArray,id:String=UUID.randomUUID().toString(),pin:String=tls.second):ShareGrant {
        require(UUID.fromString(id).toString()==id)
        val slug=mac(key,"ssid/$id").hexShare().take(10).uppercase()
        return ShareGrant(id,"DIRECT-"+slug.take(2)+"-PB"+slug.drop(2),b64(mac(key,"psk/$id")).take(32),
            b64(mac(key,"token/$id")),pin,version=2).also { it.check() }
    }
}
