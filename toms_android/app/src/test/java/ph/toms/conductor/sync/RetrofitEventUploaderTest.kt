package ph.toms.conductor.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ph.toms.conductor.data.db.PendingEvent
import ph.toms.conductor.settings.DeviceConfigStore

class RetrofitEventUploaderTest {

    private lateinit var server: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private class TestConfigStore(
        override val deviceId: String = "dev-test-1",
        initialUrl: String = "http://localhost:8080",
        initialToken: String? = "dev-test-1.secret123",
    ) : DeviceConfigStore {
        override val serverUrl: StateFlow<String> = MutableStateFlow(initialUrl)
        override val deviceToken: StateFlow<String?> = MutableStateFlow(initialToken)
        override fun setServerUrl(url: String) {}
        override fun setDeviceToken(token: String?) {}
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        okHttpClient = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun pendingEvent(id: String = "e1", seq: Long = 1) = PendingEvent(
        seq = seq,
        eventId = id,
        deviceId = "dev-test-1",
        type = "trip_created",
        payload = """{"fareCentavos":1500}""",
        createdAtMillis = 10_000L,
        attemptCount = 0,
    )

    @Test
    fun `empty batch completes immediately with empty ack without hitting network`() = runBlocking {
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(emptyList())
        assertTrue(res is UploadResult.Acked)
        assertEquals(emptySet<String>(), (res as UploadResult.Acked).eventIds)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `upload fails if device token is missing`() = runBlocking {
        val config = TestConfigStore(initialUrl = server.url("/").toString(), initialToken = null)
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(listOf(pendingEvent()))
        assertTrue(res is UploadResult.Failed)
        assertTrue((res as UploadResult.Failed).reason.contains("not enrolled"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `successful upload acks accepted and duplicate event ids`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"accepted":["e1"],"duplicates":["e2"],"rejected":[]}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(listOf(pendingEvent("e1", 1), pendingEvent("e2", 2)))

        assertTrue(res is UploadResult.Acked)
        val acked = (res as UploadResult.Acked).eventIds
        assertEquals(setOf("e1", "e2"), acked)

        val recorded = server.takeRequest()
        assertEquals("/api/events", recorded.path)
        assertEquals("Bearer dev-test-1.secret123", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"event_id\":\"e1\""))
        assertTrue(body.contains("\"delivery_channel\":\"data_a\""))
    }

    @Test
    fun `rejected events are reported with their reason by id or by batch index`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"accepted":["e1"],"duplicates":[],"rejected":[
                        {"index":1,"event_id":"e2","reason":"unknown device"},
                        {"index":2,"reason":"bad payload"}]}""",
                ),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(listOf(pendingEvent("e1", 1), pendingEvent("e2", 2), pendingEvent("e3", 3)))

        res as UploadResult.Acked
        assertEquals(setOf("e1"), res.eventIds)
        assertEquals(mapOf("e2" to "unknown device", "e3" to "bad payload"), res.rejected)
    }

    @Test
    fun `with no server address nothing is sent or fetched and the reason says to set one`() = runBlocking {
        val uploader = RetrofitEventUploader(TestConfigStore(initialUrl = ""), okHttpClient)
        val uploaded = uploader.upload(listOf(pendingEvent()))
        val fares = uploader.fetchConfig()
        val cards = uploader.fetchApprovedCards()

        assertEquals("Set the server address on More", (uploaded as UploadResult.Failed).reason)
        assertEquals("Set the server address on More", (fares as ConfigFetch.Failed).reason)
        assertEquals("Set the server address on More", cards.exceptionOrNull()?.message)
        assertEquals(0, server.requestCount)

        val blank = RetrofitEventUploader(TestConfigStore(initialUrl = "   "), okHttpClient)
        assertTrue(blank.upload(listOf(pendingEvent())) is UploadResult.Failed)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `the cached service follows a changed server url`() = runBlocking {
        val other = MockWebServer().apply { start() }
        try {
            val url = MutableStateFlow(server.url("/").toString())
            val config = object : DeviceConfigStore {
                override val deviceId = "dev-test-1"
                override val serverUrl: StateFlow<String> = url
                override val deviceToken: StateFlow<String?> = MutableStateFlow("dev-test-1.secret123")
                override fun setServerUrl(url: String) {}
                override fun setDeviceToken(token: String?) {}
            }
            val ok = """{"accepted":["e1"],"duplicates":[],"rejected":[]}"""
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(ok))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(ok))
            other.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(ok))
            val uploader = RetrofitEventUploader(config, okHttpClient)

            uploader.upload(listOf(pendingEvent()))
            uploader.upload(listOf(pendingEvent()))
            assertEquals(2, server.requestCount)
            url.value = other.url("/").toString()
            uploader.upload(listOf(pendingEvent()))
            assertEquals(2, server.requestCount)
            assertEquals(1, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `HTTP 401 returns failed with status`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(listOf(pendingEvent()))

        assertTrue(res is UploadResult.Failed)
        assertTrue((res as UploadResult.Failed).reason.contains("401"))
    }

    @Test
    fun `server down or connection error returns failed`() = runBlocking {
        // Shutdown server immediately to cause connection error
        server.shutdown()
        val config = TestConfigStore(initialUrl = "http://127.0.0.1:${server.port}")
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.upload(listOf(pendingEvent()))

        assertTrue(res is UploadResult.Failed)
    }

    @Test
    fun `fetchApprovedCards returns map when server answers 200 OK`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"cards":{"AABBCCDD":"uuid-123","11223344":"uuid-456"},"count":2}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.fetchApprovedCards()

        assertTrue(res.isSuccess)
        val list = res.getOrThrow()
        val cards = list.cards
        assertEquals(2, cards.size)
        assertEquals("uuid-123", cards["AABBCCDD"])
        assertEquals("uuid-456", cards["11223344"])
        // An older server sends no statuses: that is "none", not a failure.
        assertTrue(list.statuses.isEmpty())

        val recorded = server.takeRequest()
        assertEquals("/api/cards/approved", recorded.path)
        assertEquals("Bearer dev-test-1.secret123", recorded.getHeader("Authorization"))
    }

    @Test
    fun `fetchApprovedCards reads the statuses of cards that must not be used`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"cards":{"AABBCCDD":"uuid-123"},"statuses":{"11223344":"lost","55667788":"suspended"},"count":1,"timestamp":"x"}""",
                ),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val list = RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().getOrThrow()

