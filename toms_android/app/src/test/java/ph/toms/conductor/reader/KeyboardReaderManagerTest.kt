package ph.toms.conductor.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The third reader in the chooser: who is picked, who reads, and which taps go through. */
class KeyboardReaderManagerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun tearDown() = scope.cancel()

    private val err = ReaderStatus.Error("x")

    @Test fun `auto prefers a plugged-in keyboard reader, then a usable USB reader, then the phone`() {
        fun auto(k: ReaderStatus, u: ReaderStatus) = CardReaderManager.compute(ReaderChoice.AUTO, u, ReaderStatus.Ready, k).active
        assertEquals(ReaderKind.KEYBOARD, auto(ReaderStatus.Ready, ReaderStatus.Ready))
        assertEquals(ReaderKind.KEYBOARD, auto(ReaderStatus.Ready, ReaderStatus.NoReader))
        assertEquals(ReaderKind.KEYBOARD, auto(err, ReaderStatus.Ready))
        assertEquals(ReaderKind.USB, auto(ReaderStatus.NoReader, ReaderStatus.Ready))
        assertEquals(ReaderKind.USB, auto(ReaderStatus.NoReader, ReaderStatus.PermissionNeeded()))
        assertEquals(ReaderKind.PHONE_NFC, auto(ReaderStatus.NoReader, ReaderStatus.NoReader))
        assertEquals(ReaderKind.PHONE_NFC, auto(ReaderStatus.NoReader, ReaderStatus.PermissionNeeded(denied = true)))
    }

    @Test fun `choosing the keyboard reader uses it whatever its state, and the other choices never use it`() {
        for (k in listOf(ReaderStatus.Ready, ReaderStatus.NoReader, err)) {
            assertEquals(ReaderKind.KEYBOARD, CardReaderManager.compute(ReaderChoice.KEYBOARD, ReaderStatus.Ready, ReaderStatus.Ready, k).active)
            assertEquals(ReaderKind.USB, CardReaderManager.compute(ReaderChoice.USB, ReaderStatus.Ready, ReaderStatus.Ready, k).active)
            assertEquals(ReaderKind.PHONE_NFC, CardReaderManager.compute(ReaderChoice.PHONE_NFC, ReaderStatus.Ready, ReaderStatus.Ready, k).active)
        }
    }

    @Test fun `the chip and More say the three keyboard states in plain words`() {
        fun s(k: ReaderStatus) = CardReaderManager.compute(ReaderChoice.KEYBOARD, ReaderStatus.NoReader, ReaderStatus.Ready, k)
        assertEquals("Keyboard reader ready", s(ReaderStatus.Ready).chip)
        assertEquals("No keyboard reader", s(ReaderStatus.NoReader).chip)
        assertEquals("Keyboard reader sent unreadable data", s(ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE)).chip)
        assertEquals("Keyboard reader", s(ReaderStatus.Ready).name)
        assertTrue(s(ReaderStatus.Ready).detail.contains("keyboard reader is ready"))
        assertTrue(s(ReaderStatus.NoReader).detail.contains("No keyboard reader is plugged in"))
        assertEquals(KeyboardWedgeCardReader.UNREADABLE, s(ReaderStatus.Error(KeyboardWedgeCardReader.UNREADABLE)).detail)
        assertFalse(s(ReaderStatus.Error("x")).canRetry)
    }

    @Test fun `the two-reader results are unchanged when no keyboard reader is there`() {
        for (c in listOf(ReaderChoice.PHONE_NFC, ReaderChoice.USB, ReaderChoice.AUTO)) {
            for (u in listOf(ReaderStatus.Ready, ReaderStatus.NoReader, ReaderStatus.PermissionNeeded(), ReaderStatus.PermissionNeeded(true), err)) {
                val with = CardReaderManager.compute(c, u, ReaderStatus.Ready, ReaderStatus.NoReader)
                val without = CardReaderManager.compute(c, u, ReaderStatus.Ready)
                assertEquals(without, with)
            }
        }
    }

    @Test fun `only the reader in use reads, and only its taps go through, while the keyboard comes and goes`() = runBlocking {
        val nfc = FakeCardReader(ReaderKind.PHONE_NFC)
        val usb = FakeCardReader(ReaderKind.USB, ReaderStatus.NoReader)
        val kbd = FakeCardReader(ReaderKind.KEYBOARD, ReaderStatus.NoReader)
        val choice = MutableStateFlow(ReaderChoice.AUTO)
        val manager = CardReaderManager(nfc, usb, choice, scope, kbd)
        val got = mutableListOf<ReaderKind>()
        scope.launch { manager.taps.collect { got += it.source } }
        manager.start()

        assertEquals(ReaderKind.PHONE_NFC, manager.summary.value.active)
        assertTrue(nfc.running); assertFalse(kbd.running)

        kbd.setStatus(ReaderStatus.Ready)
        assertEquals(ReaderKind.KEYBOARD, manager.summary.value.active)
        assertTrue(kbd.running); assertFalse(nfc.running)
        nfc.present(byteArrayOf(1, 2, 3, 4))
        kbd.present(byteArrayOf(5, 6, 7, 8))
        usb.present(byteArrayOf(9, 9, 9, 9))
        assertEquals(listOf(ReaderKind.KEYBOARD), got)

        kbd.setStatus(ReaderStatus.NoReader)
        assertEquals(ReaderKind.PHONE_NFC, manager.summary.value.active)
        assertTrue(nfc.running); assertFalse(kbd.running)
        kbd.present(byteArrayOf(5, 6, 7, 8))
        nfc.present(byteArrayOf(1, 2, 3, 4))
        assertEquals(listOf(ReaderKind.KEYBOARD, ReaderKind.PHONE_NFC), got)
        manager.stop()
        assertFalse(kbd.running); assertFalse(nfc.running)
    }

    @Test fun `choosing the keyboard reader stops the USB reader's watching, auto keeps it`() {
        val nfc = FakeCardReader(ReaderKind.PHONE_NFC)
        val usb = FakeCardReader(ReaderKind.USB, ReaderStatus.NoReader)
        val kbd = FakeCardReader(ReaderKind.KEYBOARD, ReaderStatus.Ready)
        val choice = MutableStateFlow(ReaderChoice.AUTO)
        val manager = CardReaderManager(nfc, usb, choice, scope, kbd)
        manager.start()
        assertTrue(usb.running)
        choice.value = ReaderChoice.KEYBOARD
        assertFalse(usb.running)
        assertTrue(kbd.running)
        manager.stop()
    }

    @Test fun `the manager's key sink reaches a real keyboard reader and is false without one`() {
        val devices = FakeKeyboardDevices()
        val real = KeyboardWedgeCardReader(devices, scope)
        val withReader = CardReaderManager(FakeCardReader(ReaderKind.PHONE_NFC), FakeCardReader(ReaderKind.USB), MutableStateFlow(ReaderChoice.AUTO), scope, real)
        val key = KeyTyper().keys('3')[0]
        assertTrue(withReader.keys.offer(key))
        assertFalse(withReader.keys.offer(key.copy(deviceId = 99)))
        val without = CardReaderManager(FakeCardReader(ReaderKind.PHONE_NFC), FakeCardReader(ReaderKind.USB), MutableStateFlow(ReaderChoice.AUTO), scope)
        assertFalse(without.keys.offer(key))
    }

    // ---- telling the reader from other keyboards

    private fun dev(vid: Int = 0xFFFF, pid: Int = 0x0035, virtual: Boolean = false, external: Boolean = true, keyboard: Boolean = true) =
        InputDeviceFacts(1, vid, pid, virtual, external, keyboard)

    @Test fun `only an external, non-virtual keyboard with the reader's vendor and product id is the reader`() {
        assertTrue(KeyboardReaderMatch.isReader(dev()))
        assertFalse("the phone's own keys", KeyboardReaderMatch.isReader(dev(external = false)))
        assertFalse("the virtual keyboard", KeyboardReaderMatch.isReader(dev(virtual = true)))
        assertFalse("not a keyboard", KeyboardReaderMatch.isReader(dev(keyboard = false)))
        assertFalse("another keyboard", KeyboardReaderMatch.isReader(dev(vid = 0x046D, pid = 0xC31C)))
        assertFalse("same vendor, other product", KeyboardReaderMatch.isReader(dev(pid = 0x0036)))
        assertFalse("no ids", KeyboardReaderMatch.isReader(dev(vid = 0, pid = 0)))
    }
}
