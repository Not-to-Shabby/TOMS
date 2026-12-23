package ph.toms.conductor.ui.layout

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.OpenTrip
import ph.toms.conductor.domain.Stop
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.settings.PrefsSettings
import ph.toms.conductor.ui.groupByDestination

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LayoutLogicTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    // ---- the setting

    @Test fun `every layout survives a restart`() {
        for (v in LayoutVariant.entries) {
            PrefsSettings(context).setLayout(v)
            assertEquals(v, PrefsSettings(context).layout.value)
        }
    }

    @Test fun `nothing saved, or a value this version does not know, is A`() {
        context.getSharedPreferences("toms_settings", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(LayoutVariant.A, PrefsSettings(context).layout.value)
        context.getSharedPreferences("toms_settings", Context.MODE_PRIVATE).edit().putString("test_layout", "Z").commit()
        assertEquals(LayoutVariant.A, PrefsSettings(context).layout.value)
    }

    @Test fun `there are exactly the six layouts asked for, A first`() {
        assertEquals(listOf("A", "B", "C", "D", "E", "F"), LayoutVariant.entries.map { it.name })
    }

    // ---- the stop buttons

    private fun stops(n: Int) = (1..n).map { Stop("s$it", "Stop $it", 0.0, 0.0) }
    private fun ids(c: StopChoices) = c.stops.map { it.id }

    @Test fun `a route of up to six stops is shown whole in route order with no More button`() {
        for (n in 2..STOP_BUTTONS) {
            val c = stopChoices(stops(n), "s2", "s1")
            assertEquals((1..n).map { "s$it" }, ids(c))
            assertFalse(c.more)
        }
    }

    @Test fun `a longer route shows the next five after the boarding stop, and More stops`() {
        val c = stopChoices(stops(10), "s2", "s4")
        assertEquals(listOf("s3", "s4", "s5", "s6", "s7"), ids(c))
        assertTrue(c.more)
    }

    @Test fun `near the end of the list it wraps to the start`() {
        assertEquals(listOf("s9", "s10", "s1", "s2", "s3"), ids(stopChoices(stops(10), "s8", "s9")))
    }

    @Test fun `a chosen stop further on is always one of the buttons`() {
        val c = stopChoices(stops(10), "s1", "s9")
        assertEquals(listOf("s2", "s3", "s4", "s5", "s9"), ids(c))
        assertEquals(5, c.stops.size)
    }

    @Test fun `an unknown boarding or destination still gives five stops`() {
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), ids(stopChoices(stops(8), "", "")))
    }

    @Test fun `layout F always has More stops, showing a route of up to eight whole`() {
        for (n in 2..8) {
            val c = stopChoices(stops(n), "s1", "s2", STOP_BUTTONS_F, alwaysMore = true)
            assertEquals((1..n).map { "s$it" }, ids(c))
            assertTrue("$n stops", c.more)
        }
        val nine = stopChoices(stops(9), "s1", "s9", STOP_BUTTONS_F, alwaysMore = true)
        assertEquals((2..9).map { "s$it" }, ids(nine))
        assertTrue(nine.more)
        val long = stopChoices(stops(12), "s2", "s1", STOP_BUTTONS_F, alwaysMore = true)
        assertEquals(listOf("s3", "s4", "s5", "s6", "s7", "s8", "s9", "s1"), ids(long))
        assertTrue(long.more)
    }

    // ---- compact Collect

    private fun open(id: String, to: String, state: CardState = CardState.ASSIGNED_UNPAID) =
        OpenTrip(Trip(id, "c$id", "n$id", "s1", to, null, null, 1500, 1500, 0, 1, null, 0L), state)

    @Test fun `trips are grouped by destination, groups in the order the list first reaches them, order kept inside`() {
        val list = listOf(open("1", "s3", CardState.RETURNED_UNPAID), open("2", "s2"), open("3", "s3"), open("4", "s2", CardState.ASSIGNED_PAID))
        val groups = groupByDestination(list)
        assertEquals(listOf("s3", "s2", "s2"), groups.map { it.first }) // the last one is the paid card
        assertEquals(listOf(listOf("1", "3"), listOf("2"), listOf("4")), groups.map { g -> g.second.map { it.trip.id } })
        assertEquals(list.size, groups.sumOf { it.second.size })
    }

    @Test fun `every unpaid trip comes before every paid one, and a destination can head both parts`() {
        val list = listOf(open("1", "s2"), open("2", "s3"), open("3", "s2", CardState.ASSIGNED_PAID), open("4", "s3", CardState.ASSIGNED_PAID))
        val groups = groupByDestination(list)
        assertEquals(listOf("s2", "s3", "s2", "s3"), groups.map { it.first })
        assertEquals(listOf("1", "2", "3", "4"), groups.flatMap { g -> g.second.map { it.trip.id } })
        // what the list keys its headings by
        assertEquals(groups.size, groups.map { it.second.first().trip.id }.toSet().size)
    }

    // ---- the log file

    @Test fun `the file starts with the header and keeps every row`() {
        val file = File.createTempFile("log", ".csv").apply { delete() }
        val log = FileUsabilityLog(file) { ZoneId.of("Asia/Manila") }
        assertEquals(UsabilityLog.CSV_HEADER + "\n", log.csv())
        log.record(LayoutVariant.C, "0.1.0", 1_767_225_600_000, Boarding(4, 1_767_225_595_500, clearUsed = false), TapResultKind.STARTED)
        log.record(LayoutVariant.C, "0.1.0", 1_767_225_700_000, Boarding(), TapResultKind.REFUSED)
        assertEquals(
            listOf(
                UsabilityLog.CSV_HEADER,
                "C,0.1.0,2026-01-01T08:00:00+08:00,4.5,4,no,started",
                "C,0.1.0,2026-01-01T08:01:40+08:00,,0,no,refused",
            ),
            log.csv().trim().lines(),
        )
        file.delete()
    }

    @Test fun `a log that cannot be written does not stop anything`() {
        val folder = File.createTempFile("not", "file").apply { delete(); mkdirs() }
        FileUsabilityLog(folder).record(LayoutVariant.A, "1", 0, Boarding(), TapResultKind.STARTED)
        folder.delete()
    }
}
