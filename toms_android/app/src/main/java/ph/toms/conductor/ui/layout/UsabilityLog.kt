package ph.toms.conductor.ui.layout

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** The button presses that went into one boarding, up to the card tap. */
data class Boarding(val presses: Int = 0, val firstPressAtMillis: Long? = null, val clearUsed: Boolean = false)

/** Counts Board button presses between boardings. Main thread only. */
class BoardingMeter {
    private var current = Boarding()

    fun press(atMillis: Long) {
        current = current.copy(presses = current.presses + 1, firstPressAtMillis = current.firstPressAtMillis ?: atMillis)
    }

    fun clearUsed() {
        current = current.copy(clearUsed = true)
    }

    fun reset() {
        current = Boarding()
    }

    /** A card was tapped: what was pressed for it. Counting starts again. */
    fun take(): Boarding = current.also { reset() }

    /** The tap did not start a trip, so the same boarding is still being made: put its presses back. */
    fun giveBack(b: Boarding) {
        current = Boarding(
            presses = b.presses + current.presses,
            firstPressAtMillis = b.firstPressAtMillis ?: current.firstPressAtMillis,
            clearUsed = b.clearUsed || current.clearUsed,
        )
    }
}

enum class TapResultKind { STARTED, EXISTING, REFUSED }

/**
 * The survey's log: one row for each card tap on Board. It has no card UID, no name and no location, and nothing in it is ever sent
 * anywhere by the app; it leaves the phone only when a person exports it from More.
 */
interface UsabilityLog {
    fun record(layout: LayoutVariant, appVersion: String, tapAtMillis: Long, boarding: Boarding, result: TapResultKind)

    /** The whole log as CSV, header included. */
    fun csv(): String

    object None : UsabilityLog {
        override fun record(layout: LayoutVariant, appVersion: String, tapAtMillis: Long, boarding: Boarding, result: TapResultKind) {}
        override fun csv() = CSV_HEADER + "\n"
    }

    companion object {
        const val CSV_HEADER = "layout,app_version,tap_time,seconds_since_first_press,button_presses,clear_used,result"

        fun row(layout: LayoutVariant, appVersion: String, tapAtMillis: Long, boarding: Boarding, result: TapResultKind, zone: ZoneId): String {
            val time = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(tapAtMillis).truncatedTo(ChronoUnit.SECONDS).atZone(zone))
            val seconds = boarding.firstPressAtMillis?.let { String.format(Locale.ROOT, "%.1f", (tapAtMillis - it).coerceAtLeast(0) / 1000.0) } ?: ""
            return listOf(layout.name, appVersion, time, seconds, boarding.presses, if (boarding.clearUsed) "yes" else "no", result.name.lowercase(Locale.ROOT))
                .joinToString(",")
        }
    }
}

/** Appends to a file in the app's private storage. A write that fails is dropped: the log must never get in the way of a boarding. */
class FileUsabilityLog(private val file: File, private val zone: () -> ZoneId = ZoneId::systemDefault) : UsabilityLog {

    @Synchronized
    override fun record(layout: LayoutVariant, appVersion: String, tapAtMillis: Long, boarding: Boarding, result: TapResultKind) {
        try {
            if (!file.exists()) file.writeText(UsabilityLog.CSV_HEADER + "\n")
            file.appendText(UsabilityLog.row(layout, appVersion, tapAtMillis, boarding, result, zone()) + "\n")
        } catch (_: IOException) {
        }
    }

    @Synchronized
    override fun csv(): String = if (file.exists()) file.readText() else UsabilityLog.CSV_HEADER + "\n"
}
