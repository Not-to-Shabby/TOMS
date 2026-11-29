package ph.toms.conductor.enrol

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import ph.toms.conductor.settings.DeviceConfigStore

/** A store that records every call, so a test can prove nothing was written. */
private class RecordingConfig(server: String = "", token: String? = null) : DeviceConfigStore {
    override val deviceId = "phone-test"
    override val serverUrl = MutableStateFlow(server)
    override val deviceToken = MutableStateFlow(token)
    val calls = mutableListOf<String>()
    var failToken = false
    override fun setServerUrl(url: String) { calls += "server"; serverUrl.value = url }
    override fun setDeviceToken(token: String?) {
        calls += "token"
        if (failToken) throw IllegalStateException("keystore")
        deviceToken.value = token
    }
}

private class FakePair(var result: PairResult) : PairService {
    val calls = mutableListOf<Triple<ServerAddress, String, String>>()
    override suspend fun pair(server: ServerAddress, code: String, deviceId: String): PairResult {
        calls += Triple(server, code, deviceId)
        return result
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EnrolViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val code = "K7M29XQFR4TH" // fake
    private val token = "phone-test.fake-secret-for-tests"
    private val release = ServerPolicy(allowHttp = false)

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun qr(server: String) = "toms-enrol://v1?server=${URLEncoder.encode(server, "UTF-8")}&code=K7M2-9XQF-R4TH"

    private fun vm(config: RecordingConfig, pair: FakePair, policy: ServerPolicy = release) =
        EnrolViewModel(config, pair).also { it.policy = policy }

    private fun run(vm: EnrolViewModel) = dispatcher.scheduler.advanceUntilIdle()

    // ---- nothing before the person confirms

    @Test fun `a scan stops at the dialog with no request and nothing stored`() {
        val config = RecordingConfig(); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
        v.onScanned(qr("https://toms.example"))
        run(v)
        assertEquals(EnrolStep.Confirm, v.state.value.step)
        assertEquals("toms.example", v.state.value.confirm!!.server.hostForDisplay)
        assertTrue(pair.calls.isEmpty())
        assertTrue(config.calls.isEmpty())
    }

    @Test fun `typing a code stops at the dialog too`() {
        val config = RecordingConfig("https://toms.example"); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
        v.submitTyped("k7m2 9xqf r4th", "")
        run(v)
        assertEquals(EnrolStep.Confirm, v.state.value.step)
        assertTrue(pair.calls.isEmpty())
        assertTrue(config.calls.isEmpty())
    }

    @Test fun `cancel leaves the server, the token and the device id exactly as they were`() {
        val config = RecordingConfig("https://old.example", "phone-test.old"); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
        v.onScanned(qr("https://other.example"))
        v.cancel()
        run(v)
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertNull(v.state.value.confirm)
        assertTrue(pair.calls.isEmpty())
        assertTrue(config.calls.isEmpty())
        assertEquals("https://old.example", config.serverUrl.value)
        assertEquals("phone-test.old", config.deviceToken.value)
        assertEquals("phone-test", config.deviceId)
    }

    @Test fun `the code is held only between the scan and the answer, and dropped on cancel, success and failure`() {
        val a = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        assertFalse(a.holdsCode)
        a.onScanned(qr("https://toms.example"))
        assertTrue(a.holdsCode)
        a.cancel()
        assertFalse("after cancel", a.holdsCode)

        val b = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        b.onScanned(qr("https://toms.example")); b.confirm(); run(b)
        assertFalse("after success", b.holdsCode)

        val c = vm(RecordingConfig(), FakePair(PairResult.Failed(PairFailure.Refused)))
        c.onScanned(qr("https://toms.example")); c.confirm(); run(c)
        assertFalse("after failure", c.holdsCode)

        val d = vm(RecordingConfig("https://toms.example"), FakePair(PairResult.Enrolled(token)))
        d.submitTyped("K7M2-9XQF-R4TH", "")
        assertTrue(d.holdsCode)
        d.reset()
        assertFalse("after reset", d.holdsCode)
    }

    @Test fun `after cancel a stray confirm sends nothing`() {
        val config = RecordingConfig(); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
        v.onScanned(qr("https://toms.example"))
        v.cancel()
        v.confirm()
        run(v)
        assertTrue(pair.calls.isEmpty())
        assertTrue(config.calls.isEmpty())
    }

    @Test fun `a QR for another host while a server is stored shows the switch warning with both hosts`() {
        val v = vm(RecordingConfig("https://old.example"), FakePair(PairResult.Enrolled(token)))
        v.onScanned(qr("https://toms.perchbuilds.me.evil.example"))
        val ask = v.state.value.confirm!!
        assertEquals("toms.perchbuilds.me.evil.example", ask.server.hostForDisplay)
        assertEquals("old.example", ask.switchingFrom)
    }

    @Test fun `the same host written differently is not a switch`() {
        val v = vm(RecordingConfig("https://toms.example/"), FakePair(PairResult.Enrolled(token)))
        v.onScanned(qr("https://TOMS.example"))
        assertNull(v.state.value.confirm!!.switchingFrom)
    }

    @Test fun `no stored server is not a switch`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        v.onScanned(qr("https://toms.example"))
        assertNull(v.state.value.confirm!!.switchingFrom)
    }

