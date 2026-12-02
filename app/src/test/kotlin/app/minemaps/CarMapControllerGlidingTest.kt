package app.minemaps

import android.Manifest
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.car.app.HandshakeInfo
import androidx.car.app.OnDoneCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.serialization.Bundleable
import androidx.car.app.testing.ScreenController
import androidx.car.app.testing.TestCarContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import app.minemaps.car.AtlasItemIcons
import app.minemaps.car.CarMapController
import app.minemaps.car.InvalidateScheduler
import app.minemaps.car.MapScreen
import app.minemaps.car.NavScreen
import app.minemaps.data.AppLanguage
import app.minemaps.data.ArrowColors
import app.minemaps.data.Camera
import app.minemaps.data.MapStateRepository
import app.minemaps.data.NavigationMode
import app.minemaps.data.SavedPlace
import app.minemaps.data.SavedPlacesRepository
import app.minemaps.data.SettingsRepository
import app.minemaps.engine.art.TextureAtlas
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.geo.AngleMath
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.routing.RouteTracker
import app.minemaps.map.PlayerMarker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarMapControllerGlidingTest {

    private lateinit var app: MineMapsApp
    private val containers = ArrayList<AppContainer>()
    private val controllers = ArrayList<CarMapController>()
    private val surfaces = ArrayList<RecordingSurface>()
    private val scopes = ArrayList<CoroutineScope>()
    private val tempDirs = ArrayList<java.nio.file.Path>()
    private var lastElapsedNs = 0L
    private var lastWallMs = 0L

    @Before
    fun setUp() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        app = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val lm = app.getSystemService(LocationManager::class.java)!!
        Shadows.shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        lastElapsedNs = SystemClock.elapsedRealtimeNanos()
        lastWallMs = System.currentTimeMillis()
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.release() } }
        controllers.clear()
        surfaces.forEach { runCatching { it.release() } }
        surfaces.clear()
        containers.forEach { c -> runCatching { c.appScope.cancel() } }
        containers.clear()
        scopes.forEach { runCatching { it.cancel() } }
        scopes.clear()
        tempDirs.forEach { dir -> runCatching { dir.toFile().deleteRecursively() } }
        tempDirs.clear()
        ShadowChoreographer.reset()
    }

    // --- Minimal protobuf / MVT + OSRM helpers ---

    private class Pb {
        private val out = ByteArrayOutputStream()
        fun uint(field: Int, v: Long) {
            tag(field, 0)
            varint(v)
        }
        fun sint(field: Int, v: Int) = uint(field, ((v shl 1) xor (v shr 31)).toLong() and 0xFFFFFFFFL)
        fun str(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))
        fun bytes(field: Int, b: ByteArray) {
            tag(field, 2)
            varint(b.size.toLong())
            out.write(b)
        }
        fun packed(field: Int, vs: List<Int>) {
            val sub = Pb()
            for (v in vs) sub.varint(v.toLong() and 0xFFFFFFFFL)
            bytes(field, sub.toBytes())
        }
        private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        private fun varint(v0: Long) {
            var v = v0
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write((v.toInt() and 0x7F) or 0x80)
                v = v ushr 7
            }
        }
        fun toBytes(): ByteArray = out.toByteArray()
    }

    private fun zig(n: Int): Int = (n shl 1) xor (n shr 31)
    private fun cmd(id: Int, count: Int): Int = (id and 7) or (count shl 3)

    private data class RoadSpec(
        val roadClass: String,
        val pointsPx: List<Pair<Int, Int>>,
        val oneway: Int? = null,
    )

    private fun buildMvtTile(roads: List<RoadSpec>): ByteArray {
        val tile = Pb()
        if (roads.isNotEmpty()) {
            val layer = Pb()
            layer.uint(15, 2)
            layer.str(1, "transportation")
            val keys = listOf("class", "oneway")
            val values = ArrayList<ByteArray>()
            var id = 1L
            for (r in roads) {
                val clsIdx = values.size
                values.add(Pb().apply { str(1, r.roadClass) }.toBytes())
                val tags = mutableListOf(0, clsIdx)
                if (r.oneway != null) {
                    val owIdx = values.size
                    values.add(Pb().apply { sint(6, r.oneway) }.toBytes())
                    tags.add(1)
                    tags.add(owIdx)
                }
                val geom = ArrayList<Int>()
                var curX = 0
                var curY = 0
                r.pointsPx.forEachIndexed { idx, (px, py) ->
                    if (idx == 0) geom.add(cmd(1, 1)) else if (idx == 1) geom.add(cmd(2, r.pointsPx.size - 1))
                    geom.add(zig(px - curX))
                    geom.add(zig(py - curY))
                    curX = px
                    curY = py
                }
                val f = Pb()
                f.uint(1, id++)
                f.packed(2, tags)
                f.uint(3, 2L)
                f.packed(4, geom)
                layer.bytes(2, f.toBytes())
            }
            for (k in keys) layer.str(3, k)
            for (v in values) layer.bytes(4, v)
            layer.uint(5, 4096)
            tile.bytes(3, layer.toBytes())
        }
        return tile.toBytes()
    }

    private fun roadTileAtZ14(lat: Double, lon: Double, pointsPx: List<Pair<Int, Int>>, roadClass: String = "secondary"): Pair<TileKey, ByteArray> {
        val n = 1 shl 14
        val tx = ((Mercator.lonToX(lon) * n).toInt()).coerceIn(0, n - 1)
        val ty = ((Mercator.latToY(lat) * n).toInt()).coerceIn(0, n - 1)
        return TileKey(14, tx, ty) to buildMvtTile(listOf(RoadSpec(roadClass, pointsPx)))
    }

    private fun latLonFromZ14Px(key: TileKey, px: Double, py: Double): LatLng {
        val n = (1 shl key.z).toDouble()
        val wx = (key.x + px / 4096.0) / n
        val wy = (key.y + py / 4096.0) / n
        return LatLng(Mercator.yToLat(wy), Mercator.xToLon(wx))
    }

    private fun encodePolyline5(points: List<LatLng>): String {
        val sb = StringBuilder()
        var prevLat = 0
        var prevLon = 0
        fun encodeVal(v0: Int) {
            var v = if (v0 < 0) (v0 shl 1).inv() else (v0 shl 1)
            while (v >= 0x20) {
                sb.append(((0x20 or (v and 0x1F)) + 63).toChar())
                v = v shr 5
            }
            sb.append((v + 63).toChar())
        }
        for (p in points) {
            val latE5 = Math.round(p.lat * 1e5).toInt()
            val lonE5 = Math.round(p.lng * 1e5).toInt()
            encodeVal(latE5 - prevLat)
            encodeVal(lonE5 - prevLon)
            prevLat = latE5
            prevLon = lonE5
        }
        return sb.toString()
    }

    private fun polylineLengthMeters(points: List<LatLng>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += RouteTracker.metersBetween(points[i - 1].lat, points[i - 1].lng, points[i].lat, points[i].lng)
        }
        return total
    }

    private fun bearingDeg(a: LatLng, b: LatLng): Float {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lng - a.lng)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return AngleMath.normalizeDeg(Math.toDegrees(atan2(y, x))).toFloat()
    }

    private fun offsetLatLon(lat: Double, lon: Double, northM: Double, eastM: Double): LatLng {
        val dLat = northM / 111_320.0
        val dLon = eastM / (111_320.0 * cos(Math.toRadians(lat)))
        return LatLng(lat + dLat, lon + dLon)
    }

    // --- Network + AppContainer + RecordingSurface helpers ---

    private inner class FakeCarNet(
        private val tiles: Map<TileKey, ByteArray> = emptyMap(),
        private val routePoints: List<LatLng> = emptyList(),
    ) {
        @Volatile
        var offline: Boolean = false
        val pbfRequests = ConcurrentHashMap<TileKey, AtomicInteger>()

        fun pbfCount(key: TileKey): Int = pbfRequests[key]?.get() ?: 0

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                if (offline) throw IOException("offline")
                when {
                    host == "router.project-osrm.org" -> {
                        val pts = if (routePoints.isNotEmpty()) routePoints else listOf(LatLng(51.5, -0.12), LatLng(51.502, -0.12))
                        val geom = encodePolyline5(pts)
                        val start = pts.first()
                        val end = pts.last()
                        val dist = polylineLengthMeters(pts)
                        val dur = max(1.0, dist / 15.0)
                        val json = """
                            {"code":"Ok","routes":[{"geometry":"$geom","distance":$dist,"duration":$dur,"legs":[{"steps":[
                              {"maneuver":{"location":[${start.lng},${start.lat}],"type":"depart"},"name":"Curve Rd","distance":$dist,"duration":$dur},
                              {"maneuver":{"location":[${end.lng},${end.lat}],"type":"arrive"},"name":"Curve Rd","distance":0.0,"duration":0.0}
                            ]}]}]}
                        """.trimIndent()
                        Response.Builder()
                            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(json.toResponseBody("application/json".toMediaType())).build()
                    }
                    path.endsWith(".pbf") -> {
                        val m = Regex("""/(\d+)/(\d+)/(\d+)\.pbf$""").find(path)!!
                        val key = TileKey(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
                        pbfRequests.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                        val bytes = tiles[key] ?: ByteArray(0)
                        Response.Builder()
                            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(bytes.toResponseBody("application/x-protobuf".toMediaType())).build()
                    }
                    else -> {
                        Response.Builder()
                            .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"tiles":["https://test.invalid/{z}/{x}/{y}.pbf"],"minzoom":0,"maxzoom":14}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
            })
            .build()
    }

    private fun tempStore(name: String): DataStore<Preferences> {
        val dir = Files.createTempDirectory("mm-car-$name").also { tempDirs.add(it) }
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes.add(it) }
        return PreferenceDataStoreFactory.create(scope = s) { dir.resolve("$name.preferences_pb").toFile() }
    }

    private fun createContainer(
        net: FakeCarNet = FakeCarNet(),
        initialCamera: Camera? = null,
        dynamicDrivingZoom: Boolean = false,
        savedPlaces: List<SavedPlace> = emptyList(),
    ): AppContainer {
        app.container.appScope.cancel()
        val camStore = tempStore("cam")
        val setStore = tempStore("set")
        val placesStore = tempStore("places")
        runBlocking {
            if (initialCamera != null) MapStateRepository(camStore).persist(initialCamera)
            SettingsRepository(setStore).apply {
                setAutoUpdatePromptHandled(true)
                setPermissionAsked()
                setRationaleDismissed()
                setDynamicDrivingZoom(dynamicDrivingZoom)
                setNavigationMode(NavigationMode.STANDALONE)
            }
            val placesRepo = SavedPlacesRepository(placesStore)
            savedPlaces.forEach { placesRepo.add(it.name, it.lat, it.lon, it.icon, it.createdAt) }
        }
        val c = AppContainer(
            app = app,
            httpClientFactory = { net.client },
            cameraStore = camStore,
            settingsStore = setStore,
            savedPlacesStore = placesStore,
            isOnline = { !net.offline },
            startFeeders = false,
        )
        app.container = c
        containers.add(c)
        return c
    }

    private data class CarCapturedFrame(
        val timeMs: Long,
        val viewport: Viewport,
        val player: PlayerMarker?,
        val following: Boolean,
        val arrowScreenX: Float?,
        val arrowScreenY: Float?,
        val arrowScreenRotDeg: Float?,
    )

    private class CarRecordingCanvas(
        bmp: Bitmap,
        private val expectedArrowPixels: IntArray,
    ) : Canvas(bmp) {
        var arrowScreenX: Float? = null
        var arrowScreenY: Float? = null
        var arrowScreenRotDeg: Float? = null

        private val matrixStack = ArrayList<Matrix>()
        private var currentMatrix = Matrix()
        private val matrixVals = FloatArray(9)

        override fun save(): Int {
            matrixStack.add(Matrix(currentMatrix))
            return super.save()
        }

        override fun restore() {
            if (matrixStack.isNotEmpty()) currentMatrix = matrixStack.removeAt(matrixStack.lastIndex)
            super.restore()
        }

        override fun restoreToCount(saveCount: Int) {
            while (matrixStack.size >= saveCount && matrixStack.isNotEmpty()) {
                currentMatrix = matrixStack.removeAt(matrixStack.lastIndex)
            }
            super.restoreToCount(saveCount)
        }

        override fun translate(dx: Float, dy: Float) {
            currentMatrix.preTranslate(dx, dy)
            super.translate(dx, dy)
        }

        override fun rotate(degrees: Float) {
            currentMatrix.preRotate(degrees)
            super.rotate(degrees)
        }

        override fun scale(sx: Float, sy: Float) {
            currentMatrix.preScale(sx, sy)
            super.scale(sx, sy)
        }

        override fun concat(matrix: Matrix?) {
            if (matrix != null) currentMatrix.preConcat(matrix)
            super.concat(matrix)
        }

        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            super.drawBitmap(bitmap, src, dst, paint)
            if (bitmap.width == 16 && bitmap.height == 16 && bitmap.config == Bitmap.Config.ARGB_8888) {
                val px = IntArray(16 * 16)
                bitmap.getPixels(px, 0, 16, 0, 0, 16, 16)
                if (px.contentEquals(expectedArrowPixels)) {
                    val mapped = RectF(dst)
                    currentMatrix.mapRect(mapped)
                    arrowScreenX = mapped.centerX()
                    arrowScreenY = mapped.centerY()
                    currentMatrix.getValues(matrixVals)
                    val rotRad = atan2(matrixVals[Matrix.MSKEW_Y].toDouble(), matrixVals[Matrix.MSCALE_X].toDouble())
                    arrowScreenRotDeg = AngleMath.normalizeDeg(Math.toDegrees(rotRad)).toFloat()
                }
            }
        }
    }

    private class RecordingSurface(
        val widthPx: Int,
        val heightPx: Int,
        val dpi: Int,
        private val controller: CarMapController,
        private val expectedArrowPixels: IntArray,
    ) : Surface(SurfaceTexture(0)) {
        private var valid = true
        private val backing = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val frames = ArrayList<CarCapturedFrame>()
        private var activeCanvas: CarRecordingCanvas? = null

        override fun isValid(): Boolean = valid

        override fun lockCanvas(dirty: Rect?): Canvas {
            if (!valid) throw IllegalStateException("Surface invalid")
            return CarRecordingCanvas(backing, expectedArrowPixels).also { activeCanvas = it }
        }

        override fun unlockCanvasAndPost(canvas: Canvas) {
            val rec = activeCanvas ?: return
            activeCanvas = null
            val vp = controller.viewportForTest() ?: return
            frames.add(
                CarCapturedFrame(
                    timeMs = SystemClock.uptimeMillis(),
                    viewport = vp,
                    player = controller.playerMarkerForTest(),
                    following = controller.following.value,
                    arrowScreenX = rec.arrowScreenX,
                    arrowScreenY = rec.arrowScreenY,
                    arrowScreenRotDeg = rec.arrowScreenRotDeg,
                ),
            )
        }

        fun toSurfaceContainer(): SurfaceContainer = SurfaceContainer(this, widthPx, heightPx, dpi)

        override fun release() {
            valid = false
            if (!backing.isRecycled) backing.recycle()
            super.release()
        }
    }

    private fun pumpUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(condition(), "Timed out after ${timeoutMs}ms waiting for condition")
    }

    private fun advanceFrames(count: Int, stepMs: Long = 16L) {
        repeat(count) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        }
    }

    private inner class CarHarness(
        val container: AppContainer,
        widthPx: Int = 1024,
        heightPx: Int = 600,
        dpi: Int = 160,
        stableArea: Rect = Rect(0, 0, widthPx, heightPx),
        visibleArea: Rect = Rect(0, 0, widthPx, heightPx),
    ) {
        val testCarContext: TestCarContext = TestCarContext.createCarContext(app).apply {
            updateHandshakeInfo(HandshakeInfo("test", 7))
        }
        val engine = runBlocking { container.engine.await() }
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes.add(it) }
        val controller = CarMapController(testCarContext, container, controllerScope).also { controllers.add(it) }
        val arrowPixels: IntArray = TextureAtlas.tintIcon(
            engine.atlas(TexturePack.ORIGINAL).icon("player")!!,
            ArrowColors.DEFAULT,
        )
        var surface = RecordingSurface(widthPx, heightPx, dpi, controller, arrowPixels).also { surfaces.add(it) }

        init {
            controller.onSessionStarted()
            controller.onSurfaceAvailable(surface.toSurfaceContainer())
            controller.onVisibleAreaChanged(visibleArea)
            controller.onStableAreaChanged(stableArea)
            val shadowLm = Shadows.shadowOf(app.getSystemService(LocationManager::class.java)!!)
            pumpUntil {
                @Suppress("DEPRECATION")
                shadowLm.requestLocationUpdateListeners.isNotEmpty() && surface.frames.isNotEmpty()
            }
        }

        fun injectGps(
            lat: Double,
            lon: Double,
            bearingDeg: Float?,
            speedMps: Float?,
            accuracyM: Float = 4f,
            directListener: Boolean = false,
            awaitState: Boolean = true,
        ) {
            val eNs = max(SystemClock.elapsedRealtimeNanos(), lastElapsedNs + 1_000_000L).also { lastElapsedNs = it }
            val wMs = max(System.currentTimeMillis(), lastWallMs + 1L).also { lastWallMs = it }
            val loc = Location(LocationManager.GPS_PROVIDER).apply {
                latitude = lat
                longitude = lon
                accuracy = accuracyM
                if (bearingDeg != null) bearing = bearingDeg
                if (speedMps != null) speed = speedMps
                elapsedRealtimeNanos = eNs
                time = wMs
            }
            val lm = app.getSystemService(LocationManager::class.java)!!
            val shadowLm = Shadows.shadowOf(lm)
            if (directListener) {
                @Suppress("DEPRECATION")
                val listeners = shadowLm.requestLocationUpdateListeners.toList()
                assertTrue(listeners.isNotEmpty(), "No location listeners registered")
                listeners.forEach { it.onLocationChanged(Location(loc)) }
            } else {
                shadowLm.simulateLocation(loc)
            }
            if (awaitState) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                var spins = 0
                while (System.nanoTime() < deadline) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    val cur = container.location.state.replayCache.lastOrNull()?.location
                    if (cur != null && cur.elapsedRealtimeNanos == eNs) return
                    if (++spins > 15) {
                        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                    }
                    Thread.sleep(4)
                }
                assertTrue(false, "GPS fix $eNs not delivered")
            } else {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    private fun assertArrowToViewportCoherence(frame: CarCapturedFrame, label: String = "") {
        val p = assertNotNull(frame.player, "Missing player on frame $label")
        val ax = assertNotNull(frame.arrowScreenX, "Missing drawn arrow X on frame $label")
        val ay = assertNotNull(frame.arrowScreenY, "Missing drawn arrow Y on frame $label")
        val raw = frame.viewport.worldToScreen(Mercator.lonToX(p.lon), Mercator.latToY(p.lat))
        val expected = frame.viewport.projectTilt(raw.x, raw.y)
        val err = kotlin.math.hypot(expected.x - ax, expected.y - ay)
        assertTrue(
            err <= 1.0,
            "Arrow-camera mismatch ${err}px on $label (expected=(${expected.x},${expected.y}), drawn=($ax,$ay), pitch=${frame.viewport.pitchDeg}, bearing=${frame.viewport.bearingDeg})",
        )
    }

    // --- Test 1 ---

    @Test
    fun activeCurvedRouteEmitsCoherent60HzPlayerAndFollowCameraAcrossNorth() {
        val baseLat = 51.500
        val baseLon = -0.120
        val route = listOf(
            offsetLatLon(baseLat, baseLon, 0.0, 20.0),
            offsetLatLon(baseLat, baseLon, 45.0, 6.0),
            offsetLatLon(baseLat, baseLon, 90.0, 4.0),
            offsetLatLon(baseLat, baseLon, 130.0, 18.0),
            offsetLatLon(baseLat, baseLon, 155.0, 58.0),
            offsetLatLon(baseLat, baseLon, 175.0, 110.0),
            offsetLatLon(baseLat, baseLon, 192.0, 165.0),
        )
        val c = createContainer(FakeCarNet(routePoints = route))
        val h = CarHarness(c)

        h.injectGps(route[0].lat, route[0].lng, bearingDeg(route[0], route[1]), 14f)
        c.navigation.startNavigation(route.last().lat, route.last().lng, "North Curve")
        pumpUntil { c.navigation.activePlan.value != null }
        advanceFrames(35)
        val startIdx = h.surface.frames.size

        for (i in 1 until route.size) {
            val brg = bearingDeg(route[i - 1], route[i])
            h.injectGps(route[i].lat, route[i].lng, brg, 15f)
            advanceFrames(62)
        }

        val gliding = h.surface.frames.subList(startIdx, h.surface.frames.size)
        assertTrue(gliding.size >= 150, "Expected continuous ~60Hz frames across 6 GPS windows, got ${gliding.size}")

        var crossedNorth = false
        for (i in gliding.indices) {
            val f = gliding[i]
            assertTrue(f.following)
            assertArrowToViewportCoherence(f, "route-$i")
            if (i > 0) {
                val dt = f.timeMs - gliding[i - 1].timeMs
                assertTrue(dt in 1L..32L, "Frame dt=$dt out of 60Hz range at $i")
                val dCamBrg = abs(AngleMath.shortestDeltaDeg(gliding[i - 1].viewport.bearingDeg, f.viewport.bearingDeg))
                assertTrue(dCamBrg <= 12.0, "Bearing discontinuity ${dCamBrg}deg at frame $i")
                val prevB = gliding[i - 1].viewport.bearingDeg
                val curB = f.viewport.bearingDeg
                if (prevB > 330.0 && curB < 30.0) crossedNorth = true
            }
        }
        assertTrue(crossedNorth, "Expected smooth camera bearing wrap across North (350->0->70)")
        val settled = gliding.last()
        assertEquals(38f, settled.viewport.pitchDeg, 1.5f)
        val ax = settled.arrowScreenX!!
        val ay = settled.arrowScreenY!!
        assertEquals(512f, ax, 2.0f)
        assertTrue(ay > 300f && ay < 580f, "Expected forward-look lower-center anchor, got ay=$ay")
    }

    // --- Test 2 ---

    @Test
    fun cachedZ14FreeDrivingRoadFollowsCurveAndSurvivesMemoryTrim() {
        val originLat = 51.505
        val originLon = -0.115
        val roadPx = listOf(
            1800 to 2400,
            1818 to 2350,
            1846 to 2305,
            1886 to 2268,
            1935 to 2244,
            1988 to 2232,
        )
        val (key, bytes) = roadTileAtZ14(originLat, originLon, roadPx, roadClass = "secondary")
        val p0 = latLonFromZ14Px(key, 1800.0, 2400.0)
        val p1 = latLonFromZ14Px(key, 1846.0, 2305.0)
        val p2 = latLonFromZ14Px(key, 1935.0, 2244.0)
        val pEnd = latLonFromZ14Px(key, 1988.0, 2232.0)

        val c = createContainer(FakeCarNet(tiles = mapOf(key to bytes)), initialCamera = Camera(p0.lat, p0.lng, 16.0, 0.0))
        val engine = runBlocking { c.engine.await() }

        runBlocking { engine.warmRoadsAt(Mercator.lonToX(p0.lng), Mercator.latToY(p0.lat)) }
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertTrue(engine.roadCache.hasTile(key), "z=14 road network must survive critical memory trim")

        val h = CarHarness(c)
        assertNull(c.navigation.activePlan.value)

        h.injectGps(p0.lat, p0.lng, bearingDeg(p0, latLonFromZ14Px(key, 1818.0, 2350.0)), 14f)
        advanceFrames(35)
        val startIdx = h.surface.frames.size

        h.injectGps(p1.lat, p1.lng, bearingDeg(latLonFromZ14Px(key, 1818.0, 2350.0), p1), 14f)
        advanceFrames(62)
        h.injectGps(p2.lat, p2.lng, bearingDeg(latLonFromZ14Px(key, 1886.0, 2268.0), p2), 14f)
        advanceFrames(62)
        h.injectGps(pEnd.lat, pEnd.lng, bearingDeg(p2, pEnd), 14f)
        advanceFrames(62)

        val frames = h.surface.frames.subList(startIdx, h.surface.frames.size)
        assertTrue(frames.size >= 45, "Expected continuous 60Hz gliding on free-driving road, got ${frames.size}")

        val headings = frames.mapNotNull { it.player?.bearingDeg?.toDouble() }
        assertTrue(headings.any { it < 40.0 } && headings.any { it > 62.0 }, "Expected smooth curve heading transition, got $headings")
        frames.forEachIndexed { idx, f -> assertArrowToViewportCoherence(f, "z14-free-$idx") }
    }

    // --- Test 3 ---

    @Test
    fun unwarmedFreeDrivingRoadAutoWarmsViaEnsureRoadTileAndOffRoadFallsBackCleanly() {
        val originLat = 51.510
        val originLon = -0.105
        val roadPx = listOf(1000 to 3000, 1000 to 2000, 1000 to 1000)
        val (key, bytes) = roadTileAtZ14(originLat, originLon, roadPx, roadClass = "tertiary")
        val p0 = latLonFromZ14Px(key, 1000.0, 3000.0)
        val p1 = latLonFromZ14Px(key, 1000.0, 2100.0)
        val offRoad = offsetLatLon(p1.lat, p1.lng, 20.0, 120.0)

        val net = FakeCarNet(tiles = mapOf(key to bytes))
        val c = createContainer(net, initialCamera = Camera(p0.lat, p0.lng, 16.0, 0.0))
        val engine = runBlocking { c.engine.await() }
        assertFalse(engine.roadCache.hasTile(key), "Cache must start unwarmed")

        val h = CarHarness(c)
        h.injectGps(p0.lat, p0.lng, 0f, 12f)
        pumpUntil { engine.roadCache.hasTile(key) }
        assertTrue(net.pbfCount(key) >= 1, "Expected async fetch via ensureRoadTile")
        advanceFrames(35)

        h.injectGps(p1.lat, p1.lng, 0f, 12f)
        advanceFrames(45)
        val roadFramesCount = h.surface.frames.size
        assertTrue(roadFramesCount >= 20)

        h.injectGps(offRoad.lat, offRoad.lng, 85f, 10f)
        advanceFrames(50)

        val offRoadFrames = h.surface.frames.subList(roadFramesCount, h.surface.frames.size)
        assertTrue(offRoadFrames.isNotEmpty())
        offRoadFrames.forEachIndexed { idx, f -> assertArrowToViewportCoherence(f, "offroad-$idx") }
        val finalPlayer = assertNotNull(offRoadFrames.last().player)
        val distToOffRoad = RouteTracker.metersBetween(finalPlayer.lat, finalPlayer.lon, offRoad.lat, offRoad.lng)
        assertTrue(distToOffRoad < 12.0, "Off-road fallback should converge near offRoad fix, dist=$distToOffRoad")
    }

    // --- Test 4 ---

    @Test
    fun lhdAndRhdSplitScreenStableAreaCoherenceAndMidDriveSwitchUnderTilt() {
        val baseLat = 51.500
        val baseLon = -0.120
        // Stop the replay well short of arrival; the first two legs are normal driving fixes.
        val route = listOf(
            offsetLatLon(baseLat, baseLon, 0.0, 0.0),
            offsetLatLon(baseLat, baseLon, 13.0, 5.0),
            offsetLatLon(baseLat, baseLon, 22.0, 14.0),
            offsetLatLon(baseLat, baseLon, 160.0, 120.0),
        )
        val c = createContainer(FakeCarNet(routePoints = route))
        val lhdArea = Rect(360, 0, 1024, 600)
        val rhdArea = Rect(0, 0, 664, 600)

        val h = CarHarness(c, widthPx = 1024, heightPx = 600, dpi = 160, stableArea = lhdArea, visibleArea = lhdArea)
        h.injectGps(route[0].lat, route[0].lng, bearingDeg(route[0], route[1]), 14f)
        c.navigation.startNavigation(route.last().lat, route.last().lng, "Split")
        pumpUntil { c.navigation.activePlan.value != null }
        advanceFrames(62)

        h.injectGps(route[1].lat, route[1].lng, bearingDeg(route[1], route[2]), 14f)
        advanceFrames(35)

        val lhdSettled = h.surface.frames.last()
        assertEquals(38f, lhdSettled.viewport.pitchDeg, 1.5f)
        assertEquals(692f, lhdSettled.arrowScreenX!!, 2.0f)
        assertTrue(lhdSettled.arrowScreenY!! > lhdArea.exactCenterY())

        val switchIdx = h.surface.frames.size
        h.controller.onVisibleAreaChanged(rhdArea)
        h.controller.onStableAreaChanged(rhdArea)
        h.injectGps(route[2].lat, route[2].lng, bearingDeg(route[2], route[3]), 14f)
        advanceFrames(40)

        val rhdFrames = h.surface.frames.subList(switchIdx, h.surface.frames.size)
        val rhdPoses = rhdFrames.mapNotNull { frame -> frame.player?.let { LatLng(it.lat, it.lon) } }.distinct()
        assertTrue(rhdPoses.size >= 15, "Expected at least 15 distinct glide positions after switching panes, got ${rhdPoses.size}")
        h.surface.frames.forEachIndexed { idx, f ->
            if (f.player != null) assertArrowToViewportCoherence(f, "split-lhd-rhd-$idx")
        }
        val rhdSettled = rhdFrames.last()
        assertEquals(332f, rhdSettled.arrowScreenX!!, 2.0f)
        assertTrue(rhdSettled.arrowScreenY!! > rhdArea.exactCenterY() && rhdSettled.arrowScreenY < rhdArea.bottom)
    }

    // --- Test 5 ---

    @Test
    fun highDpiSplitScreenStableAreaCoherenceUnderTilt() {
        val baseLat = 51.500
        val baseLon = -0.120
        val route = listOf(
            offsetLatLon(baseLat, baseLon, 0.0, 0.0),
            offsetLatLon(baseLat, baseLon, 35.0, 12.0),
            offsetLatLon(baseLat, baseLon, 70.0, 30.0),
            offsetLatLon(baseLat, baseLon, 105.0, 55.0),
            offsetLatLon(baseLat, baseLon, 140.0, 85.0),
        )
        val c = createContainer(FakeCarNet(routePoints = route))
        val area = Rect(440, 20, 1260, 700)
        val h = CarHarness(c, widthPx = 1280, heightPx = 720, dpi = 320, stableArea = area, visibleArea = area)
        h.injectGps(route[0].lat, route[0].lng, bearingDeg(route[0], route[1]), 14f)
        c.navigation.startNavigation(route.last().lat, route.last().lng, "HiDPI")
        pumpUntil { c.navigation.activePlan.value != null }
        advanceFrames(62)

        h.injectGps(route[1].lat, route[1].lng, bearingDeg(route[1], route[2]), 14f)
        advanceFrames(62)
        h.injectGps(route[2].lat, route[2].lng, bearingDeg(route[2], route[3]), 14f)
        advanceFrames(62)
        h.injectGps(route[3].lat, route[3].lng, bearingDeg(route[3], route[4]), 14f)
        advanceFrames(45)

        val playerFrames = h.surface.frames.filter { it.player != null }
        assertTrue(playerFrames.size >= 40, "Expected >=40 player frames, got ${playerFrames.size}")
        playerFrames.forEachIndexed { idx, f ->
            assertEquals(2.0f, f.viewport.pixelRatio, 0.01f)
            assertEquals(2.0f, f.viewport.tiltDensity, 0.01f)
            assertArrowToViewportCoherence(f, "hidpi-$idx")
        }
        val settled = playerFrames.last()
        assertEquals(38f, settled.viewport.pitchDeg, 1.5f)
        assertEquals(850f, settled.arrowScreenX!!, 2.5f)
        assertTrue(settled.arrowScreenY!! in area.exactCenterY()..area.bottom.toFloat())
    }

    // --- Test 6 ---

    @Test
    fun convergenceIdleAndStationaryJitterProduceZeroRunawayDraws() {
        val baseLat = 51.500
        val baseLon = -0.120
        val c = createContainer(FakeCarNet(), initialCamera = Camera(baseLat, baseLon, 16.5, 0.0))
        val h = CarHarness(c)

        val pMove = offsetLatLon(baseLat, baseLon, 25.0, 0.0)
        h.injectGps(baseLat, baseLon, 0f, 8f)
        advanceFrames(35)
        h.injectGps(pMove.lat, pMove.lng, 0f, 8f)
        advanceFrames(45)
        assertTrue(h.surface.frames.last().viewport.pitchDeg >= 30f, "Expected driving pitch before stop")

        // Red light stop (rw06): speedMps = 0f -> pitch settles cleanly to 0f by 46 frames (~736ms) and frame loop goes idle.
        h.injectGps(pMove.lat, pMove.lng, 0f, 0f)
        advanceFrames(46)
        assertEquals(0f, h.controller.viewportForTest()!!.pitchDeg, 0.01f, "rw06: pitch should settle cleanly to 0f")
        pumpUntil { !h.controller.isFrameLoopActiveForTest() }
        val settledFrameCount = h.surface.frames.size
        assertFalse(h.controller.isFrameLoopActiveForTest(), "Frame loop must go idle after convergence")

        advanceFrames(32)
        assertEquals(settledFrameCount, h.surface.frames.size, "Expected 0 draws during converged idle window")

        val j1 = offsetLatLon(pMove.lat, pMove.lng, 0.6, 0.4)
        val j2 = offsetLatLon(pMove.lat, pMove.lng, -0.5, 0.3)
        h.injectGps(j1.lat, j1.lng, 45f, 0.1f, accuracyM = 10f)
        advanceFrames(35)
        h.injectGps(j2.lat, j2.lng, 90f, 0.1f, accuracyM = 10f)
        pumpUntil { !h.controller.isFrameLoopActiveForTest() }

        val countAfterJitter = h.surface.frames.size
        advanceFrames(32)
        assertEquals(countAfterJitter, h.surface.frames.size, "Expected 0 runaway draws after jitter window")
        assertFalse(h.controller.isFrameLoopActiveForTest())
    }

    // --- Test 7 ---

    @Test
    fun onSessionStoppedPausesCompletelyAndOnSessionStartedResumesCleanly() {
        val baseLat = 51.500
        val baseLon = -0.120
        val c = createContainer(FakeCarNet(), initialCamera = Camera(baseLat, baseLon, 16.0, 0.0))
        val h = CarHarness(c)

        h.injectGps(baseLat, baseLon, 0f, 10f)
        advanceFrames(35)

        h.controller.onSessionStopped()
        assertFalse(h.controller.isFrameLoopActiveForTest())
        val stoppedCount = h.surface.frames.size

        val next = offsetLatLon(baseLat, baseLon, 40.0, 0.0)
        h.injectGps(next.lat, next.lng, 0f, 12f, awaitState = false)
        advanceFrames(60)
        assertEquals(stoppedCount, h.surface.frames.size, "Stopped session must emit 0 renders")

        h.controller.onSurfaceDestroyed(h.surface.toSurfaceContainer())
        val newSurface = RecordingSurface(1024, 600, 160, h.controller, h.arrowPixels).also { surfaces.add(it) }
        h.surface = newSurface
        h.controller.onSurfaceAvailable(newSurface.toSurfaceContainer())
        h.controller.onSessionStarted()

        val resumed = offsetLatLon(baseLat, baseLon, 80.0, 10.0)
        h.injectGps(resumed.lat, resumed.lng, 10f, 12f)
        advanceFrames(45)

        assertTrue(newSurface.frames.size >= 15, "Resumed session should render continuously")
        newSurface.frames.filter { it.player != null }.forEachIndexed { idx, f ->
            assertArrowToViewportCoherence(f, "resumed-$idx")
        }
    }

    // --- Test 8 ---

    @Test
    fun releaseStopsAllRenderingResetsSmootherAndIgnoresSubsequentCallbacks() {
        val baseLat = 51.500
        val baseLon = -0.120
        val c = createContainer(FakeCarNet(), initialCamera = Camera(baseLat, baseLon, 16.0, 0.0))
        val h = CarHarness(c)

        h.injectGps(baseLat, baseLon, 0f, 10f)
        advanceFrames(35)
        assertNotNull(h.controller.playerMarkerForTest())

        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        c.location.refresh()
        pumpUntil { h.controller.playerMarkerForTest() == null }
        advanceFrames(10)
        assertNull(h.controller.playerMarkerForTest(), "Permission loss must clear playerMarkerForTest()")

        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        c.location.refresh()
        advanceFrames(35)
        h.injectGps(baseLat, baseLon, 20f, 10f)
        advanceFrames(15)
        assertNotNull(h.controller.playerMarkerForTest())

        h.controller.release()
        assertFalse(h.controller.isFrameLoopActiveForTest())
        assertNull(h.controller.playerMarkerForTest())
        val releaseFrameCount = h.surface.frames.size

        h.controller.onVisibleAreaChanged(Rect(100, 0, 1024, 600))
        h.controller.onStableAreaChanged(Rect(100, 0, 1024, 600))
        h.controller.onScroll(50f, 50f)
        h.controller.onFling(300f, 0f)
        h.controller.onScale(500f, 300f, 1.4f)
        h.controller.zoomIn()
        h.controller.zoomOut()
        h.controller.recenter()
        h.controller.showPlace(51.51, -0.11, "Cafe")
        h.controller.flyTo(51.52, -0.10)
        h.controller.onNightChanged(true)
        h.controller.onSurfaceAvailable(h.surface.toSurfaceContainer())
        h.controller.onSessionStarted()
        h.injectGps(baseLat + 0.001, baseLon, 0f, 5f, awaitState = false)
        advanceFrames(30)

        assertEquals(releaseFrameCount, h.surface.frames.size, "No frames may be drawn after release()")
        assertNull(h.controller.playerMarkerForTest())
    }

    // --- Test 9 ---

    @Test
    fun onScrollAndOnFlingDisengageFollowWhilePreservingRoadGlidingAndCleanRecenter() {
        val originLat = 51.500
        val originLon = -0.120
        val roadPx = listOf(1000 to 3400, 1000 to 3330, 1000 to 3260)
        val (key, bytes) = roadTileAtZ14(originLat, originLon, roadPx)
        val p0 = latLonFromZ14Px(key, 1000.0, 3400.0)
        val p1 = latLonFromZ14Px(key, 1000.0, 3330.0)
        val p2 = latLonFromZ14Px(key, 1000.0, 3260.0)

        val c = createContainer(FakeCarNet(tiles = mapOf(key to bytes)), initialCamera = Camera(p0.lat, p0.lng, 16.0, 0.0))
        val engine = runBlocking { c.engine.await() }
        runBlocking { engine.warmRoadsAt(Mercator.lonToX(p0.lng), Mercator.latToY(p0.lat)) }

        val h = CarHarness(c)
        h.injectGps(p0.lat, p0.lng, 0f, 12f)
        advanceFrames(35)
        assertTrue(h.controller.following.value)

        h.controller.onScroll(-140f, 90f)
        h.controller.onFling(500f, -200f)
        assertFalse(h.controller.following.value)

        val nonFollowStart = h.surface.frames.size
        h.injectGps(p1.lat, p1.lng, 0f, 12f)
        advanceFrames(55)
        val nonFollowFrames = h.surface.frames.subList(nonFollowStart, h.surface.frames.size)
        assertTrue(nonFollowFrames.size >= 25)
        assertTrue(nonFollowFrames.all { !it.following })
        val firstLat = nonFollowFrames.first().player!!.lat
        val lastLat = nonFollowFrames.last().player!!.lat
        assertTrue(lastLat > firstLat, "Player arrow must keep gliding along road while unfollowed ($firstLat -> $lastLat)")
        nonFollowFrames.forEachIndexed { idx, f -> assertArrowToViewportCoherence(f, "unfollow-$idx") }

        h.controller.recenter()
        assertTrue(h.controller.following.value)
        h.injectGps(p2.lat, p2.lng, 0f, 12f)
        advanceFrames(45)

        val recentered = h.surface.frames.last()
        assertArrowToViewportCoherence(recentered, "recentered")
        assertEquals(512f, recentered.arrowScreenX!!, 2.5f)
        val beforeCycleZ = h.controller.viewportForTest()!!.zoom
        h.controller.recenter()
        advanceFrames(25)
        val afterCycleZ = h.controller.viewportForTest()!!.zoom
        assertTrue(abs(afterCycleZ - beforeCycleZ) >= 0.5, "Expected RouteTracker.nextRecenterZoom step on 2nd recenter")
    }

    // --- Test 10 ---

    @Test
    fun splitScreenOnScaleZoomInOutShowPlaceAndFlyToPreserveNonFollowGliding() {
        val baseLat = 51.500
        val baseLon = -0.120
        val area = Rect(360, 0, 1024, 600)
        val c = createContainer(FakeCarNet(), initialCamera = Camera(baseLat, baseLon, 16.0, 0.0))
        val h = CarHarness(c, stableArea = area, visibleArea = area)

        h.injectGps(baseLat, baseLon, 10f, 10f)
        advanceFrames(35)

        val z0 = h.controller.viewportForTest()!!.zoom
        h.controller.onScale(-1f, -1f, 1.5f)
        advanceFrames(4)
        assertTrue(h.controller.following.value)
        assertTrue(h.controller.viewportForTest()!!.zoom > z0)

        h.controller.zoomOut()
        advanceFrames(25)
        assertTrue(h.controller.following.value)

        val focusX = 700f
        val focusY = 300f
        val vpBefore = h.controller.viewportForTest()!!
        val focus = vpBefore.inverseTilt(focusX.toDouble(), focusY.toDouble())
        val worldBefore = vpBefore.screenToWorld(focus.x, focus.y)
        h.controller.onScale(focusX, focusY, 1.4f)
        assertFalse(h.controller.following.value)
        val vpAfter = h.controller.viewportForTest()!!
        val worldAfter = vpAfter.screenToWorld(focus.x, focus.y)
        val anchorShiftPx = abs(worldAfter.x - worldBefore.x) * vpAfter.worldSizePx
        assertTrue(anchorShiftPx < 1.0, "Focused scale must anchor world point, shift=${anchorShiftPx}px")
        advanceFrames(5)

        val p1 = offsetLatLon(baseLat, baseLon, 30.0, 5.0)
        h.injectGps(p1.lat, p1.lng, 10f, 10f)
        advanceFrames(35)
        assertFalse(h.controller.following.value)

        val placeLat = 51.506
        val placeLon = -0.115
        h.controller.showPlace(placeLat, placeLon, "Cafe")
        advanceFrames(55)
        assertFalse(h.controller.following.value)
        val vpPlace = h.controller.viewportForTest()!!
        assertEquals(placeLat, Mercator.yToLat(vpPlace.centerY), 0.0005)
        assertEquals(placeLon, Mercator.xToLon(vpPlace.centerX), 0.0005)

        val flyLat = 51.509
        val flyLon = -0.111
        h.controller.flyTo(flyLat, flyLon)
        advanceFrames(55)
        assertFalse(h.controller.following.value)
        val vpFly = h.controller.viewportForTest()!!
        assertEquals(flyLat, Mercator.yToLat(vpFly.centerY), 0.0005)
        assertEquals(flyLon, Mercator.xToLon(vpFly.centerX), 0.0005)
        assertArrowToViewportCoherence(h.surface.frames.last(), "flyTo")
    }

    // --- Test 11 ---

    @Test
    fun navScreenEmitsZeroTemplateInvalidationsDuring60HzGliding() {
        val baseLat = 51.500
        val baseLon = -0.120
        val route = listOf(
            offsetLatLon(baseLat, baseLon, 0.0, 0.0),
            offsetLatLon(baseLat, baseLon, 90.0, 0.0),
            offsetLatLon(baseLat, baseLon, 180.0, 30.0),
        )
        val c = createContainer(FakeCarNet(routePoints = route), initialCamera = Camera(baseLat, baseLon, 16.0, 0.0))
        val h = CarHarness(c)

        val handler = Handler(Looper.getMainLooper())
        val invalidations = AtomicInteger(0)
        val navScreen = NavScreen(
            carContext = h.testCarContext,
            actions = h.controller,
            locationFlow = c.location.state,
            hasPermission = { c.location.hasPermission() },
            onPermissionGranted = { c.location.refresh() },
            onOpenPlaces = {},
            scheduler = InvalidateScheduler { delayMs, runIt ->
                handler.postDelayed({
                    invalidations.incrementAndGet()
                    runIt()
                }, delayMs)
            },
            navBannerFlow = c.navigation.bannerState,
            languageFlow = c.settings.settings.map { AppLanguage.ENGLISH }.distinctUntilChanged(),
        )
        ScreenController(navScreen).moveToState(Lifecycle.State.STARTED)

        h.injectGps(route[0].lat, route[0].lng, 0f, 12f)
        advanceFrames(35)
        invalidations.set(0)

        h.injectGps(route[1].lat, route[1].lng, 0f, 12f)
        advanceFrames(62)
        h.injectGps(route[2].lat, route[2].lng, 18f, 12f)
        advanceFrames(62)

        assertEquals(0, invalidations.get(), "NavScreen must emit 0 template invalidations during 60Hz gliding")

        h.controller.onScroll(50f, 50f)
        pumpUntil { invalidations.get() >= 1 }
    }

    // --- Test 12 ---

    @Test
    fun mapScreenCoalescesDistanceBucketsAndIgnores60HzGlidingBetweenPolls() {
        val baseLat = 51.500
        val baseLon = -0.120
        val placePos = offsetLatLon(baseLat, baseLon, 250.0, 0.0)
        val cafe = SavedPlace(id = "cafe", name = "MineCafe", lat = placePos.lat, lon = placePos.lng, createdAt = 1_000L)

        val c = createContainer(FakeCarNet(), initialCamera = Camera(baseLat, baseLon, 16.0, 0.0), savedPlaces = listOf(cafe))
        val h = CarHarness(c)

        val icons = AtlasItemIcons({ c.engine.await() }, c.settings.settings.map { it.texturePack }.distinctUntilChanged())
        val iconScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes.add(it) }
        runBlocking { c.engine.await() }
        iconScope.launch { icons.run() }

        val handler = Handler(Looper.getMainLooper())
        val invalidations = AtomicInteger(0)
        val mapScreen = MapScreen(
            carContext = h.testCarContext,
            actions = h.controller,
            savedPlacesFlow = c.savedPlaces.places,
            locationFlow = c.location.state,
            hasPermission = { c.location.hasPermission() },
            onPermissionGranted = { c.location.refresh() },
            contentLimit = { 6 },
            scheduler = InvalidateScheduler { delayMs, runIt ->
                handler.postDelayed({
                    invalidations.incrementAndGet()
                    runIt()
                }, delayMs)
            },
            icons = icons,
        )
        ScreenController(mapScreen).moveToState(Lifecycle.State.STARTED)

        h.injectGps(baseLat, baseLon, 0f, 10f)
        advanceFrames(40)
        invalidations.set(0)

        val sameBucket1 = offsetLatLon(baseLat, baseLon, 10.0, 0.0)
        val sameBucket2 = offsetLatLon(baseLat, baseLon, 35.0, 0.0)
        h.injectGps(sameBucket1.lat, sameBucket1.lng, 0f, 10f)
        advanceFrames(40)
        h.injectGps(sameBucket2.lat, sameBucket2.lng, 0f, 10f)
        advanceFrames(40)
        assertEquals(0, invalidations.get(), "Same 100m distance bucket during 60Hz gliding must produce 0 invalidations")

        val bucketJump1 = offsetLatLon(baseLat, baseLon, -200.0, 0.0)
        val bucketJump2 = offsetLatLon(baseLat, baseLon, -310.0, 0.0)
        h.injectGps(bucketJump1.lat, bucketJump1.lng, 0f, 10f)
        advanceFrames(4)
        h.injectGps(bucketJump2.lat, bucketJump2.lng, 0f, 10f, directListener = true)
        advanceFrames(6)
        assertTrue(invalidations.get() <= 1, "Expected 500ms coalescing of bucket jumps, got ${invalidations.get()}")
        advanceFrames(35)
        assertTrue(invalidations.get() >= 1, "Expected invalidation after crossing 100m distance bucket")

        val template = mapScreen.onGetTemplate() as MapWithContentTemplate
        val listTemplate = template.contentTemplate as ListTemplate
        val items = (listTemplate.singleList as ItemList).items
        assertTrue(items.isNotEmpty())
        val row = items.first() as Row
        row.onClickDelegate!!.sendClick(object : OnDoneCallback {
            override fun onSuccess(response: Bundleable?) {}
            override fun onFailure(errorType: Bundleable) {}
        })
        advanceFrames(5)
        assertFalse(h.controller.following.value)
        pumpUntil { c.navigation.activePlan.value != null }
    }
}
