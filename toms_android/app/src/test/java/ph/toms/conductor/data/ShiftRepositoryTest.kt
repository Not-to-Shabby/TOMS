package ph.toms.conductor.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import ph.toms.conductor.data.db.CardEntity
import ph.toms.conductor.data.db.EventEntity
import ph.toms.conductor.data.db.TomsDatabase
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.ShiftHistoryExport
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.sync.UploadKick

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShiftRepositoryTest {

    /** Counts the drains the repository asked for, standing in for the WorkManager kick. */
    private class CountingKick : UploadKick {
        var count = 0
        override fun kick() {
            count++
        }
    }

    private lateinit var db: TomsDatabase
    private lateinit var repo: TripRepository
    private lateinit var kick: CountingKick
    private var now = 1_000_000L
    private var eventSeq = 0
    private var shiftSeq = 0
    private val json = Json { ignoreUnknownKeys = true }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TomsDatabase::class.java).allowMainThreadQueries().build()
        kick = CountingKick()
        repo = TripRepository(
            db, deviceId = "dev-1",
            newEventId = { "evt-${eventSeq++}" },
            newShiftId = { "shift-${shiftSeq++}" },
            clock = { now },
            uploadKick = kick,
        )
    }

    @After fun tearDown() = db.close()

    private fun trip(id: String, fare: Int = 1500, uid: String = "UID$id") = Trip(
        id = id, cardUuid = "card-$uid", nfcUid = uid, boardingStopId = "s1",
        declaredDestinationStopId = "s2", actualDestinationStopId = null, discountCategoryId = null,
        computedFareCentavos = fare, fareCentavos = fare, discountCentavos = 0, fareVersion = 1,
        overrideReason = null, createdAtMillis = now,
    )

    private fun started(r: StartShiftResult) = (r as StartShiftResult.Started).shift
    private fun events() = runBlocking { db.events().all() }
    private fun types() = events().map { it.type }

    private suspend fun open(conductor: String = "juan", vehicle: String = "v1", route: String = "r1") =
        repo.startShift(conductor, vehicle, route)

    private suspend fun board(shiftId: String, t: Trip) = repo.recordTrip(t, CardState.ASSIGNED_UNPAID, now, shiftId)
    private suspend fun pay(shiftId: String?, t: Trip) =
        repo.recordCardState(t.nfcUid, t.cardUuid, t.id, CardState.ASSIGNED_PAID, now, shiftId)

    // 17
    @Test fun `starting a shift creates it and the same conductor vehicle and route resumes it`() = runBlocking {
        val first = started(open())
        assertEquals("juan", first.conductor)
        assertEquals(listOf(EventTypes.SHIFT_STARTED), types())

        val again = open() as StartShiftResult.Resumed
        assertEquals(first.id, again.shift.id)
        assertEquals("resuming must not write a second start", 1, events().size)
    }

    // 18
    @Test fun `a different conductor on the same vehicle and route is blocked and creates nothing`() = runBlocking {
        val first = started(open("juan"))
        val blocked = open("maria") as StartShiftResult.NeedsEnding
        assertEquals(first.id, blocked.open.id)
        assertEquals("the open shift is still the first one, still juan's", first.id, repo.openShift()!!.id)
        assertEquals("juan", repo.openShift()!!.conductor)
        assertEquals("nothing new written", 1, events().size)
    }

    // 19
    @Test fun `the conductor name is compared ignoring case and outer spaces`() = runBlocking {
        val first = started(open("juan"))
        val again = open("  Juan ") as StartShiftResult.Resumed
        assertEquals(first.id, again.shift.id)
    }

    // 20
    @Test fun `a different vehicle or route is blocked until the open shift is ended`() = runBlocking {
        val first = started(open())
        assertTrue(open(vehicle = "v2") is StartShiftResult.NeedsEnding)
        assertTrue(open(route = "r2") is StartShiftResult.NeedsEnding)

        assertNotNull(repo.endShift(first.id, endedBy = "juan"))
        val next = started(open(vehicle = "v2"))
        assertTrue(next.id != first.id)
        assertEquals("v2", next.vehicleId)
    }

    // 21
    @Test fun `trips and events from two shifts stay separate and untagged ones belong to none`() = runBlocking {
        val old = trip("old", 900)
        repo.recordTrip(old, CardState.ASSIGNED_UNPAID, now, shiftId = null)

        val a = started(open())
        val ta = trip("a", 1500)
        board(a.id, ta); pay(a.id, ta)
        repo.endShift(a.id, "juan")

        val b = started(open("maria"))
        val tb = trip("b", 2000)
        board(b.id, tb); pay(b.id, tb)

        val sa = repo.summaryFor(a.id)
        val sb = repo.summaryFor(b.id)
        assertEquals(1500L, sa.collectedCashCentavos)
        assertEquals(2000L, sb.collectedCashCentavos)
        assertEquals(1, sa.tripCount)
        assertEquals(1, sb.tripCount)
        assertEquals("the pre-shift trip is in no shift", 0, sb.carriedIn.stillUnpaidCount)
    }

    // 22
    @Test fun `write off and release writes the three events in order with full audit fields and no terminal return`() = runBlocking {
        val s = started(open("juan"))
        val t = trip("1", 1500)
        board(s.id, t)

        assertTrue(repo.writeOffAndRelease(s.id, t.id, actingConductor = "maria"))

        val forTrip = events().filter { it.tripId == t.id }
        assertEquals(
            listOf(EventTypes.TRIP_CREATED, EventTypes.FARE_WRITTEN_OFF, EventTypes.CONDUCTOR_RELEASED_UNPAID, EventTypes.CARD_STATE_CHANGED),
            forTrip.map { it.type },
        )
        assertEquals(CardState.AVAILABLE.name, forTrip.last().cardState)

        // The history must never contain a terminal state, because the card never reached the terminal.
        val states = forTrip.mapNotNull { it.cardState }
        assertFalse(states.contains(CardState.RETURNED.name))
        assertFalse(states.contains(CardState.RETURNED_UNPAID.name))

        for (type in listOf(EventTypes.FARE_WRITTEN_OFF, EventTypes.CONDUCTOR_RELEASED_UNPAID)) {
            val p = json.parseToJsonElement(forTrip.first { it.type == type }.payload).jsonObject
            assertEquals(s.id, p["shiftId"]!!.jsonPrimitive.content)
            assertEquals("1", p["tripId"]!!.jsonPrimitive.content)
            assertEquals("card-UID1", p["cardUuid"]!!.jsonPrimitive.content)
            assertEquals("UID1", p["nfcUid"]!!.jsonPrimitive.content)
            assertEquals("1500", p["amountCentavos"]!!.jsonPrimitive.content)
            assertEquals("uncollected at end of shift", p["reason"]!!.jsonPrimitive.content)
            assertEquals("juan", p["shiftConductor"]!!.jsonPrimitive.content)
            assertEquals("maria", p["actingConductor"]!!.jsonPrimitive.content)
        }
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()["UID1"])
    }

    @Test fun `write off does nothing for a paid card or a trip already written off`() = runBlocking {
        val s = started(open())
        val paidTrip = trip("p"); board(s.id, paidTrip); pay(s.id, paidTrip)
        assertFalse(repo.writeOffAndRelease(s.id, paidTrip.id, "juan"))
        assertEquals(CardState.ASSIGNED_PAID, repo.loadCardStates()["UIDp"])

        val unpaid = trip("u"); board(s.id, unpaid)
        assertTrue(repo.writeOffAndRelease(s.id, unpaid.id, "juan"))
        val before = events().size
        assertFalse(repo.writeOffAndRelease(s.id, unpaid.id, "juan"))
        assertEquals("a second write off writes nothing", before, events().size)
    }

    @Test fun `a card that really came back unpaid is written off and resolved, keeping its true terminal return`() = runBlocking {
        val s = started(open())
        val t = trip("1", 1500)
        board(s.id, t)
        repo.recordCardState(t.nfcUid, t.cardUuid, t.id, CardState.RETURNED_UNPAID, now, s.id)

        assertTrue(repo.writeOffAndRelease(s.id, t.id, "juan"))

        val forTrip = events().filter { it.tripId == t.id }
        assertEquals(
            listOf(EventTypes.TRIP_CREATED, EventTypes.CARD_STATE_CHANGED, EventTypes.FARE_WRITTEN_OFF, EventTypes.CARD_STATE_CHANGED),
            forTrip.map { it.type },
        )
        // The card was never released from the vehicle, so there is no release event; the return is real and stays.
        assertTrue(forTrip.none { it.type == EventTypes.CONDUCTOR_RELEASED_UNPAID })
        assertEquals(listOf("RETURNED_UNPAID", "AVAILABLE"), forTrip.mapNotNull { it.cardState })
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()["UID1"])
        assertEquals(1500L, repo.summaryFor(s.id).writtenOffCentavos)
    }

    @Test fun `open trips of a shift lists only trips whose card is still out`() = runBlocking {
        val s = started(open())
        val a = trip("a"); val b = trip("b"); val c = trip("c")
        board(s.id, a); board(s.id, b); board(s.id, c)
        pay(s.id, b)
        repo.writeOffAndRelease(s.id, c.id, "juan")

        val open = repo.openTripsOf(s.id).associate { it.trip.id to it.cardState }
        assertEquals(mapOf("a" to CardState.ASSIGNED_UNPAID, "b" to CardState.ASSIGNED_PAID), open)
    }

    // 23
    @Test fun `a released card takes a new trip and the old trip stays written off`() = runBlocking {
        val s = started(open())
        val first = trip("1", 1500, uid = "SAME")
        board(s.id, first)
        assertTrue(repo.writeOffAndRelease(s.id, first.id, "juan"))
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()["SAME"])

        val second = trip("2", 2500, uid = "SAME")
        board(s.id, second)
        assertEquals(CardState.ASSIGNED_UNPAID, repo.loadCardStates()["SAME"])
        assertEquals(setOf("1"), repo.writtenOffTripIds())

        val sum = repo.summaryFor(s.id)
        assertEquals(1500L, sum.writtenOffCentavos)
        assertEquals(listOf("1"), sum.writtenOffTripIds)
        assertEquals(2500L, sum.outstandingCentavos)
        assertEquals(listOf("2"), sum.outstandingTripIds)
        assertTrue(sum.reconciles)
    }

    // 24
    @Test fun `ending a shift writes the row the frozen summary and the event together and only once`() = runBlocking {
        val s = started(open("juan"))
        val t = trip("1", 1500)
        board(s.id, t); pay(s.id, t)
        now += 3_600_000

        val summary = repo.endShift(s.id, endedBy = "maria")
        assertNotNull(summary)
        assertEquals(1500L, summary!!.collectedCashCentavos)

        val row = db.shifts().byId(s.id)!!
        assertEquals(now, row.endedAtMillis)
        assertEquals("maria", row.endedBy)
        assertNotNull(row.summaryJson)
        assertNull(repo.openShift())

        val ended = events().filter { it.type == EventTypes.SHIFT_ENDED }
        assertEquals(1, ended.size)
        val p = json.parseToJsonElement(ended.single().payload).jsonObject
        assertEquals("juan", p["conductor"]!!.jsonPrimitive.content)
        assertEquals("maria", p["endedBy"]!!.jsonPrimitive.content)

        val count = events().size
        assertNull("a second end does nothing", repo.endShift(s.id, "maria"))
        assertEquals(count, events().size)
    }

    @Test fun `ending a shift that does not exist writes nothing`() = runBlocking {
        assertNull(repo.endShift("missing", "juan"))
        assertEquals(0, events().size)
    }

    // 25
    @Test fun `the frozen summary equals the live calculation when read back`() = runBlocking {
        val s = started(open())
        val a = trip("1", 1500); board(s.id, a); pay(s.id, a)
        val b = trip("2", 800); board(s.id, b)
        repo.writeOffAndRelease(s.id, b.id, "juan")
        val c = trip("3", 400); board(s.id, c)

        val live = repo.summaryFor(s.id)
        val returned = repo.endShift(s.id, "juan")
        assertEquals(live, returned)
        assertEquals(live, repo.frozenSummary(s.id))
    }

    // 27
    @Test fun `releasing one card leaves every other open unpaid trip untouched`() = runBlocking {
        val s = started(open())
        val a = trip("a", 1000); val b = trip("b", 2000); val c = trip("c", 3000)
        board(s.id, a); board(s.id, b); board(s.id, c)

        assertTrue(repo.writeOffAndRelease(s.id, b.id, "juan"))

        val states = repo.loadCardStates()
        assertEquals(CardState.ASSIGNED_UNPAID, states["UIDa"])
        assertEquals(CardState.AVAILABLE, states["UIDb"])
        assertEquals(CardState.ASSIGNED_UNPAID, states["UIDc"])
        assertEquals(setOf("b"), repo.writtenOffTripIds())

        val sum = repo.summaryFor(s.id)
        assertEquals(listOf("a", "c"), sum.outstandingTripIds.sorted())
        assertEquals(4000L, sum.outstandingCentavos)
        assertEquals(2000L, sum.writtenOffCentavos)
        assertTrue(events().none { it.type == EventTypes.FARE_WRITTEN_OFF && it.tripId in setOf("a", "c") })
    }

    @Test fun `a trip carried into the next shift is paid there and counted once`() = runBlocking {
        val a = started(open())
        val t = trip("1", 1500)
        board(a.id, t)
        repo.endShift(a.id, "juan")

        val b = started(open("maria"))
        pay(b.id, t)

        assertEquals(0L, repo.frozenSummary(a.id)!!.collectedCashCentavos)
        assertEquals(1500L, repo.summaryFor(b.id).collectedCashCentavos)
        assertEquals("shift A was frozen as outstanding", 1500L, repo.frozenSummary(a.id)!!.outstandingCentavos)
    }

    @Test fun `events carry the shift tag and the trip they are about`() = runBlocking {
        val s = started(open())
        val t = trip("1")
        board(s.id, t); pay(s.id, t)
        val tripEvents: List<EventEntity> = events().filter { it.tripId == "1" }
        assertTrue(tripEvents.isNotEmpty())
        assertTrue(tripEvents.all { it.shiftId == s.id })
        assertEquals(CardState.ASSIGNED_PAID.name, tripEvents.last().cardState)
    }

    // upload kicks: every committed event asks for an immediate drain, and a write that recorded nothing does not
    @Test fun `event writes kick an immediate drain and no-op writes do not`() = runBlocking {
        val s = started(open())
        assertEquals("shift_started was written, so it kicked", 1, kick.count)

        open() as StartShiftResult.Resumed
        assertEquals("resuming wrote nothing, so it did not kick", 1, kick.count)

        board(s.id, trip("1"))
        pay(s.id, trip("1"))
        assertEquals("boarding and payment each kicked", 3, kick.count)

        assertTrue("a paid trip cannot be written off", !repo.writeOffAndRelease(s.id, "1", "juan"))
        assertEquals("a refused write-off wrote nothing, so it did not kick", 3, kick.count)
    }

    @Test fun `ending a shift and a real write-off kick the drain`() = runBlocking {
        val s = started(open())
        board(s.id, trip("1"))
        assertEquals(2, kick.count)

        repo.endShift(s.id, "juan")
        assertEquals("shift_ended was written, so it kicked", 3, kick.count)

        assertTrue(repo.writeOffAndRelease(s.id, "1", "juan"))
        assertEquals(4, kick.count)

        repo.endShift("missing", "juan")
        assertEquals("ending a shift that does not exist wrote nothing, so it did not kick", 4, kick.count)
    }

    // ---- shift history

    @Test fun `the shift history reads ended shifts with write-offs and their reasons`() = runBlocking {
        val a = started(open("juan"))
        val t1 = trip("1", 1500); board(a.id, t1); pay(a.id, t1)
        now += 1
        val t2 = trip("2", 800); board(a.id, t2)
        repo.writeOffAndRelease(a.id, t2.id, "juan")
        now += 60_000
        repo.endShift(a.id, "juan")

        val ended = repo.endedShifts()
        assertEquals(1, ended.size)
        assertEquals("juan", ended.single().conductor)
        assertNotNull("the frozen summary is there", repo.frozenSummary(a.id))

        val written = repo.writtenOffTripsOf(a.id)
        assertEquals(1, written.size)
        assertEquals("2", written.single().trip.id)
        assertEquals("uncollected at end of shift", written.single().reason)
        assertEquals(800, written.single().amountCentavos)

        assertEquals("boarding order", listOf("1", "2"), repo.tripsOfShift(a.id).map { it.id })

        val b = started(open("maria"))
        assertEquals("shift b has no write-offs of its own", 0, repo.writtenOffTripsOf(b.id).size)
        now += 1
        repo.endShift(b.id, "maria")
        assertEquals("newest first", listOf(b.id, a.id), repo.endedShifts().map { it.id })
    }

    // ---- paid after the card came back unpaid

    /** A trip of [shiftId] whose card has come back without payment. */
    private suspend fun returnedUnpaid(shiftId: String, t: Trip) {
        board(shiftId, t)
        repo.recordCardState(t.nfcUid, t.cardUuid, t.id, CardState.RETURNED_UNPAID, now, shiftId)
    }

    private fun recovered() = events().filter { it.type == EventTypes.FARE_RECOVERED }

    @Test fun `paid late writes fare_recovered with the write-off fields, frees the card and counts as collected`() = runBlocking {
        val s = started(open())
        val t = trip("1", 1500)
        returnedUnpaid(s.id, t)
        val before = kick.count

        assertTrue(repo.recordPaidAfterReturn(t.id, " maria "))

        val event = recovered().single()
        assertEquals(t.id, event.tripId)
        assertEquals(s.id, event.shiftId)
        val payload = json.parseToJsonElement(event.payload).jsonObject.mapValues { it.value.jsonPrimitive.content }
        assertEquals(
            mapOf(
                "shiftId" to s.id, "tripId" to "1", "cardUuid" to t.cardUuid, "nfcUid" to t.nfcUid, "amountCentavos" to "1500",
                "reason" to "paid after return", "shiftConductor" to "juan", "actingConductor" to "maria",
            ),
            payload,
        )
        assertEquals("the payment, then the card becoming available",
            listOf(EventTypes.FARE_RECOVERED, EventTypes.CARD_STATE_CHANGED), types().takeLast(2))
        assertEquals(CardState.AVAILABLE, repo.loadCardStates()[t.nfcUid])
        assertEquals("one upload kick", before + 1, kick.count)

        val summary = repo.endShift(s.id, "juan")!!
        assertEquals(1500L, summary.collectedCashCentavos)
        assertEquals(0L, summary.unknownCentavos)
        assertEquals(0L, summary.outstandingCentavos)
        assertEquals(0L, summary.writtenOffCentavos)
        assertTrue(summary.reconciles)
        assertEquals(1500L, repo.frozenSummary(s.id)!!.collectedCashCentavos)
        val export = ShiftHistoryExport.build(repo.endedShifts().single(), repo.frozenSummary(s.id)!!, repo.tripsOfShift(s.id))
        val line = json.parseToJsonElement(export).jsonObject["trips"]!!.jsonArray.single().jsonObject
        assertEquals("collected", line["settlement"]!!.jsonPrimitive.content)
    }

    @Test fun `a second call records nothing, also from a repository made after a restart`() = runBlocking {
        val s = started(open())
        val t = trip("1", 1500)
        returnedUnpaid(s.id, t)
        assertTrue(repo.recordPaidAfterReturn(t.id, "juan"))
        val count = events().size

        assertFalse(repo.recordPaidAfterReturn(t.id, "juan"))
        assertFalse(TripRepository(db, deviceId = "dev-1", clock = { now }).recordPaidAfterReturn(t.id, "juan"))

        assertEquals(count, events().size)
        assertEquals(1, recovered().size)
    }

    @Test fun `a failure between the two writes leaves nothing behind, and it can be done again after a restart`() = runBlocking {
        val s = started(open())
        val t = trip("1", 1500)
        returnedUnpaid(s.id, t)
        val count = events().size
        var made = 0
        val dying = TripRepository(db, deviceId = "dev-1", newEventId = { if (made++ == 0) "dying-1" else error("process died") }, clock = { now })

        assertTrue(runCatching { dying.recordPaidAfterReturn(t.id, "juan") }.isFailure)
        assertEquals("the payment event was rolled back", count, events().size)
        assertEquals(CardState.RETURNED_UNPAID, repo.loadCardStates()[t.nfcUid])

        assertTrue(repo.recordPaidAfterReturn(t.id, "juan"))
        assertEquals(1, recovered().size)
    }

    @Test fun `a written-off trip is refused and stays written off`() = runBlocking {
        val s = started(open())
        val t = trip("1", 1500)
        returnedUnpaid(s.id, t)
        assertTrue(repo.writeOffAndRelease(s.id, t.id, "juan"))
        val count = events().size

        assertFalse(repo.recordPaidAfterReturn(t.id, "juan"))
        // Even if the card were somehow still marked as returned unpaid, the recorded write-off refuses it.
        db.cards().upsert(CardEntity(t.nfcUid, t.cardUuid, CardState.RETURNED_UNPAID.name, t.id, now))
        assertFalse(repo.recordPaidAfterReturn(t.id, "juan"))

        assertEquals(count, events().size)
        assertEquals(1500L, repo.summaryFor(s.id).writtenOffCentavos)
        assertEquals(0L, repo.summaryFor(s.id).collectedCashCentavos)
    }

    @Test fun `only a returned-unpaid card with a shift open can be paid late`() = runBlocking {
        val s = started(open())
        val unpaid = trip("1")
        val paid = trip("2")
        board(s.id, unpaid)
        board(s.id, paid); pay(s.id, paid)
        val count = events().size
        assertFalse("still with the passenger", repo.recordPaidAfterReturn(unpaid.id, "juan"))
        assertFalse("already paid", repo.recordPaidAfterReturn(paid.id, "juan"))
        assertFalse("no such trip", repo.recordPaidAfterReturn("nope", "juan"))
        assertEquals(count, events().size)

        repo.recordCardState(unpaid.nfcUid, unpaid.cardUuid, unpaid.id, CardState.RETURNED_UNPAID, now, s.id)
        repo.endShift(s.id, "juan")
        val ended = events().size
        assertFalse("no shift to hold the money", repo.recordPaidAfterReturn(unpaid.id, "juan"))
        assertEquals(ended, events().size)
    }

    @Test fun `a trip from an earlier shift counts in the shift that collected it, shown separately`() = runBlocking {
        val first = started(open("juan"))
        val old = trip("1", 1500)
        returnedUnpaid(first.id, old)
        val frozen = repo.endShift(first.id, "juan")!!

        now += 60_000
        val second = started(open("maria"))
        val own = trip("2", 800)
        board(second.id, own); pay(second.id, own)
        assertTrue(repo.recordPaidAfterReturn(old.id, "maria"))

        assertEquals(second.id, recovered().single().shiftId)
        val summary = repo.summaryFor(second.id)
        assertEquals(2300L, summary.collectedCashCentavos)
        assertEquals(800L, summary.collectedOwnCentavos)
        assertEquals(1500L, summary.collectedFromCarriedInCentavos)
        assertEquals("not part of this shift's own fares", 800L, summary.faresChargedCentavos)
        assertTrue(summary.reconciles)
        assertEquals("the ended shift's figures are not rewritten", frozen, repo.frozenSummary(first.id))
        assertEquals("nor does it count the money if worked out again", 0L, repo.summaryFor(first.id).collectedCashCentavos)
    }
}
