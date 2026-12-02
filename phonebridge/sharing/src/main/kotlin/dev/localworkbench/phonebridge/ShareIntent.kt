package dev.localworkbench.phonebridge

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process

data class ShareSelection(val uris: List<Uri>, val text: String?) {
    companion object {
        fun read(context: Context, intent: Intent): ShareSelection {
            require(intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)
            val uris = linkedSetOf<Uri>()
            intent.clipData?.let { clip ->
                checkFileCount(clip.itemCount,SHARE_MAX_FILES)
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
            }
            if (intent.action == Intent.ACTION_SEND) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
            else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { checkFileCount(it.size,SHARE_MAX_FILES); uris.addAll(it) }
            checkFileCount(uris.size,SHARE_MAX_FILES)
            require(uris.all {
                it.scheme == "content" && intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
                    context.checkUriPermission(it, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            })
            return ShareSelection(uris.toList(), intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
        }
    }

    /** Rebuild a received share with just the URI read grants the user supplied. */
    fun applyTo(intent: Intent, mime: String?) {
        intent.action = if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND
        intent.type = mime ?: "*/*"
        if (uris.isNotEmpty()) {
            intent.clipData = ClipData.newRawUri("Shared file", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (uris.size == 1) intent.putExtra(Intent.EXTRA_STREAM, uris.first())
            // Both PhoneBridge targets read ClipData. Do not parcel a large list twice across Binder.
            else if (uris.size <= LEGACY_FILE_LIMIT) intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        if (text != null) intent.putExtra(Intent.EXTRA_TEXT, text)
    }
}
