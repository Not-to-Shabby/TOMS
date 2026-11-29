package ph.toms.conductor.enrol

import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Why a pairing did not enrol the phone. Never carries the server's own text, the code or a token. */
sealed interface PairFailure {
    /** 400: the code or the Device ID is not in the right form. */
    data object BadForm : PairFailure
    /** 403: one answer for a wrong, used, cancelled, locked or expired code. */
    data object Refused : PairFailure
    /** 409: this Device ID is already enrolled or was revoked. The code is not used up. */
    data object AlreadyEnrolled : PairFailure
    /** 429: too many tries from this address. */
    data class TooMany(val retryAfterSeconds: Int?) : PairFailure
    /** 3xx: the server tried to send the phone elsewhere. Nothing was sent on. */
    data object Redirected : PairFailure
    /** 5xx. */
    data object ServerError : PairFailure
    /** No answer: no connection, a timeout or a TLS error. */
    data object NoConnection : PairFailure
    /** An answer that is not what the contract says (not JSON, wrong Device ID, a token that is not this phone's). */
    data object BadAnswer : PairFailure
}

sealed interface PairResult {
    /** The token is shown here once; whoever receives it must store it and keep it nowhere else. */
    class Enrolled(val token: String) : PairResult {
        override fun toString() = "Enrolled(token=<hidden>)"
    }
    data class Failed(val why: PairFailure) : PairResult
}

fun interface PairService {
    suspend fun pair(server: ServerAddress, code: String, deviceId: String): PairResult
}

/**
 * POST <server>/api/devices/pair with exactly {"code", "device_id"}. The code travels in the body only: the app's HTTP log prints
 * the request line (BASIC), so a code in the URL would be logged. No Authorization header (the route is public) and no redirects
 * are followed, so the code only ever reaches the host the person confirmed.
 */
@Singleton
class HttpPairService @Inject constructor(shared: OkHttpClient) : PairService {

    // Derived from the shared client so it keeps the timeouts and the BASIC logger (which cannot see a body).
    private val client = shared.newBuilder().followRedirects(false).followSslRedirects(false).build()

    override suspend fun pair(server: ServerAddress, code: String, deviceId: String): PairResult = withContext(Dispatchers.IO) {
        val body = JsonObject(mapOf("code" to JsonPrimitive(PairingCode.format(code)), "device_id" to JsonPrimitive(deviceId)))
            .toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder().url("${server.url}/api/devices/pair").post(body).build()
        try {
            client.newCall(request).execute().use { response ->
                when (val status = response.code) {
                    201 -> readEnrolled(response.body?.string(), deviceId)
                    400 -> PairResult.Failed(PairFailure.BadForm)
                    403 -> PairResult.Failed(PairFailure.Refused)
                    409 -> PairResult.Failed(PairFailure.AlreadyEnrolled)
                    429 -> PairResult.Failed(PairFailure.TooMany(response.header("Retry-After")?.trim()?.toIntOrNull()?.takeIf { it > 0 }))
                    in 300..399 -> PairResult.Failed(PairFailure.Redirected)
                    in 500..599 -> PairResult.Failed(PairFailure.ServerError)
                    else -> PairResult.Failed(if (status in 200..299) PairFailure.BadAnswer else PairFailure.ServerError)
                }
            }
        } catch (_: IOException) {
            PairResult.Failed(PairFailure.NoConnection)
        } catch (_: IllegalArgumentException) {
            PairResult.Failed(PairFailure.NoConnection)
        }
    }

    private fun readEnrolled(text: String?, deviceId: String): PairResult {
        val obj = try { Json.parseToJsonElement(text ?: "").jsonObject } catch (_: Exception) { return PairResult.Failed(PairFailure.BadAnswer) }
        val id = obj["device_id"]?.jsonPrimitive?.contentOrNull
        val token = obj["token"]?.jsonPrimitive?.contentOrNull
        if (id != deviceId || token == null || !token.startsWith("$deviceId.") || token.length == deviceId.length + 1) {
            return PairResult.Failed(PairFailure.BadAnswer)
        }
        return PairResult.Enrolled(token)
    }
}
