package ph.toms.conductor.reader

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What a stray key does on a window that has a focused text field and a button, with the window callback the app installs
 * ([ReaderWindowCallback], the same hook MainActivity.dispatchKeyEvent and every dialog use): the reader's digits and Enter reach
 * neither the field nor its editor action nor the button; a second keyboard's keys still type, as before.
 *
 * Robolectric delivers keys through Activity.dispatchKeyEvent, the view stage of the real pipeline. The input-method stage and the
 * pre-IME pass are not simulated here (there is no input method in a unit test), which is why the app also takes the keys in the
 * pre-IME pass (Modifier.readerKeys) and why this stays on the phone checklist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReaderKeyRoutingTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val devices = FakeKeyboardDevices()
    private val reader = KeyboardWedgeCardReader(devices, scope)
    private val taps = mutableListOf<CardTap>()

    @After fun tearDown() = scope.cancel()

    private class Screen(val activity: Activity, val field: EditText, val button: Button) {
        var editorActions = 0
        var clicks = 0
    }

    private fun screen(): Screen {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val field = EditText(activity).apply { setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_DONE }
        val button = Button(activity).apply { text = "Save"; isFocusableInTouchMode = true }
        activity.setContentView(LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; addView(field); addView(button) })
        val s = Screen(activity, field, button)
        field.setOnEditorActionListener { _, _, _ -> s.editorActions++; true }
        button.setOnClickListener { s.clicks++ }
        val window = activity.window
        window.callback = ReaderWindowCallback(window.callback) { ReaderKeySink { reader.offer(it) } }
        scope.launch { reader.taps.collect { taps += it } }
        reader.start()
        return s
    }

    /** Real android.view.KeyEvents with the device id, scan code and times a USB keyboard gives. */
    private fun press(s: Screen, device: Int, keyCode: Int, scanCode: Int, at: Long) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            s.activity.window.callback.dispatchKeyEvent(KeyEvent(at, at + if (action == KeyEvent.ACTION_UP) 4 else 0, action, keyCode, 0, 0, device, scanCode))
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun typeUid(s: Screen, device: Int, hex: String, start: Long = SystemClock.uptimeMillis()) {
        val scan = mapOf('0' to 11, '1' to 2, '2' to 3, '3' to 4, '4' to 5, '5' to 6, '6' to 7, '7' to 8, '8' to 9, '9' to 10, 'A' to 30, 'B' to 48, 'C' to 46, 'D' to 32, 'E' to 18, 'F' to 33)
        var at = start
        for (c in hex) {
            val kc = if (c.isDigit()) KeyEvent.KEYCODE_0 + (c - '0') else KeyEvent.KEYCODE_A + (c - 'A')
            press(s, device, kc, scan.getValue(c), at)
            at += 8
        }
        press(s, device, KeyEvent.KEYCODE_ENTER, 28, at)
    }

    @Test fun `a card tapped while a text field has focus types nothing and submits nothing, and is one tap`() {
        val s = screen()
        s.field.requestFocus()
        assertTrue(s.field.hasFocus())
        warmUp(s, 3) // so a leaked first digit would show (see warmUp)
        typeUid(s, FakeKeyboardDevices.READER, "363AD875")
        assertEquals("", s.field.text.toString())
        assertEquals(0, s.editorActions)
        assertEquals(1, taps.size)
    }

    @Test fun `a card tapped while a button has focus does not press it`() {
        val s = screen()
        s.button.requestFocus()
        assertTrue(s.button.hasFocus())
        typeUid(s, FakeKeyboardDevices.READER, "363AD875")
        assertEquals(0, s.clicks)
        assertEquals(1, taps.size)
    }

    @Test fun `a stray Enter from the reader on its own reaches no field and no button`() {
        val s = screen()
        s.field.requestFocus()
        press(s, FakeKeyboardDevices.READER, KeyEvent.KEYCODE_ENTER, 28, SystemClock.uptimeMillis())
        assertEquals(0, s.editorActions)
        s.button.requestFocus()
        press(s, FakeKeyboardDevices.READER, KeyEvent.KEYCODE_ENTER, 28, SystemClock.uptimeMillis() + 1_000)
        assertEquals(0, s.clicks)
        assertTrue(taps.isEmpty())
    }

    /**
     * Robolectric drops the first key typed into a freshly focused field even with no reader hook at all (seen with a throwaway probe
     * test, not committed), so one warm-up key goes first and the field is compared after it.
     */
    private fun warmUp(s: Screen, device: Int) {
        press(s, device, KeyEvent.KEYCODE_SPACE, 57, SystemClock.uptimeMillis() - 10_000)
        s.field.setText("")
    }

    @Test fun `keys from another keyboard still type and Enter still submits, as without the reader`() {
        val s = screen()
        s.field.requestFocus()
        warmUp(s, 3)
        typeUid(s, 3, "36")
        assertEquals("36", s.field.text.toString())
        // TextView may run the editor action on both the Enter down and up; what matters is that it is reached at all.
        assertTrue(s.editorActions >= 1)
        assertTrue(taps.isEmpty())
    }

    @Test fun `with the reader unplugged its old device id types again, like any keyboard`() {
        val s = screen()
        devices.ids.value = emptySet()
        s.field.requestFocus()
        warmUp(s, FakeKeyboardDevices.READER)
        typeUid(s, FakeKeyboardDevices.READER, "36")
        assertEquals("36", s.field.text.toString())
    }
}
