package `in`.ahmedabad.brtsannounce

import `in`.ahmedabad.brtsannounce.data.BoundingBox
import `in`.ahmedabad.brtsannounce.data.BrtsRoute
import `in`.ahmedabad.brtsannounce.data.GpsFix
import `in`.ahmedabad.brtsannounce.data.RouteStop
import `in`.ahmedabad.brtsannounce.engine.AnnouncementEngine
import `in`.ahmedabad.brtsannounce.engine.AnnouncementEvent
import `in`.ahmedabad.brtsannounce.engine.RouteMatchSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementEngineTest {

    private val stopX = RouteStop(1, "sX", "Nehrunagar", "nehrunagar", 23.020, 72.540, 2.0)
    private val stopY = RouteStop(2, "sY", "Jhansi Ki Rani", "jhansi_ki_rani", 23.024, 72.540, 2.0)
    private val stopZ = RouteStop(3, "sZ", "Shivranjani", "shivranjani", 23.028, 72.540, null)

    private val route = BrtsRoute(
        routeId = "brt-test",
        routeCode = "1D",
        customerRouteCode = "1D",
        headsign = "Nehrunagar - Shivranjani",
        variant = "NORMAL",
        startStopId = "sX",
        endStopId = "sZ",
        bbox = BoundingBox(23.01, 23.03, 72.53, 72.55),
        stops = listOf(stopX, stopY, stopZ),
        geometry = emptyList()
    )

    private fun snap(
        cur: RouteStop,
        nxt: RouteStop?,
        distCur: Double,
        distNxt: Double?,
        ts: Long
    ) = RouteMatchSnapshot(
        fix = GpsFix(cur.lat, cur.lon, 6f, 8f, 0f, ts),
        activeRoute = route,
        nearestNetworkStop = null,
        distanceToNearestNetworkStopM = distCur,
        currentStop = cur,
        nextStop = nxt,
        currentStopIndex = route.stops.indexOf(cur),
        nextStopIndex = nxt?.let { route.stops.indexOf(it) } ?: -1,
        distanceToCurrentStopM = distCur,
        distanceToNextStopM = distNxt,
        headingDegrees = 0.0,
        confidence = 0.9,
        isLocked = true
    )

    @Test
    fun emitsApproachAt200mThenArrivalAtStopWithoutDuplicate() {
        val engine = AnnouncementEngine()

        // Initial mid-segment position
        val first = engine.evaluate(snap(stopX, stopY, 200.0, 350.0, 1_000L))
        assertEquals(1, first.size)
        assertTrue(first[0] is AnnouncementEvent.NearestChanged)
        assertEquals("Janmarg station, Nehrunagar. Next Janmarg station, Jhansi Ki Rani", first[0].displayText)

        // ~200m before Y -> "Next Janmarg station, Y"
        val approach = engine.evaluate(snap(stopX, stopY, 350.0, 195.0, 10_000L))
        assertEquals(1, approach.size)
        assertTrue(approach[0] is AnnouncementEvent.Approach)
        assertEquals("Next Janmarg station, Jhansi Ki Rani", approach[0].displayText)

        // Still ~150m before Y -> must NOT spam approach again
        val approachRepeat = engine.evaluate(snap(stopX, stopY, 400.0, 150.0, 15_000L))
        assertTrue(approachRepeat.isEmpty())

        // Arrive at Y (<= 55m) -> "Janmarg station, Y"
        val arrival = engine.evaluate(snap(stopY, stopZ, 30.0, 420.0, 25_000L))
        assertEquals(1, arrival.size)
        assertTrue(arrival[0] is AnnouncementEvent.Arrival)
        assertEquals("Janmarg station, Jhansi Ki Rani", arrival[0].displayText)

        // Dwell at Y -> must NOT repeat arrival
        val dwell = engine.evaluate(snap(stopY, stopZ, 25.0, 420.0, 30_000L))
        assertTrue(dwell.isEmpty())
    }

    @Test
    fun emitsNearestChangedWhenStopJumpsWithoutArrival() {
        val engine = AnnouncementEngine()

        val initial = engine.evaluate(snap(stopX, stopY, 150.0, 350.0, 1_000L))
        assertEquals("Janmarg station, Nehrunagar. Next Janmarg station, Jhansi Ki Rani", initial.single().displayText)

        // Rider jumps past stop Y (e.g. GPS resumed after tunnel) without hitting 55m arrival circle
        val jump = engine.evaluate(snap(stopY, stopZ, 110.0, 340.0, 20_000L))
        assertEquals(1, jump.size)
        assertTrue(jump[0] is AnnouncementEvent.NearestChanged)
        assertEquals("Janmarg station, Jhansi Ki Rani. Next Janmarg station, Shivranjani", jump[0].displayText)
    }
}
