package ph.toms.conductor.ui

import ph.toms.conductor.enrol.ServerPolicy
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import ph.toms.conductor.ble.FakeReturnMachineLink
import ph.toms.conductor.ble.RmProtocol
import ph.toms.conductor.data.FakeConfigSync
import ph.toms.conductor.data.InitialConfig
import ph.toms.conductor.data.TestConfig
import ph.toms.conductor.data.TripRepository
import ph.toms.conductor.data.db.PendingEvent
import ph.toms.conductor.data.db.TomsDatabase
import ph.toms.conductor.domain.CalcMode
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.feedback.Cue
import ph.toms.conductor.feedback.RecordingFeedback
import ph.toms.conductor.location.LocationTracker
import ph.toms.conductor.nfc.CardRead
import ph.toms.conductor.service.ShiftServiceController
import ph.toms.conductor.ble.FakeRmKeyEnrolment
import ph.toms.conductor.ble.RealRmReadIntake
import ph.toms.conductor.telemetry.FakeDeviceStatusReporter
import ph.toms.conductor.telemetry.DeviceStatusReporter
import ph.toms.conductor.settings.DeviceConfigStore
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.settings.MemorySettings
import ph.toms.conductor.domain.ApprovedCardList
import ph.toms.conductor.sync.CardRegistrySync
import ph.toms.conductor.sync.ConfigRefresher
import ph.toms.conductor.sync.EventUploader
import ph.toms.conductor.sync.FakeUplinkManager
import ph.toms.conductor.sync.OutboxFlusher
import ph.toms.conductor.sync.UploadResult
import ph.toms.conductor.sync.UploadStats
import ph.toms.conductor.sync.UplinkState

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ConductorViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var db: TomsDatabase
    private lateinit var repo: TripRepository
    private lateinit var feedback: RecordingFeedback
    private lateinit var settings: MemorySettings
    private lateinit var location: LocationTracker
    private lateinit var deviceConfig: TestDeviceConfigStore
    private lateinit var flusher: OutboxFlusher
    private lateinit var vm: ConductorViewModel
    private lateinit var syncVm: SyncViewModel

    private class FakeUploader : EventUploader {
        override val channel = "data_a"
        var failWith: String? = null
        /** When set, the server refuses every event with this reason. */
        var rejectAll: String? = null
        override suspend fun upload(batch: List<PendingEvent>): UploadResult {
            failWith?.let { return UploadResult.Failed(it) }
            rejectAll?.let { reason -> return UploadResult.Acked(emptySet(), batch.associate { it.eventId to reason }) }
            return UploadResult.Acked(batch.map { it.eventId }.toSet())
        }
    }

    private class TestDeviceConfigStore(
        override val deviceId: String = "test-dev-1",
        initialUrl: String = "http://localhost:3000",
        initialToken: String? = "test-dev-1.secret",
    ) : DeviceConfigStore {
        override val serverUrl = MutableStateFlow(initialUrl)
        override val deviceToken = MutableStateFlow(initialToken)
        override fun setServerUrl(url: String) { serverUrl.value = url }
        override fun setDeviceToken(token: String?) { deviceToken.value = token }
    }

    private class FakeCardSync : CardRegistrySync {
        /** What the server answers. Null means unreachable, so a test that does not care keeps the built-in test cards. */
        var returnCards: Map<String, String>? = null
        var returnStatuses: Map<String, String> = emptyMap()
        var returnSerials: Map<String, String> = emptyMap()
        var returnLabels: Map<String, String> = emptyMap()
        var fail: Boolean = false
        override suspend fun fetchApprovedCards(): Result<ApprovedCardList> {
            val cards = returnCards
            return if (fail || cards == null) Result.failure(java.io.IOException("offline")) else Result.success(ApprovedCardList(cards, returnStatuses, returnSerials, returnLabels))
        }
    }

    private val uploader = FakeUploader()
    private val fakeCardSync = FakeCardSync()
    private val configSync = FakeConfigSync()
    private val fakeRmLink = FakeReturnMachineLink()
    private val fakeUplink = FakeUplinkManager()
    private val fakeShiftService = RecordingShiftService()

    /** Counts the foreground-service starts and stops the view model asks for. */
    private class RecordingShiftService : ShiftServiceController {
        var starts = 0
        var stops = 0
        val startedFor = mutableListOf<Pair<String, String>>()
        /** When false, startForShift models the skipped service (both permissions off). */
        var allowed = true
        override fun startForShift(vehicleId: String, routeId: String): Boolean {
            starts++
            startedFor.add(vehicleId to routeId)
            return allowed
        }
        override fun stop() {
            stops++
        }
    }


    private val fakeStatusReporter = FakeDeviceStatusReporter()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TomsDatabase::class.java).allowMainThreadQueries().build()
        repo = TripRepository(db, "test-dev-1")
        feedback = RecordingFeedback()
        settings = MemorySettings(Handedness.Right)
        location = LocationTracker(context)
        deviceConfig = TestDeviceConfigStore()
        flusher = OutboxFlusher(db.outbox(), uploader)
        vm = ConductorViewModel(
            repo, location, feedback, settings, deviceConfig, fakeCardSync,
            ConfigRefresher(repo, configSync), fakeRmLink, fakeShiftService, fakeStatusReporter,
            RealRmReadIntake(repo, db, fakeRmLink), FakeRmKeyEnrolment(), InitialConfig(TestConfig.config),
        )
        syncVm = SyncViewModel(repo, deviceConfig, flusher, fakeUplink)
        // Every trip belongs to a shift, so the tests run inside one.
        vm.startShift("juan", "v1", "r1")
        waitUntil { vm.state.value.shift != null }
    }

    /** Room runs on its own thread, so the test scheduler alone cannot tell when a database call has finished. */
    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < end) {
            testDispatcher.scheduler.advanceUntilIdle()
            Thread.sleep(10)
        }
        assertTrue("timed out waiting", condition())
    }

    /** Waits until no more database writes are arriving, so a late write cannot hit a closed database. */
    private fun drainWrites() {
        var last = -1
        var stable = 0
        val end = System.currentTimeMillis() + 3_000
        while (stable < 3 && System.currentTimeMillis() < end) {
            testDispatcher.scheduler.advanceUntilIdle()
            val now = runBlocking { db.events().count() }
            stable = if (now == last) stable + 1 else 0
            last = now
            Thread.sleep(15)
        }
    }

    @After
    fun tearDown() {
        drainWrites()
        db.close()
        Dispatchers.resetMain()
    }

    private fun read(uidHex: String = "6F:F1:AD:39", time: Long = 10_000L) =
        CardRead(uidHex, listOf("NfcA"), time)

    @Test
    fun `adding and clearing passengers updates tally and preview`() = runTest {
        advanceUntilIdle()
        // Starts with 1 regular passenger
        assertEquals(1, vm.state.value.tally.total)
        assertNotNull(vm.state.value.preview)

        vm.addPassenger("student")
        assertEquals(2, vm.state.value.tally.total)

        vm.clearPassengers()
        assertEquals(0, vm.state.value.tally.total)
        assertNull(vm.state.value.preview)
    }

    @Test
    fun `starting a trip resets the group to one regular and keeps the destination`() = runTest {
        advanceUntilIdle()
        vm.addPassenger("student")
        vm.addPassenger("student")
        val destination = vm.state.value.destinationStopId

        vm.onCardRead(read("6F:F1:AD:39"))
        advanceUntilIdle()

        val s = vm.state.value
        assertTrue(s.result is BoardResult.Started)
        assertEquals(3, (s.result as BoardResult.Started).trip.passengerCount)
        assertEquals(1, s.tally.total)
        assertEquals(1, s.tally.counts[null])
        assertEquals(destination, s.destinationStopId)
    }

    @Test
    fun `tapping an in-use card leaves the group being built alone`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        vm.addPassenger("pwd")
        val building = vm.state.value.tally

        vm.onCardRead(read("6F:F1:AD:39", 15_000L))
        advanceUntilIdle()

        assertTrue(vm.state.value.result is BoardResult.Existing)
        assertEquals(building, vm.state.value.tally)
    }

    @Test
    fun `tapping a free approved card on Board tab starts a trip and records it`() = runTest {
        advanceUntilIdle()
        vm.addPassenger(null) // 2 regular passengers
        vm.onCardRead(read("6F:F1:AD:39"))
        advanceUntilIdle()

        val res = vm.state.value.result
        assertTrue("Expected Started result, got $res", res is BoardResult.Started)
        val trip = (res as BoardResult.Started).trip
        assertEquals(2, trip.passengerCount)
        assertEquals(Cue.Done, feedback.cues.last())

        // In openTrips list
        assertEquals(1, vm.state.value.openTrips.size)
        assertEquals(trip.id, vm.state.value.openTrips.first().trip.id)
        assertEquals(CardState.ASSIGNED_UNPAID, vm.state.value.openTrips.first().state)

        // Stored in repository
        val stored = repo.loadTrips()
        assertEquals(1, stored.size)
        assertEquals(trip.id, stored.first().id)
    }

    @Test
    fun `tapping an in-use card on Board tab shows its existing trip without creating a new one`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val firstTrip = (vm.state.value.result as BoardResult.Started).trip

        // Tap the same card again (after debounce window)
        vm.onCardRead(read("6F:F1:AD:39", 15_000L))
        advanceUntilIdle()

        val secondRes = vm.state.value.result
        assertTrue("Expected Existing result, got $secondRes", secondRes is BoardResult.Existing)
        val existing = (secondRes as BoardResult.Existing).trip
        assertEquals(firstTrip.id, existing.id)
        assertEquals(Cue.Opened, feedback.cues.last())

        // Still only 1 trip in repository
        assertEquals(1, repo.loadTrips().size)
    }

    @Test
    fun `tapping an unknown card plays Refused and shows error`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("99:99:99:99"))
        advanceUntilIdle()

        val res = vm.state.value.result
        assertTrue(res is BoardResult.Refused)
        assertEquals(Cue.Refused, feedback.cues.last())
    }

    @Test
    fun `tapping a card on Collect tab focuses that trip and does not create a trip`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val trip = (vm.state.value.result as BoardResult.Started).trip

        // Switch to Collect tab
        vm.selectTab(Tab.Collect)
        assertEquals(Tab.Collect, vm.state.value.tab)

        // Tap the card while on Collect tab
        vm.onCardRead(read("6F:F1:AD:39", 15_000L))
        advanceUntilIdle()

        assertEquals(trip.id, vm.state.value.focusTripId)
        assertEquals(Cue.Opened, feedback.cues.last())
        assertEquals(1, repo.loadTrips().size)
    }

    @Test
    fun `tapping a free card on Collect tab does not create a trip`() = runTest {
        advanceUntilIdle()
        vm.selectTab(Tab.Collect)
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        assertEquals(0, repo.loadTrips().size)
        assertEquals("Open Board to start a trip", vm.state.value.notice)
        assertEquals(Cue.Refused, feedback.cues.last())
    }

    @Test
    fun `marking a trip paid updates state to ASSIGNED_PAID`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val tripId = (vm.state.value.result as BoardResult.Started).trip.id

        vm.markPaid(tripId)
        advanceUntilIdle()

        val open = vm.state.value.openTrips.first()
        assertEquals(CardState.ASSIGNED_PAID, open.state)
        assertEquals(Cue.Done, feedback.cues.last())
    }

    @Test
    fun `returning a paid card transitions through RETURNED to AVAILABLE and frees the slot`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val tripId = (vm.state.value.result as BoardResult.Started).trip.id
        vm.markPaid(tripId)
        advanceUntilIdle()

        vm.returnCard(tripId)
        advanceUntilIdle()

        // Card is released to AVAILABLE, so openTrips should now be empty
        assertTrue("openTrips should be empty after card is returned and released", vm.state.value.openTrips.isEmpty())
        assertEquals(Cue.Done, feedback.cues.last())

        // The card can now start a fresh trip
        vm.onCardRead(read("6F:F1:AD:39", 20_000L))
        advanceUntilIdle()
        assertTrue(vm.state.value.result is BoardResult.Started)
    }

    @Test
    fun `marking a card lost keeps the trip open and records the lost state`() = runTest {        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val tripId = (vm.state.value.result as BoardResult.Started).trip.id

        vm.markLost(tripId)
        advanceUntilIdle()

        // The Board card follows the state, and a lost card is not a write-off: nothing is settled.
        assertEquals(CardState.LOST, (vm.state.value.result as BoardResult.Started).state)
        assertEquals(Cue.Done, feedback.cues.last())
        // A lost card leaves the Collect list (its fare is settled and reconciled later, not collected here).
        assertTrue("the lost card is not on Collect", vm.state.value.openTrips.isEmpty())
        // The state on screen is synchronous; the recorded event lands on Room's own thread.
        waitUntil { runBlocking { db.events().all().any { it.cardState == CardState.LOST.name } } }
        assertTrue("nothing was written off", runBlocking { repo.writtenOffTripIds().isEmpty() })

        // The lost card cannot start another trip; it is refused with where to look.
        vm.onCardRead(read("6F:F1:AD:39", 20_000L))
        advanceUntilIdle()
        assertTrue(vm.state.value.result is BoardResult.Refused)
    }

    /** Feeds the shadowed LocationManager a fix from [atMillis], like the receiver would. */
    private fun gnssFixAt(atMillis: Long, lat: Double = 8.10): android.location.Location =
        android.location.Location("gps").apply {
            latitude = lat
            longitude = 124.0
            accuracy = 5f
            time = atMillis
        }

    private val lmShadow
        get() = Shadows.shadowOf(
            ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager,
        )

    @Test
    fun `a stale fix at a stop is refreshed at tap time and lands on the trip`() = runTest {
        lmShadow.setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        // The vehicle has been waiting at the stop for almost a minute: the last fix is old.
        lmShadow.setLastKnownLocation(android.location.LocationManager.GPS_PROVIDER, gnssFixAt(1_000L))
        vm.startLocation()
        waitUntil { vm.state.value.fix != null }

        // The tap happens 40 s later, so the on-screen fix is stale and TripFactory would drop it.
        vm.onCardRead(read("6F:F1:AD:39", 41_000L))
        // Run the tap as far as its one-shot fresh-fix request, then answer it with a fresh fix.
        testDispatcher.scheduler.runCurrent()
        lmShadow.simulateLocation(gnssFixAt(40_000L, lat = 8.20))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        advanceUntilIdle()

        waitUntil { runBlocking { repo.loadTrips().isNotEmpty() } }
        val trip = runBlocking { repo.loadTrips().single() }
        assertNotNull("the trip kept its location", trip.gps)
        assertEquals(8.20, trip.gps!!.lat, 0.0)
    }

    @Test
    fun `when no fresh fix comes in time the trip is still recorded without gps`() = runTest {
        lmShadow.setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        lmShadow.setLastKnownLocation(android.location.LocationManager.GPS_PROVIDER, gnssFixAt(1_000L))
        vm.startLocation()
        waitUntil { vm.state.value.fix != null }

        vm.onCardRead(read("6F:F1:AD:39", 41_000L))
        // No fix is delivered; the one-shot request times out and the trip goes out without GPS.
        advanceUntilIdle()
        waitUntil { runBlocking { repo.loadTrips().isNotEmpty() } }
        val trip = runBlocking { repo.loadTrips().single() }
        assertNull(trip.gps)
    }

    @Test
    fun `the board says getting location while the fresh fix is on its way`() = runTest {
        lmShadow.setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        lmShadow.setLastKnownLocation(android.location.LocationManager.GPS_PROVIDER, gnssFixAt(1_000L))
        vm.startLocation()
        waitUntil { vm.state.value.fix != null }

        vm.onCardRead(read("6F:F1:AD:39", 41_000L))
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.state.value.result is BoardResult.GettingLocation)

        lmShadow.simulateLocation(gnssFixAt(40_000L, lat = 8.20))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        advanceUntilIdle()
        waitUntil { runBlocking { repo.loadTrips().isNotEmpty() } }
        assertTrue("the wait ended in a started trip", vm.state.value.result is BoardResult.Started)
    }

    @Test
    fun `two taps of the same card inside the fresh-fix wait start exactly one trip`() = runTest {
        lmShadow.setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        lmShadow.setLastKnownLocation(android.location.LocationManager.GPS_PROVIDER, gnssFixAt(1_000L))
        vm.startLocation()
        waitUntil { vm.state.value.fix != null }

        // Tap 1 goes into the fresh-fix wait.
        vm.onCardRead(read("6F:F1:AD:39", 41_000L))
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.state.value.result is BoardResult.GettingLocation)

        // Tap 2 two seconds later: outside the 1.5 s debounce window, but the first tap is still
        // waiting for its fix and its trip is not recorded yet. It must start nothing.
        vm.onCardRead(read("6F:F1:AD:39", 43_000L))
        advanceUntilIdle()

        waitUntil { runBlocking { repo.loadTrips().isNotEmpty() } }
        assertEquals("one tap, one trip", 1, runBlocking { repo.loadTrips().size })
        assertEquals(
            "exactly one trip_created event reached the outbox",
            1,
            runBlocking { db.events().ofType(ph.toms.conductor.data.EventTypes.TRIP_CREATED).size },
        )
        assertTrue(vm.state.value.result is BoardResult.Started)
    }

    @Test
    fun `a cold start with no fix at all still takes the one-shot and the trip gets gps`() = runTest {
        lmShadow.setProviderEnabled(android.location.LocationManager.GPS_PROVIDER, true)
        // No last known location at all, so the screen has never had a fix (fresh app, indoors start).
        vm.startLocation()
        assertTrue("no fix yet", vm.state.value.fix == null)

        vm.onCardRead(read("6F:F1:AD:39", 41_000L))
        testDispatcher.scheduler.runCurrent()
        assertTrue(vm.state.value.result is BoardResult.GettingLocation)

        lmShadow.simulateLocation(gnssFixAt(40_500L, lat = 8.30))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        advanceUntilIdle()
        waitUntil { runBlocking { repo.loadTrips().isNotEmpty() } }
        val trip = runBlocking { repo.loadTrips().single() }
        assertNotNull("the one-shot rescue gave the trip its location", trip.gps)
        assertEquals(8.30, trip.gps!!.lat, 0.0)
    }

    @Test
    fun `openCalcFor pre-populates calculator with trip fare and switches to Calc tab`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val trip = (vm.state.value.result as BoardResult.Started).trip

        vm.openCalcFor(trip)
        assertEquals(Tab.Calc, vm.state.value.tab)
        assertEquals(CalcMode.CHANGE, vm.state.value.calcMode)
        assertEquals(trip.fareCentavos, vm.state.value.calcDueCentavos)
    }

    @Test
    fun `setting handedness updates state`() = runTest {
        advanceUntilIdle()
        assertEquals(Handedness.Right, vm.state.value.handedness)
        vm.setHandedness(Handedness.Left)
        advanceUntilIdle()
        assertEquals(Handedness.Left, vm.state.value.handedness)
    }

    @Test
    fun `flushNow triggers outbox flusher and updates uploadMessage`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        // Pending events present in outbox
        assertTrue(db.outbox().pendingCountNow() > 0)

        syncVm.flushNow()
        // Wait briefly for background thread query to complete
        var tries = 0
        while (syncVm.state.value.isUploading && tries < 20) {
            advanceUntilIdle()
            Thread.sleep(20)
            tries++
        }
        assertNotNull(syncVm.state.value.uploadMessage)
        assertTrue(syncVm.state.value.uploadMessage!!.startsWith("Uploaded"))
        assertEquals(0, db.outbox().pendingCountNow())
    }

    @Test
    fun `when uplink is restored after dead zone pending outbox events are automatically drained`() = runTest {
        advanceUntilIdle()
        fakeUplink.simulateOffline()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        waitUntil { runBlocking { db.outbox().pendingCountNow() } > 0 }
        assertTrue(db.outbox().pendingCountNow() > 0)
        assertEquals(UplinkState.Offline, syncVm.state.value.uplinkState)

        // Bus exits dead zone into 4G coverage -> Uplink restored
        fakeUplink.simulateRestored(isCellular = true)
        advanceUntilIdle()
        waitUntil { !syncVm.state.value.isUploading && runBlocking { db.outbox().pendingCountNow() } == 0 }

        assertEquals(0, db.outbox().pendingCountNow())
        assertEquals(UplinkState.Online(isCellular = true), syncVm.state.value.uplinkState)
        assertTrue(syncVm.state.value.uploadMessage!!.startsWith("Uploaded"))
    }

    @Test
    fun `updating server URL and device token updates state and enrollment`() = runTest {
        advanceUntilIdle()
        // An http bench address is a debug build thing; this test also runs in the release variant.
        syncVm.serverPolicy = ServerPolicy(allowHttp = true)
        syncVm.updateServerUrl("http://192.168.1.100:3000")
        syncVm.updateDeviceToken("dev-1.mytoken123")
        advanceUntilIdle()

        assertEquals("http://192.168.1.100:3000", syncVm.state.value.serverUrl)
        assertTrue(syncVm.state.value.isEnrolled)

        syncVm.updateDeviceToken(null)
        advanceUntilIdle()
        assertTrue(!syncVm.state.value.isEnrolled)
    }

    @Test
    fun `a release build refuses an address that is not https`() = runTest {
        advanceUntilIdle()
        syncVm.serverPolicy = ServerPolicy(allowHttp = false)
        val before = syncVm.state.value.serverUrl

        assertTrue(!syncVm.updateServerUrl("http://192.168.1.100:3000"))
        advanceUntilIdle()

        assertEquals(before, syncVm.state.value.serverUrl)
    }

    @Test
    fun `with no server address upload now and retry refused try nothing and say what to do`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val before = db.outbox().pending(10).map { it.attemptCount }
        deviceConfig.setServerUrl("")
        waitUntil { syncVm.state.value.needsServer }

        syncVm.flushNow()
        advanceUntilIdle()

        assertTrue(syncVm.state.value.needsServer)
        assertEquals("Set the server address on More", syncVm.state.value.uploadMessage)
        assertTrue(!syncVm.state.value.isUploading)
        assertEquals("no attempt was counted against the waiting events", before, db.outbox().pending(10).map { it.attemptCount })
        assertTrue("the events are still waiting", db.outbox().pendingCountNow() > 0)

        syncVm.retryRefused()
        advanceUntilIdle()
        assertEquals("Set the server address on More", syncVm.state.value.uploadMessage)
    }

    @Test
    fun `retry refused events sends them again, and a second refusal parks them again`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        uploader.rejectAll = "unknown device"
        syncVm.flushNow()
        waitUntil { !syncVm.state.value.isUploading && syncVm.state.value.parkedCount > 0 }
        val parked = syncVm.state.value.parkedCount
        assertTrue(parked > 0)
        assertTrue("the reason is listed", syncVm.state.value.parked.all { it.reason == "unknown device" })

        // The server still refuses: each press is one try, the events go back to parked with the reason it gave now.
        uploader.rejectAll = "still unknown"
        syncVm.retryRefused()
        waitUntil { !syncVm.state.value.isUploading && syncVm.state.value.parked.all { it.reason == "still unknown" } && syncVm.state.value.parkedCount >= parked }
        assertEquals(0, db.outbox().pendingCountNow())

        // The cause is fixed: the next press delivers them and the list empties.
        uploader.rejectAll = null
        syncVm.retryRefused()
        waitUntil { !syncVm.state.value.isUploading && syncVm.state.value.parkedCount == 0 }
        assertEquals(0, db.outbox().pendingCountNow())
        assertTrue(syncVm.state.value.parked.isEmpty())
    }

    @Test
    fun `a refused event is reported as set aside and counted as parked, not pending`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        uploader.rejectAll = "unknown device"

        syncVm.flushNow()
        var tries = 0
        while (syncVm.state.value.isUploading && tries < 20) {
            advanceUntilIdle()
            Thread.sleep(20)
            tries++
        }
        advanceUntilIdle()

        assertTrue(syncVm.state.value.uploadMessage!!.contains("refused by the server"))
        assertEquals(0, db.outbox().pendingCountNow())
        assertTrue(db.outbox().parkedCountNow() > 0)
        var seen = 0
        while (syncVm.state.value.parkedCount == 0 && seen++ < 20) { advanceUntilIdle(); Thread.sleep(20) }
        assertTrue(syncVm.state.value.parkedCount > 0)
        assertEquals(0, syncVm.state.value.pendingCount)
    }

    @Test
    fun `syncApprovedCards updates approvedCards in config and caches them in Room`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("99998888" to "custom-uuid-99")
        vm.syncApprovedCards()
        var tries = 0
        while (vm.state.value.config.approvedCards.cardUuidFor("99998888") == null && tries < 20) {
            advanceUntilIdle()
            Thread.sleep(20)
            tries++
        }

        assertEquals("custom-uuid-99", vm.state.value.config.approvedCards.cardUuidFor("99998888"))
        val cached = repo.loadApprovedCards()
        assertNotNull(cached)
        assertEquals("custom-uuid-99", cached!!["99998888"])
    }

    /** Runs a sync and waits until the fake has been asked and the state has settled. */
    private fun TestScope.syncAndWait(until: () -> Boolean) {
        vm.syncApprovedCards()
        var tries = 0
        while (!until() && tries < 30) {
            advanceUntilIdle()
            Thread.sleep(20)
            tries++
        }
        advanceUntilIdle()
    }

    @Test
    fun `tapping a card the office marked lost says so instead of card not recognised`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "uuid-ok")
        fakeCardSync.returnStatuses = mapOf("0BAD1111" to "lost")
        syncAndWait { vm.state.value.config.approvedCards.blockedStatusFor("0BAD1111") != null }

        vm.onCardRead(read("0B:AD:11:11"))
        advanceUntilIdle()

        val res = vm.state.value.result
        assertTrue("Expected Refused, got $res", res is BoardResult.Refused)
        assertEquals("Card reported lost. Keep it and tell the office.", (res as BoardResult.Refused).message)
        assertEquals(Cue.Refused, feedback.cues.last())
        assertEquals(0, repo.loadTrips().size)
    }

    @Test
    fun `each reason gets its own message`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "uuid-ok")
        fakeCardSync.returnStatuses = mapOf("0BAD2222" to "suspended", "0BAD3333" to "retired")
        syncAndWait { vm.state.value.config.approvedCards.blockedStatusFor("0BAD3333") != null }

        vm.onCardRead(read("0BAD2222", 10_000L))
        advanceUntilIdle()
        assertEquals("Card suspended. Do not use.", (vm.state.value.result as BoardResult.Refused).message)

        vm.onCardRead(read("0BAD3333", 20_000L))
        advanceUntilIdle()
        assertEquals("Card retired. Do not use.", (vm.state.value.result as BoardResult.Refused).message)
    }

    @Test
    fun `a card that was never in the registry is still just not recognised`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "uuid-ok")
        fakeCardSync.returnStatuses = mapOf("0BAD1111" to "lost")
        syncAndWait { vm.state.value.config.approvedCards.blockedStatusFor("0BAD1111") != null }

        vm.onCardRead(read("99:99:99:99"))
        advanceUntilIdle()
        assertEquals("Card not recognised", (vm.state.value.result as BoardResult.Refused).message)
    }

    @Test
    fun `a card that goes missing from the list while a passenger is aboard can still be tapped to collect`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val trip = (vm.state.value.result as BoardResult.Started).trip

        // The office marks that card lost while the passenger is still aboard.
        fakeCardSync.returnCards = emptyMap()
        fakeCardSync.returnStatuses = mapOf("6FF1AD39" to "lost")
        syncAndWait { vm.state.value.config.approvedCards.blockedStatusFor("6FF1AD39") != null }

        vm.onCardRead(read("6F:F1:AD:39", 30_000L))
        advanceUntilIdle()
        val res = vm.state.value.result
        assertTrue("Expected the open trip, got $res", res is BoardResult.Existing)
        assertEquals(trip.id, (res as BoardResult.Existing).trip.id)
        assertEquals(1, repo.loadTrips().size)
    }

    @Test
    fun `the number printed on a card reaches the phone with the sync and stays through a restart`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1", "AABBCCDD" to "uuid-2")
        fakeCardSync.returnSerials = mapOf("6FF1AD39" to "RP-0042")
        syncAndWait { vm.state.value.config.approvedCards.serialFor("6FF1AD39") != null }

        // Found however the reader writes the chip, and none for a card with no number.
        assertEquals("RP-0042", vm.state.value.config.approvedCards.serialFor("6F:F1:AD:39"))
        assertEquals(null, vm.state.value.config.approvedCards.serialFor("AABBCCDD"))
        // Saved, so a phone that starts with no signal still shows it.
        assertEquals(mapOf("6FF1AD39" to "RP-0042"), repo.loadApprovedCardList()!!.serials)
    }

    @Test
    fun `a phone that starts with no signal still shows the numbers it saved`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1")
        fakeCardSync.returnSerials = mapOf("6FF1AD39" to "RP-0042")
        syncAndWait { vm.state.value.config.approvedCards.serialFor("6FF1AD39") != null }

        // A second start over the same database, with the server unreachable: the saved list is what it works from.
        fakeCardSync.fail = true
        val restarted = ConductorViewModel(
            repo, location, feedback, settings, deviceConfig, fakeCardSync,
            ConfigRefresher(repo, configSync), fakeRmLink, fakeShiftService, fakeStatusReporter,
            RealRmReadIntake(repo, db, fakeRmLink), FakeRmKeyEnrolment(), InitialConfig(TestConfig.config),
        )
        waitUntil { restarted.state.value.config.approvedCards.serialFor("6FF1AD39") != null }
        assertEquals("RP-0042", restarted.state.value.config.approvedCards.serialFor("6F:F1:AD:39"))
    }

    @Test
    fun `the Collect row has the card's number once the card is on the list`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1")
        fakeCardSync.returnSerials = mapOf("6FF1AD39" to "RP-0042")
        syncAndWait { vm.state.value.config.approvedCards.serialFor("6FF1AD39") != null }
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        val open = vm.state.value.openTrips.single()
        // The very function the Collect row calls, so a change to what the row shows fails here.
        assertEquals("Card RP-0042", ph.toms.conductor.ui.cardNumberLine(vm.state.value.config.approvedCards, open.trip))
    }

    @Test
    fun `the Collect row names the card by number and label, the way the website's Card Label column does`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1")
        fakeCardSync.returnSerials = mapOf("6FF1AD39" to "RP-0042")
        fakeCardSync.returnLabels = mapOf("6FF1AD39" to "Front door")
        syncAndWait { vm.state.value.config.approvedCards.labelFor("6FF1AD39") != null }
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        val trip = vm.state.value.openTrips.single().trip
        assertEquals("Card RP-0042 \u00B7 Front door", ph.toms.conductor.ui.cardNumberLine(vm.state.value.config.approvedCards, trip))
        assertEquals(mapOf("6FF1AD39" to "Front door"), repo.loadApprovedCardList()!!.labels)
    }

    @Test
    fun `a label alone still names the card, and a number alone shows just the number`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val trip = vm.state.value.openTrips.single().trip
        fun line(serials: Map<String, String>, labels: Map<String, String>) =
            ph.toms.conductor.ui.cardNumberLine(ph.toms.conductor.domain.ApprovedCards(emptyMap(), emptyMap(), serials, labels), trip)
        assertEquals("Card Front door", line(emptyMap(), mapOf("6FF1AD39" to "Front door")))
        assertEquals("Card RP-0042", line(mapOf("6FF1AD39" to "RP-0042"), emptyMap()))
        assertEquals(null, line(emptyMap(), emptyMap()))
    }

    @Test
    fun `a phone that starts with no signal still shows the labels it saved, and an older save loads with none`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1")
        fakeCardSync.returnLabels = mapOf("6FF1AD39" to "Front door")
        syncAndWait { vm.state.value.config.approvedCards.labelFor("6FF1AD39") != null }
        fakeCardSync.fail = true
        val restarted = ConductorViewModel(
            repo, location, feedback, settings, deviceConfig, fakeCardSync,
            ConfigRefresher(repo, configSync), fakeRmLink, fakeShiftService, fakeStatusReporter,
            RealRmReadIntake(repo, db, fakeRmLink), FakeRmKeyEnrolment(), InitialConfig(TestConfig.config),
        )
        waitUntil { restarted.state.value.config.approvedCards.labelFor("6FF1AD39") != null }
        assertEquals("Front door", restarted.state.value.config.approvedCards.labelFor("6F:F1:AD:39"))

        db.config().put(ph.toms.conductor.data.db.ConfigCacheEntity(key = "approved_card_labels", version = 1, json = "not json", fetchedAtMillis = 0))
        assertTrue(repo.loadApprovedCardList()!!.labels.isEmpty())
    }

    @Test
    fun `a card with no number gets no line on the Collect row`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        assertEquals(null, ph.toms.conductor.ui.cardNumberLine(vm.state.value.config.approvedCards, vm.state.value.openTrips.single().trip))
    }

    @Test
    fun `a card taken out of service keeps its number, so it is still named on the Collect list`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("6FF1AD39" to "00000000-0000-4000-8000-00000000f1a1")
        fakeCardSync.returnSerials = mapOf("6FF1AD39" to "RP-0042")
        syncAndWait { vm.state.value.config.approvedCards.serialFor("6FF1AD39") != null }
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        fakeCardSync.returnCards = emptyMap()
        fakeCardSync.returnStatuses = mapOf("6FF1AD39" to "lost")
        syncAndWait { vm.state.value.config.approvedCards.cardUuidFor("6FF1AD39") == null }

        assertEquals("Card RP-0042", ph.toms.conductor.ui.cardNumberLine(vm.state.value.config.approvedCards, vm.state.value.openTrips.single().trip))
    }

    @Test
    fun `an empty list from the server clears the saved cards, so a card taken out of service stops working`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("99998888" to "custom-uuid-99")
        syncAndWait { vm.state.value.config.approvedCards.cardUuidFor("99998888") != null }
        assertEquals("custom-uuid-99", repo.loadApprovedCards()!!["99998888"])

        fakeCardSync.returnCards = emptyMap()
        fakeCardSync.returnStatuses = mapOf("99998888" to "retired")
        syncAndWait { vm.state.value.config.approvedCards.cardUuidFor("99998888") == null }

        assertEquals(null, vm.state.value.config.approvedCards.cardUuidFor("99998888"))
        assertEquals("retired", vm.state.value.config.approvedCards.blockedStatusFor("99998888"))
        assertTrue(repo.loadApprovedCards()!!.isEmpty())
        assertEquals("retired", repo.loadApprovedCardList()!!.statuses["99998888"])
    }

    @Test
    fun `a failed sync leaves the saved cards alone, so the conductor keeps working offline`() = runTest {
        advanceUntilIdle()
        fakeCardSync.returnCards = mapOf("99998888" to "custom-uuid-99")
        syncAndWait { vm.state.value.config.approvedCards.cardUuidFor("99998888") != null }

        fakeCardSync.fail = true
        syncAndWait { false }

        assertEquals("custom-uuid-99", vm.state.value.config.approvedCards.cardUuidFor("99998888"))
        assertEquals("custom-uuid-99", repo.loadApprovedCards()!!["99998888"])
    }

    @Test
    fun `the saved statuses survive being saved and loaded`() = runTest {
        repo.saveApprovedCardList(ApprovedCardList(mapOf("AA" to "u1"), mapOf("BB" to "lost")))
        val loaded = repo.loadApprovedCardList()!!
        assertEquals(mapOf("AA" to "u1"), loaded.cards)
        assertEquals(mapOf("BB" to "lost"), loaded.statuses)
    }

    @Test
    fun `the saved card numbers survive being saved and loaded, and an older save loads with none`() = runTest {
        repo.saveApprovedCardList(ApprovedCardList(mapOf("AA" to "u1"), mapOf("BB" to "lost"), mapOf("AA" to "RP-1", "BB" to "RP-2")))
        val loaded = repo.loadApprovedCardList()!!
        assertEquals(mapOf("AA" to "RP-1", "BB" to "RP-2"), loaded.serials)
        assertEquals(mapOf("AA" to "u1"), loaded.cards)

        // A list saved before card numbers existed has no numbers key at all.
        db.config().put(ph.toms.conductor.data.db.ConfigCacheEntity(key = "approved_card_serials", version = 1, json = "not json", fetchedAtMillis = 0))
        assertTrue(repo.loadApprovedCardList()!!.serials.isEmpty())
        assertEquals(mapOf("AA" to "u1"), repo.loadApprovedCardList()!!.cards)
    }

    @Test
    fun `a list saved by the older app, with no statuses, still loads`() = runTest {
        // Written the way the previous version wrote it: only the card map, under the old key.
        repo.saveApprovedCards(mapOf("AA" to "u1"))
        db.config().put(
            ph.toms.conductor.data.db.ConfigCacheEntity(key = "approved_card_statuses", version = 1, json = "not json", fetchedAtMillis = 0),
        )
        val loaded = repo.loadApprovedCardList()!!
        assertEquals(mapOf("AA" to "u1"), loaded.cards)
        assertTrue(loaded.statuses.isEmpty())
    }

    @Test
    fun `nothing is saved yet means no list, not an empty one`() = runTest {
        assertEquals(null, repo.loadApprovedCardList())
        assertEquals(null, repo.loadApprovedCards())
    }

    // ---- Return Machine BLE integration tests

    @Test
    fun `paid_check with paid card resolves trip, releases card, and replies OK`() = runTest {
        advanceUntilIdle()
        // 1. Conductor starts trip on board
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        val tripId = (vm.state.value.result as BoardResult.Started).trip.id
        // 2. Conductor marks trip paid
        vm.markPaid(tripId)
        advanceUntilIdle()
        assertEquals(CardState.ASSIGNED_PAID, vm.state.value.openTrips.single().state)

        // 3. Passenger taps card at exit Return Machine -> RM queries paid_check
        fakeRmLink.emitPaidCheck(checkSeq = 101L, uidHex = "6F:F1:AD:39")
        advanceUntilIdle()

        // 4. Phone answers VERDICT_OK (0)
        assertEquals(1, fakeRmLink.sentPaidReplies.size)
        assertEquals(101L, fakeRmLink.sentPaidReplies.last().checkSeq)
        assertEquals(RmProtocol.VERDICT_OK, fakeRmLink.sentPaidReplies.last().verdict)

        // 5. Trip is completed and card released to AVAILABLE
        assertTrue(vm.state.value.openTrips.isEmpty())
        waitUntil { runBlocking { repo.loadCardStates()["6FF1AD39"] } == CardState.AVAILABLE }
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()["6FF1AD39"])
    }

    @Test
    fun `paid_check with unpaid card triggers RETURNED_UNPAID alarm and replies UNPAID`() = runTest {
        advanceUntilIdle()
        // 1. Conductor starts trip (unpaid by default)
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        assertEquals(CardState.ASSIGNED_UNPAID, vm.state.value.openTrips.single().state)

        // 2. Passenger attempts to exit without paying
        fakeRmLink.emitPaidCheck(checkSeq = 102L, uidHex = "6F:F1:AD:39")
        advanceUntilIdle()

        // 3. Phone answers VERDICT_UNPAID (1)
        assertEquals(1, fakeRmLink.sentPaidReplies.size)
        assertEquals(102L, fakeRmLink.sentPaidReplies.last().checkSeq)
        assertEquals(RmProtocol.VERDICT_UNPAID, fakeRmLink.sentPaidReplies.last().verdict)

        // 4. Card transitions to RETURNED_UNPAID and appears as alarm in Collect list
        assertEquals(CardState.RETURNED_UNPAID, vm.state.value.openTrips.single().state)
        waitUntil { runBlocking { repo.loadCardStates()["6FF1AD39"] } == CardState.RETURNED_UNPAID }
        assertEquals(CardState.RETURNED_UNPAID, repo.loadCardStates()["6FF1AD39"])
    }

    @Test
    fun `clearAlarm resolves card to available and sends remote alarm silence command to RM`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()
        fakeRmLink.emitPaidCheck(checkSeq = 105L, uidHex = "6F:F1:AD:39")
        advanceUntilIdle()
        assertEquals(CardState.RETURNED_UNPAID, vm.state.value.openTrips.single().state)

        val tripId = vm.state.value.openTrips.single().trip.id
        assertEquals(0, fakeRmLink.alarmClearCalls)

        // Conductor taps "Clear alarm" on phone
        vm.clearAlarm(tripId)
        advanceUntilIdle()

        // 1. Sends hardware silence command 0x05 to RM via CHAR_DIAG
        assertEquals(1, fakeRmLink.alarmClearCalls)

        // 2. Card resolves to AVAILABLE and is cleared from open trips
        assertTrue(vm.state.value.openTrips.isEmpty())
        waitUntil { runBlocking { repo.loadCardStates()["6FF1AD39"] } == CardState.AVAILABLE }
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()["6FF1AD39"])
    }

    @Test
    fun `paid_check with unknown card replies UNKNOWN`() = runTest {
        advanceUntilIdle()
        fakeRmLink.emitPaidCheck(checkSeq = 103L, uidHex = "99:88:77:66")
        advanceUntilIdle()

        assertEquals(1, fakeRmLink.sentPaidReplies.size)
        assertEquals(103L, fakeRmLink.sentPaidReplies.last().checkSeq)
        assertEquals(RmProtocol.VERDICT_UNKNOWN, fakeRmLink.sentPaidReplies.last().verdict)
    }

    @Test
    fun `paid_check with card already returned replies ALREADY_RETURNED`() = runTest {
        advanceUntilIdle()
        // Card is available / not currently in trip
        fakeRmLink.emitPaidCheck(checkSeq = 104L, uidHex = "6F:F1:AD:39")
        advanceUntilIdle()

        assertEquals(1, fakeRmLink.sentPaidReplies.size)
        assertEquals(104L, fakeRmLink.sentPaidReplies.last().checkSeq)
        assertEquals(RmProtocol.VERDICT_ALREADY_RETURNED, fakeRmLink.sentPaidReplies.last().verdict)
    }

    @Test
    fun `RM connection automatically syncs full card state table snapshot`() = runTest {
        advanceUntilIdle()
        vm.onCardRead(read("6F:F1:AD:39", 10_000L))
        advanceUntilIdle()

        fakeRmLink.simulateConnected("TOMS-RM-3C48")
        advanceUntilIdle()

        assertTrue(fakeRmLink.sentStateUpdates.isNotEmpty())
        val update = fakeRmLink.sentStateUpdates.last()
        assertTrue(update.snapshot)
        assertTrue(update.entries.any { it.uidHex == "6FF1AD39" && it.status == RmProtocol.STATUS_ASSIGNED_UNPAID })
    }

    @Test
    fun `heartbeat telemetry updates rmHeartbeat in state`() = runTest {
        advanceUntilIdle()
        val hb = RmProtocol.Heartbeat(
            uptimeS = 120L,
            batteryPct = 92,
            batteryMv = 4150,
            nfcStatus = 0,
            stateVersion = 1L,
            bufferedReads = 0,
            resetReason = 0,
        )
        fakeRmLink.emitHeartbeat(hb)
        advanceUntilIdle()

        assertEquals(hb, vm.state.value.rmHeartbeat)
        assertEquals(92, vm.state.value.rmHeartbeat?.batteryPct)
    }

    // ---- foreground service follows the shift

    @Test
    fun `the foreground service starts with the shift and stops at End Shift`() = runTest {
        advanceUntilIdle()
        assertEquals(1, fakeShiftService.starts)
        assertEquals(listOf("v1" to "r1"), fakeShiftService.startedFor)
        assertEquals(0, fakeShiftService.stops)

        vm.requestEndShift()
        waitUntil { vm.state.value.endPrompt != null }
        vm.confirmEndShift(writeOff = false)
        // The stop happens after the endShift transaction commits on Room's real IO thread.
        waitUntil { fakeShiftService.stops == 1 }
        assertNull(vm.state.value.shift)
    }

    @Test
    fun `a resumed shift starts the service once, and the blocked path never stops it twice`() = runTest {
        advanceUntilIdle()
        vm.requestEndShift()
        waitUntil { vm.state.value.endPrompt != null }
        vm.confirmEndShift(writeOff = true)
        waitUntil { fakeShiftService.stops == 1 }

        // A new start opens the service again: two starts total.
        vm.startShift("maria", "v1", "r1")
        waitUntil { vm.state.value.shift != null }
        assertEquals(2, fakeShiftService.starts)
        assertEquals(1, fakeShiftService.stops)
    }

    @Test
    fun `a blocked start leaves the earlier service running`() = runTest {
        advanceUntilIdle()
        val firstStarts = fakeShiftService.starts
        assertEquals(1, firstStarts)

        // Another conductor tries to start: the shift is blocked, nothing is started or stopped.
        vm.startShift("maria", "v1", "r1")
        waitUntil { vm.state.value.blockedBy != null }
        advanceUntilIdle()

        assertEquals(firstStarts, fakeShiftService.starts)
        assertEquals(0, fakeShiftService.stops)
    }

    @Test
    fun `a skipped service (both permissions off) sets a note on screen`() = runTest {
        fakeShiftService.allowed = false
        vm.startShift("juan", "v1", "r1")
        // The second start runs applyStart again, which sets the note when the controller skips.
        waitUntil { vm.state.value.serviceNote != null }

        assertEquals(SERVICE_NOTE, vm.state.value.serviceNote)
        // The shift still works; only the background protection is missing.
        assertEquals(2, fakeShiftService.starts)
        fakeShiftService.allowed = true
    }

    @Test
    fun `keep screen on follows the setting`() = runTest {
        advanceUntilIdle()
        assertTrue(vm.state.value.keepScreenOn)
        vm.setKeepScreenOn(false)
        advanceUntilIdle()
        assertFalse(vm.state.value.keepScreenOn)
    }
}