        assertEquals(mapOf("AABBCCDD" to "uuid-123"), list.cards)
        assertEquals(mapOf("11223344" to "lost", "55667788" to "suspended"), list.statuses)
    }

    @Test
    fun `fetchApprovedCards reads the printed numbers of the cards, and none from an older server`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"cards":{"AABBCCDD":"uuid-123","11223344":"uuid-456"},"statuses":{"55667788":"lost"},"serials":{"AABBCCDD":"RP-0001","55667788":"RP-0003"},"count":2}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val list = RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().getOrThrow()
        assertEquals(mapOf("AABBCCDD" to "RP-0001", "55667788" to "RP-0003"), list.serials)
        assertTrue(list.labels.isEmpty())

        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"cards":{"AABBCCDD":"uuid-123"},"count":1}"""),
        )
        val older = RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().getOrThrow()
        assertTrue(older.serials.isEmpty())
        assertEquals(mapOf("AABBCCDD" to "uuid-123"), older.cards)
    }

    @Test
    fun `fetchApprovedCards reads the card labels, and none from an older server`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"cards":{"AABBCCDD":"uuid-123"},"serials":{"AABBCCDD":"RP-0001"},"labels":{"AABBCCDD":"Front door"},"count":1}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val list = RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().getOrThrow()
        assertEquals(mapOf("AABBCCDD" to "Front door"), list.labels)
    }

    @Test
    fun `fetchApprovedCards copes with an empty list from the server`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"cards":{},"statuses":{},"count":0}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val list = RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().getOrThrow()

        assertTrue(list.cards.isEmpty())
        assertTrue(list.statuses.isEmpty())
    }

    @Test
    fun `fetchApprovedCards fails, rather than returning an empty list, when the server errors`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        assertTrue(RetrofitEventUploader(config, okHttpClient).fetchApprovedCards().isFailure)
    }

    @Test
    fun `fetchApprovedCards fails when device is not enrolled`() = runBlocking {
        val config = TestConfigStore(initialUrl = server.url("/").toString(), initialToken = null)
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.fetchApprovedCards()

        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull()?.message?.contains("not enrolled") == true)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `conductor login succeeds with valid credentials and returns display name`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody("""{"token":"jwt-123","user":{"id":5,"username":"juan","name":"Juan Dela Cruz","role":"conductor"}}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.login("juan", "password123")

        assertTrue(res.isSuccess)
        assertEquals("Juan Dela Cruz", res.getOrThrow().displayName)
        assertEquals("jwt-123", res.getOrThrow().token)

        val req = server.takeRequest()
        assertEquals("/api/conductors/login", req.path)
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"username\":\"juan\""))
        assertTrue(body.contains("\"password\":\"password123\""))
    }

    @Test
    fun `conductor login returns server error message on 401 invalid credentials`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Invalid username or password"}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.login("juan", "wrongpass")

        assertTrue(res.isFailure)
        assertEquals("Invalid username or password", res.exceptionOrNull()?.message)
    }

    @Test
    fun `conductor login returns server error message on 429 rate limit`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(429).setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Too many failed attempts. Try again later."}"""),
        )
        val config = TestConfigStore(initialUrl = server.url("/").toString())
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.login("juan", "pass")

        assertTrue(res.isFailure)
        assertEquals("Too many failed attempts. Try again later.", res.exceptionOrNull()?.message)
    }

    @Test
    fun `conductor login fails when server URL is blank`() = runBlocking {
        val config = TestConfigStore(initialUrl = "")
        val uploader = RetrofitEventUploader(config, okHttpClient)
        val res = uploader.login("juan", "pass")

        assertTrue(res.isFailure)
        assertEquals(NO_SERVER_MESSAGE, res.exceptionOrNull()?.message)
        assertEquals(0, server.requestCount)
    }
}
