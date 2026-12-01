package app.minemaps.e2e

import android.graphics.Rect
import android.os.Looper
import androidx.car.app.HandshakeInfo
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestCarContext
import androidx.lifecycle.Lifecycle
import app.minemaps.car.CarMapController
import app.minemaps.car.InvalidateScheduler
import app.minemaps.car.MapScreen
import app.minemaps.car.NavScreen
import app.minemaps.data.Camera
import app.minemaps.data.SavedPlace
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.routing.RouteTracker
import app.minemaps.location.LocationState
import app.minemaps.location.LocationStatus
import app.minemaps.ui.Screen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class E2ePhoneAndCarSurfaceTest {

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
        container.navigation.startNavigation(points.last().lat, points.last().lng, "Route Dest")
        val deadline = System.currentTimeMillis() + 5_000L
        while (container.navigation.activePlan.value == null && System.currentTimeMillis() < deadline) {
            env.stepVirtualMs(16)
            Thread.sleep(5)
        }
        assertNotNull(container.navigation.activePlan.value)
    }

    // ==================== F8: Phone MapView + MainScreen ====================

    @Test
    fun e2e_f8_01_coherentPhoneArrowHeadingAndFollowCameraGliding() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 75.0, startTangentDeg = 350.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(5)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, 350f, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 45 * (fixes.size - 1), label = "F8-01")
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "F8-01")
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 350f, fixes.last().second,
                maxStepDeg = 5f, forbiddenInterval = 110f..330f, minChangingFrames = 20, label = "F8-01 heading",
            )
            val steadyY = frames.drop(20).map { it.arrowScreenY }.average().toFloat()
            val halfW = phone.mapView.width / 2f
            for ((i, f) in frames.drop(20).withIndex()) {
                assertTrue(abs(f.arrowScreenX - halfW) <= 10f, "F8-01 frame $i arrow X=${f.arrowScreenX} fought camera (center=$halfW)")
                assertTrue(abs(f.arrowScreenY - steadyY) <= 18f, "F8-01 frame $i arrow Y=${f.arrowScreenY} bounced vs $steadyY")
            }
        } finally {
            phone.close()
        }
    }

    @Test
    fun e2e_f8_02_rapidFollowRetargetingWithoutUpdateDrops250msCadence() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 60.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 5.0).take(5)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, 0f, 15f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 15f, directListener = true)
                frames += phone.stepFrames(16) // 256 ms (< 450 ms old animator duration!)
            }
            frames += phone.stepFrames(55)
            val last = frames.last()
            val errM = E2eGeo.metersBetween(last.arrowLat, last.arrowLon, fixes.last().first.lat, fixes.last().first.lng)
            assertTrue(errM <= 1.5, "F8-02 arrow dropped rapid follow updates: err=${"%.2f".format(errM)}m")
            assertEquals(phone.mapView.width / 2f, last.arrowScreenX, 2f, "F8-02 camera did not follow the arrow horizontally")
            assertEquals(phone.mapView.height * 0.68f, last.arrowScreenY, 2f, "F8-02 camera did not reach the driving follow position")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 55, label = "F8-02")
        } finally {
            phone.close()
        }
    }

    @Test
    fun e2e_f8_03_nonFollowArrowGlidingWhenUserPannedAway() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 20)
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey), roads = listOf(MvtRoadTileBuilder.RoadSpec(road, "primary", "Main Rd")))
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(5)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            runBlocking { phone.engine.repository.get(vtKey) }
            phone.awaitTilesIdle()
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)

            // User drags map away -> following becomes false
            phone.dispatchDrag(540f, 960f, 250f, 150f, steps = 10)
            assertFalse(phone.vm.following.value, "Drag must disengage follow mode")
            env.stepVirtualMs(2000L) // Measure GPS-induced camera movement after the fling settles.
            val camAfterPan = phone.mapView.camera()

            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                phone.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                frames += phone.stepFrames(62)
            }
            assertFalse(phone.vm.following.value)
            assertEquals(camAfterPan.lat, phone.mapView.camera().lat, 1e-5, "GPS updates hijacked panned camera lat")
            assertEquals(camAfterPan.lon, phone.mapView.camera().lon, 1e-5, "GPS updates hijacked panned camera lon")
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.65, minMovingFrames = 40 * (fixes.size - 1), label = "F8-03")
            E2eAssertions.assertRoadAligned(frames, road, maxCrossTrackM = 4.5, label = "F8-03")
        } finally {
            phone.close()
        }
    }

    @Test
    fun e2e_f8_04_phoneLifecyclePauseStopAndHiddenScreenIdleAndResume() {
        val road = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(road, stepM = 12.0).take(7)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            phone.stepFrames(35)
            startOsrmRoute(container, network, road)
            phone.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val activeFrames = phone.stepFrames(40)
            E2eAssertions.assertContinuousMotion(activeFrames, maxSingleStepM = 0.65, minMovingFrames = 25, label = "F8-04 active")

            // Phase A: Screen.SETTINGS hides MapView
            phone.vm.screen.value = Screen.SETTINGS
            env.stepVirtualMs(100)
            phone.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f, awaitState = false)
            val hiddenDirty = phone.countDirtyOnlyFrames(1000L)
            assertTrue(hiddenDirty <= 1, "F8-04 Phase A hidden MapView drew $hiddenDirty frames during Screen.SETTINGS")

            // Phase B: Return to Screen.MAP -> resumes gliding
            phone.vm.screen.value = Screen.MAP
            env.stepVirtualMs(64)
            phone.injectGps(fixes[3].first.lat, fixes[3].first.lng, fixes[3].second, 12f)
            val resumedB = phone.stepFrames(62)
            E2eAssertions.assertContinuousMotion(resumedB, maxSingleStepM = 0.85, minMovingFrames = 35, label = "F8-04 Phase B")

            // Phase C: Activity ON_PAUSE -> ON_STOP
            phone.controller.pause().stop()
            env.stepVirtualMs(64)
            phone.injectGps(fixes[4].first.lat, fixes[4].first.lng, fixes[4].second, 12f, awaitState = false)
            val stoppedDirty = phone.countDirtyOnlyFrames(1000L)
            assertEquals(0, stoppedDirty, "F8-04 Phase C ON_STOP drew $stoppedDirty frames")

            // Phase D: Activity ON_START -> ON_RESUME
            phone.controller.start().resume()
            env.stepVirtualMs(64)
            phone.injectGps(fixes[5].first.lat, fixes[5].first.lng, fixes[5].second, 12f)
            val resumedD = phone.stepFrames(62)
            E2eAssertions.assertContinuousMotion(resumedD, maxSingleStepM = 0.95, minMovingFrames = 35, label = "F8-04 Phase D")
        } finally {
            phone.close()
        }
    }

    @Test
    fun e2e_f8_05_phoneManualGesturesAndUiControlsPreservation() {
        val road = (0..10).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 12.0) }
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(road[0].lat, road[0].lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, container)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(road[0].lat, road[0].lng, 45f, 10f)
            phone.stepFrames(35)

            // 1) Drag + Fling
            val camBeforeDrag = phone.mapView.camera()
            phone.dispatchDrag(540f, 960f, 180f, 0f, steps = 5, stepMs = 10L)
            assertFalse(phone.vm.following.value)
            phone.stepFrames(20)
            assertTrue(abs(phone.mapView.camera().lon - camBeforeDrag.lon) > 1e-5, "F8-05 drag/fling did not move camera")

            // 2) Recenter + zoom cycle (14.5 / 16.5 / 18.5)
            val nextZ = RouteTracker.nextRecenterZoom(phone.mapView.zoom)
            phone.vm.startFollowing(nextZ)
            phone.injectGps(road[1].lat, road[1].lng, 45f, 10f)
            phone.stepFrames(40)
            assertTrue(phone.vm.following.value)
            assertEquals(nextZ, phone.mapView.zoom, 0.35)

            // 3) Pinch zoom + Double tap
            val zBeforePinch = phone.mapView.zoom
            phone.dispatchTwoFingerGesture(540f, 960f, startSpanPx = 280f, endSpanPx = 760f)
            assertFalse(phone.vm.following.value)
            assertTrue(phone.mapView.zoom > zBeforePinch + 0.3, "F8-05 pinch did not zoom in")

            val zBeforeDbl = phone.mapView.zoom
            phone.dispatchDoubleTap(300f, 400f)
            phone.stepFrames(25)
            assertTrue(phone.mapView.zoom > zBeforeDbl + 0.7, "F8-05 double tap did not zoom in +1")

            // 4) Two-finger twist + Compass reset
            val bBeforeTwist = phone.mapView.bearing
            phone.dispatchTwoFingerGesture(540f, 960f, startSpanPx = 300f, endSpanPx = 345f, startAngleDeg = 0f, endAngleDeg = 42f, steps = 8)
            assertTrue(abs(E2eGeo.shortestAngleDelta(bBeforeTwist, phone.mapView.bearing)) > 5.0, "F8-05 twist did not rotate bearing")
            phone.mapView.animateBearing(0.0, 300L)
            phone.stepFrames(25)
            assertTrue(abs(E2eGeo.shortestAngleDelta(0.0, phone.mapView.bearing)) <= 1.5, "F8-05 compass reset failed")

            // 5) Zoom +/- controls while following
            phone.vm.startFollowing(16.5)
            phone.stepFrames(35)
            val zFollow = phone.mapView.zoom
            phone.mapView.zoomBy(1.0)
            phone.stepFrames(25)
            assertEquals(zFollow + 1.0, phone.mapView.zoom, 0.25)
            phone.mapView.zoomBy(-1.0)
            phone.stepFrames(25)
            assertEquals(zFollow, phone.mapView.zoom, 0.25)

            // 6) Search / Saved flyTo while GPS continues
            phone.vm.onUserMoved()
            phone.vm.requestFlyTo(Camera(48.8700, 2.3300, 16.5))
            phone.stepFrames(5)
            phone.injectGps(road[2].lat, road[2].lng, 45f, 10f)
            phone.stepFrames(55)
            assertEquals(48.8700, phone.mapView.camera().lat, 0.002)
            assertEquals(2.3300, phone.mapView.camera().lon, 0.002)
        } finally {
            phone.close()
        }
    }

    // ==================== F9: Android Auto CarMapController, NavScreen, MapScreen ====================

    @Test
    fun e2e_f9_01_coherentCarArrowHeadingAndFollowCameraGliding() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 85.0, startTangentDeg = 0.0, sweepDeg = 75.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 13.0).take(5)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 95.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 13f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)
            val frames = ArrayList<ReconstructedFrame>()
            for (i in 1 until fixes.size) {
                car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 13f)
                frames += car.stepFrames(62)
            }
            E2eAssertions.assertContinuousMotion(frames, maxSingleStepM = 0.7, minMovingFrames = 45 * (fixes.size - 1), label = "F9-01")
            E2eAssertions.assertRoadAligned(frames, curve, maxCrossTrackM = 4.0, label = "F9-01")
            val steadyY = frames.drop(20).map { it.arrowScreenY }.average().toFloat()
            for ((i, f) in frames.drop(20).withIndex()) {
                assertTrue(abs(f.arrowScreenX - 640f) <= 10f, "F9-01 frame $i arrow X=${f.arrowScreenX} fought focalX=640")
                assertTrue(abs(f.arrowScreenY - steadyY) <= 18f, "F9-01 frame $i arrow Y=${f.arrowScreenY} bounced vs $steadyY")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f9_02_lhdAndRhdSplitScreenStableAreaCoherenceAndDynamicSwitch() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 85.0, startTangentDeg = 315.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 12.0).take(5)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 80.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val stable = Rect(16, 96, 1264, 680)
        val car = CarE2eSession(
            env, container, bmMap, 1280, 720, 160,
            initialVisible = Rect(0, 0, 760, 720),
            initialStable = stable,
        )
        try {
            car.injectGps(fixes[0].first.lat, fixes[0].first.lng, 315f, 12f)
            car.stepFrames(35)
            startOsrmRoute(container, network, curve)

            car.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val lhdFrames = car.stepFrames(62)
            E2eAssertions.assertContinuousMotion(lhdFrames, maxSingleStepM = 0.65, minMovingFrames = 40, label = "F9-02 LHD")
            for ((i, f) in lhdFrames.withIndex()) {
                assertTrue(f.arrowScreenX in 368f..408f, "F9-02 LHD frame $i X=${f.arrowScreenX} not centered around 388")
                assertTrue(f.arrowScreenY in 400f..620f, "F9-02 LHD frame $i Y=${f.arrowScreenY} outside lower pane")
            }

            // Switch mid-turn from LHD -> RHD
            car.setAreas(Rect(520, 0, 1280, 720), stable)
            car.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f)
            val rhdFrames = car.stepFrames(62)
            E2eAssertions.assertFinitePose(rhdFrames, "F9-02 RHD")
            E2eAssertions.assertContinuousMotion(rhdFrames, maxSingleStepM = 0.65, minMovingFrames = 40, label = "F9-02 RHD")
            for ((i, f) in rhdFrames.drop(3).withIndex()) {
                assertTrue(f.arrowScreenX in 872f..912f, "F9-02 RHD frame $i X=${f.arrowScreenX} not centered around 892")
                assertTrue(f.arrowScreenY in 400f..620f, "F9-02 RHD frame $i Y=${f.arrowScreenY} outside lower pane")
            }
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f9_03_carConvergenceIdleOnSessionStoppedOnSessionStartedAndRelease() {
        val pts = (0..5).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, 0.0, i * 12.0) }
        val vtKey = E2eGeo.tileKeyAt(48.8566, 2.3522)
        val tiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey)).toMutableMap()
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts[3]), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = tiles)
        val container = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            car.injectGps(pts[0].lat, pts[0].lng, 0f, 12f)
            car.stepFrames(35)
            car.injectGps(pts[1].lat, pts[1].lng, 0f, 12f)
            car.stepFrames(90)

            // Phase A: idle after convergence
            car.stepFrames(35)
            val idleDraws = car.rawDrawCountDuring(1000L)
            assertEquals(0, idleDraws, "F9-03 Phase A expected 0 draws after convergence, got $idleDraws")

            // Phase B: onSessionStopped -> 0 draws even with new fixes
            car.controller.onSessionStopped()
            car.injectGps(pts[2].lat, pts[2].lng, 0f, 12f, awaitState = false)
            car.injectGps(pts[3].lat, pts[3].lng, 0f, 12f, awaitState = false)
            val stoppedDraws = car.rawDrawCountDuring(1000L)
            assertEquals(0, stoppedDraws, "F9-03 Phase B onSessionStopped still drew $stoppedDraws frames")

            // Phase C: onSessionStarted resumes smoothly
            car.controller.onSessionStarted()
            car.injectGps(pts[4].lat, pts[4].lng, 0f, 12f)
            val resumedDraws = car.rawDrawCountDuring(500L)
            assertTrue(resumedDraws >= 10, "F9-03 Phase C onSessionStarted failed to resume draws ($resumedDraws)")

            // Phase D: release safety
            car.controller.release()
            car.controller.onScroll(10f, 10f)
            car.controller.onScale(400f, 300f, 1.2f)
            car.controller.onSurfaceDestroyed(car.surfaceContainer)
            car.injectGps(pts[5].lat, pts[5].lng, 0f, 12f, awaitState = false)
            val releasedDraws = car.rawDrawCountDuring(300L)
            assertEquals(0, releasedDraws, "F9-03 Phase D drew frames after release()")
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f9_04_carManualScrollFlingSplitScreenScaleRecenterAndZoom() {
        val pts = (0..4).map { i -> E2eGeo.offsetPoint(48.8566, 2.3522, i * 12.0, 0.0) }
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(pts[0], pts[2]), offsetM = 45.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(pts[0].lat, pts[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(
            env, container, bmMap, 1280, 720, 160,
            initialVisible = Rect(0, 0, 760, 720),
            initialStable = Rect(16, 96, 1264, 680),
        )
        try {
            car.injectGps(pts[0].lat, pts[0].lng, 90f, 12f)
            car.stepFrames(35)
            car.injectGps(pts[1].lat, pts[1].lng, 90f, 12f)
            car.stepFrames(62)

            // 1) Scroll disengages follow and pans camera
            val beforeScroll = car.lastFrame()!!
            car.controller.onScroll(100f, -50f)
            val afterScroll = car.stepFrames(5).last()
            assertFalse(car.controller.following.value)
            assertTrue(E2eGeo.metersBetween(beforeScroll.cameraLat, beforeScroll.cameraLon, afterScroll.cameraLat, afterScroll.cameraLon) > 10.0)

            // Arrow still glides while panned away
            car.injectGps(pts[2].lat, pts[2].lng, 90f, 12f)
            val pannedGlide = car.stepFrames(62)
            E2eAssertions.assertContinuousMotion(pannedGlide, maxSingleStepM = 0.65, minMovingFrames = 35, label = "F9-04 panned glide")

            // 2) Fling coasts then stops cleanly
            car.controller.onFling(800f, 0f)
            val flingFrames = car.stepFrames(100)
            assertFalse(car.controller.following.value)
            assertTrue(flingFrames.size in 5..95, "F9-04 fling did not coast and settle cleanly: ${flingFrames.size}")
            assertEquals(0, car.rawDrawCountDuring(500L), "F9-04 fling kept redrawing after settling")

            // 3) Split-screen scale around (388, 388)
            val beforeScale = car.lastFrame()!!
            car.controller.onScale(388f, 388f, 1.5f)
            val afterScale = car.stepFrames(5).last()
            assertTrue(afterScale.cameraZoom > beforeScale.cameraZoom + 0.4)

            // 4) Recenter restores following & cycles zoom
            car.controller.recenter()
            assertTrue(car.controller.following.value)
            val recenterFrames = car.stepFrames(40)
            assertTrue(recenterFrames.last().arrowScreenX in 368f..408f)

            val zBeforeCycle = car.lastFrame()!!.cameraZoom
            val expectedCycleZ = RouteTracker.nextRecenterZoom(zBeforeCycle)
            car.controller.recenter()
            val cycled = car.stepFrames(40).last()
            assertEquals(expectedCycleZ, cycled.cameraZoom, 0.35)

            // 5) zoomIn / zoomOut (clamped at CarMapController.MAX_ZOOM = 19.0)
            val zPre = cycled.cameraZoom
            val expectedIn = minOf(zPre + 1.0, CarMapController.MAX_ZOOM)
            car.controller.zoomIn()
            val zIn = car.stepFrames(25).last().cameraZoom
            assertEquals(expectedIn, zIn, 0.25)
            car.controller.zoomOut()
            val zOut = car.stepFrames(25).last().cameraZoom
            assertEquals(zIn - 1.0, zOut, 0.25)
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f9_05_zeroTemplateRefreshBurstsOnNavScreenAndMapScreenDuring60HzGliding() {
        val curve = E2eGeo.buildCircularArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 0.0, sweepDeg = 85.0, numPoints = 35)
        val fixes = E2eGeo.samplePolylineAtMeters(curve, stepM = 15.0).take(11) // 10 s drive crossing 100 m buckets
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(curve[0], curve[curve.size / 2], curve.last()), offsetM = 120.0)
        val network = E2eMockNetwork()
        val container = env.createContainer(network, Camera(curve[0].lat, curve[0].lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, container, bmMap)

        val navCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        var navSchedules = 0
        val navScheduler = InvalidateScheduler { _, action ->
            navSchedules++
            action()
        }
        val navScreen = NavScreen(
            navCtx, car.controller, container.location.state,
            { true }, {}, {}, navScheduler,
            navBannerFlow = container.navigation.bannerState,
        )
        val navCtrl = ScreenController(navScreen)
        navCtrl.moveToState(Lifecycle.State.STARTED)

        val mapCtx = TestCarContext.createCarContext(env.app).apply { updateHandshakeInfo(HandshakeInfo("test", 7)) }
        val placesFlow = MutableStateFlow(listOf(SavedPlace("s1", "Target", curve.last().lat, curve.last().lng, 1L)))
        val locFlow = MutableStateFlow(LocationState(null, LocationStatus.SEARCHING))
        val pendingMapActions = ArrayList<() -> Unit>()
        var mapSchedules = 0
        val mapScheduler = InvalidateScheduler { _, action ->
            mapSchedules++
            pendingMapActions.add(action)
        }
        val mapScreen = MapScreen(mapCtx, car.controller, placesFlow, locFlow, { true }, {}, { 6 }, mapScheduler)
        val mapCtrl = ScreenController(mapScreen)
        mapCtrl.moveToState(Lifecycle.State.STARTED)

        try {
            // Prime initial fix and settle initial NavScreen/MapScreen template
            val loc0 = car.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 15f)
            locFlow.value = LocationState(loc0, LocationStatus.OK)
            car.stepFrames(35)
            pendingMapActions.toList().also { pendingMapActions.clear() }.forEach { it() }
            navScreen.onGetTemplate()
            mapScreen.onGetTemplate()

            val navBeforeDrive = navSchedules
            val mapBeforeDrive = mapSchedules

            var totalCarFrames = 0
            for (i in 1 until fixes.size) {
                val loc = car.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 15f)
                locFlow.value = LocationState(loc, LocationStatus.OK)
                val segFrames = car.stepFrames(62)
                totalCarFrames += segFrames.size
                // Simulate host honoring 500 ms invalidate callbacks
                pendingMapActions.toList().also { pendingMapActions.clear() }.forEach { it() }
            }

            assertTrue(totalCarFrames >= 450, "F9-05 expected ~600 60Hz frames across 10 s drive, got $totalCarFrames")
            assertEquals(0, navSchedules - navBeforeDrive, "NavScreen emitted extra template invalidations during steady 60 Hz gliding!")
            val mapDelta = mapSchedules - mapBeforeDrive
            assertTrue(mapDelta <= 21, "MapScreen exceeded 500 ms coalescing quota: $mapDelta invalidations over 10 s")

            // 10-event burst inside 100 ms on MapScreen -> at most 1 scheduled invalidation until flushed
            val burstStart = mapSchedules
            for (k in 1..10) {
                placesFlow.value = (1..k).map { SavedPlace("p$it", "Place $it", curve.last().lat + it * 0.002, curve.last().lng, it.toLong()) }
            }
            assertTrue(mapSchedules - burstStart <= 1, "MapScreen burst scheduled ${mapSchedules - burstStart} > 1")
            pendingMapActions.toList().also { pendingMapActions.clear() }.forEach { it() }
        } finally {
            navCtrl.moveToState(Lifecycle.State.DESTROYED)
            mapCtrl.moveToState(Lifecycle.State.DESTROYED)
            car.close()
        }
    }
}
