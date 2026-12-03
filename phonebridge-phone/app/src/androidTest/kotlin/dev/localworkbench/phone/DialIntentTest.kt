package dev.localworkbench.phone

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class) class DialIntentTest {
    @Test fun launcherOffersRedialAndTypingStartsANewNumber() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val app=ctx.applicationContext as PhoneApp
        val prefs=app.book.prefs
        val saved=prefs.getString("lastDial",null)
        val stamp=prefs.getLong("lastDialAt",0)
        try {
            prefs.edit().putString("lastDial","+1").putLong("lastDialAt",Long.MAX_VALUE).commit()
            val intent=Intent(ctx,MainActivity::class.java).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                scenario.onActivity { a ->
                    assertEquals("+1",a.dial)
                }
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_9)
                scenario.onActivity { a ->
                    assertEquals("9",a.dial)
                    a.appendDigits("4"); assertEquals("94",a.dial)
                    assertEquals("+1",prefs.getString("lastDial",""))
                    a.call("")
                    a.focusNumberEditor(true)
                    a.editNumber(a.dialEntry.copy(selection = TextRange(2)))
                    a.editNumber(TextFieldValue("+18", TextRange(3)))
                    assertEquals("8", a.dial)
                    a.call("")
                    a.editNumber(a.dialEntry.copy(selection = TextRange(2)))
                    a.editNumber(TextFieldValue("+", TextRange(1)))
                    assertEquals("", a.dial)
                    assertTrue(app.calls.entries.isEmpty())
                }
            }
        } finally { prefs.edit().putString("lastDial",saved).putLong("lastDialAt",stamp).commit() }
    }

    @Test fun telIntentPrefillsWithoutCalling() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val intent=Intent(Intent.ACTION_DIAL,Uri.parse("tel:5550137"),ctx,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            scenario.onActivity { a ->
                assertEquals("Keypad",a.page)
                assertEquals("5550137",a.dial)
                assertTrue(a.app.calls.entries.isEmpty())
            }
        }
    }
}
