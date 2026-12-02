package dev.localworkbench.phonebridge

import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.TelephonyManager
import com.google.i18n.phonenumbers.PhoneNumberUtil
import kotlinx.serialization.json.*
import java.util.Locale

class ContactSyncManager(private val app:Bridge, private val resolver:android.content.ContentResolver=app.contentResolver) {
    private val nub=PhoneNumberUtil.getInstance()
    private fun region()=runCatching { app.getSystemService(TelephonyManager::class.java).networkCountryIso }
        .getOrNull()?.ifBlank { null }?.uppercase(Locale.ROOT)?:Locale.getDefault().country
    fun normalized(raw:String,country:String)=runCatching {
        val n=nub.parse(raw,country); if(nub.isPossibleNumber(n)) nub.format(n,PhoneNumberUtil.PhoneNumberFormat.E164) else raw
    }.getOrDefault(raw)
    fun ringtoneUris():List<String> = resolver.query(ContactsContract.Contacts.CONTENT_URI,
        arrayOf(ContactsContract.Contacts.CUSTOM_RINGTONE),"custom_ringtone IS NOT NULL",null,null)?.use { c->
        buildSet { while(c.moveToNext()) c.getString(0)?.let(::add) }.toList() }.orEmpty()
    suspend fun rows(assets: suspend (Uri,Int,String)->String?):Map<String,JsonObject> {
        val country=region(); val phones=mutableMapOf<String,MutableList<JsonObject>>()
        resolver.query(Phone.CONTENT_URI,arrayOf(Phone.CONTACT_ID,Phone.NUMBER,Phone.TYPE,Phone.LABEL),null,null,null)?.use { c->
            while(c.moveToNext()) {
                val raw=c.getString(1)?:continue
                val label=Phone.getTypeLabel(app.resources,c.getInt(2),c.getString(3)).toString()
                phones.getOrPut(c.getString(0)){mutableListOf()}.add(obj("raw" to raw,"normalized" to normalized(raw,country),"label" to label))
            }
        } ?: error("Contacts provider unavailable")
        val out=linkedMapOf<String,JsonObject>()
        resolver.query(ContactsContract.Contacts.CONTENT_URI,arrayOf("_id","lookup","display_name","starred",
            "photo_thumb_uri","custom_ringtone","contact_last_updated_timestamp"),null,null,"_id")?.use { c->
            while(c.moveToNext()) {
                val id=c.getString(0); val photo=c.getString(4)?.let { assets(Uri.parse(it),512*1024,"contact-photo") }
                out[id]=obj("id" to id,"lookup" to c.getString(1),"name" to c.getString(2),"favorite" to (c.getInt(3)!=0),
                    "numbers" to JsonArray(phones[id].orEmpty()),"photo" to photo,"ringtone" to c.getString(5),"updatedAt" to c.getLong(6))
            }
        } ?: error("Contacts provider unavailable")
        return out
    }
}
