package ph.toms.conductor.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the conductor is told about opening the Return Machine's pairing window (firmware/PROTOCOL.md 8.1): on a running machine,
 * hold its button for 6 seconds and let go; or switch it off and on while holding it. Nothing here ran on a Return Machine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RmPairingWindowWordingTest {

    private class Notices { val seen = mutableListOf<RmKeyStatus?>() }

    private fun tracker(n: Notices) = RmPairingTracker { n.seen.add(it) }

    private val steps = RmPairingTracker.OPEN_WINDOW_STEPS

    // ---- the one instruction

    @Test
    fun `the instruction gives the running machine hold first, then the power-up hold`() {
        assertTrue(steps, steps.contains("6 seconds"))
        assertTrue(steps, steps.contains("3 beeps"))
        assertTrue(steps, steps.contains("switch it off and on while holding the button"))
        assertTrue("the running machine's way comes first", steps.indexOf("6 seconds") < steps.indexOf("switch it off and on"))
    }

    @Test
    fun `the instruction is short enough to read on a bus`() {
        assertTrue("${steps.length} characters", steps.length <= 160)
    }

    @Test
    fun `the instruction does not say the hold clears the bond, and does not mention the diagnostic mode`() {
        for (word in listOf("clear", "forget", "delete", "erase", "5 seconds", "diagnostic", "diag", "3 seconds", "0.8")) {
            assertFalse("mentions $word", steps.contains(word, ignoreCase = true))
        }
    }

    // ---- every message that sends the conductor to the machine says it

    private fun allPairingTexts(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        run {
            val n = Notices(); val t = tracker(n)
            t.onConnected(bonded = false); t.onBondRequested(); t.onPairingRequest(0)
            out += "weak pairing" to n.seen.last()!!.text
        }
        run {
            val n = Notices(); val t = tracker(n)
            t.onConnected(bonded = false); t.onBondRequested()
            t.onBondChanged(RmPairingTracker.BOND_NONE, RmPairingTracker.BOND_BONDING)
            t.onBondChanged(RmPairingTracker.BOND_BONDING, RmPairingTracker.BOND_NONE)
            out += "ended with no bond" to n.seen.last()!!.text
        }
        run {
            val n = Notices(); val t = tracker(n)
            t.onWriteRefused(5)
            out += "write refused, not authenticated" to n.seen.last()!!.text
        }
        run {
            val n = Notices(); val t = tracker(n)
            repeat(RmPairingTracker.STALE_AFTER) { t.onLinkUp(bonded = true); t.onLinkDown(bonded = true) }
            out += "stale bond" to n.seen.last()!!.text
            t.onForgetRefused()
            out += "forget refused" to n.seen.last()!!.text
            // The app (or the person, in Android settings) removed the old pairing: the next step is to pair again.
            t.onBondChanged(RmPairingTracker.BOND_BONDED, RmPairingTracker.BOND_NONE)
            assertEquals(RmPairingTracker.Phase.RE_PAIRING, t.phase)
            out += "old pairing removed" to n.seen.last()!!.text
        }
        return out
    }

    @Test
    fun `every message that sends the conductor to the machine gives both ways, and none says only the power-up hold`() {
        val texts = allPairingTexts()
        // weak pairing, ended with no bond, write refused, stale bond, forget refused, old pairing removed. (The key refusal is checked
        // in RmSecurityTest, through the real provisioning path.)
        assertEquals(listOf("weak pairing", "ended with no bond", "write refused, not authenticated", "stale bond", "forget refused", "old pairing removed"), texts.map { it.first })
        for ((name, text) in texts) {
            assertTrue("$name: $text", text.contains(steps))
            assertFalse("$name still says the old instruction: $text", text.contains("while switching it on"))
        }
    }

    @Test
    fun `the stale bond prompt still says to forget the old pairing first, and still mentions PAIRING on the machine`() {
        val text = allPairingTexts().first { it.first == "stale bond" }.second
        assertTrue(text, text.contains("has forgotten this phone"))
        assertTrue(text, text.contains("Forget old pairing"))
        assertTrue(text, text.contains("60 seconds"))
        assertTrue(text, text.contains("PAIRING"))
    }

    @Test
    fun `no pairing text names a command, a status, a key or the machine's diagnostic mode`() {
        for ((name, text) in allPairingTexts()) {
            for (word in listOf("0x", "diag", "SMP", "ATT", "HMAC", "LTK", "bt_unpair", "diagnostic")) {
                assertFalse("$name mentions $word: $text", text.contains(word))
            }
        }
    }

    @Test
    fun `a refused pairing says the machine did not accept it and does not claim to know the window was closed`() {
        val text = allPairingTexts().first { it.first == "ended with no bond" }.second
        assertTrue(text, text.contains("did not accept pairing"))
        assertFalse(text, text.contains("window is closed") || text.contains("window was closed"))
    }

    // ---- the stale-bond threshold, and which message a weak pairing keeps

    @Test
    fun `three connections in a row that end before they are usable, with Android still bonded, raise the prompt, and two do not`() {
        // The number itself is pinned here (rm_protocol_phone.md says 3): the other tests use the constant, so they would follow a change.
        assertEquals(3, RmPairingTracker.STALE_AFTER)
        val n = Notices(); val t = tracker(n)
        repeat(2) { t.onLinkUp(bonded = true); t.onLinkDown(bonded = true) }
        assertFalse(t.staleBond)
        assertNull(n.seen.lastOrNull())
        t.onLinkUp(bonded = true); t.onLinkDown(bonded = true)
        assertTrue(t.staleBond)
        assertEquals(RmPairingTracker.Phase.STALE_BOND, t.phase)
    }

    @Test
    fun `a weak pairing that then ends without a bond keeps the weak-pairing message, not the did-not-accept one`() {
        val n = Notices(); val t = tracker(n)
        t.onConnected(bonded = false); t.onBondRequested(); t.onPairingRequest(0)
        val weak = n.seen.last()!!.text
        t.onBondChanged(RmPairingTracker.BOND_NONE, RmPairingTracker.BOND_BONDING)
        t.onBondChanged(RmPairingTracker.BOND_BONDING, RmPairingTracker.BOND_NONE)
        assertEquals(RmPairingTracker.Phase.WEAK, t.phase)
        assertEquals(weak, n.seen.last()!!.text)
        assertFalse(n.seen.last()!!.text.contains("did not accept pairing"))
        assertTrue(n.seen.last()!!.text.contains(steps))
    }

    @Test
    fun `a bond that was made and later removed is not reported as a pairing the machine refused`() {
        val n = Notices(); val t = tracker(n)
        t.onConnected(bonded = true)
        t.onBondChanged(RmPairingTracker.BOND_BONDED, RmPairingTracker.BOND_NONE)
        assertEquals(RmPairingTracker.Phase.IDLE, t.phase)
        assertTrue(n.seen.none { it?.text?.contains("did not accept pairing") == true })
    }

    // ---- no phone-side opener, and unknown diag notifies are ignored

    @Test
    fun `the phone sends only the diag commands it has always sent, none of which opens a pairing window`() {
        // The commands the app can put on the diag characteristic (RmProtocol.CMD_*): clear alarm 05, provision key 06,
        // wire layout 07, key replace 08. The firmware has no command for opening the window (it needs the button), and
        // the app must not grow one.
        val sent = listOf(
            RmProtocol.CMD_CLEAR_ALARM, RmProtocol.CMD_PROVISION_KEY, RmProtocol.CMD_WIRE_LAYOUT, RmProtocol.CMD_KEY_REPLACE,
        )
        assertEquals(listOf(0x05, 0x06, 0x07, 0x08), sent)
        val cmdConstants = RmProtocol::class.java.declaredFields.filter { it.name.startsWith("CMD_") }.map { it.name }.sorted()
        assertEquals(listOf("CMD_CLEAR_ALARM", "CMD_KEY_REPLACE", "CMD_PROVISION_KEY", "CMD_WIRE_LAYOUT"), cmdConstants)
    }

    private fun hex(s: String) = ByteArray(s.replace(" ", "").length / 2) { s.replace(" ", "").substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun `the diag notifies of the diagnostic app's new commands are ignored by the conductor`() {
        val neg = RmLayoutNegotiation()
        // 03 backlight reply [0x83, arg, lit, 1], 0A orientation reply [0x8A, arg, turned, 1], 0B LCD state [0x8B, turned, lit, 1]
        // and the shapes an older machine sends (byte 3 is 0), as in firmware/PROTOCOL.md section 4.
        for (frame in listOf("83 00 01 01", "83 01 00 00", "8A 01 01 01", "8A 02 00 00", "8B 01 01 01", "8B 00 00 00")) {
            neg.onDiagNotify(hex(frame))
            assertEquals(frame, RmProtocol.Layout.V1, neg.layout.value)
        }
        neg.onDiagNotify(hex("87 00 02 02"))
        assertEquals(RmProtocol.Layout.V2, neg.layout.value)
        for (frame in listOf("83 00 01 01", "8A 01 01 01", "8B 01 01 01", "8B 00 00 00")) {
            neg.onDiagNotify(hex(frame))
            assertEquals("a new diag notify must not change a layout already in force: $frame", RmProtocol.Layout.V2, neg.layout.value)
        }
    }

    @Test
    fun `the new diag notifies are not read as a provisioning or key replace answer either`() {
        for (frame in listOf("83 00 01 01", "83 01 00 00", "8A 01 01 01", "8B 01 01 01", "8B 00 00 00")) {
            assertNull(frame, RmProtocol.decodeProvisionReply(hex(frame)))
            assertNull(frame, RmProtocol.decodeReplaceReply(hex(frame)))
            assertNull(frame, RmProtocol.decodeWireReply(hex(frame)))
        }
    }

    @Test
    fun `the fake link has no way to open a pairing window either`() {
        val methods = FakeReturnMachineLink::class.java.methods.map { it.name.lowercase() }
        assertFalse(methods.any { it.contains("openpairing") || it.contains("openwindow") || it.contains("startpairing") })
        val real = ReturnMachineLink::class.java.methods.map { it.name.lowercase() }
        assertFalse(real.any { it.contains("openpairing") || it.contains("openwindow") || it.contains("startpairing") })
    }
}
