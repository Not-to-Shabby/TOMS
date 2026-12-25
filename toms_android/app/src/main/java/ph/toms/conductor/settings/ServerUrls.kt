package ph.toms.conductor.settings

import java.net.URI
import java.util.Locale

/** `scheme://host:port` with case, a trailing dot and the default port normalised; null when [url] is not an absolute address. */
private fun originOf(url: String): String? {
    val uri = try { URI(url.trim()) } catch (_: Exception) { return null }
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: return null
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> -1
    }
    return "$scheme://$host:$port"
}

/** Whether two stored addresses are the same server. Anything that cannot be read as an address must match as text. */
fun sameServer(a: String, b: String): Boolean {
    val first = originOf(a)
    return if (first != null) first == originOf(b) else a.trim().removeSuffix("/") == b.trim().removeSuffix("/")
}
