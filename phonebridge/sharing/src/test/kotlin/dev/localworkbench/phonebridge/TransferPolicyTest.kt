package dev.localworkbench.phonebridge

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class TransferPolicyTest {
    private val good=TransferConditions(65,true,0,256*MIB,false)
    private val policy=TransferPolicy(minBattery=40,chargeFromMiB=16,reserveMiB=128)
    @Test fun conditionsIncludeEqualityBoundariesAndUnknownBattery(){
        assertNull(policy.hold(good.copy(battery=40,free=128*MIB),16*MIB))
        assertNotNull(policy.hold(good.copy(battery=null),1))
        assertNotNull(policy.hold(good.copy(battery=39),1))
        assertNull(policy.hold(good.copy(charging=false),16*MIB-1))
        assertNotNull(policy.hold(good.copy(charging=false),16*MIB))
        assertNotNull(policy.hold(good.copy(free=128*MIB-1),1))
        assertNull(policy.hold(good.copy(thermal=1),1))
        assertNotNull(policy.hold(good.copy(thermal=2),1))
        assertNull(policy.copy(pauseHot=false).hold(good.copy(thermal=4),1))
        assertNotNull(policy.hold(good.copy(metered=true),1))
        assertNull(policy.copy(unmetered=false).hold(good.copy(metered=true),1))
        assertFalse(policy.copy(overnightEnd=policy.overnightStart).valid())
    }
    @Test fun localWindowsCrossMidnightAndDaylightChanges(){
        val zone=ZoneId.of("Europe/Berlin")
        fun t(s:String)=Instant.parse(s).toEpochMilli()
        fun window(s:String)=policy.nextWindow(t(s),zone)
        assertEquals(t("2026-03-28T21:00:00Z"),window("2026-03-28T21:00:00Z"))
        assertEquals(t("2026-03-29T04:59:59Z"),window("2026-03-29T04:59:59Z"))
        assertEquals(t("2026-03-29T20:00:00Z"),window("2026-03-29T05:00:00Z"))
        assertEquals(t("2026-10-25T01:30:00Z"),window("2026-10-25T01:30:00Z"))
        val repeated=policy.copy(overnightStart=135,overnightEnd=140)
        assertEquals(t("2026-10-25T01:15:00Z"),repeated.nextWindow(t("2026-10-25T00:50:00Z"),zone))
        val gap=policy.copy(overnightStart=150,overnightEnd=185)
        assertEquals(t("2026-03-29T01:00:00Z"),gap.nextWindow(t("2026-03-29T00:55:00Z"),zone))
        val day=policy.copy(overnightStart=8*60,overnightEnd=12*60)
        assertEquals(t("2026-10-26T07:00:00Z"),day.nextWindow(t("2026-10-25T12:00:00Z"),zone))
    }
    @Test fun dueTimesAndPrioritySurviveSerialization(){
        val target=QueueTarget(QueueDestination.PHONE,"saved-key","Phone")
        fun row(id:String,created:Long,priority:QueuePriority)=QueuedTransfer(id,target,"a",100,created,priority,QueueTiming.AT,at=300)
        val entries=listOf(row("c",1,QueuePriority.LOW),row("b",2,QueuePriority.HIGH),row("a",1,QueuePriority.HIGH))
        val persisted=wire.decodeFromString<List<QueuedTransfer>>(wire.encodeToString(entries))
        assertEquals(listOf("a","b","c"),persisted.sortedWith(queueOrder).map{it.id})
        assertEquals(300L,entries.first().due(200,policy))
        assertEquals(400L,entries.first().copy(retryAt=400).due(200,policy))
        assertTrue(target.trusted(Prefs(shareContacts=listOf(ShareContact("saved-key","Renamed")))))
        val pc=QueueTarget(QueueDestination.DESKTOP,"pc","PC","pc","pin")
        assertFalse(pc.trusted(Prefs(peers=listOf(Peer("pc","PC","",1,"different")))))
        assertEquals(TransferPolicy(),wire.decodeFromString<Prefs>("{}").transferPolicy)
    }
}
