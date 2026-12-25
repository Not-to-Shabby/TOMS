package ph.toms.conductor.ui.layout

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ph.toms.conductor.domain.Stop
import ph.toms.conductor.ui.BoardScreen
import ph.toms.conductor.ui.theme.TomsTheme
import ph.toms.conductor.ui.theme.TouchTarget

/**
 * Layout F with the long stop names seen on the development phone. Real text measuring (native graphics) on its screen size; the
 * phone's own font may differ slightly, so this is not a check on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w389dp-h886dp-296dpi")
class StopNamesTest {

    @get:Rule val compose = createEmptyComposeRule()

    private val names = listOf(
        "Roxas Ave, Mahayahay", "Zamora St, Villa Verde", "Mariano Badelles Sr. St, Poblacion", "Mariano Badelles Sr. St, Mahayahay",
    )

    /** One word that is wider than a button at the normal size, whatever the font: the phone's is wider than the computer's. */
    private val longWord = "Tambacanville"

    /** The test's own reading of the drawn lines, so it does not lean on the function it is checking. */
    private fun brokenInsideAWord(layout: TextLayoutResult, text: String): Boolean =
        (0 until layout.lineCount - 1).any { Regex("[A-Za-z0-9]{2}").matches(text.substring(layout.getLineEnd(it) - 1, layout.getLineEnd(it) + 1)) }

    private fun board(variant: LayoutVariant, names: List<String> = this.names) {
        val stops = names.mapIndexed { i, n -> Stop("s${i + 1}", n, 8.2 + i * 0.01, 124.24) }
        val state = SampleData.state(variant).let { it.copy(config = it.config.copy(stops = stops), boardingStopId = "s2", destinationStopId = "s1") }
        Robolectric.buildActivity(ComponentActivity::class.java).setup().get().setContent {
            TomsTheme {
                Box(Modifier.height(664.dp)) { BoardScreen(state, { _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, variant = variant) }
            }
        }
        compose.waitForIdle()
    }

    /** The text layout of a stop's button: the last node with that name (the From row may show it too). */
    private fun layoutOf(name: String): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        compose.onAllNodesWithText(name).onLast().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.single()
    }

    @Test fun `no stop name in layout F is split inside a word`() {
        board(LayoutVariant.F)
        for (name in names) {
            val layout = layoutOf(name)
            assertFalse("$name is split at ${layout.layoutInput.style.fontSize}", brokenInsideAWord(layout, name))
            assertTrue("$name is drawn too small: ${layout.layoutInput.style.fontSize}", layout.layoutInput.style.fontSize.value >= 14f)
        }
    }

    @Test fun `a name that fits keeps the normal size`() {
        board(LayoutVariant.F)
        assertEquals(20f, layoutOf("Zamora St, Villa Verde").layoutInput.style.fontSize.value)
    }

    @Test fun `a word too wide for the button is drawn smaller until it is whole`() {
        board(LayoutVariant.F, listOf(longWord, "Zamora St", "Villa Verde"))
        val layout = layoutOf(longWord)
        assertFalse("split at ${layout.layoutInput.style.fontSize}", brokenInsideAWord(layout, longWord))
        assertEquals(1, layout.lineCount)
        assertTrue("not made smaller", layout.layoutInput.style.fontSize.value < 20f)
        assertTrue("made too small", layout.layoutInput.style.fontSize.value >= 14f)
    }

    @Test fun `the same word is split in layout C, which shows the computer's text does need the fix`() {
        board(LayoutVariant.C, listOf(longWord, "Zamora St", "Villa Verde"))
        assertTrue(brokenInsideAWord(layoutOf(longWord), longWord))
    }

    @Test fun `layout F keeps three buttons to a row`() {
        board(LayoutVariant.F)
        val tops = names.take(3).map { compose.onAllNodesWithText(it).onLast().getBoundsInRoot() }
        assertTrue(tops[0].left < tops[1].left && tops[1].left < tops[2].left)
        val fourth = compose.onAllNodesWithText(names[3]).onLast().getBoundsInRoot()
        assertTrue("the fourth stop starts the next row", fourth.top > tops[0].top && fourth.left < tops[1].left)
    }

    @Test fun `with these names Clear is still whole on the development phone`() {
        board(LayoutVariant.F)
        val clear = compose.onNodeWithText("Clear").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Clear ${clear.top} to ${clear.bottom}", clear.bottom <= 664.dp && clear.bottom - clear.top >= TouchTarget - 1.dp) // one dp for pixel rounding at 296 dpi
    }

    @Test fun `layout C is left as it was`() {
        board(LayoutVariant.C)
        for (name in names) assertEquals(20f, layoutOf(name).layoutInput.style.fontSize.value)
    }
}
