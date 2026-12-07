package ph.toms.conductor.reader

import java.util.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ph.toms.conductor.domain.ApprovedCards
import ph.toms.conductor.nfc.toUidHex

/** A keyboard reader that a test plugs in and unplugs. */
class FakeKeyboardDevices(initial: Set<Int> = setOf(READER)) : KeyboardReaderDevices {
    val ids = MutableStateFlow(initial)
    override val readerIds: StateFlow<Set<Int>> = ids
    companion object { const val READER = 7 }
}

/**
 * Types like a reader: each key is a down and an up, [gap] ms apart. Scan codes are the Linux key codes a USB keyboard reports (what
 * the app reads first). [useScanCodes] false sends Android key codes only, as a key injected by software arrives.
 */
class KeyTyper(var device: Int = FakeKeyboardDevices.READER, var at: Long = 1_000, var gap: Long = 8, var useScanCodes: Boolean = true) {
    private val scan = mapOf(
        '0' to 11, '1' to 2, '2' to 3, '3' to 4, '4' to 5, '5' to 6, '6' to 7, '7' to 8, '8' to 9, '9' to 10,
        'A' to 30, 'B' to 48, 'C' to 46, 'D' to 32, 'E' to 18, 'F' to 33, 'G' to 34, 'X' to 45, 'Z' to 44, ' ' to 57, '.' to 52,
    )
    private fun keyCode(c: Char) = when (c) {
        in '0'..'9' -> 7 + (c - '0')
        in 'A'..'Z' -> 29 + (c - 'A')
        ' ' -> 62
        else -> 0
    }

    /** Down and up for one character. Lower case is sent as the same key with Shift off, which is what a keyboard does. */
    fun keys(c: Char): List<ReaderKey> {
        val u = c.uppercaseChar()
        val sc = if (useScanCodes) scan[u] ?: 0 else 0
        val kc = keyCode(u)
        val down = ReaderKey(device, true, kc, sc, at)
        at += gap
        val up = ReaderKey(device, false, kc, sc, at)
        return listOf(down, up)
    }

    fun shift(down: Boolean): ReaderKey = ReaderKey(device, down, 59, if (useScanCodes) 42 else 0, at)

    fun enter(): List<ReaderKey> {
        val down = ReaderKey(device, true, 66, if (useScanCodes) 28 else 0, at)
        at += gap
        return listOf(down, ReaderKey(device, false, 66, if (useScanCodes) 28 else 0, at)).also { at += gap }
    }

    fun read(text: String): List<ReaderKey> = text.flatMap { keys(it).also { at += gap } } + enter()
}

class KeyboardWedgeCardReaderTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val devices = FakeKeyboardDevices()
    private val logged = mutableListOf<String>()
    private val reader = KeyboardWedgeCardReader(devices, scope, clock = { 42L }, log = { logged += it })
    private val taps = mutableListOf<CardTap>()
    private val typer = KeyTyper()

    init {
        scope.launch { reader.taps.collect { taps += it } }
        reader.start()
    }

    @After fun tearDown() = scope.cancel()

    private fun type(keys: List<ReaderKey>): List<Boolean> = keys.map { reader.offer(it) }

    private fun uidHexes() = taps.map { it.uid.toUidHex() }

    // ---- what is a card

    @Test fun `8, 14 and 20 digits are a 4, 7 and 10-byte UID in the byte order typed`() {
        type(typer.read("363AD875"))
        type(typer.read("01020304050607"))
        type(typer.read("0102030405060708090A"))
        assertEquals(listOf("36:3A:D8:75", "01:02:03:04:05:06:07", "01:02:03:04:05:06:07:08:09:0A"), uidHexes())
        assertEquals(listOf(4, 7, 10), taps.map { it.uid.size })
        assertTrue(taps.all { it.source == ReaderKind.KEYBOARD && it.atMillis == 42L })
        assertEquals(ReaderStatus.Ready, reader.status.value)
    }

    @Test fun `lower and upper case give the same UID, with or without Shift around the letters`() {
        type(typer.read("363ad875"))
        type(listOf(typer.shift(true)) + typer.read("363AD875").dropLast(2) + listOf(typer.shift(false)) + typer.enter())
        assertEquals(listOf("36:3A:D8:75", "36:3A:D8:75"), uidHexes())
    }

    @Test fun `the UID reaches the boarding logic in the app's one convention, the same the server and Return Machine use`() {
        type(typer.read("01020304050607"))
        val text = taps.single().toCardRead().uidHex
        assertEquals("01:02:03:04:05:06:07", text)
        assertEquals("01020304050607", ApprovedCards.normalizeUid(text))
    }

    @Test fun `a remapped layout does not change the UID, because the physical key is read, not the key code`() {
        // Under the Android French layout the key that types "a" on a US keyboard (scan code 30) reports KEYCODE_Q (45), and Caps Lock
        // or a number row layout can change the digits' key codes too. The reader's keys keep their scan codes, so the UID is the same.
        var at = 7_000L
        fun k(sc: Int, kc: Int) = listOf(ReaderKey(7, true, kc, sc, at), ReaderKey(7, false, kc, sc, at + 4)).also { at += 8 }
        val q = 45 // KEYCODE_Q
        // 3 6 3 A D 8 7 5, with the A key reporting KEYCODE_Q and the digits reporting key codes for other characters
        val seq = k(4, 8) + k(7, 9) + k(4, 8) + k(30, q) + k(32, 32) + k(9, 7) + k(8, 16) + k(6, 13) + k(28, 66)
        type(seq)
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
    }

    @Test fun `key codes alone, without scan codes, still read`() {
        typer.useScanCodes = false
        type(typer.read("363AD875"))
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
    }

    @Test fun `the keypad digits and the keypad Enter read as well`() {
        val keys = "36".map { it } // top row
        var at = 5_000L
        fun k(sc: Int, kc: Int) = listOf(ReaderKey(7, true, kc, sc, at), ReaderKey(7, false, kc, sc, at + 4)).also { at += 8 }
        // 3 6 on the keypad (KP3 = 81, KP6 = 77), then 3 A D 8 7 5 on the top row, then keypad Enter (96)
        val seq = k(81, 147) + k(77, 150) + k(4, 10) + k(30, 29) + k(32, 32) + k(9, 15) + k(8, 14) + k(6, 12) + k(96, 160)
        type(seq)
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
        assertEquals(2, keys.size)
    }

    // ---- what is not

    @Test fun `wrong lengths are unreadable and give no tap`() {
        for (digits in listOf("", "3", "363AD8751", "0102030405060", "0102030405060708090A1")) {
            taps.clear()
            type(typer.read(digits))
            assertTrue("<$digits>", taps.isEmpty())
            assertEquals("<$digits>", ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE), reader.status.value)
        }
    }

    @Test fun `non-hex characters make the whole read unreadable, nothing is guessed`() {
        for (text in listOf("363AD87G", "363AD8 75", "363AD.75", "Z63AD875", "363AD875X")) {
            taps.clear()
            type(typer.read(text))
            assertTrue(text, taps.isEmpty())
            assertEquals(text, ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE), reader.status.value)
        }
    }

    @Test fun `Enter alone is unreadable`() {
        type(typer.enter())
        assertTrue(taps.isEmpty())
        assertEquals(ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE), reader.status.value)
    }

    @Test fun `a good read after an unreadable one clears the notice`() {
        type(typer.read("12"))
        assertTrue(reader.status.value is ReaderStatus.Error)
        type(typer.read("363AD875"))
        assertEquals(ReaderStatus.Ready, reader.status.value)
        assertEquals(1, taps.size)
    }

    @Test fun `a reader in the wrong mode typing a long stream is unreadable and does not grow without end`() {
        type(typer.read("0123456789ABCDEF".repeat(500)))
        assertTrue(taps.isEmpty())
        assertTrue(reader.status.value is ReaderStatus.Error)
    }

    // ---- bursts

    @Test fun `two cards back to back are two taps`() {
        type(typer.read("363AD875"))
        type(typer.read("01020304050607"))
        assertEquals(listOf("36:3A:D8:75", "01:02:03:04:05:06:07"), uidHexes())
    }

    @Test fun `a burst split by a long gap is dropped, and the rest alone is too short`() {
        type(typer.read("363A").dropLast(2))
        typer.at += WedgeParser.MAX_KEY_GAP_MILLIS + 1
        type(typer.read("D875"))
        assertTrue(taps.isEmpty())
        assertEquals(ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE), reader.status.value)
    }

    @Test fun `a stalled partial buffer is dropped, so the next full read is a card on its own`() {
        type(typer.read("0102").dropLast(2))
        typer.at += 5_000
        type(typer.read("363AD875"))
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
    }

    @Test fun `typing at a person's speed never makes a card`() {
        typer.gap = 120 // a fast typist; a reader sends a key in a few milliseconds
        type(typer.read("363AD875"))
        assertTrue(taps.isEmpty())
    }

    @Test fun `a gap exactly at the limit still reads, one millisecond over does not`() {
        val atLimit = KeyTyper(gap = WedgeParser.MAX_KEY_GAP_MILLIS / 2)
        type(atLimit.read("363AD875"))
        assertEquals(1, taps.size)
        taps.clear()
        val over = KeyTyper(at = 900_000, gap = WedgeParser.MAX_KEY_GAP_MILLIS / 2 + 1)
        type(over.read("363AD875"))
        assertTrue(taps.isEmpty())
    }

    @Test fun `random key sequences never crash and never invent a tap from a wrong length`() {
        val rnd = Random(20261206)
        repeat(3_000) {
            val key = ReaderKey(
                deviceId = if (rnd.nextInt(10) == 0) rnd.nextInt(20) else FakeKeyboardDevices.READER,
                down = rnd.nextBoolean(), keyCode = rnd.nextInt(300) - 5, scanCode = rnd.nextInt(260) - 2,
                eventTimeMillis = rnd.nextLong() % 10_000_000, repeatCount = rnd.nextInt(3),
            )
            reader.offer(key)
        }
        assertTrue(taps.all { it.uid.size in setOf(4, 7, 10) })
    }

    @Test fun `a held key that auto-repeats adds nothing`() {
        val k = typer.keys('3')
        type(listOf(k[0], k[0].copy(repeatCount = 1, eventTimeMillis = k[0].eventTimeMillis + 2), k[1]))
        type(typer.read("63AD875"))
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
    }

    // ---- which keys are taken

    @Test fun `every key from the reader is taken, and keys from any other device are not`() {
        assertTrue(type(typer.read("363AD875")).all { it })
        val other = KeyTyper(device = 3)
        assertTrue(type(other.read("363AD875")).none { it })
        assertEquals(1, taps.size)
    }

    @Test fun `keys from another keyboard in the middle of a read do not join it`() {
        val half = typer.read("363A").dropLast(2)
        val otherTyper = KeyTyper(device = 3, at = typer.at)
        val other = otherTyper.read("D875")
        type(half + other)
        // The half read never got its Enter: it must not combine with the other keyboard's keys, and it goes stale on its own.
        assertTrue(taps.isEmpty())
        typer.at = otherTyper.at + 1_000 // one clock for everybody, as on a phone
        type(typer.read("363AD875"))
        assertEquals(listOf("36:3A:D8:75"), uidHexes())
    }

    @Test fun `the reader's keys are taken even while it is not the reader in use, but give no tap`() {
        reader.stop()
        assertTrue(type(typer.read("363AD875")).all { it })
        assertTrue(taps.isEmpty())
    }

    @Test fun `with no reader plugged in nothing is taken`() {
        devices.ids.value = emptySet()
        assertTrue(type(typer.read("363AD875")).none { it })
        assertTrue(taps.isEmpty())
    }

    // ---- plug and unplug

    @Test fun `status follows plug and unplug`() {
        assertEquals(ReaderStatus.Ready, reader.status.value)
        devices.ids.value = emptySet()
        assertEquals(ReaderStatus.NoReader, reader.status.value)
        devices.ids.value = setOf(FakeKeyboardDevices.READER)
        assertEquals(ReaderStatus.Ready, reader.status.value)
    }

    @Test fun `unplugging during a read drops the half read, and a replug starts clean`() {
        type(typer.read("363A").dropLast(2))
        devices.ids.value = emptySet()
        devices.ids.value = setOf(FakeKeyboardDevices.READER)
        type(typer.read("01020304050607"))
        assertEquals(listOf("01:02:03:04:05:06:07"), uidHexes())
    }

    @Test fun `replugging gives a new device id and that one is taken`() {
        devices.ids.value = setOf(12)
        val k = KeyTyper(device = 12)
        assertTrue(type(k.read("363AD875")).all { it })
        assertFalse(reader.offer(typer.keys('3')[0]))
        assertEquals(1, taps.size)
    }

    // ---- the log

    @Test fun `the log never holds a full UID, only a two-byte prefix, and the control proves the log sees taps`() {
        type(typer.read("363AD875"))
        type(typer.read("01020304050607"))
        type(typer.read("0102030405060708090A"))
        assertTrue(logged.any { it.contains("363A") })
        val all = logged.joinToString("\n").uppercase().replace(":", "")
        for (full in listOf("363AD875", "01020304050607", "0102030405060708090A", "3AD8", "030405")) assertFalse(full, all.contains(full))
    }

    @Test fun `the result's text never prints the UID`() {
        assertFalse(WedgeResult.Card(byteArrayOf(0x36, 0x3A, 0xD8.toByte(), 0x75)).toString().contains("36"))
    }

    // ---- the parser alone

    @Test fun `the parser gives one result per Enter and keeps the byte order`() {
        val p = WedgeParser()
        val results = KeyTyper().read("A1B2C3D4").mapNotNull { p.feed(it) }
        assertEquals(1, results.size)
        assertArrayEquals(byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte()), (results[0] as WedgeResult.Card).uid)
    }
}
