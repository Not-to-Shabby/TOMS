package ph.toms.ota

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The power reading as the firmware sends it (firmware/PROTOCOL.md section 9; the same 19 bytes are asserted in
 * firmware/lib/toms_core/test/test_ina.c, so a change to either side breaks one of the two test suites).
 * Nothing here ran against a real machine or a real INA219.
 */
class PowerReadingTest {
    /** The firmware test's reply: status ok, charging, 3984 mV, -123.4 mA, min -200.0, max 50.0, avg -70.0, -45000 uAh, 4242 samples. */
    private val goodReply = byteArrayOf(
        0x89.toByte(), 0x01, 0x01, 0x90.toByte(), 0x0F, 0x2E, 0xFB.toByte(), 0x30, 0xF8.toByte(),
        0xF4.toByte(), 0x01, 0x44, 0xFD.toByte(), 0x38, 0x50, 0xFF.toByte(), 0xFF.toByte(), 0x92.toByte(), 0x10,
    )

    @Test fun parsesTheFirmwareReplyByteForByte() {
        val r = PowerReading.parse(goodReply)
        assertNotNull(r)
        r!!
        assertEquals(PowerStatus.OK, r.status)
        assertTrue(r.charging)
        assertEquals(3984, r.millivolts)
        assertEquals(-1234, r.current01ma)
        assertEquals(-2000, r.min01ma)
        assertEquals(500, r.max01ma)
        assertEquals(-700, r.avg01ma)
        assertEquals(-45000L, r.chargeUah)
        assertEquals(4242, r.samples)
        assertTrue(r.hasData)
    }

    @Test fun signsAreSignedAndTheVoltageIsNot() {
        // 0xFFFF as a voltage is 65535 mV (unsigned); as a current it is -1 (0.1 mA) (signed)
        val b = goodReply.copyOf()
        b[3] = 0xFF.toByte(); b[4] = 0xFF.toByte()
        b[5] = 0xFF.toByte(); b[6] = 0xFF.toByte()
        val r = PowerReading.parse(b)!!
        assertEquals(65535, r.millivolts)
        assertEquals(-1, r.current01ma)
        // the most negative value the firmware can send, and the largest positive
        b[5] = 0x01; b[6] = 0x80.toByte() // -32767
        assertEquals(-32767, PowerReading.parse(b)!!.current01ma)
        b[5] = 0xFF.toByte(); b[6] = 0x7F // 32767
        assertEquals(32767, PowerReading.parse(b)!!.current01ma)
        // the charge counter is a signed 32-bit: 0xFFFFFFFF is -1, 0x80000001 is the most negative
        b[13] = 0xFF.toByte(); b[14] = 0xFF.toByte(); b[15] = 0xFF.toByte(); b[16] = 0xFF.toByte()
        assertEquals(-1L, PowerReading.parse(b)!!.chargeUah)
        b[13] = 0x01; b[14] = 0; b[15] = 0; b[16] = 0x80.toByte()
        assertEquals(-2147483647L, PowerReading.parse(b)!!.chargeUah)
    }

    @Test fun statusWordsAreNeverNumbers() {
        for ((code, want) in listOf(0 to PowerStatus.NOT_FITTED, 2 to PowerStatus.READ_ERROR, 3 to PowerStatus.POWERED_DOWN)) {
            val b = goodReply.copyOf()
            b[1] = code.toByte()
            b[2] = 1 // a charging flag on a non-OK status must be ignored
            val r = PowerReading.parse(b)!!
            assertEquals(want, r.status)
            assertFalse(r.hasData)
            assertFalse(r.charging)
            assertEquals(0, r.millivolts) // the numbers behind a status that is not OK are not shown
            assertEquals(0, r.current01ma)
        }
        assertEquals("No INA219 fitted", powerHeadline(PowerReading(PowerStatus.NOT_FITTED)))
        assertEquals("Read error", powerHeadline(PowerReading(PowerStatus.READ_ERROR)))
        assertEquals("Charging", powerHeadline(PowerReading.parse(goodReply)))
        val dis = goodReply.copyOf(); dis[2] = 0
        assertEquals("Discharging", powerHeadline(PowerReading.parse(dis)))
        assertEquals("Waiting for the first reading", powerHeadline(null))
    }

    @Test fun refusalAndGarbageNeverBecomeNumbers() {
        // the machine's refusal for a locked session, exactly as the firmware builds it ([0x80|cmd, 0, 0, 0xFF])
        val refused = PowerReading.parse(byteArrayOf(0x89.toByte(), 0, 0, 0xFF.toByte()))
        assertEquals(PowerStatus.REFUSED, refused!!.status)
        assertFalse(refused.hasData)
        // a build without the monitor answers the generic acknowledgement [0x89, 0x09, 0, 0]: not a refusal,
        // not a reading, "unknown"
        val generic = PowerReading.parse(byteArrayOf(0x89.toByte(), 0x09, 0, 0))
        assertEquals(PowerStatus.UNKNOWN, generic!!.status)
        assertFalse(generic.hasData)
        // the same 4 bytes with the wrong last byte are not a refusal either
        assertEquals(PowerStatus.UNKNOWN, PowerReading.parse(byteArrayOf(0x89.toByte(), 0, 0, 1))!!.status)
        // wrong length, unknown status byte: "unknown", not a guess
        assertEquals(PowerStatus.UNKNOWN, PowerReading.parse(goodReply.copyOf(18))!!.status)
        assertEquals(PowerStatus.UNKNOWN, PowerReading.parse(goodReply + byteArrayOf(0))!!.status)
        val b = goodReply.copyOf(); b[1] = 9
        assertEquals(PowerStatus.UNKNOWN, PowerReading.parse(b)!!.status)
        // another command's reply is not ours: null, so the existing handlers keep seeing it
        assertNull(PowerReading.parse(byteArrayOf(0x84.toByte(), 0, 0x32, 1, 6, 0)))
        assertNull(PowerReading.parse(byteArrayOf()))
        // random bytes: never a crash, never a reading with data unless it is a well-formed OK frame
        val rng = java.util.Random(42)
        repeat(20000) {
            val n = rng.nextInt(40)
            val junk = ByteArray(n).also { rng.nextBytes(it) }
            val r = PowerReading.parse(junk)
            if (r != null && r.hasData) {
                assertEquals(19, n)
                assertEquals(0x89, junk[0].toInt() and 0xFF)
                assertEquals(1, junk[1].toInt() and 0xFF)
            }
        }
    }

