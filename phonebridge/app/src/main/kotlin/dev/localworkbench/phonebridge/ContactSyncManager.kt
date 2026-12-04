package dev.localworkbench.phonebridge

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.RawContacts
import android.provider.ContactsContract.Data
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
    fun edit(p: JsonObject) {
        val id = p.s("id").toLongOrNull()?.takeIf { it > 0 } ?: error("Invalid contact")
        val numberId = p.s("dataId").toLongOrNull()?.takeIf { it > 0 }
        val name = p.s("name").trim()
        val number = p.s("number").trim()
        val original = p.s("originalNumber")
        val oldName = p.s("originalName")
        require(name.isNotEmpty() && name.length <= 256 && number.length <= 64 &&
            p.s("lookup").isNotEmpty() && p.l("updatedAt") > 0)
        if (number != original) require(number.matches(Regex("""[+0-9*#(),. xX;-]+""")) && number.any(Char::isDigit))
        val contact = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI,id)
        val ops = arrayListOf(ContentProviderOperation.newAssertQuery(contact)
            .withValue(ContactsContract.Contacts.LOOKUP_KEY,p.s("lookup"))
            .withValue(ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,p.l("updatedAt"))
            .withExpectedCount(1).build())
        val writable = "contact_id=? AND mimetype=? AND is_read_only=0"
        val rawIds = mutableSetOf<Long>()
        val names = if (name != oldName || (numberId == null && number != original)) {
            resolver.query(Data.CONTENT_URI,arrayOf(Data._ID,Data.RAW_CONTACT_ID,StructuredName.DISPLAY_NAME),
                writable,arrayOf(id.toString(),StructuredName.CONTENT_ITEM_TYPE),null)?.use { c ->
                buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getLong(1), c.getString(2))) }
            }.orEmpty()
        } else emptyList()
        // An aggregate can contain multiple source names. Refuse an ambiguous edit.
        val source = names.singleOrNull { it.third == oldName } ?: names.singleOrNull()
        if (name != oldName) {
            requireNotNull(source) { "Contact has no unique editable name" }
            rawIds += source.second
            ops += ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Data.CONTENT_URI,source.first))
                .withSelection(writable,arrayOf(id.toString(),StructuredName.CONTENT_ITEM_TYPE))
                .withValue(StructuredName.DISPLAY_NAME,name).withExpectedCount(1).build()
        }
        if (number != original && numberId != null) {
            val uri = ContentUris.withAppendedId(Data.CONTENT_URI,numberId)
            val where = "$writable AND data1=?"
            val args = arrayOf(id.toString(),Phone.CONTENT_ITEM_TYPE,original)
            val raw = resolver.query(uri,arrayOf(Data.RAW_CONTACT_ID),where,args,null)?.use { c ->
                if (c.moveToFirst()) c.getLong(0) else null
            } ?: error("Phone number changed")
            rawIds += raw
            ops += ContentProviderOperation.newUpdate(uri).withSelection(where,args)
                .withValue(Phone.NUMBER,number).withExpectedCount(1).build()
        } else if (number != original) {
            require(original.isEmpty() && source != null) { "Sync contacts before editing" }
            rawIds += source.second
            ops += ContentProviderOperation.newAssertQuery(Phone.CONTENT_URI)
                .withSelection("contact_id=?",arrayOf(id.toString())).withExpectedCount(0).build()
            ops += ContentProviderOperation.newInsert(Data.CONTENT_URI).withValue(Data.RAW_CONTACT_ID,source.second)
                .withValue(Data.MIMETYPE,Phone.CONTENT_ITEM_TYPE).withValue(Phone.TYPE,Phone.TYPE_OTHER)
                .withValue(Phone.NUMBER,number).build()
        }
        for (raw in rawIds) ops.add(1,ContentProviderOperation.newAssertQuery(ContentUris.withAppendedId(RawContacts.CONTENT_URI,raw))
            .withValue(RawContacts.RAW_CONTACT_IS_READ_ONLY,0).withValue(RawContacts.CONTACT_ID,id).withExpectedCount(1).build())
        resolver.applyBatch(ContactsContract.AUTHORITY, ops)
    }
    suspend fun rows(assets: suspend (Uri,Int,String)->String?):Map<String,JsonObject> {
        val country=region(); val phones=mutableMapOf<String,MutableList<JsonObject>>()
        resolver.query(Phone.CONTENT_URI,arrayOf(Phone.CONTACT_ID,Phone.NUMBER,Phone.TYPE,Phone.LABEL,Phone._ID),null,null,null)?.use { c->
            while(c.moveToNext()) {
                val raw=c.getString(1)?:continue
                val label=Phone.getTypeLabel(app.resources,c.getInt(2),c.getString(3)).toString()
                phones.getOrPut(c.getString(0)){mutableListOf()}.add(obj("raw" to raw,"normalized" to normalized(raw,country),"label" to label,"dataId" to c.getString(4)))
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
