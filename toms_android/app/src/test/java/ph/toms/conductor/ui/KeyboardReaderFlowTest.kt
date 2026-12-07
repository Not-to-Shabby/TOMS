package ph.toms.conductor.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ph.toms.conductor.ble.FakeReturnMachineLink
import ph.toms.conductor.ble.FakeRmKeyEnrolment
import ph.toms.conductor.ble.RealRmReadIntake
import ph.toms.conductor.data.EventTypes
import ph.toms.conductor.data.FakeConfigSync
import ph.toms.conductor.data.InitialConfig
import ph.toms.conductor.data.TestConfig
import ph.toms.conductor.data.TripRepository
import ph.toms.conductor.data.db.TomsDatabase
import ph.toms.conductor.domain.ApprovedCardList
import ph.toms.conductor.feedback.RecordingFeedback
import ph.toms.conductor.location.LocationTracker
import ph.toms.conductor.reader.CardReaderManager
import ph.toms.conductor.reader.FakeCardReader
import ph.toms.conductor.reader.FakeKeyboardDevices
import ph.toms.conductor.reader.KeyTyper
import ph.toms.conductor.reader.KeyboardWedgeCardReader
import ph.toms.conductor.reader.ReaderChoice
import ph.toms.conductor.reader.ReaderKind
import ph.toms.conductor.reader.ReaderStatus
import ph.toms.conductor.reader.toCardRead
import ph.toms.conductor.service.ShiftServiceController
import ph.toms.conductor.settings.DeviceConfigStore
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.settings.MemorySettings
import ph.toms.conductor.sync.CardRegistrySync
import ph.toms.conductor.sync.ConfigRefresher
import ph.toms.conductor.telemetry.FakeDeviceStatusReporter

