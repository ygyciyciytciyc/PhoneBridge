package dev.localworkbench.phonebridge
import org.junit.Assert.*
import org.junit.Test

class PersonalSharingTest {
    @Test fun upgradeIsOptInAndSecurityDoesNotLeakAcrossFeatures() {
        val old=wire.decodeFromString<Prefs>("{}").personal
        for(m in PersonalMode.entries) { assertFalse(old.enabled(m));assertFalse(old.locked(m)) }
        val on=old.switch(PersonalMode.LOCATION,true,false).switch(PersonalMode.PIN,true,true)
            .switch(PersonalMode.SYNC,true,true)
        assertTrue(on.enabled(PersonalMode.PIN));assertTrue(on.locked(PersonalMode.LOCATION))
        assertTrue(on.locked(PersonalMode.CLIP));assertFalse(on.enabled(PersonalMode.SYNC))
        assertFalse(on.locked(PersonalMode.CONTACT));assertFalse(on.enabled(PersonalMode.CONTACT))
        assertFalse(on.switch(PersonalMode.CLIP,false,true).locked(PersonalMode.SYNC))
        assertEquals(on,wire.decodeFromString<PersonalPrefs>(wire.encodeToString(on)))
    }
    @Test fun pinsAcceptMapProvidersWithoutOpeningUnknownLinks() {
        assertEquals("https://maps.app.goo.gl/example",MapPin.from("Meeting place\nhttps://maps.app.goo.gl/example"))
        for(link in listOf("https://www.google.de/maps/place/Test","https://goo.gl/maps/abc","geo:12.4,-45.1?q=Test","https://www.openstreetmap.org/?mlat=1"))assertTrue(link,MapPin.valid(link))
        for(link in listOf("https://google.com.example.org/maps/place/Test","https://maps.google.com@else.example/maps","https://goo.gl/search","http://maps.google.com","file:///tmp/location","geo:NaN,0","geo:0,181"))assertFalse(link,MapPin.valid(link))
        assertNull(MapPin.from("an ordinary file share"))
    }
    @Test fun locationExpiresEvenOfflineAndStopCannotBeUndoneByALateHeartbeat() {
        var time=100L
        val lease=LocationLease { time };lease.start(60_000)
        time+=32_000;assertEquals(28_000L,lease.remaining())
        lease.limitTo(120_000);assertEquals(28_000L,lease.remaining())
        lease.limitTo(3000);time+=3000;assertEquals(0L,lease.remaining())
        lease.limitTo(60_000);assertEquals(0L,lease.remaining())
        lease.start(60_000);lease.revoke();lease.limitTo(10_000);assertEquals(0L,lease.remaining())
    }
    @Test fun durationCoordinatesCardsAndClipboardHaveBoundaries() {
        assertTrue(PersonalLimits.minutes(1));assertTrue(PersonalLimits.minutes(1440))
        assertFalse(PersonalLimits.minutes(0));assertFalse(PersonalLimits.minutes(1441))
        assertTrue(PersonalLimits.point(-90.0,180.0));assertFalse(PersonalLimits.point(0.0,Double.NaN))
        assertTrue(ContactCard(phone="+12025550123").valid());assertFalse(ContactCard().valid())
        assertFalse(ContactCard(note="a".repeat(501)).valid())
        assertTrue(PersonalLimits.clip("x".repeat(24576)));assertFalse(PersonalLimits.clip("é".repeat(12289)))
        assertFalse(PersonalLimits.clip(""))
    }
}
