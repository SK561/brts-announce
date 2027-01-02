package `in`.ahmedabad.brtsannounce

import `in`.ahmedabad.brtsannounce.data.BoundingBox
import `in`.ahmedabad.brtsannounce.data.BrtsRoute
import `in`.ahmedabad.brtsannounce.data.BrtsStop
import `in`.ahmedabad.brtsannounce.data.GpsFix
import `in`.ahmedabad.brtsannounce.data.LatLon
import `in`.ahmedabad.brtsannounce.data.RouteStop
import `in`.ahmedabad.brtsannounce.data.RouteSummary
import `in`.ahmedabad.brtsannounce.engine.RouteMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteMatcherTest {

    private val stopA = RouteStop(1, "sA", "Stop A", "stop_a", 23.0000, 72.5000, 2.0)
    private val stopB = RouteStop(2, "sB", "Stop B", "stop_b", 23.0000, 72.5060, 2.0)
    private val stopC = RouteStop(3, "sC", "Stop C", "stop_c", 23.0000, 72.5120, null)

    private val routeEast = BrtsRoute(
        routeId = "r-east",
        routeCode = "1D",
        customerRouteCode = "1D",
        headsign = "Stop A - Stop C",
        variant = "NORMAL",
        startStopId = "sA",
        endStopId = "sC",
        bbox = BoundingBox(22.999, 23.001, 72.499, 72.513),
        stops = listOf(stopA, stopB, stopC),
        geometry = listOf(LatLon(23.0000, 72.5000), LatLon(23.0000, 72.5120))
    )

    private val routeWest = BrtsRoute(
        routeId = "r-west",
        routeCode = "1U",
        customerRouteCode = "1U",
        headsign = "Stop C - Stop A",
        variant = "NORMAL",
        startStopId = "sC",
        endStopId = "sA",
        bbox = BoundingBox(22.999, 23.001, 72.499, 72.513),
        stops = listOf(
            stopC.copy(sequence = 1),
            stopB.copy(sequence = 2),
            stopA.copy(sequence = 3)
        ),
        geometry = listOf(LatLon(23.0000, 72.5120), LatLon(23.0000, 72.5000))
    )

    private val allStops = listOf(
        BrtsStop("sA", name = "Stop A", audioSlug = "stop_a", lat = 23.0000, lon = 72.5000, hasCoords = true, inRoute = true),
        BrtsStop("sB", name = "Stop B", audioSlug = "stop_b", lat = 23.0000, lon = 72.5060, hasCoords = true, inRoute = true),
        BrtsStop("sC", name = "Stop C", audioSlug = "stop_c", lat = 23.0000, lon = 72.5120, hasCoords = true, inRoute = true)
    )

    private val summaries = listOf(routeEast, routeWest).map { r ->
        RouteSummary(r.routeId, r.agency, "routes/${r.routeId}.json", r.routeCode, r.headsign, r.stops.size, r.bbox, true, r.stops.map { it.stopId })
    }

    private fun buildMatcher() = RouteMatcher(allStops, summaries) { id ->
        when (id) {
            "r-east" -> routeEast
            "r-west" -> routeWest
            else -> null
        }
    }

    @Test
    fun infersEastboundDirectionCorrectly() {
        val matcher = buildMatcher()
        matcher.update(GpsFix(23.0000, 72.5005, 8f, 8f, 90f, 1_000L))
        val snap = matcher.update(GpsFix(23.0000, 72.5020, 8f, 8f, 90f, 4_000L))
        assertNotNull(snap)
        assertEquals("r-east", snap!!.activeRoute?.routeId)
        assertTrue(snap.isLocked)
        assertEquals("sA", snap.currentStop?.stopId)
        assertEquals("sB", snap.nextStop?.stopId)
    }

    @Test
    fun infersWestboundDirectionCorrectly() {
        val matcher = buildMatcher()
        matcher.update(GpsFix(23.0000, 72.5115, 8f, 8f, 270f, 1_000L))
        val snap = matcher.update(GpsFix(23.0000, 72.5100, 8f, 8f, 270f, 4_000L))
        assertNotNull(snap)
        assertEquals("r-west", snap!!.activeRoute?.routeId)
        assertTrue(snap.isLocked)
        assertEquals("sC", snap.currentStop?.stopId)
        assertEquals("sB", snap.nextStop?.stopId)
    }

    @Test
    fun keepsNextStopDuringApproachBeforeArrivalSnap() {
        val matcher = buildMatcher()
        matcher.update(GpsFix(23.0000, 72.5010, 6f, 8f, 90f, 1_000L))
        // ~180m west of Stop B (Stop B is closer than Stop A, but we haven't arrived yet)
        val snap = matcher.update(GpsFix(23.0000, 72.50425, 6f, 8f, 90f, 10_000L))
        assertNotNull(snap)
        assertEquals("sA", snap!!.currentStop?.stopId)
        assertEquals("sB", snap.nextStop?.stopId)
        assertTrue(snap.distanceToNextStopM!! in 140.0..210.0)
    }

    @Test
    fun ignoresLowAccuracyGpsFix() {
        val matcher = buildMatcher()
        val snap = matcher.update(GpsFix(23.0000, 72.5020, 150f, null, null, 1_000L))
        assertNull(snap)
    }
}
