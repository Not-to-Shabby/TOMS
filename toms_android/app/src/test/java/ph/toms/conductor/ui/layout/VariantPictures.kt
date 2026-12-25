package ph.toms.conductor.ui.layout

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ph.toms.conductor.reader.ReaderChoice
import ph.toms.conductor.reader.CardReaderManager
import ph.toms.conductor.reader.ReaderStatus
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.ui.BoardResult
import ph.toms.conductor.ui.BoardScreen
import ph.toms.conductor.ui.CollectScreen
import ph.toms.conductor.ui.ConductorState
import ph.toms.conductor.ui.StatusStrip
import ph.toms.conductor.ui.SyncState
import ph.toms.conductor.ui.Tab
import ph.toms.conductor.ui.TabBar
import ph.toms.conductor.ui.theme.TomsTheme

/**
 * Draws each layout to documentation/ui_variants/ on the computer (Robolectric's native graphics), from made-up data. These are not
 * screenshots of a phone. Runs only when asked: ./gradlew :app:testDebugUnitTest --tests '*VariantPictures*' -PuiPictures=true
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// The development phone's screen: 720x1640 at 296 dpi.
@Config(sdk = [33], qualifiers = "w389dp-h886dp-296dpi")
class VariantPictures {

    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun `draw every layout, Board and Collect, both hands`() {
        assumeTrue("only when asked", System.getProperty("uiPictures") == "true")
        val out = File("../../documentation/ui_variants").apply { mkdirs() }
        val reader = CardReaderManager.compute(ReaderChoice.PHONE_NFC, ReaderStatus.NoReader, ReaderStatus.Ready)
        for (variant in LayoutVariant.entries) {
            for (hand in Handedness.entries) {
                for (tab in listOf(Tab.Board, Tab.Collect)) {
                    val state = SampleData.state(variant).copy(tab = tab, handedness = hand, keepType = variant == LayoutVariant.D)
                    draw(state, reader, File(out, "${variant.name}_${tab.name.lowercase()}_${hand.name.lowercase()}.png"))
                }
                // Board right after a tap, with the trip card: the state that needs the most room.
                val tapped = SampleData.state(variant).copy(handedness = hand, result = BoardResult.Started(SampleData.trips[0].trip, SampleData.trips[0].state), keepType = variant == LayoutVariant.D)
                draw(tapped, reader, File(out, "${variant.name}_board-tapped_${hand.name.lowercase()}.png"))
            }
        }
    }

    @Test
    fun `draw layout C on a route of ten stops`() {
        assumeTrue("only when asked", System.getProperty("uiPictures") == "true")
        val reader = CardReaderManager.compute(ReaderChoice.PHONE_NFC, ReaderStatus.NoReader, ReaderStatus.Ready)
        val state = SampleData.state(LayoutVariant.C).copy(config = SampleData.longRoute, boardingStopId = "s2", destinationStopId = "s4")
        draw(state, reader, File("../../documentation/ui_variants", "C_board-long-route_right.png"))
        val eight = SampleData.state(LayoutVariant.F).copy(config = SampleData.eightStops, boardingStopId = "s1", destinationStopId = "s4")
        draw(eight, reader, File("../../documentation/ui_variants", "F_board-eight-stops_right.png"))
        val named = listOf("Roxas Ave, Mahayahay", "Zamora St, Villa Verde", "Mariano Badelles Sr. St, Poblacion", "Mariano Badelles Sr. St, Mahayahay")
            .mapIndexed { i, n -> ph.toms.conductor.domain.Stop("s${i + 1}", n, 8.2 + i * 0.01, 124.24) }
        val long = SampleData.state(LayoutVariant.F).copy(config = SampleData.config.copy(stops = named), boardingStopId = "s2", destinationStopId = "s1")
        draw(long, reader, File("../../documentation/ui_variants", "F_board-long-names_right.png"))
    }

    private fun draw(state: ConductorState, reader: ph.toms.conductor.reader.ReaderSummary, file: File) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            TomsTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxSize()) {
                        StatusStrip(
                            "BUS-12  ·  Carmen - Gusa", reader, state, SyncState(),
                            layoutLabel = state.layout.takeIf { it != LayoutVariant.A }?.let { "Layout ${it.name}" },
                        )
                        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
                            if (state.tab == Tab.Board) {
                                BoardScreen(state, { _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, variant = state.layout)
                            } else {
                                CollectScreen(state, {}, {}, {}, {}, {}, {}, variant = state.layout)
                            }
                        }
                        TabBar(state) {}
                    }
                }
            }
        }
        // The test clock runs the frames, so a layout that scrolls itself after a tap has done so before it is drawn.
        compose.waitForIdle()
        val view: View = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.pause().stop().destroy()
    }
}
