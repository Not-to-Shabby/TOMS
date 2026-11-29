package ph.toms.conductor.enrol

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The pairing call, against a local server: what it sends, what it refuses to follow, and what each answer becomes. */
class HttpPairServiceTest {

    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer
    private val deviceId = "phone-test"
    private val code = "K7M29XQFR4TH" // fake
    private val goodToken = "phone-test.fake-secret-for-tests"

    private val logged = mutableListOf<String>()

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        other = MockWebServer().apply { start() }
    }

    @After fun tearDown() {
        server.shutdown()
        other.shutdown()
    }

    private fun client(timeoutMs: Long = 2_000): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS).readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            // The same logger the app uses (BASIC), pointed at a list so a test can search it.
            .addInterceptor(HttpLoggingInterceptor { logged += it }.apply { level = HttpLoggingInterceptor.Level.BASIC })
            .build()

    private fun addr(s: MockWebServer) = ServerAddress("http", s.hostName, s.port)

    private fun pair(timeoutMs: Long = 2_000, target: MockWebServer = server) =
        runBlocking { HttpPairService(client(timeoutMs)).pair(addr(target), code, deviceId) }

    private fun created() = MockResponse().setResponseCode(201).setBody("""{"device_id":"$deviceId","token":"$goodToken","vehicle_id":"v1"}""")

    // ---- the request

    @Test fun `exactly one POST to the pair route with a body of just code and device_id`() {
        server.enqueue(created())
        pair()
        assertEquals(1, server.requestCount)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", req.method)
        assertEquals("/api/devices/pair", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals(setOf("code", "device_id"), body.keys)
        assertEquals("K7M2-9XQF-R4TH", body["code"].toString().trim('"'))
        assertEquals(deviceId, body["device_id"].toString().trim('"'))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
    }

    @Test fun `no part of the code is in the path or query, and there is no Authorization header`() {
        server.enqueue(created())
        pair()
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertFalse(req.path!!.contains("K7M2", ignoreCase = true))
        assertFalse(req.path!!.contains("R4TH", ignoreCase = true))
        assertFalse("?" in req.path!!)
        assertNull(req.getHeader("Authorization"))
        for ((name, value) in req.headers) assertFalse("$name carries the code", value.contains("9XQF", ignoreCase = true))
    }

    // ---- redirects

    @Test fun `a redirect is not followed and the other server receives nothing`() {
        for (status in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", other.url("/api/devices/pair").toString()))
            val result = pair()
            assertEquals("status $status", PairResult.Failed(PairFailure.Redirected), result)
        }
        assertEquals(0, other.requestCount)
        assertEquals(4, server.requestCount)
    }

    // ---- the answers

    @Test fun `201 with this phone's id and token is enrolled`() {
        server.enqueue(created())
        val result = pair()
        assertEquals(goodToken, (result as PairResult.Enrolled).token)
    }

    @Test fun `a 201 for another device id, or a token that is not this phone's, or no token, is refused`() {
        for (body in listOf(
            """{"device_id":"someone-else","token":"someone-else.x","vehicle_id":"v1"}""",
            """{"device_id":"$deviceId","token":"someone-else.x"}""",
            """{"device_id":"$deviceId","token":"$deviceId."}""",
            """{"device_id":"$deviceId"}""",
            """{"token":"$deviceId.x"}""",
            """{"device_id":"$deviceId","token":"phone-test-2.x"}""",
        )) {
            server.enqueue(MockResponse().setResponseCode(201).setBody(body))
            assertEquals(body, PairResult.Failed(PairFailure.BadAnswer), pair())
        }
    }

    @Test fun `invalid json or an empty body on a 201 is refused`() {
        for (body in listOf("not json", "", "[]", "null")) {
            server.enqueue(MockResponse().setResponseCode(201).setBody(body))
            assertEquals(body, PairResult.Failed(PairFailure.BadAnswer), pair())
        }
    }

    @Test fun `each status becomes its own failure`() {
        val cases = mapOf(
            400 to PairFailure.BadForm, 403 to PairFailure.Refused, 409 to PairFailure.AlreadyEnrolled,
            500 to PairFailure.ServerError, 502 to PairFailure.ServerError, 503 to PairFailure.ServerError,
            404 to PairFailure.ServerError, 401 to PairFailure.ServerError,
        )
        for ((status, why) in cases) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("""{"error":"raw server text"}"""))
            assertEquals("status $status", PairResult.Failed(why), pair())
        }
    }

    @Test fun `429 keeps Retry-After when it is a positive number`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "42"))
        assertEquals(PairResult.Failed(PairFailure.TooMany(42)), pair())
        server.enqueue(MockResponse().setResponseCode(429))
        assertEquals(PairResult.Failed(PairFailure.TooMany(null)), pair())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "soon"))
        assertEquals(PairResult.Failed(PairFailure.TooMany(null)), pair())
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "-5"))
        assertEquals(PairResult.Failed(PairFailure.TooMany(null)), pair())
    }

    @Test fun `a dropped connection and a timeout are no connection`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(PairResult.Failed(PairFailure.NoConnection), pair())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(PairResult.Failed(PairFailure.NoConnection), pair(timeoutMs = 300))
    }

    @Test fun `a server that is not there is no connection`() {
        val closed = MockWebServer().apply { start() }
        val a = addr(closed)
        closed.shutdown()
        assertEquals(PairResult.Failed(PairFailure.NoConnection), runBlocking { HttpPairService(client()).pair(a, code, deviceId) })
    }

    @Test fun `the plain-words text never shows the server's own text or a class name`() {
        for (why in listOf(PairFailure.BadForm, PairFailure.Refused, PairFailure.AlreadyEnrolled, PairFailure.TooMany(7), PairFailure.TooMany(null),
            PairFailure.Redirected, PairFailure.ServerError, PairFailure.NoConnection, PairFailure.BadAnswer)) {
            val text = EnrolViewModel.plainWords(why)
            assertFalse(text, text.contains("Exception") || text.contains("raw server text") || text.contains("PairFailure") || text.contains("403") || text.contains("409"))
        }
        assertTrue(EnrolViewModel.plainWords(PairFailure.Refused).contains("10 minutes"))
        assertTrue(EnrolViewModel.plainWords(PairFailure.AlreadyEnrolled).contains("clearing this app's data"))
        assertTrue(EnrolViewModel.plainWords(PairFailure.TooMany(30)).contains("30 seconds"))
    }

    @Test fun `the result never prints the token`() {
        assertFalse(PairResult.Enrolled(goodToken).toString().contains("fake-secret"))
    }

    // ---- the log

    @Test fun `the HTTP log of a whole pairing holds neither the code nor the token, and the control proves the log can see`() {
        server.enqueue(created())
        pair()
        logged += "marker-line-for-the-positive-control"
        assertTrue("the logger must see something", logged.any { it.contains("POST") && it.contains("/api/devices/pair") })
        assertTrue(logged.any { it.contains("marker-line-for-the-positive-control") })
        val all = logged.joinToString("\n")
        assertFalse(all.contains("K7M2", ignoreCase = true))
        assertFalse(all.contains("9XQF", ignoreCase = true))
        assertFalse(all.contains("fake-secret"))
    }
}
