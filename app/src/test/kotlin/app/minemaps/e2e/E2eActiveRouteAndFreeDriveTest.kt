package app.minemaps.e2e

import android.graphics.Rect
import app.minemaps.data.Camera
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class E2eActiveRouteAndFreeDriveTest {

    private lateinit var env: E2eTestEnv

    @Before
    fun setUp() {
        env = E2eTestEnv().apply { setUp() }
    }

    @After
    fun tearDown() {
        env.tearDown()
    }

    private fun startOsrmRoute(
        container: app.minemaps.AppContainer,
        network: E2eMockNetwork,
        points: List<LatLng>,
        waitTick: () -> Unit,
    ) {
        network.osrmResponseJson = OsrmRouteJsonBuilder.buildOsrmJson(points)
        val dest = points.last()
        container.navigation.startNavigation(dest.lat, dest.lng, "Route Dest")
        val deadline = System.currentTimeMillis() + 5_000L
        while (container.navigation.activePlan.value == null && System.currentTimeMillis() < deadline) {
            env.stepVirtualMs(16)
            waitTick()
            Thread.sleep(5)
        }
        assertNotNull(container.navigation.activePlan.value, "OSRM route failed to activate")
    }

    // ==================== F1: Active-Route Road-Following ====================

    @Test
    fun f1_t1_01_ninetyDegreeCurvedActiveRoute1HzTo60HzGlide_carAndPhone() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(9)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[curve.size / 2], curve.first(), curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = MvtRoadTileBuilder.buildTiles(listOf(E2eGeo.tileKeyAt(48.8566, 2.3522))).toMutableMap())

        // 1) Car verification
        val carContainer = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            startOsrmRoute(carContainer, network, curve) { }
            val carFrames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                carFrames += car.stepFrames(62)
            }
            E2eAssertions.assertFinitePose(carFrames, "F1-T1-01 Car")
            E2eAssertions.assertContinuousMotion(carFrames, maxSingleStepM = 0.65, minMovingFrames = 45 * (fixes.size - 1), label = "F1-T1-01 Car")
            E2eAssertions.assertMonotonicArcProgress(carFrames, curve, label = "F1-T1-01 Car")
            E2eAssertions.assertRoadAligned(carFrames, curve, maxCrossTrackM = 3.5, label = "F1-T1-01 Car")
        } finally {
            car.close()
        }

        // 2) Phone verification
        val phoneContainer = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(phoneContainer, network, curve) { }
            val phoneFrames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                phoneFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertFinitePose(phoneFrames, "F1-T1-01 Phone")
            E2eAssertions.assertContinuousMotion(phoneFrames, maxSingleStepM = 0.65, minMovingFrames = 45 * (fixes.size - 1), label = "F1-T1-01 Phone")
            E2eAssertions.assertMonotonicArcProgress(phoneFrames, curve, label = "F1-T1-01 Phone")
            E2eAssertions.assertRoadAligned(phoneFrames, curve, maxCrossTrackM = 3.5, label = "F1-T1-01 Phone")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f1_t1_02_sCurveChicaneActiveRouteTracking() {
        val sCurve = E2eGeo.buildSCurve(48.8560, 2.3500, radiusM = 55.0, startTangentDeg = 10.0, firstSweepDeg = -90.0, secondSweepDeg = 90.0, pointsPerArc = 16)
        val fixes = E2eGeo.samplePolylineAtMeters(sCurve, stepM = 10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(sCurve[0], sCurve[sCurve.size / 2], sCurve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(sCurve[0].lat, sCurve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 10f)
            car.stepFrames(35)
            startOsrmRoute(container, network, sCurve) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 10f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, sCurve, maxCrossTrackM = 3.5, label = "F1-T1-02")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.6, minMovingFrames = 40 * (fixes.size - 1), label = "F1-T1-02")
            E2eAssertions.assertMonotonicArcProgress(frames, sCurve, label = "F1-T1-02")
        } finally {
            car.close()
        }
    }

    @Test
    fun f1_t1_03_roundabout270DegreeLoopActiveRoute() {
        val center = LatLng(48.8570, 2.3522)
        val radiusM = 28.0
        val loop = (0..30).map { i ->
            val deg = 180.0 + (270.0 * i / 30.0)
            E2eGeo.destinationPoint(center.lat, center.lng, deg, radiusM)
        }
        val fixes = E2eGeo.samplePolylineAtMeters(loop, stepM = 14.0) // ~2s chord cuts inside central island if not road-following
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(center), offsetM = 80.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(center.lat, center.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 7f)
            car.stepFrames(35)
            startOsrmRoute(container, network, loop) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 7f)
                frames += car.stepFrames(120)
            }
            E2eAssertions.assertFinitePose(frames, "F1-T1-03")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.5, minMovingFrames = 60, label = "F1-T1-03")
            for ((i, f) in frames.withIndex()) {
                val r = E2eGeo.metersBetween(center.lat, center.lng, f.arrowLat, f.arrowLon)
                assertTrue(r in 22.0..34.0, "F1-T1-03 frame $i cut inside/outside roundabout r=${"%.2f".format(r)}m")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f1_t1_04_multiVertexDensePolylineAcrossZ14TileSeam() {
        // z14 boundary tx=8296 -> 8297 is at wx = 8297 / 16384.0
        val seamLon = Mercator.xToLon(8297.0 / 16384.0)
        val start = E2eGeo.offsetPoint(48.8615, seamLon, -70.0, -30.0)
        val arc = E2eGeo.buildCircularArc(start.lat, start.lng, radiusM = 90.0, startTangentDeg = 85.0, sweepDeg = -55.0, numPoints = 35)
        // Uneven vertex spacing: dense near seam, sparse away
        val uneven = arc.filterIndexed { idx, _ -> idx < 5 || idx > 28 || idx % 3 == 0 }
        val fixes = E2eGeo.samplePolylineAtMeters(uneven, stepM = 14.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(uneven[0], uneven[uneven.size / 2], uneven.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(uneven[0].lat, uneven[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 14f)
            car.stepFrames(35)
            startOsrmRoute(container, network, uneven) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 14f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.75, minMovingFrames = 35 * (fixes.size - 1), label = "F1-T1-04")
            E2eAssertions.assertMonotonicArcProgress(frames, uneven, label = "F1-T1-04")
            E2eAssertions.assertRoadAligned(frames, uneven, maxCrossTrackM = 4.0, label = "F1-T1-04")
        } finally {
            car.close()
        }
    }

    @Test
    fun f1_t1_05_noisyLateralGpsJitterOnCurvedActiveRoute() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 20.0, sweepDeg = 70.0, numPoints = 25)
        val baseFixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 11.0).take(8)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(baseFixes[0].first.lat, baseFixes[0].first.lng, baseFixes[0].second, 11f, accuracyM = 8f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until baseFixes.size) {
                val (pt, brg) = baseFixes[i]
                val side = if (i % 2 == 0) 6.0 else -6.0
                val jittered = E2eGeo.destinationPoint(pt.lat, pt.lng, brg + 90.0, side)
                phone.injectGps(jittered.lat, jittered.lng, brg, 11f, accuracyM = 8f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "F1-T1-05")
            E2eAssertions.assertMonotonicArcProgress(frames, curve, label = "F1-T1-05")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (baseFixes.size - 1), label = "F1-T1-05")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f1_t2_01_phoneAndCarCoherentArrowAndFollowCameraParity() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 75.0, startTangentDeg = 350.0, sweepDeg = 85.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 13.0).take(7)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()

        val phoneContainer = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        val phoneFrames = ArrayList<ReconstructedFrame>()
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 13f)
            phone.stepFrames(35)
            startOsrmRoute(phoneContainer, network, curve) { }
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                phoneFrames += phone.stepFrames(62)
            }
        } finally {
            phone.close()
        }

        val carContainer = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        val carFrames = ArrayList<ReconstructedFrame>()
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 13f)
            car.stepFrames(35)
            startOsrmRoute(carContainer, network, curve) { }
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                carFrames += car.stepFrames(62)
            }
        } finally {
            car.close()
        }

        E2eAssertions.assertContinuousMotion(phoneFrames, maxSingleStepM = 0.7, minMovingFrames = 45 * (fixes.size - 1), label = "F1-T2-01 Phone")
        E2eAssertions.assertContinuousMotion(carFrames, maxSingleStepM = 0.7, minMovingFrames = 45 * (fixes.size - 1), label = "F1-T2-01 Car")
        E2eAssertions.assertRoadAligned(phoneFrames, curve, maxCrossTrackM = 4.0, label = "F1-T2-01 Phone")
        E2eAssertions.assertRoadAligned(carFrames, curve, maxCrossTrackM = 4.0, label = "F1-T2-01 Car")

        // Arrow stays locked near follow focal anchor (coherence with follow camera)
        val phoneAnchorY = phoneFrames.drop(30).map { it.arrowScreenY }.average().toFloat()
        for (f in phoneFrames.drop(30)) {
            assertTrue(abs(f.arrowScreenX - 540f) < 35f, "Phone arrow drifted X=${f.arrowScreenX}")
            assertTrue(abs(f.arrowScreenY - phoneAnchorY) < 45f, "Phone arrow bounced Y=${f.arrowScreenY} vs $phoneAnchorY")
        }
        val carAnchorY = carFrames.drop(30).map { it.arrowScreenY }.average().toFloat()
        for (f in carFrames.drop(30)) {
            assertTrue(abs(f.arrowScreenX - 640f) < 35f, "Car arrow drifted X=${f.arrowScreenX}")
            assertTrue(abs(f.arrowScreenY - carAnchorY) < 45f, "Car arrow bounced Y=${f.arrowScreenY} vs $carAnchorY")
        }
    }

    @Test
    fun f1_t2_02_androidAutoLhdSplitScreenTiltedActiveRoute() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 70.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(6)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 85.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap,
            widthPx = 1280, heightPx = 720, dpi = 160,
            initialVisible = Rect(0, 0, 760, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F1-T2-02")
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "F1-T2-02")
            for ((i, f) in frames.withIndex()) {
                assertTrue(f.arrowScreenX in 16f..760f, "F1-T2-02 frame $i arrow X=${f.arrowScreenX} outside LHD pane [16..760]")
                assertTrue(f.arrowScreenY in 96f..680f, "F1-T2-02 frame $i arrow Y=${f.arrowScreenY} outside stable [96..680]")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun f1_t2_03_silentRerouteMidCurveActivePlanSwap() {
        val routeA = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val fixesA = E2eGeo.samplePolylineAtMeters(routeA, stepM = 12.0).take(5)
        val branchStart = fixesA[3].first
        val routeB = E2eGeo.buildCircularArc(branchStart.lat, branchStart.lng, radiusM = 75.0, startTangentDeg = 30.0, sweepDeg = -75.0, numPoints = 20)
        val fixesB = E2eGeo.samplePolylineAtMeters(routeB, stepM = 12.0).drop(1).take(4)

        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(routeA[0].lat, routeA[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(fixesA[0].first.lat, fixesA[0].first.lng, fixesA[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, routeA) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1..3) {
                phone.injectGps(fixesA[i].first.lat, fixesA[i].first.lng, fixesA[i].second, 12f)
                frames += phone.stepFrames(if (i == 3) 25 else 62)
            }
            val preSwap = frames.last()
            // Swap activePlan mid-glide
            startOsrmRoute(container, network, routeB) { }
            val swapFrames = phone.stepFrames(15)
            val jump = E2eGeo.metersBetween(preSwap.arrowLat, preSwap.arrowLon, swapFrames.first().arrowLat, swapFrames.first().arrowLon)
            assertTrue(jump <= 2.5, "F1-T2-03 route swap caused backward/teleport jump ${"%.2f".format(jump)}m")

            val framesB = ArrayList<ReconstructedFrame>()
            for ((pt, brg) in fixesB) {
                phone.injectGps(pt.lat, pt.lng, brg, 12f)
                framesB += phone.stepFrames(62)
            }
            E2eAssertions.assertFinitePose(frames + swapFrames + framesB, "F1-T2-03")
            E2eAssertions.assertRoadAligned(framesB.drop(15), routeB, maxCrossTrackM = 4.5, label = "F1-T2-03 B")
            E2eAssertions.assertContinuousMotion(frames + swapFrames + framesB, maxSingleStepM = 0.75, minMovingFrames = 200, label = "F1-T2-03")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f1_t2_04_hairpinUTurnActiveRouteArcContinuity() {
        val outbound = (0..6).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 10.0) }
        val hairpin = E2eGeo.buildCircularArc(outbound.last().lat, outbound.last().lng, radiusM = 12.0, startTangentDeg = 0.0, sweepDeg = 180.0, numPoints = 15)
        val inbound = (1..14).map { i -> E2eGeo.offsetPoint(hairpin.last().lat, hairpin.last().lng, 0.0, -i * 10.0) }
        val route = outbound + hairpin.drop(1) + inbound
        val fixes = E2eGeo.samplePolylineAtMeters(route, stepM = 9.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(outbound[3], hairpin[7]), offsetM = 90.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(route[0].lat, route[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 9f)
            car.stepFrames(35)
            startOsrmRoute(container, network, route) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until (fixes.size - 5)) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 9f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertMonotonicArcProgress(frames, route, allowBackwardEpsM = 1.5, label = "F1-T2-04")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 35 * (fixes.size - 6), label = "F1-T2-04")
        } finally {
            car.close()
        }
    }

    @Test
    fun f1_t2_05_realOsmFixturePlusOsrmStartNavigation() {
        val parisPbf = MvtRoadTileBuilder.loadRealParisTile14()
        val realFixes = MvtRoadTileBuilder.quaiBranlyRealFixes()
        val routePts = realFixes.map { it.first }
        val network = E2eMockNetwork(tiles = mutableMapOf(TileKey(14, 8296, 5636) to parisPbf))
        val container = env.createContainer(network, Camera(routePts[0].lat, routePts[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(realFixes[0].first.lat, realFixes[0].first.lng, realFixes[0].second, 22f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, routePts) { }
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until realFixes.size) {
                phone.injectGps(realFixes[i].first.lat, realFixes[i].first.lng, realFixes[i].second, 22f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 1.1, minMovingFrames = 45 * (realFixes.size - 1), label = "F1-T2-05")
            E2eAssertions.assertRoadAligned(frames, routePts, maxCrossTrackM = 4.0, label = "F1-T2-05")
        } finally {
            phone.close()
        }
    }

    // ==================== F2: Free-Driving Road-Following ====================

    @Test
    fun f2_t1_01_freeDrivingCurvedPrimaryRoadInMvtTile() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 45.0, startTangentDeg = 0.0, sweepDeg = 120.0, numPoints = 30)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 42.0).take(3) // 2.3s at 18 m/s -> ~4.7m chord sagitta
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Av Test")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[road.size / 2], road.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 18f)
            car.stepFrames(144) // 2.3 s at 18 m/s matches 42 m spacing
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 18f)
                val segFrames = car.stepFrames(144)
                E2eAssertions.assertMidpointFollowsCurveNotChord(segFrames, fixes[i - 1].first, fixes[i].first, road, "F2-T1-01 seg $i")
                frames += segFrames
            }
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F2-T1-01")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 120, label = "F2-T1-01")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t1_02_freeDrivingCurvedRoadCrossingZ14TileSeam() {
        val seamLon = Mercator.xToLon(8297.0 / 16384.0)
        val start = E2eGeo.offsetPoint(48.8610, seamLon, -55.0, -25.0)
        val road = E2eGeo.buildCircularArc(start.lat, start.lng, radiusM = 75.0, startTangentDeg = 85.0, sweepDeg = -70.0, numPoints = 25)
        val k1 = TileKey(14, 8296, 5636)
        val k2 = TileKey(14, 8297, 5636)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(k1, k2), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "secondary", "Seam Rd")))
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 11.0).take(8)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking {
                phone.engine.repository.get(k1)
                phone.engine.repository.get(k2)
            }
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 11f)
            phone.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 11f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F2-T1-02")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T1-02")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f2_t1_03_realOsmFixtureFreeDrivingCurve() {
        val parisPbf = MvtRoadTileBuilder.loadRealParisTile14()
        val road = MvtRoadTileBuilder.extractRealCurvedRoadFromParisTile(parisPbf)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 18.0).take(6)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(fixes[0].first, fixes[fixes.size / 2].first, fixes.last().first), offsetM = 95.0)
        val vtKey = TileKey(14, 8296, 5636)
        val network = E2eMockNetwork(tiles = mutableMapOf(vtKey to parisPbf))
        val container = env.createContainer(network, Camera(fixes[0].first.lat, fixes[0].first.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 15f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 15f)
                frames += car.stepFrames(75)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.85, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T1-03")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 5.0, label = "F2-T1-03")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t1_04_parallelRoadDisambiguationByHeading() {
        val roadA = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 55.0, numPoints = 20)
        val roadB = roadA.map { E2eGeo.offsetPoint(it.lat, it.lng, 22.0, 0.0) }.reversed()
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            roads = listOf(
                MvtRoadTileBuilder.RoadSpec(roadA, "primary", "Road A", oneway = true),
                MvtRoadTileBuilder.RoadSpec(roadB, "primary", "Road B", oneway = true),
            ),
        )
        val fixes = E2eGeo.samplePolylineAtMeters(roadA, stepM = 12.0).take(6)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(roadA[0], roadA[roadA.size / 2], roadA.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(roadA[0].lat, roadA[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, roadA, maxCrossTrackM = 4.0, label = "F2-T1-04")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T1-04")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t1_05_tJunction90DegreeTurnOntoIntersectingRoad() {
        val nsRoad = (0..10).map { i -> E2eGeo.offsetPoint(48.8560, 2.3522, 0.0, i * 10.0) }
        val ewRoad = E2eGeo.buildCircularArc(nsRoad.last().lat, nsRoad.last().lng, radiusM = 70.0, startTangentDeg = 90.0, sweepDeg = 35.0, numPoints = 15)
        val vtKey = E2eGeo.tileKeyAt(48.8560, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            roads = listOf(
                MvtRoadTileBuilder.RoadSpec(nsRoad, "tertiary", "North St"),
                MvtRoadTileBuilder.RoadSpec(ewRoad, "secondary", "East Ave"),
            ),
        )
        val combined = nsRoad.drop(4) + ewRoad.drop(1)
        val fixes = E2eGeo.samplePolylineAtMeters(combined, stepM = 11.0).take(8)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(fixes[0].first.lat, fixes[0].first.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 11f)
            phone.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 11f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T1-05")
            E2eAssertions.assertRoadAligned(frames.takeLast(62), ewRoad, maxCrossTrackM = 5.0, label = "F2-T1-05 post-turn")
        } finally {
            phone.close()
        }
    }

    @Test
    fun f2_t2_01_phoneAndCarTiltedFreeDrivingCoherence() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 85.0, startTangentDeg = 10.0, sweepDeg = 75.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 13.0).take(6)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Tilted Rd")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[road.size / 2], road.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())

        val phoneContainer = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 13f)
            phone.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                frames += phone.stepFrames(62)
            }
            assertTrue(frames.last().cameraPitchDeg >= 30f, "Phone did not enter tilted navMode")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T2-01 Phone")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F2-T2-01 Phone")
        } finally {
            phone.close()
        }

        val carContainer = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 13f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                frames += car.stepFrames(62)
            }
            assertTrue(frames.last().cameraPitchDeg >= 30f, "Car did not enter tilted navMode")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T2-01 Car")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F2-T2-01 Car")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t2_02_freeDrivingContinuesAfterTileRepositoryClearMemory() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 85.0, startTangentDeg = 0.0, sweepDeg = 85.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(6)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "MemTest Rd")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[road.size / 2], road.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.engine.repository.clearMemory()
            network.offline = true
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T2-02")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F2-T2-02")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t2_03_delayedAsyncTileArrivalMidDrive() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(7)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Async Rd")))
        val gate = CompletableDeferred<Unit>()
        val network = E2eMockNetwork(tiles = tiles.toMutableMap(), pbfGate = gate)
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            val earlyFrames = ArrayList<ReconstructedFrame>()
            for (i in 1..2) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                earlyFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(earlyFrames, maxSingleStepM = 0.7, minMovingFrames = 80, label = "F2-T2-03 early")

            // Release tile download mid-drive and wait for decode
            gate.complete(Unit)
            phone.awaitTilesIdle()

            val lateFrames = ArrayList<ReconstructedFrame>()
            for (i in 3 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                lateFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(lateFrames, maxSingleStepM = 0.75, minMovingFrames = 40 * (fixes.size - 3), label = "F2-T2-03 late")
            E2eAssertions.assertRoadAligned(lateFrames.drop(30), road, maxCrossTrackM = 4.5, label = "F2-T2-03 late road")
        } finally {
            gate.complete(Unit)
            phone.close()
        }
    }

    @Test
    fun f2_t2_04_ignoreNonDrivableRailAndFootwayFeaturesNearRoad() {
        val road = (0..12).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 10.0) }
        val rail = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 60.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 15)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            roads = listOf(
                MvtRoadTileBuilder.RoadSpec(rail, "rail", "Tram Line"),
                MvtRoadTileBuilder.RoadSpec(rail, "path", "Footpath"),
                MvtRoadTileBuilder.RoadSpec(road, "tertiary", "Main St"),
            ),
        )
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(6)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(road[0], road[road.size / 2], road.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.0, label = "F2-T2-04")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T2-04")
        } finally {
            car.close()
        }
    }

    @Test
    fun f2_t2_05_rhdSplitScreenFreeDrivingWithDynamicDrivingZoom() {
        val motorway = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 140.0, startTangentDeg = 0.0, sweepDeg = 55.0, numPoints = 30)
        val fixes = E2eGeo.samplePolylineAtMeters(motorway, stepM = 18.0).take(7)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(motorway, "motorway", "A1")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(motorway[0], motorway[motorway.size / 2], motorway.last()), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(motorway[0].lat, motorway[0].lng, 17.5), dynamicDrivingZoom = true, bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap,
            widthPx = 1280, heightPx = 720, dpi = 160,
            initialVisible = Rect(520, 0, 1280, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 5f)
            car.stepFrames(35)
            val startZoom = car.lastFrame()?.cameraZoom ?: 17.5
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                val spd = 8f + i * 3f // ramps up to 26 m/s
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, spd)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 1.0, minMovingFrames = 40 * (fixes.size - 1), label = "F2-T2-05")
            E2eAssertions.assertRoadAligned(frames, motorway, maxCrossTrackM = 5.0, label = "F2-T2-05")
            for ((i, f) in frames.withIndex()) {
                assertTrue(f.arrowScreenX in 520f..1264f, "F2-T2-05 frame $i X=${f.arrowScreenX} outside RHD [520..1264]")
            }
            val endZoom = frames.last().cameraZoom
            assertFalse(endZoom > startZoom - 0.1, "Expected dynamicDrivingZoom to zoom out from $startZoom at 26 m/s, got $endZoom")
        } finally {
            car.close()
        }
    }
}
