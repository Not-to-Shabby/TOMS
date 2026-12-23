package ph.toms.conductor.ui.layout

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ph.toms.conductor.BuildConfig
import ph.toms.conductor.ble.FakeReturnMachineLink
import ph.toms.conductor.ble.FakeRmKeyEnrolment
import ph.toms.conductor.ble.RealRmReadIntake
import ph.toms.conductor.data.FakeConfigSync
import ph.toms.conductor.data.InitialConfig
import ph.toms.conductor.data.TestConfig
import ph.toms.conductor.data.TripRepository
import ph.toms.conductor.data.db.TomsDatabase
import ph.toms.conductor.domain.ApprovedCardList
import ph.toms.conductor.domain.PassengerTally
import ph.toms.conductor.feedback.RecordingFeedback
import ph.toms.conductor.location.LocationTracker
import ph.toms.conductor.nfc.CardRead
import ph.toms.conductor.service.ShiftServiceController
import ph.toms.conductor.settings.DeviceConfigStore
import ph.toms.conductor.settings.MemorySettings
import ph.toms.conductor.sync.CardRegistrySync
import ph.toms.conductor.sync.ConfigRefresher
import ph.toms.conductor.telemetry.FakeDeviceStatusReporter
import ph.toms.conductor.ui.BoardResult
import ph.toms.conductor.ui.ConductorViewModel

