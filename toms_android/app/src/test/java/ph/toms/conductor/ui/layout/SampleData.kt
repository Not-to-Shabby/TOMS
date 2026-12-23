package ph.toms.conductor.ui.layout

import ph.toms.conductor.data.TestConfig
import ph.toms.conductor.domain.ApprovedCards
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.DiscountCategory
import ph.toms.conductor.domain.OpenTrip
import ph.toms.conductor.domain.Stop
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.ui.ConductorState

/** Made-up stops, trips and card numbers for the layout tests and pictures. No real passenger card is in here. */
object SampleData {
    private val names = listOf("Carmen", "Cogon Market", "Lapasan", "Gusa Terminal")

    val config = TestConfig.config.copy(
        stops = names.mapIndexed { i, n -> Stop("s${i + 1}", n, 8.20 + i * 0.01, 124.24) },
        approvedCards = ApprovedCards(emptyMap(), serials = (1..6).associate { "0000000$it" to "TOMS-000$it" }),
    )

    /** PWD listed first, so it shares a row with Regular and the mirroring can be seen. */
    val pwdFirst = config.copy(discountCategories = listOf(DiscountCategory("pwd", "PWD", 20), DiscountCategory("senior", "Senior", 20)))

    val eightStops = config.copy(stops = (1..8).map { Stop("s$it", "Stop $it", 8.2 + it * 0.01, 124.24) })

    val longRoute = config.copy(stops = (1..10).map { Stop("s$it", "Stop $it", 8.2 + it * 0.01, 124.24) })

    private fun trip(n: Int, to: String, fare: Int, state: CardState = CardState.ASSIGNED_UNPAID) =
        OpenTrip(Trip("t$n", "card$n", "0000000$n", "s1", to, null, null, fare, fare, 0, 1, null, n * 60_000L), state)

    val trips = listOf(
        trip(1, "s2", 1500), trip(2, "s4", 2500), trip(3, "s2", 1500), trip(4, "s4", 2500), trip(5, "s3", 2000),
        trip(6, "s4", 2500, CardState.ASSIGNED_PAID),
    )

    fun state(layout: LayoutVariant) = ConductorState(
        config = config,
        boardingStopId = "s1",
        destinationStopId = "s2",
        openTrips = trips,
        layout = layout,
        layoutSwitch = true,
    )
}
