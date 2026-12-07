package ph.toms.conductor.domain

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** How close a fix has to be to count as "at" a stop when the server did not say. The same as the server's default (`radius_m`). */
const val DEFAULT_STOP_RADIUS_METERS = 100.0

/** [radiusMeters] is how near a position fix must be to count as being at this stop. The server sets it per stop. */
data class Stop(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val radiusMeters: Double = DEFAULT_STOP_RADIUS_METERS,
)

data class DiscountCategory(
    val id: String,
    val name: String,
    val percent: Int,
    val active: Boolean = true,
) {
    init {
        require(percent in 0..100) { "discount percent must be 0..100" }
    }
}

/**
 * Fare parameters as delivered by server settings. Money is in centavos.
 * [roundingStepCentavos] of 100 rounds the charged fare to the nearest whole peso (half up).
 */
data class FareConfig(
    val version: Int,
    val baseFareCentavos: Int,
    val baseDistanceKm: Double,
    val perKmCentavos: Int,
    val roundingStepCentavos: Int,
)

/**
 * What the server's card registry says: the cards that may be used (chip to card UUID), and the cards that
 * exist but must not be used, with why ("suspended", "lost" or "retired"). [statuses] is empty when the
 * server is an older one that does not send it.
 */
data class ApprovedCardList(
    val cards: Map<String, String>,
    val statuses: Map<String, String> = emptyMap(),
    /** Chip to the number printed on the card, when the server has one. Empty from an older server or for cards with no number. */
    val serials: Map<String, String> = emptyMap(),
    /** Chip to the card's label from the registry, only where it adds to the number (the website's rule). Empty from an older server. */
    val labels: Map<String, String> = emptyMap(),
)

/** Maps the NFC UID read from a card to the printed QR card UUID. Set from the card registry. */
class ApprovedCards(entries: Map<String, String>, statuses: Map<String, String> = emptyMap(), serials: Map<String, String> = emptyMap(), labels: Map<String, String> = emptyMap()) {
    private val byUid = entries.mapKeys { normalizeUid(it.key) }
    private val serialByUid = serials.mapKeys { normalizeUid(it.key) }.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
    private val labelByUid = labels.mapKeys { normalizeUid(it.key) }.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
    private val blockedByUid = statuses.mapKeys { normalizeUid(it.key) }.filterKeys { it !in byUid }

    fun cardUuidFor(uid: String): String? = byUid[normalizeUid(uid)]

    /** The number printed on the card with this chip, or null when the registry has none (or this is an older server). */
    fun serialFor(uid: String): String? = serialByUid[normalizeUid(uid)]

    /** The label the registry page shows for the card when it adds to the number, or null. */
    fun labelFor(uid: String): String? = labelByUid[normalizeUid(uid)]

    /** Why a card that the registry knows must not be used ("lost", "suspended", "retired"), or null. */
    fun blockedStatusFor(uid: String): String? = blockedByUid[normalizeUid(uid)]

    val size: Int get() = byUid.size

    companion object {
        fun normalizeUid(uid: String): String =
            uid.filterNot { it == ':' || it == ' ' || it == '-' }.uppercase()
    }
}

data class TomsConfig(
    val version: Int,
    val stops: List<Stop>,
    val fare: FareConfig,
    val discountCategories: List<DiscountCategory>,
    val approvedCards: ApprovedCards,
) {
    fun stop(id: String): Stop? = stops.firstOrNull { it.id == id }
    fun category(id: String): DiscountCategory? = discountCategories.firstOrNull { it.id == id }

    companion object {
        /**
         * What the phone holds before any fares have been downloaded: no stops, no discounts, no fare. It prices
         * nothing (a trip needs two stops), so it can never charge a passenger. Never a stand-in for real fares.
         */
        val EMPTY = TomsConfig(
            version = 0,
            stops = emptyList(),
            fare = FareConfig(version = 0, baseFareCentavos = 0, baseDistanceKm = 1.0, perKmCentavos = 0, roundingStepCentavos = 100),
            discountCategories = emptyList(),
            approvedCards = ApprovedCards(emptyMap()),
        )
    }
}

/**
 * The highest fare version the server accepts on a trip event (`fare_version`). The server keeps its config
 * version within 1..this, and the phone refuses a config outside it, so a trip is never rejected for its version.
 */
const val MAX_FARE_VERSION = 1_000_000

/**
 * The stops, fare and discounts the server published for this phone's route. Money is in centavos.
 * [version] is the server's: it is the fare version every trip made with this config records.
 * [fetchedAtMillis] is when the phone last got it from the server.
 */
data class ServerConfig(
    val version: Int,
    val vehicleId: String = "",
    val vehiclePlate: String = "",
    val routeId: String = "",
    val routeName: String = "",
    val stops: List<Stop>,
    val fare: FareConfig,
    val discountCategories: List<DiscountCategory>,
    val fetchedAtMillis: Long,
) {
    /** [base] with this config's stops, fare and discounts. The approved cards are not part of it, so they are kept. */
    fun applyTo(base: TomsConfig): TomsConfig =
        base.copy(version = version, stops = stops, fare = fare, discountCategories = discountCategories)

    fun info() = ConfigInfo(version, routeName, fetchedAtMillis)
}

/** Which fares are loaded, for the screens that say so. [fetchedAtMillis] is null for built-in test data. */
data class ConfigInfo(val version: Int, val routeName: String, val fetchedAtMillis: Long?)

fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6371000.0
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dPhi = Math.toRadians(lat2 - lat1)
    val dLambda = Math.toRadians(lon2 - lon1)
    val a = sin(dPhi / 2) * sin(dPhi / 2) + cos(phi1) * cos(phi2) * sin(dLambda / 2) * sin(dLambda / 2)
    return r * 2 * atan2(sqrt(a), sqrt(1 - a))
}