/** Variant D's lock and the usability log, through the real view model and database. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LayoutViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var db: TomsDatabase
    private lateinit var repo: TripRepository
    private val settings = MemorySettings()
    private val logFile = File.createTempFile("usability", ".csv").apply { delete() }
    private val log = FileUsabilityLog(logFile)
    private var eventSeq = 0
    private var shiftSeq = 0
    private var clock = 1_000_000L

    private val cardA = "6F:F1:AD:39"
    private val cardB = "36:AF:5E:75"
    private val cardC = "56:5E:A4:75"
    private val unknown = "99:99:99:99"

    private class Device : DeviceConfigStore {
        override val deviceId = "dev-1"
        override val serverUrl = MutableStateFlow("http://localhost:3000")
        override val deviceToken = MutableStateFlow<String?>(null)
        override fun setServerUrl(url: String) { serverUrl.value = url }
        override fun setDeviceToken(token: String?) { deviceToken.value = token }
    }

    private class NoCardSync : CardRegistrySync {
        override suspend fun fetchApprovedCards(): Result<ApprovedCardList> = Result.failure(java.io.IOException("not used"))
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), TomsDatabase::class.java).allowMainThreadQueries().build()
        repo = TripRepository(db, "dev-1", newEventId = { "evt-${eventSeq++}" }, newShiftId = { "shift-${shiftSeq++}" })
    }

    @After fun tearDown() {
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
        logFile.delete()
    }

    private fun settle(condition: () -> Boolean = { true }) {
        val end = System.currentTimeMillis() + 5_000
        do {
            dispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        } while (!condition() && System.currentTimeMillis() < end)
        assertTrue("timed out waiting", condition())
    }

    private fun vm(available: Boolean = true, layout: LayoutVariant = LayoutVariant.D): ConductorViewModel {
        settings.setLayout(layout)
        val link = FakeReturnMachineLink()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vm = ConductorViewModel(
            repo, LocationTracker(context), RecordingFeedback(), settings, Device(), NoCardSync(), ConfigRefresher(repo, FakeConfigSync()), link,
            ShiftServiceController.None, FakeDeviceStatusReporter(), RealRmReadIntake(repo, db, link), FakeRmKeyEnrolment(),
            InitialConfig(TestConfig.config), LayoutTest(available, "9.9.9", log),
        )
        vm.startShift("juan", "v1", "r1")
        settle { vm.state.value.shift != null }
        return vm
    }

    private fun ConductorViewModel.tap(uid: String) {
        clock += 10_000
        val before = state.value.result
        onCardRead(CardRead(uid, listOf("NfcA"), clock))
        settle { state.value.result !== before && state.value.result != BoardResult.GettingLocation }
        settle()
    }

    private fun ConductorViewModel.group() = state.value.tally.counts

    /** A group of two students, built the way the screen builds it, each press counted. */
    private fun ConductorViewModel.twoStudents() {
        boardPress(); clearPassengers()
        boardPress(); addPassenger("student")
        boardPress(); addPassenger("student")
    }

    private fun rows() = log.csv().trim().lines().drop(1).map { it.split(",") }

    // ---- variant D's lock

    @Test fun `without the lock the group goes back to one regular after a tap, as today`() {
        val vm = vm()
        vm.twoStudents()
        vm.tap(cardA)
        assertTrue(vm.state.value.result is BoardResult.Started)
        assertEquals(PassengerTally.starting().counts, vm.group())
    }

    @Test fun `with the lock the type and count stay for the next taps, and each trip covers the group`() {
        val vm = vm()
        vm.twoStudents()
        vm.setKeepType(true)
        for (card in listOf(cardA, cardB, cardC)) {
            vm.tap(card)
            val trip = (vm.state.value.result as BoardResult.Started).trip
            assertEquals(2, trip.passengerCount)
            assertEquals(mapOf<String?, Int>("student" to 2), vm.group())
            assertTrue(vm.state.value.keepType)
        }
    }

    @Test fun `Clear turns the lock off`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.clearPassengers()
        assertFalse(vm.state.value.keepType)
        assertEquals(0, vm.state.value.tally.total)
    }

    @Test fun `changing the group turns the lock off`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.addPassenger("pwd")
        assertFalse(vm.state.value.keepType)
    }

    @Test fun `changing the group after a tap turns the lock off and starts a new group, as today`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.tap(cardA)
        vm.addPassenger("pwd")
        assertFalse(vm.state.value.keepType)
        assertEquals(mapOf<String?, Int>("pwd" to 1), vm.group())
        vm.tap(cardB)
        assertEquals(PassengerTally.starting().counts, vm.group())
    }

    @Test fun `changing the destination leaves the lock and the group`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.selectDestination("s4")
        assertTrue(vm.state.value.keepType)
        assertEquals(mapOf<String?, Int>("student" to 2), vm.group())
    }

    @Test fun `a refused tap keeps the lock and the group, and the next good card gets that group`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.tap(unknown)
        assertTrue(vm.state.value.result is BoardResult.Refused)
        assertTrue(vm.state.value.keepType)
        assertEquals(mapOf<String?, Int>("student" to 2), vm.group())
        vm.tap(cardA)
        assertEquals(2, (vm.state.value.result as BoardResult.Started).trip.passengerCount)
    }

    @Test fun `a mixed group is kept whole`() {
        val vm = vm()
        vm.clearPassengers()
        vm.addPassenger(null); vm.addPassenger("senior"); vm.addPassenger("student")
        vm.setKeepType(true)
        vm.tap(cardA); vm.tap(cardB)
        assertEquals(3, (vm.state.value.result as BoardResult.Started).trip.passengerCount)
        assertEquals(mapOf<String?, Int>(null to 1, "senior" to 1, "student" to 1), vm.group())
    }

    @Test fun `the lock cannot be turned on for an empty group`() {
        val vm = vm()
        vm.clearPassengers()
        vm.setKeepType(true)
        assertFalse(vm.state.value.keepType)
    }

    @Test fun `ending the shift turns the lock off`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.requestEndShift()
        settle { vm.state.value.endPrompt != null }
        vm.confirmEndShift(writeOff = false)
        settle { vm.state.value.shift == null }
        assertFalse(vm.state.value.keepType)
    }

    @Test fun `starting or resuming a shift turns the lock off`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.startShift("juan", "v1", "r1") // the same person's open shift is resumed
        settle { !vm.state.value.keepType }
        assertFalse(vm.state.value.keepType)
    }

    @Test fun `another layout turns the lock off and cannot turn it on`() {
        val vm = vm()
        vm.twoStudents(); vm.setKeepType(true)
        vm.setLayout(LayoutVariant.A)
        settle { vm.state.value.layout == LayoutVariant.A }
        assertFalse(vm.state.value.keepType)
        vm.setKeepType(true)
        assertFalse(vm.state.value.keepType)
    }

    // ---- availability

    @Test fun `a build without the switch shows A whatever is saved, ignores the choice and writes no log`() {
        val vm = vm(available = false, layout = LayoutVariant.B)
        assertEquals(LayoutVariant.A, vm.state.value.layout)
        assertFalse(vm.state.value.layoutSwitch)
        vm.setLayout(LayoutVariant.C)
        settle()
        assertEquals(LayoutVariant.A, vm.state.value.layout)
        assertEquals(LayoutVariant.B, settings.layout.value) // not overwritten either
        vm.boardPress()
        vm.tap(cardA)
        assertFalse(logFile.exists())
    }

    @Test fun `only a debug build has the switch`() {
        assertEquals(BuildConfig.BUILD_TYPE == "debug", BuildConfig.LAYOUT_TEST)
    }

    // ---- the log

    @Test fun `one row per tap with layout, version, presses, seconds and Clear`() {
        val vm = vm(layout = LayoutVariant.B)
        vm.twoStudents()
        // The meter is stamped with the phone's clock, and the card read with its own: make the tap 3 seconds after now.
        clock = System.currentTimeMillis() + 3_000 - 10_000
        vm.tap(cardA)
        val row = rows().single()
        assertEquals("B", row[0])
        assertEquals("9.9.9", row[1])
        assertTrue(row[2], row[2].matches(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?([+-]\d\d:\d\d|Z)""")))
        assertTrue(row[3], row[3].toDouble() in 0.5..3.5)
        assertEquals("3", row[4])
        assertEquals("yes", row[5])
        assertEquals("started", row[6])
    }

    @Test fun `a tap with no presses has no seconds, and the next boarding starts from zero`() {
        val vm = vm(layout = LayoutVariant.A)
        vm.tap(cardA)
        vm.boardPress(); vm.addPassenger("pwd")
        vm.tap(cardB)
        vm.tap(cardC)
        assertEquals(listOf("0", "1", "0"), rows().map { it[4] })
        assertEquals("", rows()[0][3])
        assertEquals(listOf("no", "no", "no"), rows().map { it[5] })
    }

    @Test fun `a refused tap is logged and its presses carry on into the tap that succeeds`() {
        val vm = vm(layout = LayoutVariant.A)
        vm.twoStudents()
        vm.tap(unknown)
        vm.boardPress(); vm.selectDestination("s4")
        vm.tap(cardA)
        assertEquals(listOf("refused", "started"), rows().map { it[6] })
        assertEquals(listOf("3", "4"), rows().map { it[4] })
        assertEquals(listOf("yes", "yes"), rows().map { it[5] })
    }

    @Test fun `a card already on a trip is logged as existing`() {
        val vm = vm(layout = LayoutVariant.A)
        vm.tap(cardA)
        vm.dismissResult()
        vm.tap(cardA)
        assertEquals(listOf("started", "existing"), rows().map { it[6] })
    }

    @Test fun `taps outside the Board are not logged`() {
        val vm = vm(layout = LayoutVariant.A)
        vm.selectTab(ph.toms.conductor.ui.Tab.Collect)
        clock += 10_000
        vm.onCardRead(CardRead(cardA, listOf("NfcA"), clock))
        settle()
        assertFalse(logFile.exists())
    }

    @Test fun `the log holds no card UID, card id, trip id, conductor or vehicle`() {
        val vm = vm(layout = LayoutVariant.A)
        vm.twoStudents()
        vm.tap(cardA); vm.tap(unknown); vm.tap(cardB)
        val trip = (vm.state.value.result as BoardResult.Started).trip
        val csv = log.csv()
        assertEquals(3, rows().size) // the control: the taps are really in there
        val banned = listOf(cardA, cardB, unknown, "6FF1AD39", "36AF5E75", "99999999", trip.id, trip.cardUuid, "f1a1", "f1a2", "juan", "v1", "dev-1", "shift-0", "Stop")
        for (word in banned) assertFalse("the log holds $word", csv.contains(word, ignoreCase = true))
        assertEquals(UsabilityLog.CSV_HEADER, csv.lines().first())
        assertTrue(rows().all { it.size == 7 })
    }

    @Test fun `the CSV the screen exports is the file's content`() {
        val vm = vm(layout = LayoutVariant.A)
        assertEquals(UsabilityLog.CSV_HEADER + "\n", vm.usabilityCsv())
        vm.tap(cardA)
        assertEquals(logFile.readText(), vm.usabilityCsv())
    }
}
