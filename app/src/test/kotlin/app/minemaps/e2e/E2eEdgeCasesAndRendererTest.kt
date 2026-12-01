package app.minemaps.e2e

import android.graphics.Bitmap
import android.graphics.Rect
import app.minemaps.car.StableArea
import app.minemaps.data.Camera
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.layout.RenderProfile
import app.minemaps.map.MapEngine
import app.minemaps.map.MapOverlays
import app.minemaps.map.MapRenderer
import app.minemaps.map.PlayerMarker
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class E2eEdgeCasesAndRendererTest {

    private lateinit var env: E2eTestEnv

    @Before
    fun setUp() {
        env = E2eTestEnv().apply { setUp() }
    }

    @After
    fun tearDown() {
        env.tearDown()
    }

    // ==================== F6: Stationary Jitter & Teleport Snap ====================

    @Test
    fun e2e_f6_01_stationaryGpsJitterAndErraticBearingSuppressionAndIdle() {
        val anchor = LatLng(48.856600, 2.352200)
        val vtKey = E2eGeo.tileKeyAt(anchor.lat, anchor.lng)
        val emptyTiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey)).toMutableMap()
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(anchor), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = emptyTiles)

        val jitterOffsets = listOf(
            0.000018 to -0.000015,
            -0.000020 to 0.000012,
            0.000010 to 0.000022,
            -0.000015 to -0.000018,
            0.000022 to 0.000005,
            -0.000012 to 0.000020,
            0.000016 to -0.000014,
            -0.000018 to -0.000010,
            0.000008 to 0.000015,
            0.0 to 0.0,
        )
        val erraticBearings = listOf(0f, 142f, 275f, 19f, 210f, 330f, 45f, 185f, 290f, 90f)
        val speeds = listOf<Float?>(0.0f, 0.4f, null, 0.0f, 0.3f, null, 0.0f, 0.4f, 0.0f, 0.0f)

        // 1) Phone
        val phoneContainer = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0), bookmarks = bmList)
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.awaitTilesIdle()
            env.injectCompassHeading(90f)
            phone.injectGps(anchor.lat, anchor.lng, 90f, 0f, accuracyM = 5f)
            phone.stepFrames(45)

            val frames = ArrayList<ReconstructedFrame>()
            for (i in jitterOffsets.indices) {
                val (dLat, dLon) = jitterOffsets[i]
                phone.injectGps(anchor.lat + dLat, anchor.lng + dLon, erraticBearings[i], speeds[i], accuracyM = 5f)
                frames += phone.stepFrames(62)
            }
            E2eAssertions.assertFinitePose(frames, "F6-01 Phone")
            for (i in frames.indices) {
                val f = frames[i]
                val distM = E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon)
                assertTrue(distM <= 3.5, "F6-01 Phone frame $i drifted ${"%.2f".format(distM)}m from anchor")
                val hErr = abs(E2eGeo.shortestAngleDelta(90.0, f.arrowWorldHeadingDeg.toDouble()))
                assertTrue(hErr <= 4.0, "F6-01 Phone frame $i heading wobbled to ${f.arrowWorldHeadingDeg} (err=$hErr)")
                if (i > 0) {
                    val stepM = E2eGeo.metersBetween(frames[i - 1].arrowLat, frames[i - 1].arrowLon, f.arrowLat, f.arrowLon)
                    assertTrue(stepM <= 0.08, "F6-01 Phone frame $i jitter step ${"%.3f".format(stepM)}m > 0.08m")
                }
            }
            phone.stepFrames(35)
            val idleDirty = phone.countDirtyOnlyFrames(1000L)
            assertEquals(0, idleDirty, "F6-01 Phone must emit 0 redraws once converged/stationary")
        } finally {
            phone.close()
        }

        // 2) Car
        val carContainer = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            env.injectCompassHeading(90f)
            car.injectGps(anchor.lat, anchor.lng, 90f, 0f, accuracyM = 5f)
            car.stepFrames(45)

            val frames = ArrayList<ReconstructedFrame>()
            for (i in jitterOffsets.indices) {
                val (dLat, dLon) = jitterOffsets[i]
                car.injectGps(anchor.lat + dLat, anchor.lng + dLon, erraticBearings[i], speeds[i], accuracyM = 5f)
                frames += car.stepFrames(62)
            }
            if (frames.isNotEmpty()) {
                E2eAssertions.assertFinitePose(frames, "F6-01 Car")
                for (i in frames.indices) {
                    val f = frames[i]
                    val distM = E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon)
                    assertTrue(distM <= 3.5, "F6-01 Car frame $i drifted ${"%.2f".format(distM)}m from anchor")
                    val hErr = abs(E2eGeo.shortestAngleDelta(90.0, f.arrowWorldHeadingDeg.toDouble()))
                    assertTrue(hErr <= 4.0, "F6-01 Car frame $i heading wobbled to ${f.arrowWorldHeadingDeg}")
                    if (i > 0) {
                        val stepM = E2eGeo.metersBetween(frames[i - 1].arrowLat, frames[i - 1].arrowLon, f.arrowLat, f.arrowLon)
                        assertTrue(stepM <= 0.08, "F6-01 Car frame $i jitter step ${"%.3f".format(stepM)}m > 0.08m")
                    }
                }
            }
            car.stepFrames(45)
            val idleDraws = car.rawDrawCountDuring(1000L)
            assertEquals(0, idleDraws, "F6-01 Car must emit 0 draws when converged stationary")
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f6_02_stationaryDeviceHeadingRotationAcrossNorthWithoutPositionDrift() {
        val anchor = LatLng(48.856600, 2.352200)
        val vtKey = E2eGeo.tileKeyAt(anchor.lat, anchor.lng)
        val emptyTiles = MvtRoadTileBuilder.buildTiles(listOf(vtKey)).toMutableMap()
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(anchor), offsetM = 95.0)
        val network = E2eMockNetwork(tiles = emptyTiles)

        // 1) Phone
        val phoneContainer = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0))
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.awaitTilesIdle()
            env.injectCompassHeading(350f)
            phone.injectGps(anchor.lat, anchor.lng, null, 0f)
            phone.stepFrames(40)

            val frames = ArrayList<ReconstructedFrame>()
            for ((stepIdx, deg) in listOf(358f, 4f, 12f).withIndex()) {
                if (stepIdx == 2) {
                    phone.injectGps(anchor.lat + 0.000012, anchor.lng - 0.000010, null, 0f)
                }
                env.injectCompassHeading(deg, settleEvents = 6)
                frames += phone.stepFrames(16)
            }
            frames += phone.stepFrames(50)
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 350f, 12f,
                maxStepDeg = 8f, forbiddenInterval = 25f..335f, minChangingFrames = 4, label = "F6-02 Phone",
            )
            for (f in frames) {
                assertTrue(E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon) <= 0.5)
            }
            val postIdle = phone.countDirtyOnlyFrames(800L)
            assertEquals(0, postIdle, "F6-02 Phone did not return to idle after rotation settled")
        } finally {
            phone.close()
        }

        // 2) Car
        val carContainer = env.createContainer(network, Camera(anchor.lat, anchor.lng, 17.0), bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            runBlocking { car.engine.repository.get(vtKey) }
            env.injectCompassHeading(350f)
            car.injectGps(anchor.lat, anchor.lng, null, 0f)
            car.stepFrames(40)

            val frames = ArrayList<ReconstructedFrame>()
            for ((stepIdx, deg) in listOf(358f, 4f, 12f).withIndex()) {
                if (stepIdx == 2) {
                    car.injectGps(anchor.lat + 0.000012, anchor.lng - 0.000010, null, 0f)
                }
                env.injectCompassHeading(deg, settleEvents = 6)
                frames += car.stepFrames(16)
            }
            frames += car.stepFrames(50)
            E2eAssertions.assertShortestAngleProgression(
                frames.map { it.arrowWorldHeadingDeg }, 350f, 12f,
                maxStepDeg = 8f, forbiddenInterval = 25f..335f, minChangingFrames = 4, label = "F6-02 Car",
            )
            for (f in frames) {
                assertTrue(E2eGeo.metersBetween(anchor.lat, anchor.lng, f.arrowLat, f.arrowLon) <= 0.5)
            }
            val postIdle = car.rawDrawCountDuring(800L)
            assertEquals(0, postIdle, "F6-02 Car did not return to idle after rotation settled")
        } finally {
            car.close()
        }
    }

    @Test
    fun e2e_f6_03_largeInstantaneousTeleportSnapFollowAndNonFollow() {
        val start = LatLng(48.8500, 2.3522)
        val preJump = LatLng(48.8510, 2.3522)
        val teleportDest = LatLng(48.8654, 2.3522) // ~1.6 km north (> 300m)
        val panTarget = LatLng(48.8700, 2.3600)
        val (bmList, bmMap) = env.createRefBookmarksAround(listOf(preJump, teleportDest, panTarget), offsetM = 95.0)
        val network = E2eMockNetwork()

        // Part A + B on Phone
        val phoneContainer = env.createContainer(network, Camera(start.lat, start.lng, 17.0), dynamicDrivingZoom = false)
        val phone = PhoneE2eSession.launch(env, phoneContainer)
        try {
            phone.awaitTilesIdle()
            phone.injectGps(start.lat, start.lng, 0f, 15f)
            phone.stepFrames(35)
            phone.injectGps(preJump.lat, preJump.lng, 0f, 15f)
            phone.stepFrames(62)

            // Teleport 1.6 km with following = true
            phone.injectGps(teleportDest.lat, teleportDest.lng, 0f, 15f)
            val snapFrames = phone.stepFrames(3)
            val postSnap = phone.stepFrames(40)
            val errByFrame2 = E2eGeo.metersBetween(teleportDest.lat, teleportDest.lng, snapFrames[1].arrowLat, snapFrames[1].arrowLon)
            assertTrue(errByFrame2 <= 2.5, "F6-03 Phone Part A failed to snap within 2 frames: err=${"%.1f".format(errByFrame2)}m")
            for (f in snapFrames + postSnap) {
                assertFalse(f.arrowLat in 48.8520..48.8640, "F6-03 Phone rendered arrow in forbidden midpoint terrain lat=${f.arrowLat}")
                assertTrue(f.arrowLat <= teleportDest.lat + 0.00001, "F6-03 Phone overshot teleport destination")
            }

            // Part B: manual pan away (following = false), then another 1.6 km teleport back to start
            phone.dispatchDrag(540f, 960f, -200f, 0f, steps = 10, stepMs = 80L)
            phone.stepFrames(5)
            phone.mapView.setCamera(Camera(panTarget.lat, panTarget.lng, 17.0))
            phone.vm.onUserMoved()
            val anchoredCam = phone.mapView.camera()
            assertFalse(phone.vm.following.value)

            phone.injectGps(start.lat, start.lng, 0f, 15f)
            val nonFollowFrames = phone.stepFrames(5)
            val snapBackErr = E2eGeo.metersBetween(start.lat, start.lng, nonFollowFrames[1].arrowLat, nonFollowFrames[1].arrowLon)
            assertTrue(snapBackErr <= 2.5, "F6-03 Phone Part B arrow failed to snap: $snapBackErr m")
            assertEquals(anchoredCam.lat, phone.mapView.camera().lat, 1e-5, "F6-03 Part B moved non-follow camera")
            assertEquals(anchoredCam.lon, phone.mapView.camera().lon, 1e-5, "F6-03 Part B moved non-follow camera")
        } finally {
            phone.close()
        }

        // Part A + B on Car
        val carContainer = env.createContainer(network, Camera(start.lat, start.lng, 17.0), dynamicDrivingZoom = false, bookmarks = bmList)
        val car = CarE2eSession(env, carContainer, bmMap)
        try {
            car.injectGps(start.lat, start.lng, 0f, 15f)
            car.stepFrames(35)
            car.injectGps(preJump.lat, preJump.lng, 0f, 15f)
            car.stepFrames(62)

            car.injectGps(teleportDest.lat, teleportDest.lng, 0f, 15f)
            val snapFrames = car.stepFrames(3)
            assertTrue(snapFrames.isNotEmpty(), "F6-03 Car emitted no snap frame")
            val snapLast = snapFrames.last()
            val snapErr = E2eGeo.metersBetween(teleportDest.lat, teleportDest.lng, snapLast.arrowLat, snapLast.arrowLon)
            assertTrue(snapErr <= 3.0, "F6-03 Car failed immediate snap: $snapErr m")
            val activeArea = StableArea.activeArea(car.visibleArea, car.stableArea)
            val expectedCamPt = Viewport.forwardLookCenter(
                Mercator.lonToX(teleportDest.lng),
                Mercator.latToY(teleportDest.lat),
                snapLast.cameraZoom,
                activeArea?.height() ?: car.heightPx,
                1f,
                snapLast.cameraBearingDeg,
                0.16 * snapLast.cameraPitchDeg / 38f,
            )
            val camErr = E2eGeo.metersBetween(
                Mercator.yToLat(expectedCamPt.y),
                Mercator.xToLon(expectedCamPt.x),
                snapLast.cameraLat,
                snapLast.cameraLon,
            )
            assertTrue(camErr <= 3.5, "F6-03 Car follow camera did not snap to forwardLookCenter: $camErr m")
            assertEquals(car.widthPx / 2f, snapLast.arrowScreenX, 6f, "F6-03 Car arrow X not centered")
        } finally {
            car.close()
        }
    }

    // ==================== F7: MapRenderer 60 Hz LabelLayout Stability ====================

    private fun awaitLabelsReady(renderer: MapRenderer, vp: Viewport, overlays: MapOverlays, invalidations: AtomicInteger) {
        val bmp = Bitmap.createBitmap(vp.widthPx, vp.heightPx, Bitmap.Config.ARGB_8888)
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            var last = -1
            while (System.currentTimeMillis() < deadline) {
                val cur = invalidations.get()
                if (cur != last || renderer.pendingLabelCount() == 0) {
                    last = cur
                    renderer.draw(E2eRecordingCanvas(bmp, E2eIconMatcher(MapEngine(env.app, E2eMockNetwork().client()).atlas(TexturePack.ORIGINAL))), vp, overlays, false)
                    if (renderer.pendingLabelCount() == 0 && renderer.pendingTileCount() == 0) return
                }
                Thread.sleep(15)
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun e2e_f7_01_curvedGlidingLabelStabilityPanBufferAndBudget() {
        val center = LatLng(48.8566, 2.3522)
        val vp0 = Viewport(Mercator.lonToX(center.lng), Mercator.latToY(center.lat), 17.0, 1280, 720, 1f, bearingDeg = 10.0, pitchDeg = 0f, tiltDensity = 1f)
        val places = ArrayList<MvtRoadTileBuilder.PlaceSpec>()
        val pois = ArrayList<MvtRoadTileBuilder.PoiSpec>()

        // Stable center anchors + grid of 40 places & 15 POIs
        val anchorWorld = vp0.screenToWorld(640.0, 360.0)
        places.add(MvtRoadTileBuilder.PlaceSpec("AnchorCity", Mercator.yToLat(anchorWorld.y), Mercator.xToLon(anchorWorld.x), "city", rank = 1))
        val enterWorld = vp0.screenToWorld(-70.0, 360.0)
        places.add(MvtRoadTileBuilder.PlaceSpec("CityEnter", Mercator.yToLat(enterWorld.y), Mercator.xToLon(enterWorld.x), "city", rank = 2))

        for (i in 0 until 38) {
            val sx = 120.0 + (i % 8) * 145.0
            val sy = 90.0 + (i / 8) * 125.0
            val w = vp0.screenToWorld(sx, sy)
            places.add(MvtRoadTileBuilder.PlaceSpec("Town_$i", Mercator.yToLat(w.y), Mercator.xToLon(w.x), "town", rank = 10 + i))
        }
        for (i in 0 until 15) {
            val sx = 180.0 + (i % 5) * 200.0
            val sy = 150.0 + (i / 5) * 180.0
            val w = vp0.screenToWorld(sx, sy)
            pois.add(MvtRoadTileBuilder.PoiSpec("Cafe_$i", Mercator.yToLat(w.y), Mercator.xToLon(w.x), "cafe", "cafe", rank = i + 1))
        }

        val centerKey = E2eGeo.tileKeyAt(center.lat, center.lng)
        val gridKeys = (-1..1).flatMap { dy -> (-1..1).map { dx -> TileKey(14, centerKey.x + dx, centerKey.y + dy) } }
        val tiles = MvtRoadTileBuilder.buildTiles(gridKeys, places = places, pois = pois)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val engine = MapEngine(env.app, network.client()).apply { clearCache() }
        val invalidations = AtomicInteger(0)
        val renderer = MapRenderer(engine, RenderProfile.PHONE, density = 1f, pixelRatioOverride = 1f) { invalidations.incrementAndGet() }
        val matcher = E2eIconMatcher(engine.atlas(TexturePack.ORIGINAL))
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        try {
            awaitLabelsReady(renderer, vp0, MapOverlays.EMPTY, invalidations)

            // 1) Pan-buffer entry during 120-frame straight pan leftwards (1.2 px/frame)
            var appearedAtFrame = -1
            for (f in 0 until 120) {
                val pCenter = vp0.screenToWorld(640.0 - f * 1.2, 360.0)
                val vp = Viewport(pCenter.x, pCenter.y, 17.0, 1280, 720, 1f, bearingDeg = 10.0, pitchDeg = 0f, tiltDensity = 1f)
                val canvas = E2eRecordingCanvas(bmp, matcher)
                renderer.draw(canvas, vp, MapOverlays.EMPTY, false)
                val cap = canvas.toCapture()
                // CityEnter starts at x = -70; crosses x = 0 around frame 58
                if (appearedAtFrame < 0 && cap.labels.any { it.cx < 40f && abs(it.cy - 360f) < 35f }) {
                    appearedAtFrame = f
                }
            }
            assertTrue(appearedAtFrame in 1..65, "F7-01 pan-buffer label should enter smoothly before/at x=0, appearedAt=$appearedAtFrame")

            // 2) 120-frame curved + zoom-ramping glide: check CPU budget and zero single-frame flicker
            val tStart = System.nanoTime()
            val anchorVisibility = ArrayList<Boolean>(120)
            for (f in 0 until 120) {
                val frac = f / 119.0
                val brg = 10.0 + 25.0 * frac
                val z = 17.0 + 0.15 * frac
                val pt = E2eGeo.destinationPoint(center.lat, center.lng, brg, 28.0 * frac)
                val vp = Viewport(Mercator.lonToX(pt.lng), Mercator.latToY(pt.lat), z, 1280, 720, 1f, bearingDeg = brg, pitchDeg = 0f, tiltDensity = 1f)
                val overlays = MapOverlays(player = PlayerMarker(pt.lat, pt.lng, 4f, brg.toFloat(), 14f))
                val canvas = E2eRecordingCanvas(bmp, matcher)
                renderer.draw(canvas, vp, overlays, false)
                val labels = canvas.toCapture().labels
                assertTrue(labels.isNotEmpty(), "F7-01 frame $f rendered 0 labels")
                // Track stability of labels in interior [200..1080, 120..600]
                anchorVisibility.add(labels.any { it.cx in 350f..930f && it.cy in 160f..560f })
            }
            val elapsedMs = (System.nanoTime() - tStart) / 1_000_000L
            assertTrue(elapsedMs < 8_000L, "F7-01 120-frame curved draw exceeded CPU budget: ${elapsedMs}ms")
            val toggles = (1 until anchorVisibility.size).count { anchorVisibility[it] != anchorVisibility[it - 1] }
            assertTrue(toggles <= 1, "F7-01 interior labels flickered ($toggles toggles)")
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun e2e_f7_02_arrowObstacleAvoidancePreservedDuring60HzGliding() {
        val start = LatLng(48.8560, 2.3522)
        val mid = LatLng(48.8570, 2.3522)
        val end = LatLng(48.8580, 2.3522)
        val side = E2eGeo.offsetPoint(mid.lat, mid.lng, 120.0, 0.0)
        val vtKey = E2eGeo.tileKeyAt(mid.lat, mid.lng)
        val tiles = MvtRoadTileBuilder.buildTiles(
            listOf(vtKey),
            places = listOf(
                MvtRoadTileBuilder.PlaceSpec("Central Ave", mid.lat, mid.lng, "city", rank = 1),
                MvtRoadTileBuilder.PlaceSpec("Side Town", side.lat, side.lng, "town", rank = 2),
            ),
        )
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val engine = MapEngine(env.app, network.client()).apply { clearCache() }
        val invalidations = AtomicInteger(0)
        val renderer = MapRenderer(engine, RenderProfile.PHONE, density = 1f, pixelRatioOverride = 1f) { invalidations.incrementAndGet() }
        val matcher = E2eIconMatcher(engine.atlas(TexturePack.ORIGINAL))
        val bmp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            val vpFixed = Viewport(Mercator.lonToX(mid.lng), Mercator.latToY(mid.lat), 17.0, 1080, 1920, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
            awaitLabelsReady(renderer, vpFixed, MapOverlays.EMPTY, invalidations)

            // Mode B (Follow OFF): arrow glides right through the label at mid
            for (f in 0 until 90) {
                val frac = f / 89.0
                val pLat = start.lat + (end.lat - start.lat) * frac
                val overlays = MapOverlays(player = PlayerMarker(pLat, mid.lng, 4f, 0f, 12f))
                val canvas = E2eRecordingCanvas(bmp, matcher)
                renderer.draw(canvas, vpFixed, overlays, false)
                val cap = canvas.toCapture()
                val arrow = cap.arrow!!
                val half = arrow.sizePx / 2f
                for (l in cap.labels) {
                    val intersects = l.right > arrow.screenX - half && l.left < arrow.screenX + half &&
                        l.bottom > arrow.screenY - half && l.top < arrow.screenY + half
                    assertFalse(intersects, "F7-02 Mode B frame $f label $l occluded player arrow $arrow")
                }
                assertTrue(cap.labels.any { it.cx > arrow.screenX + 60f }, "F7-02 Mode B frame $f dropped adjacent Side Town label")
            }

            // Mode A (Follow ON): forwardLookCenter tracks player with pitch
            for (f in 0 until 90) {
                val frac = f / 89.0
                val pLat = start.lat + (end.lat - start.lat) * frac
                val center = Viewport.forwardLookCenter(Mercator.lonToX(mid.lng), Mercator.latToY(pLat), 17.0, 1920, 1f, 0.0, 0.18)
                val vpFollow = Viewport(center.x, center.y, 17.0, 1080, 1920, 1f, bearingDeg = 0.0, pitchDeg = 38f, tiltDensity = 1f)
                val overlays = MapOverlays(player = PlayerMarker(pLat, mid.lng, 4f, 0f, 12f))
                val canvas = E2eRecordingCanvas(bmp, matcher)
                renderer.draw(canvas, vpFollow, overlays, false)
                val cap = canvas.toCapture()
                val arrow = cap.arrow!!
                val half = arrow.sizePx / 2f
                for (l in cap.labels) {
                    val intersects = l.right > arrow.screenX - half && l.left < arrow.screenX + half &&
                        l.bottom > arrow.screenY - half && l.top < arrow.screenY + half
                    assertFalse(intersects, "F7-02 Mode A frame $f label $l occluded player arrow $arrow")
                }
            }
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun e2e_f7_03_postTiltSplitScreenClippingAndCarBudgetDuring60HzGliding() {
        val center = LatLng(48.8566, 2.3522)
        val vpLhd0 = Viewport(
            Mercator.lonToX(center.lng), Mercator.latToY(center.lat), 17.0, 1280, 720, 1f,
            bearingDeg = 345.0, pitchDeg = 38f, focalX = 388.0, focalY = 388.0,
            visLeft = 16.0, visTop = 96.0, visRight = 760.0, visBottom = 680.0, tiltDensity = 1f,
        )
        val places = ArrayList<MvtRoadTileBuilder.PlaceSpec>()
        // 30 high-rank labels in obscured right pane [820..1220]
        for (i in 0 until 30) {
            val pre = vpLhd0.inverseTilt(830.0 + (i % 5) * 75.0, 150.0 + (i / 5) * 80.0)
            val w = vpLhd0.screenToWorld(pre.x, pre.y)
            places.add(MvtRoadTileBuilder.PlaceSpec("Obs_$i", Mercator.yToLat(w.y), Mercator.xToLon(w.x), "city", rank = i + 1))
        }
        // 12 visible labels inside [60..700, 140..620]
        for (i in 0 until 12) {
            val pre = vpLhd0.inverseTilt(90.0 + (i % 3) * 230.0, 160.0 + (i / 3) * 120.0)
            val w = vpLhd0.screenToWorld(pre.x, pre.y)
            places.add(MvtRoadTileBuilder.PlaceSpec("Vis_$i", Mercator.yToLat(w.y), Mercator.xToLon(w.x), "town", rank = 100 + i))
        }

        val vtKey = E2eGeo.tileKeyAt(center.lat, center.lng)
        val gridKeys = (-1..1).flatMap { dy -> (-1..1).map { dx -> TileKey(14, vtKey.x + dx, vtKey.y + dy) } }
        val tiles = MvtRoadTileBuilder.buildTiles(gridKeys, places = places)
        val network = E2eMockNetwork(tiles = tiles.toMutableMap())
        val engine = MapEngine(env.app, network.client()).apply { clearCache() }
        val invalidations = AtomicInteger(0)
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) { invalidations.incrementAndGet() }
        val matcher = E2eIconMatcher(engine.atlas(TexturePack.ORIGINAL))
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        try {
            awaitLabelsReady(renderer, vpLhd0, MapOverlays.EMPTY, invalidations)
            for (f in 0 until 60) {
                val brg = E2eGeo.normalize360(345.0 + 45.0 * (f / 59.0))
                val vp = Viewport(
                    Mercator.lonToX(center.lng), Mercator.latToY(center.lat), 17.0, 1280, 720, 1f,
                    bearingDeg = brg, pitchDeg = 38f, focalX = 388.0, focalY = 388.0,
                    visLeft = 16.0, visTop = 96.0, visRight = 760.0, visBottom = 680.0, tiltDensity = 1f,
                )
                val canvas = E2eRecordingCanvas(bmp, matcher)
                renderer.draw(canvas, vp, MapOverlays.EMPTY, false)
                val drawn = canvas.toCapture().labels
                assertTrue(drawn.size >= 6, "F7-03 frame $f obscured labels starved CAR visible labels: ${drawn.size}")
                for (d in drawn) {
                    assertTrue(d.right >= 15f && d.left <= 761f, "F7-03 frame $f label spilled horizontally outside LHD [16..760]: $d")
                    assertTrue(d.bottom >= 95f && d.top <= 681f, "F7-03 frame $f label spilled vertically outside LHD [96..680]: $d")
                }
            }
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }
}
