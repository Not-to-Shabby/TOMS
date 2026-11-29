package ph.toms.conductor.enrol

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * A server the phone can be enrolled with. The host is what is shown AND what is contacted: it is lower-cased, a trailing dot is
 * removed, and only plain ASCII host names are accepted, so two different hosts cannot be made to look the same.
 */
data class ServerAddress(val scheme: String, val host: String, val port: Int?) {
    /** `host` or `host:port`, in full. This is what the person is asked to confirm. */
    val hostForDisplay: String get() = if (port == null) host else "$host:$port"

    /** The address without a trailing slash, as it is stored and called. */
    val url: String get() = "$scheme://$hostForDisplay"

    /** Same server: host and port, whatever the scheme was written as. */
    fun sameServerAs(other: ServerAddress): Boolean = host == other.host && port == other.port
}

/** Whether an `http` server is acceptable. Release builds: no. Debug builds: yes. Passed in so a test can run both. */
class ServerPolicy(val allowHttp: Boolean)

sealed interface QrParse {
    data class Ok(val server: ServerAddress, val code: String) : QrParse
    /** Anything that is not exactly what the dashboard draws. The payload is never echoed. */
    data object Invalid : QrParse
}

object EnrolQr {
    private val HOST = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")

    /**
     * An absolute server address: scheme https (http too when [policy] allows), a plain host, an optional port, no user-info, no
     * query, no fragment, and no path beyond a slash. Null for anything else.
     */
    fun parseServer(raw: String, policy: ServerPolicy): ServerAddress? {
        val text = raw.trim()
        if (text.isEmpty() || text.any { it.isISOControl() || it.isWhitespace() }) return null
        val uri = try { URI(text) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && !(scheme == "http" && policy.allowHttp)) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if (!uri.rawPath.isNullOrEmpty() && uri.rawPath != "/") return null
        // A "https://host?x" or "https://host#x" has an empty path but a query or fragment, caught above; "https:///x" has no host.
        val host = (uri.host ?: return null).lowercase(Locale.ROOT).removeSuffix(".")
        if (host.isEmpty() || host.length > 253 || !HOST.matches(host)) return null
        val port = if (uri.port == -1) null else uri.port
        if (port != null && port !in 1..65535) return null
        return ServerAddress(scheme, host, port)
    }

    /** What a person types in the server field: a bare host name means https. Everything else goes through [parseServer]. */
    fun parseTypedServer(raw: String, policy: ServerPolicy): ServerAddress? {
        val text = raw.trim()
        return parseServer(if ("://" in text) text else "https://$text", policy)
    }

    /**
     * Exactly `toms-enrol://v1?server=<url-encoded address>&code=<code>`: that scheme, that host, one `server`, one `code`, nothing
     * else. The server goes through [parseServer] and the code through [PairingCode.parse].
     */
    fun parse(text: String, policy: ServerPolicy): QrParse {
        if (text.any { it.isISOControl() || it.isWhitespace() }) return QrParse.Invalid
        val uri = try { URI(text) } catch (_: Exception) { return QrParse.Invalid }
        if (uri.scheme != "toms-enrol" || uri.rawAuthority != "v1") return QrParse.Invalid
        if (!uri.rawPath.isNullOrEmpty() || uri.rawFragment != null) return QrParse.Invalid
        val query = uri.rawQuery ?: return QrParse.Invalid
        val values = HashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) return QrParse.Invalid
            val key = pair.substring(0, eq)
            if (key != "server" && key != "code") return QrParse.Invalid
            if (values.containsKey(key)) return QrParse.Invalid
            values[key] = try { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") } catch (_: Exception) { return QrParse.Invalid }
        }
        val server = parseServer(values["server"] ?: return QrParse.Invalid, policy) ?: return QrParse.Invalid
        val code = PairingCode.parse(values["code"] ?: return QrParse.Invalid) ?: return QrParse.Invalid
        return QrParse.Ok(server, code)
    }
}
