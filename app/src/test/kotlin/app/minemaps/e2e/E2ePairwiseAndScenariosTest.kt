package app.minemaps.e2e

import android.content.Intent
import android.graphics.Rect
import androidx.car.app.HandshakeInfo
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestCarContext
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import app.minemaps.car.InvalidateScheduler
import app.minemaps.car.MapScreen
import app.minemaps.car.NavScreen
import app.minemaps.data.Camera
import app.minemaps.data.SavedPlace
import app.minemaps.engine.data.NetState
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.routing.RoadAlert
import app.minemaps.engine.routing.RoadAlertKind
import app.minemaps.location.LocationState
import app.minemaps.location.LocationStatus
import app.minemaps.ui.InfoCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class E2ePairwiseAndScenariosTest {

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
        assertNotNull(container.navigation.activePlan.value)
    }

    // ==================== Tier 3: Cross-Feature Pairwise (P01 - P10) ====================

    @Test
    fun p01_activeCurvedRouteAcrossNorthOnAndroidAutoRhdSplitScreen() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 55.0, startTangentDeg = 335.0, sweepDeg = 55.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 11.0).take(5)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 80.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap, 1280, 720, 160,
            initialVisible = Rect(520, 0, 1280, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        val navCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        var navInvalidates = 0
        val navScreen = NavScreen(navCtx, car.controller, container.location.state, { true }, {}, {}, InvalidateScheduler { _, a -> navInvalidates++; a() })
        val navCtrl = ScreenController(navScreen).also { it.moveToState(Lifecycle.State.STARTED) }
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 335f, 11f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            navScreen.onGetTemplate()
            val navStart = navInvalidates

            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 11f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "P01")
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 335f, fixes.last().second,
                maxStepDeg = 6f, forbiddenInterval = 60f..300f, minChangingFrames = 15, label = "P01",
            )
            for (f in frames.drop(5)) {
                assertTrue(f.arrowScreenX in 870f..915f, "P01 RHD X=${f.arrowScreenX} outside [870..915]")
            }
            assertEquals(0, navInvalidates - navStart, "P01 NavScreen burst during 60Hz drive")
        } finally {
            navCtrl.moveToState(Lifecycle.State.DESTROYED)
            car.close()
        }
    }

    @Test
    fun p02_freeDriveCurveToUnmappedParkingLotToManualPanAndRecenter() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 75.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Loop Rd")))
        val roadFixes = E2eGeo.samplePolylineAtMeters(road, stepM = 10.0).take(4)
        val lotFixes = (1..3).map { i -> E2eGeo.offsetPoint(roadFixes.last().first.lat, roadFixes.last().first.lng, i * 16.0, 0.0) to 90f }

        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.awaitTilesIdle()
            phone.injectGps(roadFixes[0].first.lat, roadFixes[0].first.lng, roadFixes[0].second, 10f)
            phone.stepFrames(35)
            val roadFrames = ArrayList<ReconstructedFrame>()
            for (i in 1 until roadFixes.size) {
                phone.injectGps(roadFixes[i].first.lat, roadFixes[i].first.lng, roadFixes[i].second, 10f)
                roadFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(roadFrames, road, maxCrossTrackM = 4.5, label = "P02 road")

            // Enter unmapped parking lot
            phone.injectGps(lotFixes[0].first.lat, lotFixes[0].first.lng, lotFixes[0].second, 8f)
            val lotEnter = phone.stepFrames(62)
            E2eAssertions.assertContinuousMotion(lotEnter, maxSingleStepM = 0.9, minMovingFrames = 30, label = "P02 lot")

            // Manual drag pan -> camera stays fixed while arrow glides slowly
            phone.dispatchDrag(540f, 960f, 220f, 0f)
            assertFalse(phone.vm.following.value)
            env.stepVirtualMs(2000L) // Let fling settle before snapshotting camera
            val pannedCam = phone.mapView.camera()
            phone.injectGps(lotFixes[1].first.lat, lotFixes[1].first.lng, lotFixes[1].second, 8f)
            val pannedFrames = phone.stepFrames(62)
            assertEquals(pannedCam.lat, phone.mapView.camera().lat, 1e-5)
            E2eAssertions.assertContinuousMotion(pannedFrames, maxSingleStepM = 0.8, minMovingFrames = 30, label = "P02 panned")

            // Recenter -> camera glides smoothly back to arrow
            phone.vm.startFollowing(17.0)
            phone.injectGps(lotFixes[2].first.lat, lotFixes[2].first.lng, lotFixes[2].second, 8f)
            val recenterFrames = phone.stepFrames(62)
            assertTrue(phone.vm.following.value)
            val endFrame = recenterFrames.last()
            val expectedCamPt = Viewport.forwardLookCenter(
                Mercator.lonToX(endFrame.arrowLon),
                Mercator.latToY(endFrame.arrowLat),
                endFrame.cameraZoom,
                phone.mapView.height,
                phone.mapView.renderer.pixelRatio,
                endFrame.cameraBearingDeg,
                0.18 * (endFrame.cameraPitchDeg / 38f).coerceIn(0f, 1f),
            )
            val endCamDist = E2eGeo.metersBetween(
                Mercator.yToLat(expectedCamPt.y),
                Mercator.xToLon(expectedCamPt.x),
                endFrame.cameraLat,
                endFrame.cameraLon,
            )
            assertTrue(endCamDist <= 3.0, "P02 recenter did not return camera to forwardLookCenter ($endCamDist m)")
            assertEquals(phone.mapView.width / 2f, endFrame.arrowScreenX, 3f, "P02 recenter arrow X not centered")
            assertEquals(phone.mapView.height * 0.68f, endFrame.arrowScreenY, 3f, "P02 recenter arrow Y not at driving anchor")
        } finally {
            phone.close()
        }
    }

    @Test
    fun p03_irregularPollsPlusDynamicDrivingZoomPlus60HzLabelStability() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 160.0, startTangentDeg = 0.0, sweepDeg = 50.0, numPoints = 30)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val places = (0 until 12).map { i ->
            val p = E2eGeo.offsetPoint(road[i * 2].lat, road[i * 2].lng, 45.0 * if (i % 2 == 0) 1 else -1, 0.0)
            MvtRoadTileBuilder.PlaceSpec("City_$i", p.lat, p.lng, "town", rank = i + 1)
        }
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "motorway", "M1")), places = places)
        val sampled = E2eGeo.samplePolylineAtMeters(road, stepM = 10.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.6), dynamicDrivingZoom = true)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.awaitTilesIdle()
            phone.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 8f)

            val schedule = listOf(
                Triple(1, 500, 12f),
                Triple(4, 3000, 18f),
                Triple(5, 800, 24f),
                Triple(7, 500, 28f),
            )
            val frames = ArrayList<ReconstructedFrame>()
            for ((idx, ms, spd) in schedule) {
                frames += phone.stepFrames(maxOf(32, ms / 16))
                val pt = sampled[minOf(sampled.lastIndex, idx)]
                phone.injectGps(pt.first.lat, pt.first.lng, pt.second, spd)
            }
            frames += phone.stepFrames(62)
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 1.1, minMovingFrames = 110, label = "P03")
            for (f in frames) {
                val arrow = f.capture.arrow ?: continue
                val half = arrow.sizePx / 2f
                for (l in f.capture.labels) {
                    val hits = l.right > arrow.screenX - half && l.left < arrow.screenX + half &&
                        l.bottom > arrow.screenY - half && l.top < arrow.screenY + half
                    assertFalse(hits, "P03 label occluded arrow at (${arrow.screenX}, ${arrow.screenY})")
                }
            }
        } finally {
            phone.close()
        }
    }

    @Test
    fun p04_stationaryJitterPlusCompassSpinAcrossNorthPlusLifecyclePauseResume() {
        val anchor = LatLng(48.8566, 2.3522)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            env.injectCompassHeading(340f)
            phone.injectGps(anchor.lat, anchor.lng, 120f, 0f)
            phone.stepFrames(30)

            env.injectCompassHeading(20f, settleEvents = 8)
            val spinFrames = phone.stepFrames(45)
            E2eAssertions.assertShortestAngleProgression(
                spinFrames.map { it.arrowWorldHeadingDeg }, 340f, 20f,
                maxStepDeg = 8f, forbiddenInterval = 40f..320f, minChangingFrames = 4, label = "P04 spin",
            )
            for (f in spinFrames) {
                assertTrue(E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon) <= 0.5)
            }

            // Pause & stop while rotating compass to 180
            phone.controller.pause().stop()
            env.injectCompassHeading(180f, settleEvents = 4)
            assertEquals(0, phone.countDirtyOnlyFrames(1000L), "P04 ON_STOP must emit 0 draws")

            phone.controller.start().resume()
            env.injectCompassHeading(180f, settleEvents = 6)
            val resumeFrames = phone.stepFrames(50)
            assertTrue(abs(E2eGeo.shortestAngleDelta(180.0, resumeFrames.last().arrowWorldHeadingDeg.toDouble())) <= 15.0)
            assertTrue(E2eGeo.metersBetween(anchor.lat, anchor.lng, resumeFrames.last().arrowLat, resumeFrames.last().arrowLon) <= 0.5)
        } finally {
            phone.close()
        }
    }

    @Test
    fun p05_activeRouteOffRouteDetourLatePollAndRerouteSwap() {
        val routeA = (0..10).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 25.0) }
        val offPt = E2eGeo.offsetPoint(routeA[2].lat, routeA[2].lng, 105.0, 0.0)
        val routeB = (0..8).map { i -> E2eGeo.offsetPoint(offPt.lat, offPt.lng, i * 20.0, 0.0) }
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(routeA[0].lat, routeA[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.injectGps(routeA[0].lat, routeA[0].lng, 0f, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, routeA)
            val planA = container.navigation.activePlan.value
            network.osrmResponseJson = OsrmRouteJsonBuilder.buildOsrmJson(routeB)

            phone.injectGps(routeA[1].lat, routeA[1].lng, 0f, 12f)
            phone.stepFrames(95) // ~1.52 s so 108 m off-route move stays below 100 m/s teleport guard
            // Turn off route (> 85m East)
            phone.injectGps(offPt.lat, offPt.lng, 90f, 12f)
            val offFrames = phone.stepFrames(155) // 2.5 s late poll gap
            val deadline = System.currentTimeMillis() + 3_000L
            while (container.navigation.activePlan.value === planA && System.currentTimeMillis() < deadline) {
                env.stepVirtualMs(16)
                Thread.sleep(5)
            }
            assertTrue(container.navigation.activePlan.value !== planA, "P05 did not swap to reroute plan")
            phone.injectGps(routeB[1].lat, routeB[1].lng, 90f, 12f)
            val rerouteFrames = phone.stepFrames(62)
            E2eAssertions.assertContinuousMotion(offFrames + rerouteFrames, maxSingleStepM = 1.6, minMovingFrames = 80, label = "P05")
            E2eAssertions.assertRoadAligned(rerouteFrames.drop(20), routeB, maxCrossTrackM = 4.5, label = "P05 routeB")
        } finally {
            phone.close()
        }
    }

    @Test
    fun p06_freeDriveFull360RoundaboutInZ14TileWithDenseCarLabels() {
        val center = LatLng(48.8566, 2.3522)
        val radiusM = 35.0
        val roundabout = (0..36).map { i -> E2eGeo.destinationPoint(center.lat, center.lng, i * 10.0, radiusM) }
        val vtKey = E2eGeo.tileKeyAt(center.lat, center.lng)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            roads = listOf(MvtRoadTileBuilder.RoadSpec(roundabout, "primary", "Place Roundabout")),
            places = listOf(
                MvtRoadTileBuilder.PlaceSpec("Center", center.lat, center.lng, "city", rank = 1),
                MvtRoadTileBuilder.PlaceSpec("North", E2eGeo.offsetPoint(center.lat, center.lng, 0.0, 70.0).lat, center.lng, "town", rank = 2),
                MvtRoadTileBuilder.PlaceSpec("East", center.lat, E2eGeo.offsetPoint(center.lat, center.lng, 70.0, 0.0).lng, "town", rank = 3),
            ),
        )
        val fixes = E2eGeo.samplePolylineAtMeters(roundabout, stepM = 10.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(center), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(center.lat, center.lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 10f)
            car.stepFrames(35)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 10f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 35 * (fixes.size - 1), label = "P06")
            for ((i, f) in frames.withIndex()) {
                val r = E2eGeo.metersBetween(center.lat, center.lng, f.arrowLat, f.arrowLon)
                assertTrue(r in 29.0..41.0, "P06 frame $i deviated from roundabout radius: r=${"%.2f".format(r)}m")
                val arrow = f.capture.arrow!!
                val half = arrow.sizePx / 2f
                for (l in f.capture.labels) {
                    val hits = l.right > arrow.screenX - half && l.left < arrow.screenX + half &&
                        l.bottom > arrow.screenY - half && l.top < arrow.screenY + half
                    assertFalse(hits, "P06 frame $i label occluded arrow")
                }
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun p07_tunnelExitTeleportOnDualPhoneAndCarSharingAppContainer() {
        val pre1 = LatLng(48.8500, 2.3522)
        val pre2 = E2eGeo.offsetPoint(pre1.lat, pre1.lng, 0.0, 12.0)
        val exit = LatLng(48.8635, 2.3522) // ~1.5 km jump
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pre2, exit), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(pre1.lat, pre1.lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val phone = PhoneE2eSession.launch(env, container)
        val car = CarE2eSession(env, container, bmMap)
        val navCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        var navInvalidates = 0
        val navScreen = NavScreen(navCtx, car.controller, container.location.state, { true }, {}, {}, InvalidateScheduler { _, a -> navInvalidates++; a() })
        val navCtrl = ScreenController(navScreen).also { it.moveToState(Lifecycle.State.STARTED) }
        try {
            phone.injectGps(pre1.lat, pre1.lng, 0f, 12f)
            phone.stepFrames(35)
            car.stepFrames(35)
            navScreen.onGetTemplate()
            val navBefore = navInvalidates

            phone.injectGps(pre2.lat, pre2.lng, 0f, 12f)
            phone.stepFrames(62)
            car.stepFrames(5)

            // 1.5 km tunnel exit teleport
            val carDrawsBeforeSnap = car.surface.frames.size
            phone.injectGps(exit.lat, exit.lng, 0f, 12f)
            // Both surfaces draw on the same looper; advancing the phone also draws the car's snap frame.
            val pSnap = phone.stepFrames(2)
            assertTrue(car.surface.frames.size > carDrawsBeforeSnap, "P07 Car emitted no snap frame")
            val cSnap = assertNotNull(car.lastFrame(), "P07 Car snap frame could not be reconstructed")
            assertTrue(E2eGeo.metersBetween(exit.lat, exit.lng, pSnap[1].arrowLat, pSnap[1].arrowLon) <= 3.0, "P07 Phone failed <=2 frame snap")
            assertTrue(E2eGeo.metersBetween(exit.lat, exit.lng, cSnap.arrowLat, cSnap.arrowLon) <= 3.0, "P07 Car failed <=2 frame snap")
            assertEquals(0, navInvalidates - navBefore, "P07 NavScreen emitted bursts on tunnel exit")
        } finally {
            navCtrl.moveToState(Lifecycle.State.DESTROYED)
            car.close()
            phone.close()
        }
    }

    @Test
    fun p08_activeRouteLhdSplitScreenSpeedCameraEnteringAndExitingPane() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(5)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val obsPlace = E2eGeo.offsetPoint(fixes[0].first.lat, fixes[0].first.lng, 350.0, 50.0)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), places = listOf(MvtRoadTileBuilder.PlaceSpec("ObscuredCity", obsPlace.lat, obsPlace.lng, "city", 1)))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 80.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap, 1280, 720, 160,
            initialVisible = Rect(0, 0, 760, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 0f, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)

            // Speed camera in obscured pane [> 760 px]
            val obsCam = E2eGeo.offsetPoint(fixes[0].first.lat, fixes[0].first.lng, 380.0, 20.0)
            container.roadAlerts.value = listOf(RoadAlert("cam1", obsCam.lat, obsCam.lng, RoadAlertKind.SPEED_CAMERA, "Camera"))
            car.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val obsFrames = car.stepFrames(62)
            assertTrue(obsFrames.all { it.capture.alertCount == 0 }, "P08 obscured speed camera rendered inside obscured pane")
            for (f in obsFrames) {
                for (l in f.capture.labels) {
                    assertTrue(l.left <= 761f, "P08 label spilled into obscured pane")
                }
            }

            // Speed camera in visible LHD pane
            val visCam = E2eGeo.offsetPoint(fixes[2].first.lat, fixes[2].first.lng, 40.0, 60.0)
            container.roadAlerts.value = listOf(RoadAlert("cam1", visCam.lat, visCam.lng, RoadAlertKind.SPEED_CAMERA, "Camera"))
            car.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f)
            val visFrames = car.stepFrames(62)
            assertTrue(visFrames.any { it.capture.alertCount > 0 }, "P08 visible speed camera did not render")
            E2eAssertions.assertContinuousMotion(obsFrames + visFrames, maxSingleStepM = 0.65, minMovingFrames = 80, label = "P08")
        } finally {
            car.close()
        }
    }

    @Test
    fun p09_offRoadJitterManualScrollFlingScaleSessionStoppedAndRecenter() {
        val anchor = LatLng(48.8566, 2.3522)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(anchor), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap, 1280, 720, 160,
            initialVisible = Rect(0, 0, 760, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        try {
            car.injectGps(anchor.lat, anchor.lng, 0f, 0f)
            car.stepFrames(35)
            car.controller.onScroll(80f, -40f)
            car.controller.onFling(400f, 0f)
            car.stepFrames(50)
            val camBeforeJitter = car.lastFrame()!!
            assertFalse(car.controller.following.value)

            car.injectGps(anchor.lat + 0.000015, anchor.lng - 0.000015, 190f, 0.2f)
            car.stepFrames(30)
            val camAfterJitter = car.lastFrame()!!
            assertEquals(camBeforeJitter.cameraLat, camAfterJitter.cameraLat, 1e-5, "P09 jitter pulled manually panned camera")

            car.controller.onScale(388f, 388f, 1.3f)
            car.stepFrames(5)
            car.controller.onSessionStopped()
            assertEquals(0, car.rawDrawCountDuring(500L))
            car.controller.onSessionStarted()
            car.controller.recenter()
            assertTrue(car.controller.following.value)
            val recentered = car.stepFrames(35).last()
            assertTrue(recentered.arrowScreenX in 368f..408f)
        } finally {
            car.close()
        }
    }

    @Test
    fun p10_highway110Kmh4sBlackoutAndCurvedOffRamp220mVs450mJump() {
        val ramp = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 280.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 60)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(ramp, "motorway", "A1")))
        val sampled = E2eGeo.samplePolylineAtMeters(ramp, stepM = 30.5) // 30.5 m/s = 110 km/h
        val pt220 = E2eGeo.samplePolylineAtMeters(ramp, stepM = 220.0)[1]
        val pt450 = E2eGeo.offsetPoint(pt220.first.lat, pt220.first.lng, 450.0, 0.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(ramp[0], ramp[ramp.size / 2], ramp.last(), pt220.first, pt450), offsetM = 120.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(ramp[0].lat, ramp[0].lng, 16.5), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 30.5f)
            car.stepFrames(35)
            car.injectGps(sampled[1].first.lat, sampled[1].first.lng, sampled[1].second, 30.5f)
            car.stepFrames(62)
            // 4 s GPS blackout -> zero overshoot past sampled[1]
            val (s1, _) = E2eGeo.projectOntoPolyline(sampled[1].first.lat, sampled[1].first.lng, ramp)
            val blackoutFrames = car.stepFrames(250)
            for (f in blackoutFrames) {
                val (s, _) = E2eGeo.projectOntoPolyline(f.arrowLat, f.arrowLon, ramp)
                assertTrue(s <= s1 + 0.5, "P10 overshot during 4s blackout: $s > $s1")
            }

            // Case A: 220 m away along curve (< 300 m, ~55 m/s < 100 m/s) -> glides smoothly along ramp
            car.injectGps(pt220.first.lat, pt220.first.lng, pt220.second, 30.5f)
            val catchUp = car.stepFrames(62)
            E2eAssertions.assertContinuousMotion(catchUp, maxSingleStepM = 5.0, minMovingFrames = 20, label = "P10 Case A 220m")
            E2eAssertions.assertRoadAligned(catchUp, ramp, maxCrossTrackM = 5.5, label = "P10 Case A 220m")

            // Case B: 450 m away (> 300 m teleport threshold) -> immediate snap
            car.injectGps(pt450.lat, pt450.lng, 90f, 30.5f)
            val snap = car.stepFrames(3)
            assertTrue(snap.isNotEmpty(), "P10 Case B 450m emitted no snap frame")
            assertTrue(E2eGeo.metersBetween(pt450.lat, pt450.lng, snap.last().arrowLat, snap.last().arrowLon) <= 3.5, "P10 Case B 450m failed immediate snap")
        } finally {
            car.close()
        }
    }

    // ==================== Tier 4: Real-World Scenarios (RW-01 - RW-06) ====================

    @Test
    fun rw01_phoneCityCommuteLoopRoundaboutTunnelBackgroundAndArrival() {
        val straight = (0..4).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 14.0) }
        val roundabout = E2eGeo.buildCircularArc(straight.last().lat, straight.last().lng, radiusM = 30.0, startTangentDeg = 0.0, sweepDeg = 270.0, numPoints = 24)
        val exitLeg = (1..5).map { i -> E2eGeo.offsetPoint(roundabout.last().lat, roundabout.last().lng, -i * 15.0, 0.0) }
        val route = straight + roundabout.drop(1) + exitLeg
        val tunnelExit = E2eGeo.offsetPoint(exitLeg.last().lat, exitLeg.last().lng, -450.0, 0.0)
        val finalStop = E2eGeo.offsetPoint(tunnelExit.lat, tunnelExit.lng, -15.0, 0.0)
        val fullRoute = route + listOf(tunnelExit, finalStop)

        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(route[0].lat, route[0].lng, 17.0))
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            val fixes = E2eGeo.samplePolylineAtMeters(route, stepM = 11.0)
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 14f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, fullRoute)

            // 1) Drive straight + roundabout
            val driveFrames = ArrayList<ReconstructedFrame>()
            for (i in 1 until minOf(fixes.size, 8)) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, if (i in 3..5) 7f else 14f)
                driveFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(driveFrames, maxSingleStepM = 0.85, minMovingFrames = 240, label = "RW-01 drive")
            E2eAssertions.assertRoadAligned(driveFrames, route, maxCrossTrackM = 4.5, label = "RW-01 drive")

            // 2) Tunnel blackout + 450 m teleport exit
            phone.stepFrames(180)
            phone.injectGps(tunnelExit.lat, tunnelExit.lng, 270f, 15f)
            val snap = phone.stepFrames(3)
            assertTrue(E2eGeo.metersBetween(tunnelExit.lat, tunnelExit.lng, snap[1].arrowLat, snap[1].arrowLon) <= 3.0)

            // 3) Manual pan + recenter
            phone.dispatchDrag(540f, 960f, 180f, 0f)
            assertFalse(phone.vm.following.value)
            phone.vm.startFollowing(17.0)
            phone.stepFrames(30)
            assertTrue(phone.vm.following.value)

            // 4) Background switch ON_PAUSE/ON_STOP -> ON_START/ON_RESUME
            phone.controller.pause().stop()
            assertEquals(0, phone.countDirtyOnlyFrames(1000L))
            phone.controller.start().resume()

            // 5) Arrival within 30 m stops route & idles
            phone.injectGps(finalStop.lat, finalStop.lng, 270f, 0f)
            phone.stepFrames(95)
            assertNull(container.navigation.activePlan.value, "RW-01 did not mark arrived & clear activePlan")
            assertEquals(0, phone.countDirtyOnlyFrames(800L), "RW-01 did not idle after arrival")
        } finally {
            phone.close()
        }
    }

    @Test
    fun rw02_androidAutoSplitScreenCommuteWithNavAndMapScreenAndDisconnect() {
        val sCurve = E2eGeo.buildSCurve(48.8566, 2.3522, radiusM = 75.0, startTangentDeg = 340.0, firstSweepDeg = 45.0, secondSweepDeg = -50.0, pointsPerArc = 12)
        val fixes = E2eGeo.samplePolylineAtMeters(sCurve, stepM = 12.0).take(7)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(sCurve[0], sCurve[sCurve.size / 2], sCurve.last()), offsetM = 80.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(sCurve[0].lat, sCurve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap, 1280, 720, 160, initialVisible = Rect(0, 0, 1280, 720), initialStable = Rect(16, 96, 1264, 680))

        val navCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        var navInvalidates = 0
        val navScreen = NavScreen(navCtx, car.controller, container.location.state, { true }, {}, {}, InvalidateScheduler { _, a -> navInvalidates++; a() })
        val navCtrl = ScreenController(navScreen).also { it.moveToState(Lifecycle.State.STARTED) }

        val mapCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        val placesFlow = MutableStateFlow((1..10).map { SavedPlace("p$it", "Place $it", sCurve.last().lat + it * 0.001, sCurve.last().lng, it.toLong()) })
        val pendingMap = ArrayList<() -> Unit>()
        var mapInvalidates = 0
        val mapScreen = MapScreen(mapCtx, car.controller, placesFlow, container.location.state, { true }, {}, { 6 }, InvalidateScheduler { _, a -> mapInvalidates++; pendingMap.add(a) })
        val mapCtrl = ScreenController(mapScreen).also { it.moveToState(Lifecycle.State.STARTED) }

        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            car.stepFrames(35)
            navScreen.onGetTemplate()
            val navBase = navInvalidates

            // 1) Switch to LHD split screen + speed camera inside visible pane
            car.setAreas(Rect(0, 0, 760, 720), Rect(16, 96, 1264, 680))
            val camPt = E2eGeo.offsetPoint(fixes[2].first.lat, fixes[2].first.lng, 20.0, 40.0)
            container.roadAlerts.value = listOf(RoadAlert("c1", camPt.lat, camPt.lng, RoadAlertKind.SPEED_CAMERA, "Camera"))
            val lhdFrames = ArrayList<ReconstructedFrame>()
            for (i in 1..3) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                lhdFrames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(lhdFrames, maxSingleStepM = 0.7, minMovingFrames = 120, label = "RW-02 LHD")
            assertTrue(lhdFrames.drop(10).all { it.arrowScreenX in 368f..408f })
            assertEquals(0, navInvalidates - navBase)

            // 2) Switch to RHD split screen + red light idle (clear camera flash)
            container.roadAlerts.value = emptyList()
            car.setAreas(Rect(520, 0, 1280, 720), Rect(16, 96, 1264, 680))
            car.injectGps(fixes[4].first.lat, fixes[4].first.lng, fixes[4].second, 12f)
            val rhdFrames = car.stepFrames(62)
            assertTrue(rhdFrames.drop(5).all { it.arrowScreenX in 872f..912f })

            // Red light stop with 2 m jitter -> idles cleanly
            car.injectGps(fixes[4].first.lat + 0.00001, fixes[4].first.lng, 0f, 0f)
            car.stepFrames(60)
            assertEquals(0, car.rawDrawCountDuring(800L), "RW-02 did not idle at red light")

            // 3) MapScreen flyTo coalescing check
            mapScreen.onGetTemplate()
            val mapBefore = mapInvalidates
            car.controller.flyTo(sCurve.last().lat, sCurve.last().lng)
            car.stepFrames(20)
            assertTrue(mapInvalidates - mapBefore <= 2)

            // 4) Head unit disconnect
            car.controller.onSessionStopped()
            car.controller.onSurfaceDestroyed(car.surfaceContainer)
            car.controller.release()
            assertEquals(0, car.rawDrawCountDuring(300L))
        } finally {
            navCtrl.moveToState(Lifecycle.State.DESTROYED)
            mapCtrl.moveToState(Lifecycle.State.DESTROYED)
            car.close()
        }
    }

    @Test
    fun rw03_phoneFreeDrivingCountrysideTrailheadCompassAndHighway() {
        val ruralCurve = E2eGeo.buildSCurve(48.8566, 2.3522, radiusM = 50.0, startTangentDeg = 0.0, firstSweepDeg = 60.0, secondSweepDeg = -60.0, pointsPerArc = 14)
        val trailLot = (1..3).map { i -> E2eGeo.offsetPoint(ruralCurve.last().lat, ruralCurve.last().lng, i * 18.0, 0.0) }
        val highway = (0..8).map { i -> E2eGeo.offsetPoint(trailLot.last().lat, trailLot.last().lng, 0.0, i * 25.0) }
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            roads = listOf(
                MvtRoadTileBuilder.RoadSpec(ruralCurve, "secondary", "Country Ln"),
                MvtRoadTileBuilder.RoadSpec(highway, "motorway", "Hwy 1"),
            ),
        )
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(ruralCurve[0].lat, ruralCurve[0].lng, 17.0), dynamicDrivingZoom = true)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.awaitTilesIdle()
            val ruralFixes = E2eGeo.samplePolylineAtMeters(ruralCurve, stepM = 16.0).take(6)
            phone.injectGps(ruralFixes[0].first.lat, ruralFixes[0].first.lng, ruralFixes[0].second, 16f)
            phone.stepFrames(35)
            val ruralFrames = ArrayList<ReconstructedFrame>()
            for (i in 1 until ruralFixes.size) {
                phone.injectGps(ruralFixes[i].first.lat, ruralFixes[i].first.lng, ruralFixes[i].second, 16f)
                ruralFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertRoadAligned(ruralFrames, ruralCurve, maxCrossTrackM = 5.0, label = "RW-03 rural")
            E2eAssertions.assertContinuousMotion(ruralFrames, maxSingleStepM = 0.9, minMovingFrames = 180, label = "RW-03 rural")

            // Off-road gravel lot -> direct fallback
            for (pt in trailLot) {
                phone.injectGps(pt.lat, pt.lng, 90f, 8f)
                val lotFrames = phone.stepFrames(62)
                E2eAssertions.assertFinitePose(lotFrames, "RW-03 lot")
            }

            // Parked compass spin across North
            env.injectCompassHeading(350f)
            phone.injectGps(trailLot.last().lat, trailLot.last().lng, null, 0f)
            phone.stepFrames(35)
            env.injectCompassHeading(10f, settleEvents = 8)
            val spinFrames = phone.stepFrames(45)
            E2eAssertions.assertShortestAngleProgression(spinFrames.map { it.arrowWorldHeadingDeg }, 350f, 10f, forbiddenInterval = 30f..330f, minChangingFrames = 4, label = "RW-03 compass")

            // Rejoin highway & ramp 10 -> 28 m/s
            val hwyFrames = ArrayList<ReconstructedFrame>()
            for (i in 1..4) {
                phone.injectGps(highway[i].lat, highway[i].lng, 0f, 10f + i * 4.5f)
                hwyFrames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(hwyFrames, maxSingleStepM = 1.5, minMovingFrames = 140, label = "RW-03 hwy")
        } finally {
            phone.close()
        }
    }

    @Test
    fun rw04_dualSurfaceSynchronizedPhoneAndAndroidAutoDrive() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 85.0, startTangentDeg = 0.0, sweepDeg = 70.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(5)
        val tunnelDest = E2eGeo.offsetPoint(fixes.last().first.lat, fixes.last().first.lng, 600.0, 0.0)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], tunnelDest), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val phone = PhoneE2eSession.launch(env, container)
        val car = CarE2eSession(env, container, bmMap, 1280, 720, 160, initialVisible = Rect(0, 0, 760, 720), initialStable = Rect(16, 96, 1264, 680))
        try {
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            car.stepFrames(15)
            startOsrmRoute(container, network, curve)

            phone.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val pf1 = phone.stepFrames(62)
            val cf1 = car.stepFrames(0) // Car frames were pumped by phone.stepFrames on the same MainLooper!
            assertTrue(car.surface.frames.size >= 40, "RW-04 Car did not render frames alongside Phone")
            E2eAssertions.assertContinuousMotion(pf1, maxSingleStepM = 0.65, minMovingFrames = 40, label = "RW-04 Phone")

            // User pans Phone away while Car remains following
            phone.dispatchDrag(540f, 960f, 200f, 0f)
            assertFalse(phone.vm.following.value)
            assertTrue(car.controller.following.value)
            env.stepVirtualMs(2000L) // Let fling settle before snapshotting panned Phone camera
            val pannedPhoneCam = phone.mapView.camera()

            phone.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f)
            val beforeCarCount = car.surface.frames.size
            val pf2 = phone.stepFrames(62)
            val afterCarCount = car.surface.frames.size
            assertEquals(pannedPhoneCam.lat, phone.mapView.camera().lat, 1e-5)
            E2eAssertions.assertContinuousMotion(pf2, maxSingleStepM = 0.65, minMovingFrames = 40, label = "RW-04 Phone non-follow")
            assertTrue(afterCarCount - beforeCarCount >= 40, "RW-04 Car stopped following when Phone panned")

            // Toggle settings + 600 m tunnel teleport
            phone.vm.setShowStreetNames(false)
            phone.vm.setShowRoadAlerts(false)
            phone.vm.startFollowing(17.0)
            phone.injectGps(tunnelDest.lat, tunnelDest.lng, 90f, 12f)
            val snapPhone = phone.stepFrames(4)
            assertTrue(E2eGeo.metersBetween(tunnelDest.lat, tunnelDest.lng, snapPhone[1].arrowLat, snapPhone[1].arrowLon) <= 3.0)
            val carLast = car.lastFrame()!!
            assertTrue(E2eGeo.metersBetween(tunnelDest.lat, tunnelDest.lng, carLast.arrowLat, carLast.arrowLon) <= 3.0)
        } finally {
            car.close()
            phone.close()
        }
    }

    @Test
    fun rw05_offlineCachedDriveWithIrregularGpsAndMidDriveGeoIntent() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 25)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Offline Rd")))
        val sampled = E2eGeo.samplePolylineAtMeters(road, stepM = 10.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            // Seed disk cache then go completely offline
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.engine.repository.clearMemory()
            network.offline = true

            phone.injectGps(sampled[0].first.lat, sampled[0].first.lng, sampled[0].second, 12f)
            phone.stepFrames(35)
            val intervals = listOf(1 to 500, 3 to 2000, 4 to 1000)
            val frames = ArrayList<ReconstructedFrame>()
            for ((idx, ms) in intervals) {
                val pt = sampled[idx]
                phone.injectGps(pt.first.lat, pt.first.lng, pt.second, 12f)
                frames += phone.stepFrames(maxOf(32, ms / 16))
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.9, minMovingFrames = 120, label = "RW-05 offline")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "RW-05 offline")

            // Deliver geo: intent mid-drive
            phone.vm.onQueryChange("coffee")
            assertTrue(phone.vm.resultsVisible.value)
            val intent = Intent(Intent.ACTION_VIEW, "geo:48.8620,2.3450?q=48.8620,2.3450(Cafe)".toUri())
            phone.controller.newIntent(intent)
            phone.stepFrames(60)

            assertFalse(phone.vm.following.value)
            assertFalse(phone.vm.resultsVisible.value)
            assertIs<InfoCard.Inspect>(phone.vm.card.value)
            assertEquals(48.8620, phone.mapView.camera().lat, 0.002)
            assertEquals(2.3450, phone.mapView.camera().lon, 0.002)
        } finally {
            phone.close()
        }
    }

    @Test
    fun rw06_longevityRedLightAndMemoryBoundedAcceleratedVirtualDrive() {
        val seg1 = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 30)
        val seg2 = E2eGeo.buildCircularArc(seg1.last().lat, seg1.last().lng, radiusM = 100.0, startTangentDeg = 90.0, sweepDeg = -90.0, numPoints = 30)
        val fullRoad = seg1 + seg2.drop(1)
        val fixes = E2eGeo.samplePolylineAtMeters(fullRoad, stepM = 12.0)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(fullRoad, "primary", "Long Rd")))
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(seg1[0], seg1.last(), seg2.last()), offsetM = 140.0)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(fullRoad[0].lat, fullRoad[0].lng, 16.8), dynamicDrivingZoom = false, bookmarks = bmList)
        val phone = PhoneE2eSession.launch(env, container)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.awaitTilesIdle()
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)

            // 1) Multi-turn drive (~10 s / ~620 frames)
            val allPhone = ArrayList<ReconstructedFrame>()
            val leg1End = minOf(10, fixes.size - 1)
            for (i in 1..leg1End) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                allPhone += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(allPhone, maxSingleStepM = 0.75, minMovingFrames = 350, label = "RW-06 leg1")

            // 2) Red-light stationary stop (~15 s virtual clock) -> idles cleanly
            val stopPt = fixes[leg1End].first
            phone.injectGps(stopPt.lat, stopPt.lng, fixes[leg1End].second, 0f)
            phone.stepFrames(45)
            val beforeIdleCar = car.surface.frames.size
            val phoneDirtyIdle = phone.countDirtyOnlyFrames(10_000L)
            val carDrawsIdle = car.surface.frames.size - beforeIdleCar
            assertEquals(0, phoneDirtyIdle, "RW-06 Phone failed red-light idle ($phoneDirtyIdle)")
            assertEquals(0, carDrawsIdle, "RW-06 Car failed red-light idle ($carDrawsIdle)")

            // 3) Backgrounded 10 s (ON_STOP + onSessionStopped) -> 0 draws
            phone.controller.pause().stop()
            car.controller.onSessionStopped()
            val beforeBgCar = car.surface.frames.size
            assertEquals(0, phone.countDirtyOnlyFrames(10_000L))
            assertEquals(0, car.surface.frames.size - beforeBgCar)

            // 4) Resume final leg to destination
            phone.controller.start().resume()
            car.controller.onSessionStarted()
            val leg2Frames = ArrayList<ReconstructedFrame>()
            for (i in (leg1End + 1) until minOf(fixes.size, leg1End + 6)) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                leg2Frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(leg2Frames, maxSingleStepM = 0.85, minMovingFrames = 140, label = "RW-06 leg2")
            E2eAssertions.assertFinitePose(allPhone + leg2Frames, "RW-06")
        } finally {
            car.close()
            phone.close()
        }
    }
}
