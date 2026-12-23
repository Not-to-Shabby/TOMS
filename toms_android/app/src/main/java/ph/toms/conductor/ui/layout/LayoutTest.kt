package ph.toms.conductor.ui.layout

import ph.toms.conductor.domain.Stop

/**
 * The layouts of the usability survey (documentation/ui_variants/). [A] is today's layout and the default; B to E each differ from it in
 * one way, F in several. Words, colours, sounds, confirm dialogs and behaviour are the same in all of them.
 */
enum class LayoutVariant(val summary: String) {
    A("Today's layout."),
    B("Thumb zone: total and tap result at the top; stops, passenger buttons and Clear at the bottom."),
    C("Stop buttons: pick the destination from buttons on Board."),
    D("Keep type: a lock keeps the passenger type and count for the next taps."),
    E("Compact Collect: shorter rows grouped by destination; Lost is behind a second step."),
    F("Nine stop buttons, a From row for where the passenger boarded, and a Tap card chip instead of the big box."),
}

/**
 * Whether this build can switch layouts, and where it writes the usability log. Only debug builds can (BuildConfig.LAYOUT_TEST);
 * a release build has no switch, always shows [LayoutVariant.A] and writes no log.
 */
class LayoutTest(val available: Boolean, val appVersion: String, val log: UsabilityLog) {
    companion object {
        val Off = LayoutTest(available = false, appVersion = "", log = UsabilityLog.None)
    }
}

/** How many destination buttons variant C has room for: two rows of three. */
const val STOP_BUTTONS = 6

/** How many destination buttons variant F has room for: three rows of three. */
const val STOP_BUTTONS_F = 9

/** What variant C puts on the Board: [stops] as buttons, and whether a "More stops" button is needed for the rest. */
data class StopChoices(val stops: List<Stop>, val more: Boolean)

/**
 * A route of up to [slots] stops is shown whole, in route order. A longer one shows the [slots] - 1 stops that follow
 * the boarding stop in route order (wrapping to the start, because the phone does not know which way the vehicle is heading), plus
 * "More stops". The chosen destination is always one of the buttons.
 */
fun stopChoices(all: List<Stop>, boardingId: String, destinationId: String, slots: Int = STOP_BUTTONS): StopChoices {
    if (all.size <= slots) return StopChoices(all, more = false)
    val start = all.indexOfFirst { it.id == boardingId } + 1
    val next = List(slots - 1) { all[(start + it) % all.size] }
    val chosen = all.firstOrNull { it.id == destinationId }
    val shown = if (chosen == null || chosen in next) next else next.dropLast(1) + chosen
    return StopChoices(shown, more = true)
}
