package dev.localworkbench.phonebridge

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

internal const val MIB = 1024L * 1024
@Serializable enum class QueuePriority(val label:String) { LOW("Low"), NORMAL("Normal"), HIGH("High") }
@Serializable enum class QueueTiming(val label:String) { READY("When ready"), AT("At a time"), OVERNIGHT("Overnight") }

@Serializable data class TransferPolicy(
    val minBattery:Int = 0, val chargeFromMiB:Long = 0, val reserveMiB:Long = 0,
    val pauseHot:Boolean = true, val unmetered:Boolean = true, val preferWired:Boolean = false,
    val overnightStart:Int = 22*60, val overnightEnd:Int = 7*60, val queueSavedSends:Boolean=false
) {
    fun valid() = minBattery in 0..100 && chargeFromMiB in 0..1048576 &&
        reserveMiB in 0..1048576 && overnightStart in 0..1439 && overnightEnd in 0..1439 && overnightStart!=overnightEnd

    fun hold(device:TransferConditions, bytes:Long):String? = when {
        pauseHot && device.thermal >= PowerManager.THERMAL_STATUS_MODERATE -> "Waiting for the phone to cool"
        minBattery>0 && (device.battery ?: -1)<minBattery -> "Waiting for at least $minBattery% battery"
        chargeFromMiB>0 && bytes>=chargeFromMiB*MIB && !device.charging -> "Waiting for charging"
        device.free<reserveMiB*MIB -> "Waiting for $reserveMiB MiB of free phone storage"
        unmetered && device.metered -> "Waiting for an unmetered transfer connection"
        else -> null
    }

    /** The window follows civil time, including overnight spans and daylight-saving changes. */
    fun nextWindow(now:Long, zone:ZoneId=ZoneId.systemDefault()):Long {
        val instant=Instant.ofEpochMilli(now)
        val local=instant.atZone(zone)
        fun inside(minute:Int) = if(overnightStart<overnightEnd) minute in overnightStart until overnightEnd
                                 else minute>=overnightStart || minute<overnightEnd
        if(inside(local.hour*60+local.minute))return now
        // During a clock overlap a local start can occur twice. A gap can also jump into a window.
        val starts=buildList {
            for(offset in 0L..2L){
                val date=local.toLocalDate().plusDays(offset).atTime(overnightStart/60,overnightStart%60)
                zone.rules.getValidOffsets(date).forEach{add(date.toInstant(it))}
            }
            zone.rules.nextTransition(instant)?.let{transition->
                val after=transition.dateTimeAfter
                if(inside(after.hour*60+after.minute))add(transition.instant)
            }
        }
        return starts.filter{it.isAfter(instant)}.min().toEpochMilli()
    }
}

data class TransferConditions(val battery:Int?, val charging:Boolean, val thermal:Int, val free:Long, val metered:Boolean)
internal fun SharingApplication.transferConditions(metered:Boolean):TransferConditions {
    val battery=registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level=battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1) ?: -1
    val scale=battery?.getIntExtra(BatteryManager.EXTRA_SCALE,0) ?: 0
    return TransferConditions(if(scale>0 && level>=0)level*100/scale else null,
        getSystemService(BatteryManager::class.java).isCharging,
        getSystemService(PowerManager::class.java).currentThermalStatus,
        StatFs(filesDir.path).availableBytes,metered)
}
internal fun checkReceiveSpace(policy:TransferPolicy, remaining:Long) {
    val available=StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    require(available-remaining>=policy.reserveMiB*MIB) { "More free storage is needed on the receiving phone" }
}

/** Shared over the authenticated desktop link. The desktop needs eligibility, not raw battery or thermal history. */
fun SharingApplication.desktopQueueConditions(metered:Boolean=false):kotlinx.serialization.json.JsonObject {
    val policy=prefs.value.transferPolicy
    val state=transferConditions(metered)
    val now=System.currentTimeMillis()
    return obj("hold" to (policy.hold(state,0) ?: ""), "free" to (state.free-policy.reserveMiB*MIB).coerceAtLeast(0),
        "chargeFrom" to (if(!state.charging)policy.chargeFromMiB*MIB else 0L),
        "overnight" to (policy.nextWindow(now)==now), "unmetered" to policy.unmetered)
}
