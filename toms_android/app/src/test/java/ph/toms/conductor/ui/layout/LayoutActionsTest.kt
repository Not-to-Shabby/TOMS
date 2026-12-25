package ph.toms.conductor.ui.layout

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.height
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.ui.BoardResult
import ph.toms.conductor.ui.BoardScreen
import ph.toms.conductor.ui.CollectScreen
import ph.toms.conductor.ui.ConductorState
import ph.toms.conductor.ui.MoreScreen
import ph.toms.conductor.ui.SyncState
import ph.toms.conductor.ui.theme.TomsTheme
import ph.toms.conductor.ui.theme.TouchTarget

/** Every layout calls the same actions for the same buttons. The real screens are composed and their buttons pressed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w389dp-h886dp-xhdpi")
class LayoutActionsTest {

    @get:Rule val compose = createEmptyComposeRule()

    private val calls = mutableListOf<String>()
    private var activity: org.robolectric.android.controller.ActivityController<ComponentActivity>? = null

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        // The screen before is destroyed, so only one is ever there to be found.
        activity?.pause()?.stop()?.destroy()
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().also { it.get().setContent { TomsTheme(content) } }
        compose.waitForIdle()
    }

    /** [height]: the room the Board has on the development phone, between the status strip and the tab bar. */
    private fun board(variant: LayoutVariant, state: ConductorState, height: androidx.compose.ui.unit.Dp? = null) = show {
        androidx.compose.foundation.layout.Box(if (height == null) androidx.compose.ui.Modifier else androidx.compose.ui.Modifier.height(height)) {
        BoardScreen(
            state = state,
            onFromTo = { from, id -> calls += "stop:${if (from) "from" else "to"}:$id" },
            onAdd = { calls += "add:$it" },
            onClear = { calls += "clear" },
            onPaid = { calls += "paid:${it.id}" },
            onCalc = { calls += "calc:${it.id}" },
            onReturn = { calls += "return:${it.id}" },
            onClearAlarm = { calls += "alarm:${it.id}" },
            onPaidNow = { calls += "paidnow:${it.id}" },
            onLost = { calls += "lost:${it.id}" },
            onUseNearest = { calls += "nearest" },
            onCalcPreview = { calls += "preview" },
            variant = variant,
            onKeepType = { calls += "keep:$it" },
            onPress = { calls += "press" },
        )
        }
    }

    private fun collect(variant: LayoutVariant, state: ConductorState) = show {
        CollectScreen(
            state = state,
            onPaid = { calls += "paid:${it.id}" },
            onCalc = { calls += "calc:${it.id}" },
            onReturn = { calls += "return:${it.id}" },
            onClearAlarm = { calls += "alarm:${it.id}" },
            onPaidNow = { calls += "paidnow:${it.id}" },
            onLost = { calls += "lost:${it.id}" },
            variant = variant,
        )
    }

    private fun click(text: String) {
        val node = compose.onNodeWithText(text)
        runCatching { node.performScrollTo() } // layouts that do not scroll have nothing to scroll to
        node.assertHeightIsAtLeast(TouchTarget).performClick()
        compose.waitForIdle()
    }

    private fun taken(): List<String> = calls.filter { it != "press" }.also { calls.clear() }

    @Test fun `passenger buttons and Clear do the same in every layout, each counted as one press`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v))
            for (label in listOf("Regular  1", "Student", "PWD", "Senior", "Clear")) click(label)
            assertEquals(v.name, 5, calls.count { it == "press" })
            assertEquals(v.name, listOf("add:null", "add:student", "add:pwd", "add:senior", "clear"), taken())
        }
    }

    @Test fun `the destination can be picked in every layout`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v))
            if (v == LayoutVariant.C || v == LayoutVariant.F) {
                click("Gusa Terminal")
                assertEquals(v.name, 1, calls.count { it == "press" })
            } else {
                click("Cogon Market") // the To row, showing the chosen stop
                click("Gusa Terminal")
                assertEquals(v.name, 2, calls.count { it == "press" })
            }
            assertEquals(v.name, listOf("stop:to:s4"), taken())
        }
    }

    @Test fun `the trip card's buttons do the same in every layout`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v).copy(result = BoardResult.Started(SampleData.trips[0].trip)))
            click("Paid"); click("Calc"); click("Lost")
            compose.onNodeWithText("Mark lost").performClick() // the confirm dialog is still there
            compose.waitForIdle()
            assertEquals(v.name, listOf("paid:t1", "calc:t1", "lost:t1"), taken())
        }
    }

    @Test fun `Collect offers the same actions in every layout, and Lost always asks first`() {
        for (v in LayoutVariant.entries) {
            val one = SampleData.state(v).copy(openTrips = listOf(SampleData.trips[0]))
            collect(v, one)
            click("Paid"); click("Calc")
            if (v == LayoutVariant.E) {
                assertEquals("Lost is not on screen until the second step", 0, compose.onAllNodesWithText("Lost").fetchSemanticsNodes().size)
                compose.onNodeWithContentDescription("More actions").assertHeightIsAtLeast(TouchTarget).assertWidthIsAtLeast(TouchTarget).performClick()
                compose.waitForIdle()
            }
            click("Lost")
            assertEquals("nothing is marked lost before the dialog is answered", listOf("paid:t1", "calc:t1"), calls)
            compose.onNodeWithText("Mark lost").performClick()
            compose.waitForIdle()
            assertEquals(v.name, listOf("paid:t1", "calc:t1", "lost:t1"), taken())
        }
    }

    @Test fun `a paid card and an unpaid return have their one button in both Collect layouts`() {
        for (v in listOf(LayoutVariant.A, LayoutVariant.E)) {
            val trip = SampleData.trips[0]
            collect(v, SampleData.state(v).copy(openTrips = listOf(trip.copy(state = CardState.ASSIGNED_PAID))))
            click("Card returned")
            assertEquals(listOf("return:t1"), taken())
            collect(v, SampleData.state(v).copy(openTrips = listOf(trip.copy(state = CardState.RETURNED_UNPAID))))
            click("Clear alarm")
            assertEquals(listOf("alarm:t1"), taken())
        }
    }

    @Test fun `the Keep button is only in layout D and says when it is on`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v))
            assertEquals(v.name, if (v == LayoutVariant.D) 1 else 0, compose.onAllNodesWithText("Keep this type").fetchSemanticsNodes().size)
        }
        board(LayoutVariant.D, SampleData.state(LayoutVariant.D))
        click("Keep this type")
        assertEquals(listOf("keep:true"), taken())
        board(LayoutVariant.D, SampleData.state(LayoutVariant.D).copy(keepType = true))
        compose.onNodeWithText("1 Regular \u00b7 kept").assertExists()
        click("\u2713 Keeping this type")
        assertEquals(listOf("keep:false"), taken())
    }

    private fun leftEdge(text: String) = compose.onNodeWithText(text).getBoundsInRoot().left
    private fun topEdge(text: String) = compose.onNodeWithText(text).getBoundsInRoot().top

    @Test fun `layout B puts the total above the destination and the passenger buttons, A the other way`() {
        board(LayoutVariant.A, SampleData.state(LayoutVariant.A))
        assertTrue(topEdge("Cogon Market") < topEdge("\u20b115"))
        board(LayoutVariant.B, SampleData.state(LayoutVariant.B))
        assertTrue(topEdge("\u20b115") < topEdge("Cogon Market"))
        assertTrue(topEdge("Cogon Market") < topEdge("Regular  1"))
        assertTrue("Clear is at the very bottom", topEdge("Clear") > 700.dp)
    }

    @Test fun `side by side buttons that a layout places are mirrored for the left hand`() {
        fun rightIsLeftOf(variant: LayoutVariant, first: String, second: String, state: ConductorState) {
            board(variant, state.copy(handedness = Handedness.Right))
            assertTrue("$variant right hand: $first left of $second", leftEdge(first) < leftEdge(second))
            board(variant, state.copy(handedness = Handedness.Left))
            assertTrue("$variant left hand: $second left of $first", leftEdge(second) < leftEdge(first))
        }
        rightIsLeftOf(LayoutVariant.B, "Regular  1", "PWD", SampleData.state(LayoutVariant.B).copy(config = SampleData.pwdFirst))
        rightIsLeftOf(LayoutVariant.C, "Carmen", "Cogon Market", SampleData.state(LayoutVariant.C))
        rightIsLeftOf(LayoutVariant.D, "Clear", "Keep this type", SampleData.state(LayoutVariant.D))
    }

    @Test fun `compact Collect puts Paid on the thumb side`() {
        val one = SampleData.state(LayoutVariant.E).copy(openTrips = listOf(SampleData.trips[0]))
        collect(LayoutVariant.E, one)
        assertTrue(leftEdge("Calc") < leftEdge("Paid"))
        collect(LayoutVariant.E, one.copy(handedness = Handedness.Left))
        assertTrue(leftEdge("Paid") < leftEdge("Calc"))
        assertEquals(0, compose.onAllNodesWithContentDescription("Lost").fetchSemanticsNodes().size)
    }

    @Test fun `right after a tap the trip card's buttons are on screen without scrolling, in every layout`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v).copy(result = BoardResult.Started(SampleData.trips[0].trip), keepType = v == LayoutVariant.D))
            for (label in listOf("Paid", "Calc", "Lost")) {
                val bounds = compose.onNodeWithText(label).assertIsDisplayed().getBoundsInRoot()
                assertTrue("$v: $label is cut off (${bounds.bottom - bounds.top} high)", bounds.bottom - bounds.top >= TouchTarget)
            }
        }
    }

    @Test fun `with the status strip and tab bar taking their room, the new layouts still show the tapped card's buttons whole`() {
        // 886 dp screen less the system bar, a three-line status strip and the tab bar; a fourth strip line takes about 36 dp more.
        for (height in listOf(664.dp, 628.dp)) {
            for (v in listOf(LayoutVariant.B, LayoutVariant.C, LayoutVariant.F)) {
                board(v, SampleData.state(v).copy(result = BoardResult.Started(SampleData.trips[0].trip)), height)
                val bounds = compose.onNodeWithText("Paid").assertIsDisplayed().getBoundsInRoot()
                assertTrue("$v at $height: Paid shows ${bounds.bottom - bounds.top} high", bounds.bottom - bounds.top >= TouchTarget)
                assertTrue("$v at $height: Paid ends at ${bounds.bottom}", bounds.bottom <= height)
            }
        }
    }

    @Test fun `only layout F replaces the TAP CARD box with a chip`() {
        for (v in LayoutVariant.entries) {
            board(v, SampleData.state(v))
            assertEquals(v.name, if (v == LayoutVariant.F) 0 else 1, compose.onAllNodesWithText("TAP CARD").fetchSemanticsNodes().size)
            assertEquals(v.name, if (v == LayoutVariant.F) 1 else 0, compose.onAllNodesWithText("Tap card").fetchSemanticsNodes().size)
        }
        // After a tap the trip card is there instead of the chip.
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F).copy(result = BoardResult.Started(SampleData.trips[0].trip)))
        compose.onNodeWithText("Tap card").assertDoesNotExist()
        compose.onNodeWithText("Paid").assertIsDisplayed()
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F).copy(result = BoardResult.Refused("Card not recognised")))
        compose.onNodeWithText("Card not recognised").assertIsDisplayed()
    }

    @Test fun `in layout F the conductor can set where the passenger boarded`() {
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F))
        compose.onNodeWithText("From").assertHeightIsAtLeast(0.dp).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Boarding at").assertExists()
        click("Lapasan")
        assertEquals(2, calls.count { it == "press" })
        assertEquals(listOf("stop:from:s3"), taken())
    }

    @Test fun `layout F fits eight stops, More stops and Clear on the development phone without scrolling`() {
        val state = SampleData.state(LayoutVariant.F).copy(config = SampleData.eightStops, boardingStopId = "s1", destinationStopId = "s2")
        board(LayoutVariant.F, state, height = 664.dp)
        // "Stop 1" is also the From row's value, so the last node with a name is its button.
        for (i in 1..8) compose.onAllNodesWithText("Stop $i").onLast().assertIsDisplayed()
        val clear = compose.onNodeWithText("Clear").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Clear is cut off: ${clear.top} to ${clear.bottom}", clear.bottom <= 664.dp && clear.bottom - clear.top >= TouchTarget)
        compose.onNodeWithText("More stops").assertIsDisplayed()
    }

    @Test fun `More stops in layout F opens the whole list even when the route fits`() {
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F))
        click("More stops")
        compose.onNodeWithText("Going to").assertExists()
        click("Gusa Terminal")
        assertEquals(2, calls.count { it == "press" })
        assertEquals(listOf("stop:to:s4"), taken())
    }

    @Test fun `layout F mirrors the stop buttons for the left hand`() {
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F))
        assertTrue(leftEdge("Lapasan") > leftEdge("Cogon Market"))
        board(LayoutVariant.F, SampleData.state(LayoutVariant.F).copy(handedness = Handedness.Left))
        assertTrue(leftEdge("Lapasan") < leftEdge("Cogon Market"))
    }

    @Test fun `More offers every layout only in a build that can switch`() {
        fun more(state: ConductorState) = show { MoreScreen(state = state, sync = SyncState(), onHand = {}, onLayout = { calls += "layout:$it" }, usabilityCsv = { "" }) }
        more(SampleData.state(LayoutVariant.A))
        for (v in LayoutVariant.entries) click(v.name)
        assertEquals(LayoutVariant.entries.map { "layout:$it" }, taken())
        compose.onNodeWithText("Export usability log (CSV)").assertExists()

        more(SampleData.state(LayoutVariant.A).copy(layoutSwitch = false))
        compose.onNodeWithText("Test layout").assertDoesNotExist()
        compose.onNodeWithText("Export usability log (CSV)").assertDoesNotExist()
    }

    @Test fun `Collect in layout E draws two groups of one destination`() {
        val both = listOf(SampleData.trips[0], SampleData.trips[2].copy(state = CardState.ASSIGNED_PAID))
        collect(LayoutVariant.E, SampleData.state(LayoutVariant.E).copy(openTrips = both))
        assertEquals(2, compose.onAllNodesWithText("To Cogon Market").fetchSemanticsNodes().size)
    }

    @Test fun `every layout with a long route keeps every stop reachable`() {
        val state = SampleData.state(LayoutVariant.C).copy(config = SampleData.longRoute, boardingStopId = "s1", destinationStopId = "s2")
        board(LayoutVariant.C, state)
        click("More stops")
        compose.onNodeWithText("Going to").assertExists()
        click("Stop 2")
        assertEquals(listOf("stop:to:s2"), taken())
    }

    @Test fun `a returned-unpaid card offers Paid now and Clear alarm in every layout, and Paid now asks first`() {
        val back = SampleData.trips[0].copy(state = CardState.RETURNED_UNPAID)
        for (v in LayoutVariant.entries) {
            val screens = listOf(
                "trip card" to { board(v, SampleData.state(v).copy(result = BoardResult.Existing(back.trip, back.state))) },
                "Collect" to { collect(v, SampleData.state(v).copy(openTrips = listOf(back))) },
            )
            for ((name, open) in screens) {
                val where = "${v.name} $name"
                open()
                click("Paid now")
                compose.onNodeWithText("Record \u20b115 as paid?").assertExists()
                compose.onNodeWithText("Cancel").performClick()
                compose.waitForIdle()
                assertEquals("$where: cancel records nothing", emptyList<String>(), taken())
                compose.onNodeWithText("Record \u20b115 as paid?").assertDoesNotExist()

                click("Paid now")
                compose.onNodeWithText("Record paid").performClick()
                compose.waitForIdle()
                assertEquals(where, listOf("paidnow:t1"), taken())

                click("Clear alarm")
                assertEquals(where, listOf("alarm:t1"), taken())
            }
        }
    }
}
