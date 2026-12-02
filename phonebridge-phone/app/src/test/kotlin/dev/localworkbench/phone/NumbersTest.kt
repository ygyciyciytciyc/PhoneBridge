package dev.localworkbench.phone

import org.junit.Assert.*
import org.junit.Test

class NumbersTest {
    @Test fun supportsInternationalPostDialAndUnicodeDigits() {
        assertEquals("+491705550184,2;3",dialString("+49 (170) 555-0184,٢;3"))
        assertEquals("*#06#",dialString("*#06#"))
        assertEquals("12",dialString("1+2"))
        assertEquals(128,dialString("7".repeat(180)).length)
    }
    @Test fun keypadPredictsNamesAndPartialNumbers() {
        assertEquals("356343", t9("Élodie"))
        assertTrue(matchPerson("Élodie", "+49 170 555 0184", "356"))
        assertTrue(matchPerson("Élodie", "+49 170 555 0184", "555-01"))
        assertFalse(matchPerson("Élodie", "+49 170 555 0184", "X555"))
    }
    @Test fun displaysConnectedDuration() {
        assertEquals("0:00", elapsedLabel(-1))
        assertEquals("12:09", elapsedLabel(729))
        assertEquals("1:00:01", elapsedLabel(3601))
    }
}
