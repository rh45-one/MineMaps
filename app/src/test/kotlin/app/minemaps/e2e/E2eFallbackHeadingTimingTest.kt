package app.minemaps.e2e

import android.os.SystemClock
import app.minemaps.data.Camera
import app.minemaps.engine.data.NetState
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.routing.RoutePlan
import app.minemaps.engine.routing.RouteStep
import app.minemaps.engine.routing.TurnDirection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class E2eFallbackHeadingTimingTest {

    private lateinit var env: E2eTestEnv

    @Before
    fun setUp() {
        env = E2eTestEnv().apply { setUp() }
    }

    @After
    fun tearDown() {
        env.tearDown()
    }

    private fun startOsrmRoute(container: app.minemaps.AppContainer, network: E2eMockNetwork, points: List<LatLng>) {
        network.osrmResponseJson = OsrmRouteJsonBuilder.buildOsrmJson(points)
        container.navigation.startNavigation(points.last().lat, points.last().lng, "Dest")
        val deadline = System.currentTimeMillis() + 5_000L
        while (container.navigation.activePlan.value == null && System.currentTimeMillis() < deadline) {
            env.stepVirtualMs(16)
            Thread.sleep(5)
        }
        assertNotNull(container.navigation.activePlan.value, "Route failed to activate")
    }

    // ==================== F3: Off-Road / Off-Route Fallback ====================

    @Test
    fun f3_t1_01_completelyUnmappedAreaDirectInterpolation_carAndPhone() {
        val pts = (0..5).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 5.6, i * 5.6) } // ~8 m/s NE
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val emptyTiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey)).toMutableMap()
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = emptyTiles)

        val carContainer = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(pts[0].lat, pts[0].lng, 45f, 8f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                car.injectGps(pts[i].lat, pts[i].lng, 45f, 8f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.45, minMovingFrames = 40 * (pts.size - 1), label = "F3-T1-01 Car")
        } finally {
            car.close()
        }

        val phoneContainer = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.injectGps(pts[0].lat, pts[0].lng, 45f, 8f)
            phone.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                phone.injectGps(pts[i].lat, pts[i].lng, 45f, 8f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.45, minMovingFrames = 40 * (pts.size - 1), label = "F3-T1-01 Phone")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f3_t1_02_seamlessRoadToOffRoadParkingLotTransition() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 40.0, numPoints = 15)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Rd")))
        val roadFixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(4)
        val lastRoad = roadFixes.last().first
        val offRoadFixes = (1..4).map { i -> E2eGeo.offsetPoint(lastRoad.lat, lastRoad.lng, i * 18.0, 0.0) to 90f }

        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], lastRoad, offRoadFixes.last().first), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(roadFixes[0].first.lat, roadFixes[0].first.lng, roadFixes[0].second, 12f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until roadFixes.size) {
                car.injectGps(roadFixes[i].first.lat, roadFixes[i].first.lng, roadFixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            for ((pt, brg) in offRoadFixes) {
                car.injectGps(pt.lat, pt.lng, brg, 9f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.9, minMovingFrames = 240, label = "F3-T1-02")
        } finally {
            car.close()
        }
    }

    @Test
    fun f3_t1_03_seamlessOffRoadToRoadReEntry() {
        val road = E2eGeo.buildCircularArc(48.8572, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val vtKey = E2eGeo.tileKeyAt(48.8572, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Main Rd")))
        val offStart = E2eGeo.offsetPoint(road[0].lat, road[0].lng, -60.0, 0.0)
        val offMid = E2eGeo.offsetPoint(road[0].lat, road[0].lng, -30.0, 0.0)
        val roadFixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(5)

        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(offStart.lat, offStart.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.injectGps(offStart.lat, offStart.lng, 90f, 10f)
            phone.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            phone.injectGps(offMid.lat, offMid.lng, 90f, 10f)
            frames += phone.stepFrames(62)
            for ((pt, brg) in roadFixes) {
                phone.injectGps(pt.lat, pt.lng, brg, 12f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.9, minMovingFrames = 200, label = "F3-T1-03")
            E2eAssertions.assertRoadAligned(frames.takeLast(120), road, maxCrossTrackM = 4.5, label = "F3-T1-03 on-road")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f3_t1_04_offRouteExcursionWhileRoutePlanRemainsActive() {
        val northRoute = (0..12).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 15.0) }
        val eastFixes = (1..5).map { i -> E2eGeo.offsetPoint(northRoute[2].lat, northRoute[2].lng, i * 16.0, 0.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(northRoute[2], eastFixes.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(northRoute[0].lat, northRoute[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(northRoute[0].lat, northRoute[0].lng, 0f, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, northRoute)
            car.injectGps(northRoute[1].lat, northRoute[1].lng, 0f, 12f)
            car.stepFrames(62)
            car.injectGps(northRoute[2].lat, northRoute[2].lng, 0f, 12f)
            car.stepFrames(62)

            val offFrames = ArrayList<ReconstructedFrame>()
            for (pt in eastFixes) {
                car.injectGps(pt.lat, pt.lng, 90f, 12f)
                offFrames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(offFrames, maxSingleStepM = 0.85, minMovingFrames = 180, label = "F3-T1-04")
            val finalDistFromRoute = E2eGeo.crossTrackMeters(offFrames.last().arrowLat, offFrames.last().arrowLon, northRoute)
            assertTrue(finalDistFromRoute > 65.0, "Arrow stayed rubber-banded to route instead of following East excursion ($finalDistFromRoute m)")
        } finally {
            car.close()
        }
    }

    @Test
    fun f3_t1_05_degenerateRouteAndMalformedGeometryResilience() {
        val pts = (0..4).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 10.0, 0.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), bookmarks = bmList)
        // Degenerate route with duplicate identical points
        container.navigation.activePlan.value = RoutePlan(
            points = listOf(pts[0], pts[0], pts[0]),
            steps = listOf(RouteStep("Go", "Rd", 0.0, 0.0, TurnDirection.STRAIGHT, pts[0])),
            distanceMeters = 0.0,
            durationSeconds = 0.0,
        )
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(pts[0].lat, pts[0].lng, 90f, 10f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                car.injectGps(pts[i].lat, pts[i].lng, 90f, 10f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.55, minMovingFrames = 150, label = "F3-T1-05")
        } finally {
            car.close()
        }
    }

    @Test
    fun f3_t2_01_phoneAndCarOffRoadDiagonalParityWithFollowCamera() {
        val pts = (0..4).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 7.0, i * 7.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts.last()), offsetM = 95.0)
        val network = E2eMockNetwork()

        val phoneContainer = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.injectGps(pts[0].lat, pts[0].lng, 45f, 10f)
            phone.stepFrames(35)
            val pf = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                phone.injectGps(pts[i].lat, pts[i].lng, 45f, 10f)
                pf += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(pf, maxSingleStepM = 0.55, minMovingFrames = 150, label = "F3-T2-01 Phone")
        } finally {
            phone.close()
        }

        val carContainer = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            car.injectGps(pts[0].lat, pts[0].lng, 45f, 10f)
            car.stepFrames(35)
            val cf = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                car.injectGps(pts[i].lat, pts[i].lng, 45f, 10f)
                cf += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(cf, maxSingleStepM = 0.55, minMovingFrames = 150, label = "F3-T2-01 Car")
        } finally {
            car.close()
        }
    }

    @Test
    fun f3_t2_02_navigationStopMidCurveCancellation() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 80.0, numPoints = 20)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Rd")))
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(6)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, road)
            phone.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val pre = phone.stepFrames(62)
            phone.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f)
            val mid = phone.stepFrames(30)
            val beforeStop = mid.last()

            container.navigation.stop()
            assertNull(container.navigation.activePlan.value)
            val afterStop = phone.stepFrames(32)
            val jump = E2eGeo.metersBetween(beforeStop.arrowLat, beforeStop.arrowLon, afterStop.first().arrowLat, afterStop.first().arrowLon)
            assertTrue(jump <= 1.0, "Navigation.stop() jumped ${"%.2f".format(jump)}m")

            val post = ArrayList<ReconstructedFrame>()
            for (i in 3 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                post += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(pre + mid + afterStop + post, maxSingleStepM = 0.7, minMovingFrames = 200, label = "F3-T2-02")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f3_t2_03_offRouteTriggersAutomaticRerouteAbove85m() {
        val routeA = (0..10).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 25.0) }
        val deviatePt = E2eGeo.offsetPoint(routeA[2].lat, routeA[2].lng, 110.0, 0.0)
        val routeB = (0..8).map { i -> E2eGeo.offsetPoint(deviatePt.lat, deviatePt.lng, i * 25.0, 0.0) }
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(routeA[0].lat, routeA[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(routeA[0].lat, routeA[0].lng, 0f, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, routeA)
            val planA = container.navigation.activePlan.value
            // Prepare OSRM response for automatic reroute
            network.osrmResponseJson = OsrmRouteJsonBuilder.buildOsrmJson(routeB)

            // Drive off route (> 85 m East)
            val frames = ArrayList<ReconstructedFrame>()
            for (step in 1..6) {
                val pt = E2eGeo.offsetPoint(routeA[2].lat, routeA[2].lng, step * 20.0, 0.0)
                phone.injectGps(pt.lat, pt.lng, 90f, 12f)
                frames += phone.stepFrames(62)
            }
            val deadline = System.currentTimeMillis() + 3_000L
            while (container.navigation.activePlan.value === planA && System.currentTimeMillis() < deadline) {
                env.stepVirtualMs(16)
                Thread.sleep(5)
            }
            assertTrue(container.navigation.activePlan.value !== planA, "NavigationController did not trigger automatic reroute > 85m")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 1.2, minMovingFrames = 200, label = "F3-T2-03")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f3_t2_04_offlineTileSourceDirectFallback() {
        val pts = (0..4).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 10.0, i * 5.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts.last()), offsetM = 95.0)
        val network = E2eMockNetwork(offline = true)
        val container = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            while (car.controller.networkState.value != NetState.OFFLINE && System.currentTimeMillis() < deadline) {
                env.stepVirtualMs(50)
                Thread.sleep(10)
            }
            assertEquals(NetState.OFFLINE, car.controller.networkState.value)
            car.injectGps(pts[0].lat, pts[0].lng, 63f, 11f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                car.injectGps(pts[i].lat, pts[i].lng, 63f, 11f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 150, label = "F3-T2-04")
        } finally {
            car.close()
        }
    }

    @Test
    fun f3_t2_05_antimeridianCrossingWrapsCleanlyViaShortestDelta() {
        val pts = listOf(
            LatLng(0.0, 179.9994),
            LatLng(0.0, 179.9996),
            LatLng(0.0, 179.9998),
            LatLng(0.0, -179.9999),
            LatLng(0.0, -179.9997),
            LatLng(0.0, -179.9995),
        )
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(LatLng(0.0, 179.9988), LatLng(0.0, -179.9988)), offsetM = 60.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(pts[0].lat, pts[0].lng, 90f, 22f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until pts.size) {
                car.injectGps(pts[i].lat, pts[i].lng, 90f, 22f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 1.2, minMovingFrames = 180, label = "F3-T2-05")
            for (f in frames) {
                assertTrue(abs(f.arrowLon) > 179.99, "Antimeridian arrow flew across prime meridian: lon=${f.arrowLon}")
            }
        } finally {
            car.close()
        }
    }

    // ==================== F4: Shortest-Path Heading Smoothing ====================

    @Test
    fun f4_t1_01_clockwiseWrapAcrossNorth350To10_carAndPhone() {
        val arc = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 350.0, sweepDeg = 20.0, numPoints = 10)
        val fixes = listOf(arc[0] to 350f, arc[arc.size / 2] to 10f, arc.last() to 10f)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(arc[0], arc.last()), offsetM = 95.0)
        val network = E2eMockNetwork()

        val carContainer = env.createContainer(network, Camera(arc[0].lat, arc[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 350f, 10f)
            car.stepFrames(35)
            car.injectGps(fixes[1].first.lat, fixes[1].first.lng, 10f, 10f)
            val f1 = car.stepFrames(62)
            E2eAssertions.assertShortestAngleProgression(
                f1.map { it.arrowWorldHeadingDeg }, 350f, 10f,
                maxStepDeg = 6f, forbiddenInterval = 30f..330f, minChangingFrames = 6, label = "F4-T1-01 Car",
            )
        } finally {
            car.close()
        }

        val phoneContainer = env.createContainer(network, Camera(arc[0].lat, arc[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, 350f, 10f)
            phone.stepFrames(35)
            phone.injectGps(fixes[1].first.lat, fixes[1].first.lng, 10f, 10f)
            val f1 = phone.stepFrames(62)
            E2eAssertions.assertShortestAngleProgression(
                f1.map { it.arrowWorldHeadingDeg }, 350f, 10f,
                maxStepDeg = 6f, forbiddenInterval = 30f..330f, minChangingFrames = 6, label = "F4-T1-01 Phone",
            )
        } finally {
            phone.close()
        }
    }

    @Test
    fun f4_t1_02_counterClockwiseWrapAcrossNorth10To350() {
        val arc = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 10.0, sweepDeg = -20.0, numPoints = 10)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(arc[0], arc.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(arc[0].lat, arc[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(arc[0].lat, arc[0].lng, 10f, 10f)
            car.stepFrames(35)
            car.injectGps(arc.last().lat, arc.last().lng, 350f, 10f)
            val frames = car.stepFrames(62)
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 10f, 350f,
                maxStepDeg = 6f, forbiddenInterval = 30f..330f, minChangingFrames = 6, label = "F4-T1-02",
            )
        } finally {
            car.close()
        }
    }

    @Test
    fun f4_t1_03_largeNear180ReversalStability() {
        val p0 = LatLng(48.8566, 2.3522)
        val p1 = E2eGeo.offsetPoint(p0.lat, p0.lng, 0.0, 10.0)
        val p2 = E2eGeo.offsetPoint(p1.lat, p1.lng, 0.5, -10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(p0, p1), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(p0.lat, p0.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(p0.lat, p0.lng, 359f, 6f)
            car.stepFrames(35)
            car.injectGps(p1.lat, p1.lng, 178f, 6f)
            val f1 = car.stepFrames(62)
            val cum1 = (1 until f1.size).sumOf { i ->
                abs(E2eGeo.shortestAngleDelta(f1[i - 1].arrowWorldHeadingDeg.toDouble(), f1[i].arrowWorldHeadingDeg.toDouble()))
            }
            val movingAngles = (1 until f1.size).count { i ->
                abs(E2eGeo.shortestAngleDelta(f1[i - 1].arrowWorldHeadingDeg.toDouble(), f1[i].arrowWorldHeadingDeg.toDouble())) > 0.2
            }
            assertTrue(movingAngles >= 6, "F4-T1-03 expected smooth heading transition across 359->178, got $movingAngles steps")
            assertTrue(cum1 <= 185.0, "F4-T1-03 took long way around ($cum1 deg)")
        } finally {
            car.close()
        }
    }

    @Test
    fun f4_t1_04_curvedRoadHeadingDerivedWithoutGpsBearing() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 10.0).take(12)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, bearingDeg = null, speedMps = 10f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, bearingDeg = null, speedMps = 10f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 0f, 80f,
                maxStepDeg = 6f, minChangingFrames = 30, label = "F4-T1-04",
            )
        } finally {
            phone.close()
        }
    }

    @Test
    fun f4_t1_05_stationaryCompassWrapAround355To5WithoutPositionDrift() {
        val anchor = LatLng(48.8566, 2.3522)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            env.injectCompassHeading(355f)
            phone.injectGps(anchor.lat, anchor.lng, bearingDeg = null, speedMps = 0f)
            phone.stepFrames(35)

            val frames = ArrayList<ReconstructedFrame>()
            env.injectCompassHeading(5f, settleEvents = 8) {
                phone.drawOnce()?.let { frames.add(it) }
            }
            frames += phone.stepFrames(35)
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 355f, 5f,
                maxStepDeg = 8f, forbiddenInterval = 25f..335f, minChangingFrames = 4, label = "F4-T1-05",
            )
            for (f in frames) {
                val drift = E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon)
                assertTrue(drift <= 0.5, "F4-T1-05 stationary compass spin drifted position by ${"%.2f".format(drift)}m")
            }
        } finally {
            phone.close()
        }
    }

    @Test
    fun f4_t2_01_coherentHeadingUpCameraAndArrowRotationAcrossNorth() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 355.0, sweepDeg = 20.0, numPoints = 15)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(4)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 355f, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 355f, fixes.last().second,
                maxStepDeg = 5f, forbiddenInterval = 40f..320f, minChangingFrames = 10, label = "F4-T2-01 arrow",
            )
            for ((i, f) in frames.withIndex()) {
                val rel = abs(E2eGeo.shortestAngleDelta(f.cameraBearingDeg, f.arrowWorldHeadingDeg.toDouble()))
                assertTrue(rel < 15.0, "F4-T2-01 frame $i arrow vs camera desynced by ${"%.2f".format(rel)} deg")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f4_t2_02_stationaryToDrivingHeadingBlend270To20ShortestPath() {
        val p0 = LatLng(48.8566, 2.3522)
        val p1 = E2eGeo.destinationPoint(p0.lat, p0.lng, 20.0, 10.0)
        val p2 = E2eGeo.destinationPoint(p1.lat, p1.lng, 20.0, 10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(p0, p2), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(p0.lat, p0.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            env.injectCompassHeading(270f)
            car.injectGps(p0.lat, p0.lng, bearingDeg = null, speedMps = 0f)
            car.stepFrames(35)

            car.injectGps(p1.lat, p1.lng, bearingDeg = 20f, speedMps = 8f)
            val f1 = car.stepFrames(62)
            car.injectGps(p2.lat, p2.lng, bearingDeg = 20f, speedMps = 8f)
            val f2 = car.stepFrames(40)
            E2eAssertions.assertShortestAngleProgression(
                (f1 + f2).map { it.arrowWorldHeadingDeg }, 270f, 20f,
                maxStepDeg = 8f, forbiddenInterval = 60f..240f, minChangingFrames = 6, label = "F4-T2-02",
            )
        } finally {
            car.close()
        }
    }

    @Test
    fun f4_t2_03_singlePollNoisyBearingSpikeDampedOnRoad() {
        val road = (0..10).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 12.0, 0.0) }
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "East Ave")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[5]), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(road[0].lat, road[0].lng, 90f, 12f, accuracyM = 4f)
            car.stepFrames(35)
            car.injectGps(road[1].lat, road[1].lng, 90f, 12f, accuracyM = 4f)
            car.stepFrames(62)
            // Outlier bearing spike
            car.injectGps(road[2].lat, road[2].lng, 125f, 12f, accuracyM = 15f)
            val spikeFrames = car.stepFrames(62)
            car.injectGps(road[3].lat, road[3].lng, 90f, 12f, accuracyM = 4f)
            spikeFrames.forEachIndexed { idx, f ->
                val dev = abs(E2eGeo.shortestAngleDelta(90.0, f.arrowWorldHeadingDeg.toDouble()))
                assertTrue(dev <= 20.0, "F4-T2-03 frame $idx whipped ${"%.1f".format(dev)} deg on single noisy bearing")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f4_t2_04_deceleratingToStopWithoutBearingPreservesHeading() {
        val p0 = LatLng(48.8566, 2.3522)
        val p1 = E2eGeo.destinationPoint(p0.lat, p0.lng, 135.0, 10.0)
        val p2 = E2eGeo.destinationPoint(p1.lat, p1.lng, 135.0, 5.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(p0.lat, p0.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(p0.lat, p0.lng, 135f, 10f)
            phone.stepFrames(35)
            phone.injectGps(p1.lat, p1.lng, 135f, 5f)
            phone.stepFrames(62)
            // Stop with !hasBearing() and no compass
            phone.injectGps(p2.lat, p2.lng, bearingDeg = null, speedMps = 0f)
            val stopFrames = phone.stepFrames(62)
            for ((i, f) in stopFrames.withIndex()) {
                val dev = abs(E2eGeo.shortestAngleDelta(135.0, f.arrowWorldHeadingDeg.toDouble()))
                assertTrue(dev <= 15.0, "F4-T2-04 frame $i snapped heading to ${f.arrowWorldHeadingDeg} instead of preserving ~135")
            }
        } finally {
            phone.close()
        }
    }

    @Test
    fun f4_t2_05_rapid90DegreeCornerTurnAt1HzInHeadingUpMode() {
        val corner = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 25.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 20)
        val fixes = E2eGeo.samplePolylineAtMeters(corner, stepM = 13.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(corner[0], corner.last()), offsetM = 85.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(corner[0].lat, corner[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 0f, 13f)
            car.stepFrames(35)
            startOsrmRoute(container, network, corner)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 0f, fixes.last().second,
                maxStepDeg = 6f, minChangingFrames = 15, label = "F4-T2-05",
            )
        } finally {
            car.close()
        }
    }

    // ==================== F5: Adaptive Cadence & Non-Overshoot ====================

    @Test
    fun f5_t1_01_variablePollIntervals05s1s2s1s() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 85.0, numPoints = 30)
        val timesS = listOf(0.0, 0.5, 1.5, 3.5, 4.5)
        val sampled = E2eGeo.samplePolylineAtMeters(curve, stepM = 6.0) // 6m = 0.5s at 12 m/s
        val fixes = listOf(sampled[0], sampled[1], sampled[3], sampled[7], sampled[9])
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                val dtMs = ((timesS[i] - timesS[i - 1]) * 1000.0).toInt()
                frames += car.stepFrames(maxOf(31, dtMs / 16))
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
            }
            frames += car.stepFrames(62)
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.85, minMovingFrames = 150, label = "F5-T1-01")
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "F5-T1-01")
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t1_02_lateMissingPollGapZeroOvershootPastLatestFix() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 95.0, startTangentDeg = 0.0, sweepDeg = 80.0, numPoints = 30)
        val sampled = E2eGeo.samplePolylineAtMeters(curve, stepM = 10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 10f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            car.injectGps(sampled[1].first.lat, sampled[1].first.lng, sampled[1].second, 10f)
            car.stepFrames(62)
            car.injectGps(sampled[2].first.lat, sampled[2].first.lng, sampled[2].second, 10f)
            val (sAt2, _) = E2eGeo.projectOntoPolyline(sampled[2].first.lat, sampled[2].first.lng, curve)
            // 3.5 s gap with NO fix
            val gapFrames = car.stepFrames(218)
            E2eAssertions.assertContinuousMotion(gapFrames, maxSingleStepM = 0.6, minMovingFrames = 25, label = "F5-T1-02 gap")
            for ((i, f) in gapFrames.withIndex()) {
                val (s, _) = E2eGeo.projectOntoPolyline(f.arrowLat, f.arrowLon, curve)
                assertTrue(s <= sAt2 + 0.5, "F5-T1-02 gap frame $i overshot latest fix! s=$s > sAt2=$sAt2")
            }
            // Resume at t = 5.5 s
            car.injectGps(sampled[5].first.lat, sampled[5].first.lng, sampled[5].second, 10f)
            val catchUpFrames = car.stepFrames(90)
            E2eAssertions.assertRoadAligned(catchUpFrames, curve, maxCrossTrackM = 4.0, label = "F5-T1-02 catchup")
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t1_03_highFrequency5HzFixStreamZeroDroppedUpdates() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 30)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 2.4).take(11) // 200 ms * 12 m/s
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f, directListener = true)
                frames += phone.stepFrames(12) // ~192 ms
            }
            frames += phone.stepFrames(65) // settle
            val endErr = E2eGeo.metersBetween(frames.last().arrowLat, frames.last().arrowLon, fixes.last().first.lat, fixes.last().first.lng)
            assertTrue(endErr <= 1.5, "F5-T1-03 arrow failed to converge to final 5Hz fix: err=${"%.2f".format(endErr)}m")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.55, minMovingFrames = 70, label = "F5-T1-03")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f5_t1_04_suddenStop20MpsTo0MpsZeroForwardOvershoot() {
        val line = (0..10).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 20.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(line[1], line[3]), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(line[0].lat, line[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(line[0].lat, line[0].lng, 0f, 20f)
            car.stepFrames(35)
            startOsrmRoute(container, network, line)
            car.injectGps(line[1].lat, line[1].lng, 0f, 20f)
            car.stepFrames(62)
            car.injectGps(line[2].lat, line[2].lng, 0f, 20f)
            car.stepFrames(62)
            val stopLine = line[3]
            val (sStop, _) = E2eGeo.projectOntoPolyline(stopLine.lat, stopLine.lng, line)
            car.injectGps(stopLine.lat, stopLine.lng, 0f, 0f)
            val fStop = car.stepFrames(62)
            car.injectGps(stopLine.lat, stopLine.lng, 0f, 0f)
            val fHold = car.stepFrames(62)
            E2eAssertions.assertContinuousMotion(fStop, maxSingleStepM = 0.9, minMovingFrames = 20, label = "F5-T1-04")
            for ((i, f) in (fStop + fHold).withIndex()) {
                val (s, _) = E2eGeo.projectOntoPolyline(f.arrowLat, f.arrowLon, line)
                assertTrue(s <= sStop + 0.5, "F5-T1-04 frame $i overshot stop line! s=$s > $sStop")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t1_05_steady1HzLatencyBoundAndPostDriveConvergence() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 110.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 30)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(10)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                val seg = car.stepFrames(62)
                frames += seg
                if (i >= 2) {
                    assertTrue(seg.isNotEmpty(), "F5-T1-05 seg $i emitted 0 frames")
                    val maxLag = seg.maxOf { f -> E2eGeo.metersBetween(f.arrowLat, f.arrowLon, fixes[i].first.lat, fixes[i].first.lng) }
                    assertTrue(maxLag <= 16.5, "F5-T1-05 lag $maxLag m exceeded 1.35 * 12 m")
                }
            }
            val settle = car.stepFrames(95)
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 40 * (fixes.size - 1), label = "F5-T1-05")
            assertTrue(settle.isNotEmpty(), "F5-T1-05 settle emitted 0 frames")
            val finalErr = E2eGeo.metersBetween(settle.last().arrowLat, settle.last().arrowLon, fixes.last().first.lat, fixes.last().first.lng)
            assertTrue(finalErr <= 0.6, "F5-T1-05 post-drive failed to converge: err=${"%.2f".format(finalErr)}m")
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t2_01_phoneMapViewOverlappingFollowRetargetingUnder500msCadence() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 70.0, startTangentDeg = 0.0, sweepDeg = 55.0, numPoints = 20)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 6.0).take(6) // 500ms * 12 m/s
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f, directListener = true)
                frames += phone.stepFrames(28) // ~448 ms (< 450 ms old animator duration!)
            }
            frames += phone.stepFrames(60)
            val last = frames.last()
            val arrowErr = E2eGeo.metersBetween(last.arrowLat, last.arrowLon, fixes.last().first.lat, fixes.last().first.lng)
            val expectedCamPt = Viewport.forwardLookCenter(
                Mercator.lonToX(fixes.last().first.lng),
                Mercator.latToY(fixes.last().first.lat),
                last.cameraZoom,
                phone.mapView.height,
                phone.mapView.renderer.pixelRatio,
                last.cameraBearingDeg,
                0.18 * (last.cameraPitchDeg / 38f).coerceIn(0f, 1f),
            )
            val camDist = E2eGeo.metersBetween(
                last.cameraLat,
                last.cameraLon,
                Mercator.yToLat(expectedCamPt.y),
                Mercator.xToLon(expectedCamPt.x),
            )
            assertTrue(arrowErr <= 1.5, "F5-T2-01 arrow did not reach final 500ms fix: $arrowErr m")
            assertTrue(camDist <= 3.0, "F5-T2-01 camera dropped overlapping follow(): forwardLook dist=$camDist m")
            assertEquals(phone.mapView.width / 2f, last.arrowScreenX, 3f, "F5-T2-01 arrow X not centered")
            assertEquals(phone.mapView.height * 0.68f, last.arrowScreenY, 3f, "F5-T2-01 arrow Y not at driving anchor")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 80, label = "F5-T2-01")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f5_t2_02_carSeamlessMidGlideRetargetingAt1Hz() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 70.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(5)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F5-T2-02")
            E2eAssertions.assertMonotonicArcProgress(frames, curve, allowBackwardEpsM = 0.2, label = "F5-T2-02")
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t2_03_brief4sGapCatchUpAlongCurveBelowTeleportThreshold() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 55.0, startTangentDeg = 0.0, sweepDeg = 110.0, numPoints = 30)
        val sampled = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            car.injectGps(sampled[1].first.lat, sampled[1].first.lng, sampled[1].second, 12f)
            car.stepFrames(62)
            // 4 s gap (~48 m along curve < 300 m teleport threshold)
            car.stepFrames(250)
            car.injectGps(sampled[5].first.lat, sampled[5].first.lng, sampled[5].second, 12f)
            val catchUp = car.stepFrames(90)
            E2eAssertions.assertMidpointFollowsCurveNotChord(catchUp, sampled[1].first, sampled[5].first, curve, "F5-T2-03")
            E2eAssertions.assertRoadAligned(catchUp, curve, maxCrossTrackM = 4.5, label = "F5-T2-03")
            E2eAssertions.assertContinuousMotion(catchUp, maxSingleStepM = 1.6, minMovingFrames = 25, label = "F5-T2-03")
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t2_04_outOfOrderStaleTimestampFixRejectedCleanly() {
        val p0 = LatLng(48.8566, 2.3522)
        val p1 = E2eGeo.offsetPoint(p0.lat, p0.lng, 0.0, 12.0)
        val p2 = E2eGeo.offsetPoint(p1.lat, p1.lng, 0.0, 12.0)
        val staleBack = E2eGeo.offsetPoint(p0.lat, p0.lng, 0.0, -50.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(p1), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(p0.lat, p0.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            val t0 = SystemClock.elapsedRealtimeNanos() + 5_000_000_000L
            val w0 = System.currentTimeMillis() + 5_000L
            env.injectLocation(container, env.buildLocation(p1.lat, p1.lng, 4f, 0f, 12f, elapsedNsOverride = t0, wallMsOverride = w0))
            car.stepFrames(15)
            env.injectLocation(container, env.buildLocation(p2.lat, p2.lng, 4f, 0f, 12f, elapsedNsOverride = t0 + 1_000_000_000L, wallMsOverride = w0 + 1_000L))
            val fGood = car.stepFrames(62)
            // Inject stale older timestamp 50m behind
            env.injectLocation(
                container,
                env.buildLocation(staleBack.lat, staleBack.lng, 4f, 0f, 12f, elapsedNsOverride = t0 - 1_000_000_000L, wallMsOverride = w0 - 1_000L),
                awaitState = false,
            )
            val fAfter = car.stepFrames(30)
            for (f in fAfter) {
                assertTrue(f.arrowLat >= fGood.last().arrowLat - 1e-5, "Stale timestamp fix pulled arrow backwards to ${f.arrowLat}")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f5_t2_05_variableCadencePlusDynamicDrivingZoomInteraction() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 0.0, sweepDeg = 65.0, numPoints = 30)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "DynZoom Rd")))
        val sampled = E2eGeo.samplePolylineAtMeters(road, stepM = 10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[road.size / 2], road.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.5), dynamicDrivingZoom = true, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 8f)
            car.stepFrames(35)
            val intervalsMs = listOf(700, 1300, 900, 1100)
            val frames = ArrayList<ReconstructedFrame>()
            for ((idx, ms) in intervalsMs.withIndex()) {
                val pt = sampled[minOf(sampled.lastIndex, (idx + 1) * 2)]
                car.injectGps(pt.first.lat, pt.first.lng, pt.second, 12f + idx * 3f)
                frames += car.stepFrames(ms / 16)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.9, minMovingFrames = 140, label = "F5-T2-05")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 5.0, label = "F5-T2-05")
        } finally {
            car.close()
        }
    }
}
