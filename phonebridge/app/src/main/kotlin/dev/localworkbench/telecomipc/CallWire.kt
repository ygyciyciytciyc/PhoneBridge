package dev.localworkbench.telecomipc

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Process

/** Wire contract for the optional on-device service. Both APKs build independently. */
object CallWire {
    const val PHONE = "dev.localworkbench.phone"
    const val COMPANION = "dev.localworkbench.phonebridge"
    const val SERVICE = "dev.localworkbench.phone.LocalCallService"
    const val CALL_SCREEN = "dev.localworkbench.phone.CompanionCallScreen"
    const val PERMISSION = "dev.localworkbench.phone.permission.LOCAL_CALLS"
    const val VERSION = 1
    const val SUBSCRIBE = 1
    const val STATE = 2
    const val COMMAND = 3
    const val RESULT = 4
    const val POLICY = 5
    const val EVENT = 6
    const val UNSUBSCRIBE = 7
    const val FRAME = 8
    const val FRAME_RECEIVED = 9
    const val PRESENTATION = 10
    const val SPAM_STATE = 11
    const val SPAM_CAPABILITY = "spamManagement"
    val spamCommands = setOf("spam.get", "spam.option", "spam.rule", "spam.removeSource", "spam.check",
        "spam.import.begin", "spam.import.chunk", "spam.import.commit", "spam.import.cancel")
    // Optional name of the paired PC's connected hands-free endpoint in SUBSCRIBE and POLICY.
    const val VOICE_ENDPOINT = "voiceEndpoint"

    fun message(kind: Int, session: String, reply: Messenger? = null, fields: Bundle.() -> Unit = {}): Message =
        Message.obtain(null, kind).apply {
            arg1 = VERSION
            replyTo = reply
            data = Bundle().apply { putString("session", session); fields() }
        }

    fun trustedUid(context: Context, uid: Int, expectedPackage: String): Boolean {
        if (uid < 0) return false
        val pm = context.packageManager
        return try {
            pm.getPackageUid(expectedPackage, 0) == uid &&
                pm.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
