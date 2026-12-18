package ph.toms.ota

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Return Machine's power monitor (an optional INA219 on the cell's plus lead), read with the read-only diag
 * command 0x09. The layout is firmware/PROTOCOL.md section 9; the machine answers on the diag characteristic:
 *
 *   [0] 0x89  [1] status  [2] flags (bit 0 = charging)  [3..4] mV u16  [5..6] current i16 (0.1 mA)
 *   [7..8] min i16  [9..10] max i16  [11..12] average i16  [13..16] charge in uAh i32  [17..18] samples u16
 *   (all little-endian, 19 bytes)
 *
 * Current INTO the cell (charging) reads NEGATIVE in this wiring; the sign is unverified until the bench check.
 * The INA219's own draw (about 1 mA, not measured by us) is part of every reading.
 * Pure Kotlin, no Android types, so it is unit-tested on the host.
 */
enum class PowerStatus { NOT_FITTED, OK, READ_ERROR, POWERED_DOWN, REFUSED, UNKNOWN }

data class PowerReading(
    val status: PowerStatus,
    val charging: Boolean = false,
    val millivolts: Int = 0,
    val current01ma: Int = 0,
    val min01ma: Int = 0,
    val max01ma: Int = 0,
    val avg01ma: Int = 0,
    val chargeUah: Long = 0,
    val samples: Int = 0,
) {
    /** True when the numbers mean something. Anything else is shown as words, never as zeros. */
    val hasData: Boolean get() = status == PowerStatus.OK

    companion object {
        const val OP_REPLY = 0x89
        const val LEN = 19
        const val CMD_READ = 0x09

        /** A reply of this length is the machine saying no (see [parse]). */
        const val REFUSAL_LEN = 4

        /** The two bytes the app writes to ask: command 09 and an argument the machine ignores. */
        fun requestFrame(): ByteArray = byteArrayOf(CMD_READ.toByte(), 0)

        /**
         * Parses a diag notification. Null when it is not a power reply at all (another command's answer).
         * The machine's 4-byte refusal [0x89, 0x00, 0x00, 0xFF] (no diagnostic session) is "refused". A build
         * without the monitor answers the generic acknowledgement [0x89, 0x09, 0x00, 0x00]; any other length or
         * status byte is "unknown", never a guess.
         */
        fun parse(b: ByteArray): PowerReading? {
            if (b.isEmpty() || (b[0].toInt() and 0xFF) != OP_REPLY) return null
            if (b.size == 4 && (b[3].toInt() and 0xFF) == 0xFF) return PowerReading(PowerStatus.REFUSED)
            if (b.size != LEN) return PowerReading(PowerStatus.UNKNOWN)
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            bb.get() // op
            val status = when (bb.get().toInt() and 0xFF) {
                0 -> PowerStatus.NOT_FITTED
                1 -> PowerStatus.OK
                2 -> PowerStatus.READ_ERROR
                3 -> PowerStatus.POWERED_DOWN
                else -> return PowerReading(PowerStatus.UNKNOWN)
            }
            val flags = bb.get().toInt() and 0xFF
            val mv = bb.short.toInt() and 0xFFFF
            val cur = bb.short.toInt()
            val mn = bb.short.toInt()
            val mx = bb.short.toInt()
            val avg = bb.short.toInt()
            val q = bb.int.toLong()
            val n = bb.short.toInt() and 0xFFFF
            if (status != PowerStatus.OK) return PowerReading(status, samples = n)
            return PowerReading(
                status = status,
                charging = (flags and 1) != 0,
                millivolts = mv,
                current01ma = cur,
                min01ma = mn,
                max01ma = mx,
                avg01ma = avg,
                chargeUah = q,
                samples = n,
            )
        }
    }
}

/** "-123.4 mA" from a 0.1 mA count; integer arithmetic only, so it never shows -0.0 or rounds a sign away. */
fun format01ma(v: Int): String {
    val neg = v < 0
    val a = Math.abs(v.toLong())
    return (if (neg) "-" else "") + (a / 10) + "." + (a % 10) + " mA"
}

/** "3.987 V" from millivolts. */
fun formatVolts(mv: Int): String = (mv / 1000).toString() + "." + (mv % 1000).toString().padStart(3, '0') + " V"

/** The charge counter in mAh with three decimals: "-0.045 mAh" from -45 uAh. Drifts; resets at power-up. */
fun formatCharge(uah: Long): String {
    val neg = uah < 0
    val a = Math.abs(uah)
    return (if (neg) "-" else "") + (a / 1000) + "." + (a % 1000).toString().padStart(3, '0') + " mAh"
}

/** What the Power view says in plain words for each state. */
fun powerHeadline(r: PowerReading?): String = when (r?.status) {
    null -> "Waiting for the first reading"
    PowerStatus.OK -> if (r.charging) "Charging" else "Discharging"
    PowerStatus.NOT_FITTED -> "No INA219 fitted"
    PowerStatus.READ_ERROR -> "Read error"
    PowerStatus.POWERED_DOWN -> "INA219 held in power-down (bench setting)"
    PowerStatus.REFUSED -> "The machine refused: unlock the diagnostic session first"
    PowerStatus.UNKNOWN -> "The machine sent a reply this app does not understand"
}

const val POWER_NOTE =
    "Current into the cell (charging) reads negative. The INA219's own draw (about 1 mA) is included in every reading."

/**
 * The CSV the owner opens later: time, mV, 0.1 mA. One line per reading, a header first. The time is the phone's
 * clock in milliseconds since the epoch (the machine has no clock the phone can trust), so the owner can line it
 * up with a multimeter log. Only readings with data are written; a "No INA219 fitted" or "Read error" interval
 * is a gap, never a row of zeros that would look like a measurement.
 */
class PowerCsv {
    private val sb = StringBuilder("time_ms,mv,current_0.1ma\n")
    var rows: Int = 0
        private set

    /** Adds one row if the reading has data. Returns whether a row was written. */
    fun add(timeMs: Long, r: PowerReading): Boolean {
        if (!r.hasData) return false
        sb.append(timeMs).append(',').append(r.millivolts).append(',').append(r.current01ma).append('\n')
        rows++
        return true
    }

    fun text(): String = sb.toString()
}