/**
 * The real keyboard reader, fed key events, through the real manager, view model and database: one tap is one boarding whichever reader
 * read it, and plugging the keyboard reader in or out in the middle of a shift loses or doubles nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeyboardReaderFlowTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: TomsDatabase
    private lateinit var vm: ConductorViewModel
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val nfc = FakeCardReader(ReaderKind.PHONE_NFC)
    private val usb = FakeCardReader(ReaderKind.USB, ReaderStatus.NoReader)
    private val devices = FakeKeyboardDevices(initial = emptySet())
    private lateinit var keyboard: KeyboardWedgeCardReader
    private lateinit var manager: CardReaderManager
    private val choice = MutableStateFlow(ReaderChoice.AUTO)
    private var eventSeq = 0
    private var shiftSeq = 0
    private var clock = 10_000L
    private val typer = KeyTyper(at = 100_000)

    private class Config : DeviceConfigStore {
        override val deviceId = "dev-1"
        override val serverUrl = MutableStateFlow("http://localhost:3000")
        override val deviceToken = MutableStateFlow<String?>(null)
        override fun setServerUrl(url: String) { serverUrl.value = url }
        override fun setDeviceToken(token: String?) { deviceToken.value = token }
    }

    private class NoCardSync : CardRegistrySync {
        override suspend fun fetchApprovedCards(): Result<ApprovedCardList> = Result.failure(java.io.IOException("not used"))
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TomsDatabase::class.java).allowMainThreadQueries().build()
        val repo = TripRepository(db, "dev-1", newEventId = { "evt-${eventSeq++}" }, newShiftId = { "shift-${shiftSeq++}" })
        val link = FakeReturnMachineLink()
        vm = ConductorViewModel(
            repo, LocationTracker(context), RecordingFeedback(), MemorySettings(Handedness.Right),
            Config(), NoCardSync(), ConfigRefresher(repo, FakeConfigSync()), link, ShiftServiceController.None, FakeDeviceStatusReporter(),
            RealRmReadIntake(repo, db, link), FakeRmKeyEnrolment(), InitialConfig(TestConfig.config),
        )
        keyboard = KeyboardWedgeCardReader(devices, scope, clock = { clock })
        manager = CardReaderManager(nfc, usb, choice, scope, keyboard)
        scope.launch { manager.taps.collect { vm.onCardRead(it.toCardRead()) } }
        manager.start()
        vm.startShift("juan", "v1", "r1")
        settle { vm.state.value.shift != null }
    }

    @After
    fun tearDown() {
        manager.stop()
        scope.cancel()
        var last = -1
        var stable = 0
        val end = System.currentTimeMillis() + 3_000
        while (stable < 3 && System.currentTimeMillis() < end) {
            dispatcher.scheduler.advanceUntilIdle()
            val now = runBlocking { db.events().count() }
            stable = if (now == last) stable + 1 else 0
            last = now
            Thread.sleep(15)
        }
        db.close()
        Dispatchers.resetMain()
    }

    private fun settle(condition: () -> Boolean = { true }) {
        val end = System.currentTimeMillis() + 5_000
        do {
            dispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        } while (!condition() && System.currentTimeMillis() < end)
        assertTrue("timed out waiting", condition())
    }

    private fun tripsStarted() = runBlocking { db.events().all() }.count { it.type == EventTypes.TRIP_CREATED }

    private fun tapOnKeyboard(hex: String) {
        clock += 5_000
        typer.at += 5_000
        typer.read(hex).forEach { keyboard.offer(it) }
        settle(); Thread.sleep(60); settle()
    }

    private fun tapOnPhone(bytes: ByteArray) {
        clock += 5_000
        runBlocking { nfc.present(bytes, clock) }
        settle(); Thread.sleep(60); settle()
    }

    private fun plug(on: Boolean) {
        devices.ids.value = if (on) setOf(FakeKeyboardDevices.READER) else emptySet()
        settle { manager.summary.value.active == (if (on) ReaderKind.KEYBOARD else ReaderKind.PHONE_NFC) }
    }

    private val cardA = byteArrayOf(0x6F, 0xF1.toByte(), 0xAD.toByte(), 0x39)
    private val cardB = "36AF5E75"
    private val cardC = byteArrayOf(0x56, 0x5E, 0xA4.toByte(), 0x75)

    @Test fun `a passenger card on the keyboard reader starts exactly one trip`() {
        plug(true)
        tapOnKeyboard(cardB)
        assertEquals(1, tripsStarted())
    }

    @Test fun `plugging the keyboard reader in and out mid-shift loses no tap and adds no trip`() {
        tapOnPhone(cardA)
        plug(true)
        tapOnKeyboard(cardB)
        plug(false)
        tapOnPhone(cardC)
        assertEquals("three cards, three trips", 3, tripsStarted())
    }

    @Test fun `the same card seen by the phone and the keyboard reader at the switch is one boarding`() {
        plug(true)
        runBlocking { nfc.present(byteArrayOf(0x36, 0xAF.toByte(), 0x5E, 0x75), clock) }
        tapOnKeyboard(cardB)
        assertEquals(1, tripsStarted())
    }

    @Test fun `an unreadable read starts nothing, keeps the keyboard reader in use and shows the notice`() {
        plug(true)
        tapOnKeyboard("36AF5E")
        assertEquals(0, tripsStarted())
        settle { manager.summary.value.status is ReaderStatus.Error }
        assertEquals(ReaderKind.KEYBOARD, manager.summary.value.active)
        assertEquals("Keyboard reader sent unreadable data", manager.summary.value.chip)
    }

    @Test fun `a card typed while the phone's NFC is chosen starts nothing`() {
        choice.value = ReaderChoice.PHONE_NFC
        devices.ids.value = setOf(FakeKeyboardDevices.READER)
        settle { manager.summary.value.keyboardStatus == ReaderStatus.Ready && manager.summary.value.active == ReaderKind.PHONE_NFC }
        tapOnKeyboard(cardB)
        assertEquals(0, tripsStarted())
    }
}