    @Test fun theRequestIsTheReadOnlyCommand() {
        assertArrayEquals(byteArrayOf(0x09, 0x00), PowerReading.requestFrame())
        // 09 is not any command the app sends today
        assertTrue(PowerReading.CMD_READ !in listOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05))
    }

    @Test fun formatsAreIntegerExactAndKeepTheSign() {
        assertEquals("-123.4 mA", format01ma(-1234))
        assertEquals("-0.5 mA", format01ma(-5)) // a naive Int division would print 0.5 or -0.0
        assertEquals("0.0 mA", format01ma(0))
        assertEquals("3200.0 mA", format01ma(32000))
        assertEquals("-3276.7 mA", format01ma(-32767))
        assertEquals("3.984 V", formatVolts(3984))
        assertEquals("0.007 V", formatVolts(7))
        assertEquals("65.535 V", formatVolts(65535))
        assertEquals("-0.045 mAh", formatCharge(-45))
        assertEquals("100.000 mAh", formatCharge(100000))
        assertEquals("-2147483.647 mAh", formatCharge(-2147483647L))
        assertTrue(POWER_NOTE.contains("negative") && POWER_NOTE.contains("1 mA"))
    }

    @Test fun csvHasAHeaderAndOnlyRealReadings() {
        val csv = PowerCsv()
        assertEquals("time_ms,mv,current_0.1ma\n", csv.text())
        val ok = PowerReading.parse(goodReply)!!
        assertTrue(csv.add(1_700_000_000_000L, ok))
        assertTrue(csv.add(1_700_000_001_000L, ok.copy(current01ma = 12, millivolts = 4012)))
        // gaps, not zero rows: no data, error, power-down and refusal write nothing
        assertFalse(csv.add(1L, PowerReading(PowerStatus.NOT_FITTED)))
        assertFalse(csv.add(2L, PowerReading(PowerStatus.READ_ERROR)))
        assertFalse(csv.add(3L, PowerReading(PowerStatus.POWERED_DOWN)))
        assertFalse(csv.add(4L, PowerReading(PowerStatus.REFUSED)))
        assertFalse(csv.add(5L, PowerReading(PowerStatus.UNKNOWN)))
        assertEquals(2, csv.rows)
        assertEquals(
            "time_ms,mv,current_0.1ma\n1700000000000,3984,-1234\n1700000001000,4012,12\n",
            csv.text(),
        )
        // no card UID, bond or key can be in it: it is built from these three numbers only
        assertFalse(csv.text().contains("uid", ignoreCase = true))
    }

    @Test fun theExistingDiagnosticParsingIsUnchanged() {
        // unlock reply, button, NFC health and plain acks parse exactly as before this change
        assertEquals(DiagEvent.SessionUnlocked(true), Ota.parseDiagEvent(byteArrayOf(0x80.toByte(), 0, 1, 0)))
        assertEquals(DiagEvent.SessionUnlocked(false), Ota.parseDiagEvent(byteArrayOf(0x80.toByte(), 0, 0, 0xFF.toByte())))
        assertEquals(DiagEvent.ButtonPress(0x0102), Ota.parseDiagEvent(byteArrayOf(0x81.toByte(), 2, 1, 1)))
        val nfc = Ota.parseDiagEvent(byteArrayOf(0x84.toByte(), 0, 0x32, 1, 6, 0))
        assertTrue(nfc is DiagEvent.NfcHealth && nfc.isOnline && nfc.versionStr == "IC 0x32 v1.6")
        assertEquals(DiagEvent.Ack(0x05, 0), Ota.parseDiagEvent(byteArrayOf(0x85.toByte(), 0, 0, 0)))
        assertEquals(DiagEvent.Ack(0x06, 0), Ota.parseDiagEvent(byteArrayOf(0x86.toByte(), 0, 0, 0)))
        assertEquals(DiagEvent.Ack(0x07, 0), Ota.parseDiagEvent(byteArrayOf(0x87.toByte(), 0, 1, 2)))
        // and the power reply is its own event
        val p = Ota.parseDiagEvent(goodReply)
        assertTrue(p is DiagEvent.Power && p.reading.status == PowerStatus.OK)
        assertTrue(Ota.parseDiagEvent(byteArrayOf()) is DiagEvent.Unknown)
        // the frames the app writes today are byte for byte what they were
        assertArrayEquals(
            byteArrayOf(0x00, 'T'.code.toByte(), 'O'.code.toByte(), 'M'.code.toByte(), 'S'.code.toByte(), '!'.code.toByte()),
            Ota.diagUnlockFrame(),
        )
        assertArrayEquals(byteArrayOf(0x01, 0x03), Ota.diagCmdFrame(0x01, 3))
        assertArrayEquals(byteArrayOf(0x04, 0x00), Ota.diagCmdFrame(0x04))
    }
}