    @Test fun `a release build refuses an http server in a QR and in the typed field`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        v.onScanned(qr("http://toms.example"))
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertNotNull(v.state.value.message)
        v.submitTyped("K7M2-9XQF-R4TH", "http://toms.example")
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertTrue(v.state.value.message!!.contains("https://"))
    }

    @Test fun `a debug build takes an http server to the dialog`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)), ServerPolicy(allowHttp = true))
        v.onScanned(qr("http://10.0.2.2:3000"))
        assertEquals("http", v.state.value.confirm!!.server.scheme)
    }

    @Test fun `a QR that is not an enrolment code is refused without echoing it`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        v.onScanned("https://evil.example/login?x=secretish-payload")
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertEquals("That is not a TOMS enrolment code.", v.state.value.message)
        assertFalse(v.state.value.toString().contains("secretish-payload"))
    }

    @Test fun `a typed code that is not a code is refused and the stored server needs no field`() {
        val v = vm(RecordingConfig("https://toms.example"), FakePair(PairResult.Enrolled(token)))
        assertFalse(v.state.value.needsServerField)
        v.submitTyped("K7M2-9XQF-R4T0", "")
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertTrue(v.state.value.message!!.contains("right form"))
        assertTrue(vm(RecordingConfig(), FakePair(PairResult.Enrolled(token))).state.value.needsServerField)
    }

    // ---- the answer

    @Test fun `confirm sends the confirmed server, the code and this phone's own id, then stores server and token`() {
        val config = RecordingConfig("https://old.example"); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
        v.onScanned(qr("https://toms.example"))
        v.confirm()
        run(v)
        assertEquals(1, pair.calls.size)
        assertEquals("https://toms.example", pair.calls[0].first.url)
        assertEquals(code, pair.calls[0].second)
        assertEquals("phone-test", pair.calls[0].third)
        assertEquals(listOf("server", "token"), config.calls)
        assertEquals("https://toms.example", config.serverUrl.value)
        assertEquals(token, config.deviceToken.value)
        assertEquals(EnrolStep.Done, v.state.value.step)
    }

    @Test fun `the stored server is not touched when the pairing fails`() {
        for (why in listOf(PairFailure.Refused, PairFailure.AlreadyEnrolled, PairFailure.TooMany(5), PairFailure.BadForm, PairFailure.NoConnection,
            PairFailure.Redirected, PairFailure.ServerError, PairFailure.BadAnswer)) {
            val config = RecordingConfig("https://old.example", "phone-test.old"); val v = vm(config, FakePair(PairResult.Failed(why)))
            v.onScanned(qr("https://toms.example"))
            v.confirm()
            run(v)
            assertTrue("$why", config.calls.isEmpty())
            assertEquals("https://old.example", config.serverUrl.value)
            assertEquals("phone-test.old", config.deviceToken.value)
            assertEquals(EnrolStep.Choose, v.state.value.step)
            assertEquals(EnrolViewModel.plainWords(why), v.state.value.message)
        }
    }

    @Test fun `if the token cannot be saved the server is put back and the person is told nothing changed`() {
        val config = RecordingConfig("https://old.example").also { it.failToken = true }
        val v = vm(config, FakePair(PairResult.Enrolled(token)))
        v.onScanned(qr("https://toms.example"))
        v.confirm()
        run(v)
        assertEquals("https://old.example", config.serverUrl.value)
        assertNull(config.deviceToken.value)
        assertEquals(EnrolStep.Choose, v.state.value.step)
        assertTrue(v.state.value.message!!.contains("Nothing was changed"))
    }

    @Test fun `a second confirm while the call is out sends nothing more`() {
        val pair = FakePair(PairResult.Enrolled(token)); val v = vm(RecordingConfig(), pair)
        v.onScanned(qr("https://toms.example"))
        v.confirm(); v.confirm()
        run(v)
        assertEquals(1, pair.calls.size)
    }

    // ---- no secrets kept or printed

    @Test fun `the state holds no code, QR text or token after success, failure and cancel`() {
        fun assertClean(v: EnrolViewModel) {
            val text = v.state.value.toString()
            for (secret in listOf("K7M2", "9XQF", "R4TH", "fake-secret", "toms-enrol")) assertFalse("$secret in state", text.contains(secret, ignoreCase = true))
        }
        run {
            val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token))); v.onScanned(qr("https://toms.example"))
            assertClean(v); v.confirm(); run(v); assertClean(v)
        }
        run {
            val v = vm(RecordingConfig(), FakePair(PairResult.Failed(PairFailure.Refused))); v.onScanned(qr("https://toms.example"))
            v.confirm(); run(v); assertClean(v)
        }
        run {
            val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token))); v.onScanned(qr("https://toms.example"))
            v.cancel(); assertClean(v)
        }
        run {
            val v = vm(RecordingConfig("https://toms.example"), FakePair(PairResult.Enrolled(token))); v.submitTyped("K7M2-9XQF-R4TH", "")
            assertClean(v)
        }
    }

    @Test fun `the whole flow prints neither the code nor the token to the log or the console, and the control proves the collector sees`() {
        ShadowLog.clear()
        val out = ByteArrayOutputStream(); val oldOut = System.out; val oldErr = System.err
        System.setOut(PrintStream(out)); System.setErr(PrintStream(out))
        try {
            val config = RecordingConfig(); val v = vm(config, FakePair(PairResult.Enrolled(token)))
            v.onScanned(qr("https://toms.example")); v.confirm(); run(v)
            v.reset(); v.submitTyped("K7M2-9XQF-R4TH", "toms.example"); v.cancel()
            android.util.Log.i("control", "marker-for-the-positive-control")
            println("marker-on-console")
        } finally { System.setOut(oldOut); System.setErr(oldErr) }
        val logs = ShadowLog.getLogs().joinToString("\n") { "${it.tag}: ${it.msg}" }
        assertTrue(logs.contains("marker-for-the-positive-control"))
        assertTrue(out.toString().contains("marker-on-console"))
        for (all in listOf(logs, out.toString())) {
            for (secret in listOf("K7M2", "9XQF", "R4TH", "fake-secret")) assertFalse("$secret printed", all.contains(secret, ignoreCase = true))
        }
    }

    // ---- the camera

    @Test fun `typing never asks for the camera`() {
        val v = vm(RecordingConfig("https://toms.example"), FakePair(PairResult.Enrolled(token)))
        v.submitTyped("K7M2-9XQF-R4TH", "")
        v.confirm(); run(v)
        assertFalse(v.state.value.wantsCamera)
        assertNull(v.state.value.cameraNote)
    }

    @Test fun `Scan asks the screen to open the camera once, and the screen clears the request`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        v.startScan()
        assertTrue(v.state.value.wantsCamera)
        v.scanHandled()
        assertFalse(v.state.value.wantsCamera)
    }

    @Test fun `a refused camera says so in plain words and the typed path stays usable`() {
        for (permanent in listOf(false, true)) {
            val config = RecordingConfig("https://toms.example"); val pair = FakePair(PairResult.Enrolled(token)); val v = vm(config, pair)
            v.startScan(); v.onCameraDenied(permanent)
            val note = v.state.value.cameraNote!!
            assertTrue(note.contains("The camera is not allowed for TOMS. You can type the code instead."))
            assertEquals(permanent, note.contains("Settings"))
            assertFalse(note.contains("restart the device"))
            assertEquals(EnrolStep.Choose, v.state.value.step)
            v.submitTyped("K7M2-9XQF-R4TH", "")
            assertEquals(EnrolStep.Confirm, v.state.value.step)
            v.confirm(); run(v)
            assertEquals(EnrolStep.Done, v.state.value.step)
        }
    }

    @Test fun `the scanner closing with the missing-permission flag is a refusal, and without it just closes`() {
        val v = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        v.onScanCancelled(missingPermission = true)
        assertNotNull(v.state.value.cameraNote)
        val w = vm(RecordingConfig(), FakePair(PairResult.Enrolled(token)))
        w.onScanCancelled(missingPermission = false)
        assertNull(w.state.value.cameraNote)
        assertEquals(EnrolStep.Choose, w.state.value.step)
    }

    @Test fun `the permission prompt never appearing leaves the screen on Choose with the typed field working`() {
        val v = vm(RecordingConfig("https://toms.example"), FakePair(PairResult.Enrolled(token)))
        v.startScan() // the screen never answers
        v.submitTyped("K7M2-9XQF-R4TH", "")
        assertEquals(EnrolStep.Confirm, v.state.value.step)
    }
}
