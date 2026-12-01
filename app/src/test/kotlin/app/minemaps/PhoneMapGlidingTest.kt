package app.minemaps

import android.Manifest
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import app.minemaps.data.Camera
import app.minemaps.data.MapStateRepository
import app.minemaps.data.NavigationMode
import app.minemaps.data.SavedPlacesRepository
import app.minemaps.data.SettingsRepository
import app.minemaps.engine.art.TextureAtlas
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.geo.AngleMath
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.layout.RenderProfile
import app.minemaps.engine.routing.PolylineCodec
import app.minemaps.engine.routing.RouteTracker
import app.minemaps.map.MapEngine
import app.minemaps.map.MapRenderer
import app.minemaps.map.MapView
import app.minemaps.ui.MainViewModel
import app.minemaps.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSensor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class PhoneMapGlidingTest {

    private lateinit var app: MineMapsApp
    private val scopes = ArrayList<CoroutineScope>()
    private val containers = ArrayList<AppContainer>()
    private var lastElapsedNs = 10_000_000_000L
    private var lastWallMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Shadows.shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val lm = app.getSystemService(LocationManager::class.java)!!
        Shadows.shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        Shadows.shadowOf(lm).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        val sm = app.getSystemService(SensorManager::class.java)!!
        @Suppress("DEPRECATION")
        Shadows.shadowOf(sm).addSensor(ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR))
        lastElapsedNs = SystemClock.elapsedRealtimeNanos()
        lastWallMs = System.currentTimeMillis()
    }

    @After
    fun tearDown() {
        containers.forEach { it.appScope.cancel() }
        containers.clear()
        scopes.forEach { it.cancel() }
        scopes.clear()
        ShadowChoreographer.reset()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private class Pb {
        val out = ByteArrayOutputStream()
        fun varint(v: Long) {
            var x = v
            while (x and 0x7fL.inv() != 0L) {
                out.write(((x and 0x7f) or 0x80).toInt())
                x = x ushr 7
            }
            out.write(x.toInt())
        }
        fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun uint(field: Int, v: Long) {
            tag(field, 0)
            varint(v)
        }
        fun bytes(field: Int, b: ByteArray) {
            tag(field, 2)
            varint(b.size.toLong())
            out.write(b)
        }
        fun str(field: Int, s: String) = bytes(field, s.toByteArray())
        fun packed(field: Int, values: List<Int>) {
            val p = Pb()
            values.forEach { p.varint(it.toLong() and 0xffffffffL) }
            bytes(field, p.out.toByteArray())
        }
        fun toBytes(): ByteArray = out.toByteArray()
    }

    private fun zig(v: Int) = (v shl 1) xor (v shr 31)
    private fun cmd(id: Int, count: Int) = (count shl 3) or id

    private fun buildRoadTiles(
        roadPoints: List<LatLng>,
        roadClass: String = "primary",
        vtZoom: Int = 14,
    ): Map<TileKey, ByteArray> {
        val n = 1 shl vtZoom
        val keys = roadPoints.map { pt ->
            val tx = floor(Mercator.lonToX(pt.lng) * n).toInt().coerceIn(0, n - 1)
            val ty = floor(Mercator.latToY(pt.lat) * n).toInt().coerceIn(0, n - 1)
            TileKey(vtZoom, tx, ty)
        }.distinct()
        return keys.associateWith { vt ->
            val l = Pb()
            l.uint(15, 2)
            l.str(1, "transportation")
            val vals = listOf(Pb().apply { str(1, roadClass) }.toBytes())
            val geom = ArrayList<Int>()
            var curX = 0
            var curY = 0
            roadPoints.forEachIndexed { idx, pt ->
                val px = ((Mercator.lonToX(pt.lng) * n - vt.x) * 4096.0).roundToInt()
                val py = ((Mercator.latToY(pt.lat) * n - vt.y) * 4096.0).roundToInt()
                if (idx == 0) geom.add(cmd(1, 1)) else if (idx == 1) geom.add(cmd(2, roadPoints.size - 1))
                geom.add(zig(px - curX))
                geom.add(zig(py - curY))
                curX = px
                curY = py
            }
            val f = Pb()
            f.uint(1, 1L)
            f.packed(2, listOf(0, 0))
            f.uint(3, 2L)
            f.packed(4, geom)
            l.bytes(2, f.toBytes())
            l.str(3, "class")
            vals.forEach { l.bytes(4, it) }
            l.uint(5, 4096)
            Pb().apply { bytes(3, l.toBytes()) }.toBytes()
        }
    }

    private fun encodePolyline5(points: List<LatLng>): String {
        val sb = StringBuilder()
        var lastLat = 0
        var lastLon = 0
        fun enc(v: Int) {
            var x = if (v < 0) (v shl 1).inv() else (v shl 1)
            while (x >= 0x20) {
                sb.append(((0x20 or (x and 0x1f)) + 63).toChar())
                x = x ushr 5
            }
            sb.append((x + 63).toChar())
        }
        for (p in points) {
            val lat = (p.lat * 1e5).roundToInt()
            val lon = (p.lng * 1e5).roundToInt()
            enc(lat - lastLat)
            enc(lon - lastLon)
            lastLat = lat
            lastLon = lon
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

    private inner class FakeNetwork(
        private val tiles: Map<TileKey, ByteArray> = emptyMap(),
        private val routePoints: List<LatLng> = emptyList(),
    ) {
        @Volatile
        var offline: Boolean = false

        fun client(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                if (offline) throw IOException("offline")
                when {
                    host == "router.project-osrm.org" -> {
                        val geom = encodePolyline5(routePoints)
                        val start = routePoints.first()
                        val end = routePoints.last()
                        val dist = polylineLengthMeters(routePoints)
                        val dur = dist / 12.0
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
        val dir = Files.createTempDirectory("mm-phone-$name")
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes.add(it) }
        return PreferenceDataStoreFactory.create(scope = s) { dir.resolve("$name.preferences_pb").toFile() }
    }

    private fun installContainer(
        network: FakeNetwork = FakeNetwork(),
        initialCamera: Camera? = null,
        dynamicDrivingZoom: Boolean = false,
        navigationMode: NavigationMode = NavigationMode.STANDALONE,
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
                setNavigationMode(navigationMode)
            }
        }
        val c = AppContainer(
            app = app,
            httpClientFactory = { network.client() },
            cameraStore = camStore,
            settingsStore = setStore,
            savedPlacesStore = placesStore,
            isOnline = { !network.offline },
            startFeeders = false,
        )
        app.container = c
        containers.add(c)
        return c
    }

    private data class RenderedArrow(
        val screenX: Float,
        val screenY: Float,
        val screenRotDeg: Float,
        val arrowLat: Double,
        val arrowLon: Double,
        val arrowWorldHeadingDeg: Float,
        val cameraLat: Double,
        val cameraLon: Double,
        val cameraZoom: Double,
        val cameraBearingDeg: Double,
        val cameraPitchDeg: Float,
        val wasDirty: Boolean,
    )

    private class ArrowRecordingCanvas(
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

    private fun findMapView(root: View): MapView? {
        if (root is MapView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findMapView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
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

    private inner class PhoneSession(
        val container: AppContainer,
        val controller: ActivityController<MainActivity>,
    ) {
        val activity: MainActivity = controller.get()
        val vm: MainViewModel
        val mapView: MapView
        val engine: MapEngine = runBlocking { container.engine.await() }
        private val arrowPixels: IntArray
        private val bmp: Bitmap
        private var drawCount = 0
        private val onDrawListener = ViewTreeObserver.OnDrawListener { drawCount++ }

        init {
            pumpUntil { findMapView(activity.window.decorView) != null }
            mapView = assertNotNull(findMapView(activity.window.decorView))
            vm = ViewModelProvider(activity)[MainViewModel::class.java]
            if (mapView.width <= 0 || mapView.height <= 0) {
                mapView.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                )
                mapView.layout(0, 0, 1080, 1920)
            }
            bmp = Bitmap.createBitmap(max(1, mapView.width), max(1, mapView.height), Bitmap.Config.ARGB_8888)
            arrowPixels = TextureAtlas.tintIcon(
                engine.atlas(TexturePack.ORIGINAL).icon("player")!!,
                mapView.renderer.arrowColor,
            )
            mapView.viewTreeObserver.addOnDrawListener(onDrawListener)
            val shadowLm = Shadows.shadowOf(app.getSystemService(LocationManager::class.java)!!)
            pumpUntil {
                @Suppress("DEPRECATION")
                shadowLm.requestLocationUpdateListeners.isNotEmpty()
            }
        }

        fun awaitTilesIdle() {
            drawOnce(true)
            pumpUntil { mapView.renderer.pendingTileCount() == 0 && mapView.renderer.pendingLabelCount() == 0 }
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
                val cur = container.location.state.replayCache.lastOrNull()
                assertTrue(false, "Location fix was not delivered: eNs=$eNs (last=$cur)")
            } else {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
        }

        fun drawOnce(wasDirty: Boolean = true): RenderedArrow? {
            val canvas = ArrowRecordingCanvas(bmp, arrowPixels)
            mapView.draw(canvas)
            val sx = canvas.arrowScreenX ?: return null
            val sy = canvas.arrowScreenY ?: return null
            val rot = canvas.arrowScreenRotDeg ?: return null
            val vp = mapView.viewport()
            val pre = vp.inverseTilt(sx.toDouble(), sy.toDouble())
            val w = vp.screenToWorld(pre.x, pre.y)
            val cam = mapView.camera()
            return RenderedArrow(
                screenX = sx,
                screenY = sy,
                screenRotDeg = rot,
                arrowLat = Mercator.yToLat(w.y.coerceIn(0.0, 1.0)),
                arrowLon = Mercator.xToLon(w.x - floor(w.x)),
                arrowWorldHeadingDeg = AngleMath.normalizeDeg(rot.toDouble() + vp.bearingDeg).toFloat(),
                cameraLat = cam.lat,
                cameraLon = cam.lon,
                cameraZoom = cam.zoom,
                cameraBearingDeg = cam.bearing,
                cameraPitchDeg = vp.pitchDeg,
                wasDirty = wasDirty,
            )
        }

        fun stepFrames(count: Int, stepMs: Long = 16L): List<RenderedArrow> {
            val out = ArrayList<RenderedArrow>(count)
            repeat(count) {
                Shadows.shadowOf(mapView).clearWasInvalidated()
                val prevDraws = drawCount
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
                val dirty = Shadows.shadowOf(mapView).wasInvalidated() || drawCount > prevDraws
                drawOnce(dirty)?.let { out.add(it) }
            }
            return out
        }

        fun countDirtyFrames(durationMs: Long): Int {
            val steps = (durationMs / 16L).toInt().coerceAtLeast(1)
            var dirty = 0
            repeat(steps) {
                Shadows.shadowOf(mapView).clearWasInvalidated()
                val prevDraws = drawCount
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                if (Shadows.shadowOf(mapView).wasInvalidated() || drawCount > prevDraws) dirty++
            }
            return dirty
        }

        fun close() {
            mapView.viewTreeObserver.removeOnDrawListener(onDrawListener)
            bmp.recycle()
            runCatching { controller.pause().stop().destroy() }
        }
    }

    private fun buildArc(
        startLat: Double,
        startLon: Double,
        radiusM: Double,
        startTangentDeg: Double,
        sweepDeg: Double,
        numPoints: Int = 25,
    ): List<LatLng> {
        val mPerLat = 111_320.0
        val mPerLon = 111_320.0 * cos(Math.toRadians(startLat))
        val cxOffBearing = Math.toRadians(startTangentDeg + 90.0)
        val cLat = startLat + (radiusM * cos(cxOffBearing)) / mPerLat
        val cLon = startLon + (radiusM * sin(cxOffBearing)) / mPerLon
        val startRadialDeg = startTangentDeg - 90.0
        return (0 until numPoints).map { i ->
            val rad = Math.toRadians(startRadialDeg + sweepDeg * i / (numPoints - 1))
            LatLng(
                cLat + (radiusM * cos(rad)) / mPerLat,
                cLon + (radiusM * sin(rad)) / mPerLon,
            )
        }
    }

    private fun sampleAtMeters(poly: List<LatLng>, stepM: Double): List<Pair<LatLng, Float>> {
        val out = ArrayList<Pair<LatLng, Float>>()
        val cum = DoubleArray(poly.size)
        for (i in 1 until poly.size) {
            cum[i] = cum[i - 1] + RouteTracker.metersBetween(poly[i - 1].lat, poly[i - 1].lng, poly[i].lat, poly[i].lng)
        }
        val total = cum.last()
        var s = 0.0
        while (s <= total + 1e-6) {
            val sc = min(s, total)
            var seg = 0
            while (seg < cum.size - 2 && cum[seg + 1] < sc) seg++
            val segLen = cum[seg + 1] - cum[seg]
            val t = if (segLen <= 1e-6) 0.0 else ((sc - cum[seg]) / segLen).coerceIn(0.0, 1.0)
            val a = poly[seg]
            val b = poly[seg + 1]
            val lat = a.lat + (b.lat - a.lat) * t
            val lon = a.lng + (b.lng - a.lng) * t
            val dN = (b.lat - a.lat) * 111_320.0
            val dE = (b.lng - a.lng) * 111_320.0 * cos(Math.toRadians(a.lat))
            val brg = AngleMath.normalizeDeg(Math.toDegrees(atan2(dE, dN))).toFloat()
            out.add(LatLng(lat, lon) to brg)
            s += stepM
        }
        return out
    }

    private fun crossTrackMeters(lat: Double, lon: Double, poly: List<LatLng>): Double {
        val mPerLat = 111_320.0
        val mPerLon = 111_320.0 * cos(Math.toRadians(lat))
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until poly.size - 1) {
            val ax = (poly[i].lng - lon) * mPerLon
            val ay = (poly[i].lat - lat) * mPerLat
            val bx = (poly[i + 1].lng - lon) * mPerLon
            val by = (poly[i + 1].lat - lat) * mPerLat
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 1e-9) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            best = min(best, hypot(ax + dx * t, ay + dy * t))
        }
        return best
    }

    private fun assertContinuousCurveMotion(
        frames: List<RenderedArrow>,
        curve: List<LatLng>,
        fixA: LatLng,
        fixB: LatLng,
        minMovingFrames: Int = 35,
        maxStepM: Double = 0.65,
        maxCrossTrackM: Double = 4.5,
    ) {
        val steps = (1 until frames.size).map {
            RouteTracker.metersBetween(frames[it - 1].arrowLat, frames[it - 1].arrowLon, frames[it].arrowLat, frames[it].arrowLon)
        }
        val moving = steps.count { it > 0.02 }
        assertTrue(moving >= minMovingFrames, "expected >= $minMovingFrames moving frames, got $moving")
        assertTrue(steps.max() <= maxStepM, "max single-frame step ${steps.max()}m > ${maxStepM}m")
        val maxCt = frames.maxOf { crossTrackMeters(it.arrowLat, it.arrowLon, curve) }
        assertTrue(maxCt <= maxCrossTrackM, "max cross-track ${maxCt}m > ${maxCrossTrackM}m")

        val midLat = (fixA.lat + fixB.lat) * 0.5
        val midLon = (fixA.lng + fixB.lng) * 0.5
        val chordSagitta = crossTrackMeters(midLat, midLon, curve)
        if (chordSagitta > 2.5) {
            val midFrame = frames[frames.size / 2]
            val ctMid = crossTrackMeters(midFrame.arrowLat, midFrame.arrowLon, curve)
            assertTrue(
                ctMid < chordSagitta * 0.45,
                "midpoint frame cut across chord: frameCt=${ctMid}m vs chordSagitta=${chordSagitta}m",
            )
        }
    }

    private fun dispatchDrag(view: View, x0: Float, y0: Float, x1: Float, y1: Float, steps: Int = 10, stepMs: Long = 16L) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x0, y0, 0)
        view.dispatchTouchEvent(down)
        down.recycle()
        for (i in 1..steps) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            val f = i.toFloat() / steps
            val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0)
            view.dispatchTouchEvent(ev)
            ev.recycle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1, 0)
        view.dispatchTouchEvent(up)
        up.recycle()
    }

    private fun dispatchPinchOrTwist(
        view: View,
        cx: Float,
        cy: Float,
        startSpan: Float,
        endSpan: Float,
        startAngleDeg: Float = 0f,
        endAngleDeg: Float = 0f,
        steps: Int = 8,
        stepMs: Long = 16L,
    ) {
        fun buildTwoFinger(downTime: Long, action: Int, span: Float, angleDeg: Float): MotionEvent {
            val r = span * 0.5f
            val rad = Math.toRadians(angleDeg.toDouble())
            val dx = (r * cos(rad)).toFloat()
            val dy = (r * sin(rad)).toFloat()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = cx - dx; y = cy - dy; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = cx + dx; y = cy + dy; pressure = 1f; size = 1f },
            )
            val count = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) 1 else 2
            return MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, count,
                props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0,
            )
        }

        val downTime = SystemClock.uptimeMillis()
        buildTwoFinger(downTime, MotionEvent.ACTION_DOWN, startSpan, startAngleDeg).also { view.dispatchTouchEvent(it); it.recycle() }
        buildTwoFinger(downTime, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), startSpan, startAngleDeg).also { view.dispatchTouchEvent(it); it.recycle() }
        for (i in 1..steps) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            val f = i.toFloat() / steps
            buildTwoFinger(
                downTime,
                MotionEvent.ACTION_MOVE,
                startSpan + (endSpan - startSpan) * f,
                startAngleDeg + (endAngleDeg - startAngleDeg) * f,
            ).also { view.dispatchTouchEvent(it); it.recycle() }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        buildTwoFinger(downTime, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), endSpan, endAngleDeg).also { view.dispatchTouchEvent(it); it.recycle() }
        buildTwoFinger(downTime, MotionEvent.ACTION_UP, endSpan, endAngleDeg).also { view.dispatchTouchEvent(it); it.recycle() }
    }

    // ==================== Test 1: Curved Active Route ====================

    @Test
    fun curvedActiveRoute_60HzArrowAndFollowCameraMoveCoherentlyAlongCurve() {
        val curve = buildArc(48.8566, 2.3522, radiusM = 75.0, startTangentDeg = 350.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = sampleAtMeters(curve, stepM = 12.0).take(5)
        val net = FakeNetwork(routePoints = curve)
        val container = installContainer(net, initialCamera = Camera(curve[0].lat, curve[0].lng, 17.0))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val session = PhoneSession(container, controller)
        try {
            session.awaitTilesIdle()
            session.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            session.stepFrames(35)
            container.navigation.startNavigation(curve.last().lat, curve.last().lng, "Dest")
            pumpUntil { container.navigation.activePlan.value != null }
            session.stepFrames(15)

            val allFrames = ArrayList<RenderedArrow>()
            for (i in 1 until fixes.size) {
                session.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                val segFrames = session.stepFrames(62)
                assertContinuousCurveMotion(segFrames, curve, fixes[i - 1].first, fixes[i].first, minMovingFrames = 40)
                allFrames += segFrames
            }

            // Shortest-path heading across 359 -> 0 deg and follow-camera alignment
            for (i in 1 until allFrames.size) {
                val hStep = abs(AngleMath.shortestDeltaDeg(allFrames[i - 1].arrowWorldHeadingDeg, allFrames[i].arrowWorldHeadingDeg))
                assertTrue(hStep <= 5f, "heading step $hStep > 5 deg at frame $i")
                assertFalse(allFrames[i].arrowWorldHeadingDeg in 110f..330f, "wrapped wrong way: ${allFrames[i].arrowWorldHeadingDeg}")
            }
            val settled = allFrames.drop(15)
            val ys = settled.map { it.screenY }
            for (f in settled) {
                assertEquals(540f, f.screenX, 10f, "arrow drifted off horizontal center")
                assertTrue(f.screenY > 1050f, "arrow not in lower forward-look third: ${f.screenY}")
                assertEquals(38f, f.cameraPitchDeg, 1f)
                assertTrue(abs(AngleMath.shortestDeltaDeg(f.cameraBearingDeg, f.arrowWorldHeadingDeg.toDouble())) <= 8.0)
            }
            assertTrue((ys.max() - ys.min()) <= 20f, "follow-camera and arrow fought vertically: span=${ys.max() - ys.min()}")
        } finally {
            session.close()
        }
    }

    // ==================== Test 2: Curved Free-Driving + Off-Road Fallback ====================

    @Test
    fun curvedFreeDrivingWithoutRoute_60HzGlidesAlongRoadTileAndFallsBackOffRoad() {
        val curve = buildArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 10.0, sweepDeg = 70.0, numPoints = 25)
        val fixes = sampleAtMeters(curve, stepM = 12.0).take(5)
        val tiles = buildRoadTiles(curve)
        val net = FakeNetwork(tiles = tiles)
        val container = installContainer(net, initialCamera = Camera(curve[0].lat, curve[0].lng, 17.0))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val session = PhoneSession(container, controller)
        try {
            val vtKey = TileKey(14, floor(Mercator.lonToX(curve[0].lng) * 16384.0).toInt(), floor(Mercator.latToY(curve[0].lat) * 16384.0).toInt())
            runBlocking { session.engine.repository.get(vtKey) }
            session.awaitTilesIdle()
            assertNull(container.navigation.activePlan.value)

            session.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            session.stepFrames(35)

            for (i in 1 until fixes.size) {
                session.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                val segFrames = session.stepFrames(62)
                assertContinuousCurveMotion(segFrames, curve, fixes[i - 1].first, fixes[i].first, minMovingFrames = 40)
                for (f in segFrames) {
                    assertEquals(540f, f.screenX, 10f)
                    assertEquals(38f, f.cameraPitchDeg, 1f)
                }
            }

            // Phase B: Off-road fallback (80m south in unmapped area, < 300m teleport threshold)
            val off1 = LatLng(fixes.last().first.lat - 0.00072, fixes.last().first.lng)
            val off2 = LatLng(off1.lat - 0.00011, off1.lng)
            session.injectGps(off1.lat, off1.lng, 180f, 12f)
            val offFrames = session.stepFrames(62) + run {
                session.injectGps(off2.lat, off2.lng, 180f, 12f)
                session.stepFrames(62)
            }
            assertTrue(offFrames.size >= 100)
            for (f in offFrames) {
                assertTrue(f.arrowLat.isFinite() && f.arrowLon.isFinite() && f.arrowWorldHeadingDeg.isFinite())
            }
            assertTrue(RouteTracker.metersBetween(off2.lat, off2.lng, offFrames.last().arrowLat, offFrames.last().arrowLon) <= 1.5)
        } finally {
            session.close()
        }
    }

    // ==================== Test 3: Rapid Retargeting (250 ms & 500 ms) ====================

    @Test
    fun rapidFollowRetargeting_250msAnd500msCadence_neverDropsInFlightFixes() {
        // Part A: Direct MapView.follow() unit test at +256 ms and +512 ms (inside old 450 ms drop window)
        val actCtrl = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = actCtrl.get()
        val netA = FakeNetwork()
        val cA = installContainer(netA, initialCamera = Camera(48.8566, 2.3522, 17.0))
        val engineA = runBlocking { cA.engine.await() }
        val rendererA = MapRenderer(engineA, RenderProfile.PHONE, 3f, 1.5f) {}
        val mapViewA = MapView(activity, rendererA).apply {
            setCamera(Camera(48.8566, 2.3522, 17.0))
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, 1080, 1920)
        }
        activity.setContentView(mapViewA)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val arrowPixels = TextureAtlas.tintIcon(engineA.atlas(TexturePack.ORIGINAL).icon("player")!!, rendererA.arrowColor)
        val bmp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            val lat0 = 48.85660
            val lat1 = 48.85670 // +11 m north
            val lat2 = 48.85680 // +22 m north
            mapViewA.follow(lat0, 2.3522, navMode = true, headingDeg = 0f, targetZoom = 17.0)
            repeat(16) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) } // +256ms
            mapViewA.follow(lat1, 2.3522, navMode = true, headingDeg = 15f)
            repeat(16) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) } // +512ms
            mapViewA.follow(lat2, 2.3522, navMode = true, headingDeg = 30f)
            repeat(65) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }

            val canvas = ArrowRecordingCanvas(bmp, arrowPixels)
            mapViewA.draw(canvas)
            val vp = mapViewA.viewport()
            val pre = vp.inverseTilt(canvas.arrowScreenX!!.toDouble(), canvas.arrowScreenY!!.toDouble())
            val w = vp.screenToWorld(pre.x, pre.y)
            val arrowErrM = RouteTracker.metersBetween(lat2, 2.3522, Mercator.yToLat(w.y), Mercator.xToLon(w.x))
            assertTrue(arrowErrM <= 1.5, "follow() retargeting dropped fix: arrowErr=${arrowErrM}m")
            assertTrue(abs(AngleMath.shortestDeltaDeg(30.0, mapViewA.camera().bearing)) <= 3.0)
        } finally {
            bmp.recycle()
            rendererA.close()
            actCtrl.pause().stop().destroy()
        }

        // Part B: End-to-end MainActivity + LocationRepository at 256 ms and 512 ms cadences
        val curve = buildArc(48.8566, 2.3522, radiusM = 90.0, startTangentDeg = 0.0, sweepDeg = 60.0, numPoints = 30)
        val rapidFixes = sampleAtMeters(curve, stepM = 5.0).take(6)
        val slowFixes = sampleAtMeters(curve, stepM = 8.0).drop(4).take(4)
        val netB = FakeNetwork(routePoints = curve)
        val containerB = installContainer(netB, initialCamera = Camera(curve[0].lat, curve[0].lng, 17.0))
        val controllerB = Robolectric.buildActivity(MainActivity::class.java).setup()
        val sessionB = PhoneSession(containerB, controllerB)
        try {
            sessionB.awaitTilesIdle()
            sessionB.injectGps(rapidFixes[0].first.lat, rapidFixes[0].first.lng, rapidFixes[0].second, 15f)
            sessionB.stepFrames(35)
            containerB.navigation.startNavigation(curve.last().lat, curve.last().lng, "Dest")
            pumpUntil { containerB.navigation.activePlan.value != null }

            val captured = ArrayList<RenderedArrow>()
            for (i in 1 until rapidFixes.size) {
                sessionB.injectGps(rapidFixes[i].first.lat, rapidFixes[i].first.lng, rapidFixes[i].second, 15f, directListener = true)
                captured += sessionB.stepFrames(16) // 256 ms between polls
            }
            captured += sessionB.stepFrames(55)
            val errRapid = RouteTracker.metersBetween(
                rapidFixes.last().first.lat, rapidFixes.last().first.lng,
                captured.last().arrowLat, captured.last().arrowLon,
            )
            assertTrue(errRapid <= 1.5, "256 ms cadence failed to converge to final fix: err=${errRapid}m")
            for (i in 1 until captured.size) {
                val step = RouteTracker.metersBetween(captured[i - 1].arrowLat, captured[i - 1].arrowLon, captured[i].arrowLat, captured[i].arrowLon)
                assertTrue(step <= 0.65, "256 ms retargeting step $step > 0.65m at frame $i")
            }

            // 512 ms cadence via shadowLm.simulateLocation
            val simFrames = ArrayList<RenderedArrow>()
            for (f in slowFixes) {
                sessionB.stepFrames(32) // 512 ms (> 500 ms minUpdateIntervalMillis)
                sessionB.injectGps(f.first.lat, f.first.lng, f.second, 15f, directListener = false)
                simFrames += sessionB.stepFrames(10)
            }
            simFrames += sessionB.stepFrames(60)
            val errSlow = RouteTracker.metersBetween(
                slowFixes.last().first.lat, slowFixes.last().first.lng,
                simFrames.last().arrowLat, simFrames.last().arrowLon,
            )
            assertTrue(errSlow <= 1.5, "512 ms cadence failed to converge: err=${errSlow}m")
        } finally {
            sessionB.close()
        }
    }

    // ==================== Test 4: Non-Follow Browsing Preserves Road Gliding ====================

    @Test
    fun nonFollowBrowsing_userPanDisengagesCameraWhileArrowGlidesAlongRoad() {
        val curve = buildArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 10.0, sweepDeg = 70.0, numPoints = 25)
        val fixes = sampleAtMeters(curve, stepM = 12.0).take(5)
        val tiles = buildRoadTiles(curve)
        val net = FakeNetwork(tiles = tiles)
        val container = installContainer(net, initialCamera = Camera(curve[0].lat, curve[0].lng, 17.0))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val session = PhoneSession(container, controller)
        try {
            val vtKey = TileKey(14, floor(Mercator.lonToX(curve[0].lng) * 16384.0).toInt(), floor(Mercator.latToY(curve[0].lat) * 16384.0).toInt())
            runBlocking { session.engine.repository.get(vtKey) }
            session.awaitTilesIdle()

            session.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            session.stepFrames(35)
            assertTrue(session.vm.following.value)

            // Drag slowly by 200x200 px (~105m at z17) so road stays well inside viewport without large fling
            dispatchDrag(session.mapView, 540f, 960f, 340f, 760f, steps = 10, stepMs = 40L)
            session.stepFrames(60)
            assertFalse(session.vm.following.value, "pan must disengage follow mode")
            val camAfterPan = session.mapView.camera()

            for (i in 1 until fixes.size) {
                session.injectGps(fixes[i].first.lat, fixes[i].first.lng, fixes[i].second, 12f)
                val segFrames = session.stepFrames(62)
                assertFalse(session.vm.following.value)
                assertEquals(camAfterPan.lat, session.mapView.camera().lat, 1e-5, "GPS fix hijacked panned camera lat")
                assertEquals(camAfterPan.lon, session.mapView.camera().lon, 1e-5, "GPS fix hijacked panned camera lon")
                assertContinuousCurveMotion(segFrames, curve, fixes[i - 1].first, fixes[i].first, minMovingFrames = 35)
            }
        } finally {
            session.close()
        }
    }

    // ==================== Test 5: Lifecycle & Hidden-Screen Idle Safety ====================

    @Test
    fun lifecycleAndHiddenScreenIdle_zeroRedrawsWhenPausedHiddenOrStationary_cleanResume() {
        val curve = buildArc(48.8566, 2.3522, radiusM = 80.0, startTangentDeg = 0.0, sweepDeg = 90.0, numPoints = 25)
        val fixes = sampleAtMeters(curve, stepM = 12.0).take(9)
        assertEquals(9, fixes.size)
        val net = FakeNetwork(routePoints = curve)
        val container = installContainer(net, initialCamera = Camera(curve[0].lat, curve[0].lng, 17.0))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val session = PhoneSession(container, controller)
        try {
            session.awaitTilesIdle()
            session.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 12f)
            session.stepFrames(35)
            container.navigation.startNavigation(curve.last().lat, curve.last().lng, "Dest")
            pumpUntil { container.navigation.activePlan.value != null }

            // Sub-phase A: Active glide then post-convergence + stationary jitter idle (0 dirty frames)
            session.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 12f)
            val activeFrames = session.stepFrames(90)
            assertTrue(activeFrames.count { it.wasDirty } >= 25)
            assertEquals(0, session.countDirtyFrames(1000L), "converged follow loop must emit 0 dirty frames")

            session.stepFrames(62)
            val preStop = session.drawOnce(false)!!
            session.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 0f)
            session.stepFrames(45)
            assertEquals(0, session.countDirtyFrames(1000L), "stationary settle must emit 0 dirty frames")

            val settled = session.drawOnce(false)!!
            val jitterOffsets = listOf(0.000007 to 0.000005, -0.000006 to 0.000006, 0.000005 to -0.000006)
            val jitterBearings = listOf(10f, 352f, 28f)
            for (k in jitterOffsets.indices) {
                session.stepFrames(62)
                session.injectGps(
                    settled.arrowLat + jitterOffsets[k].first,
                    settled.arrowLon + jitterOffsets[k].second,
                    jitterBearings[k],
                    0.1f,
                )
            }
            session.stepFrames(35)
            assertEquals(0, session.countDirtyFrames(1000L), "stationary jitter must emit 0 dirty frames")
            val afterJitter = session.drawOnce(false)!!
            assertTrue(RouteTracker.metersBetween(settled.arrowLat, settled.arrowLon, afterJitter.arrowLat, afterJitter.arrowLon) <= 0.5)
            assertTrue(abs(AngleMath.shortestDeltaDeg(settled.arrowWorldHeadingDeg, afterJitter.arrowWorldHeadingDeg)) <= 3f)
            assertTrue(RouteTracker.metersBetween(preStop.arrowLat, preStop.arrowLon, afterJitter.arrowLat, afterJitter.arrowLon) <= 1.5)

            // Sub-phase B: Hidden screen (Screen.SETTINGS) idle & Screen.MAP clean resume
            session.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 12f)
            session.stepFrames(10)
            session.vm.screen.value = Screen.SETTINGS
            repeat(8) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
            session.stepFrames(32)
            session.injectGps(fixes[3].first.lat, fixes[3].first.lng, fixes[3].second, 12f)
            val hiddenDirty = session.countDirtyFrames(1000L)
            assertTrue(hiddenDirty <= 1, "hidden Screen.SETTINGS must not run 60 Hz redraw loop, dirty=$hiddenDirty")

            session.vm.screen.value = Screen.MAP
            repeat(4) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
            session.injectGps(fixes[4].first.lat, fixes[4].first.lng, fixes[4].second, 12f)
            val resumedScreenFrames = session.stepFrames(85)
            assertTrue(resumedScreenFrames.count { it.wasDirty } >= 30, "gliding must resume cleanly on Screen.MAP")
            assertTrue(RouteTracker.metersBetween(fixes[4].first.lat, fixes[4].first.lng, resumedScreenFrames.last().arrowLat, resumedScreenFrames.last().arrowLon) <= 1.5)

            // Sub-phase C: Activity ON_PAUSE / ON_STOP idle & ON_START / ON_RESUME clean resume
            session.injectGps(fixes[5].first.lat, fixes[5].first.lng, fixes[5].second, 12f)
            session.stepFrames(10)
            controller.pause()
            assertEquals(0, session.countDirtyFrames(500L), "ON_PAUSE must stop redraws immediately")
            controller.stop()
            session.stepFrames(32)
            session.injectGps(fixes[6].first.lat, fixes[6].first.lng, fixes[6].second, 12f, awaitState = false)
            assertEquals(0, session.countDirtyFrames(1000L), "ON_STOP must emit 0 redraws even on incoming fixes")

            controller.start().resume()
            repeat(4) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS) }
            session.injectGps(fixes[7].first.lat, fixes[7].first.lng, fixes[7].second, 12f)
            val resumedActFrames = session.stepFrames(85)
            assertTrue(resumedActFrames.count { it.wasDirty } >= 30, "gliding must resume cleanly after ON_RESUME")
            assertTrue(RouteTracker.metersBetween(fixes[7].first.lat, fixes[7].first.lng, resumedActFrames.last().arrowLat, resumedActFrames.last().arrowLon) <= 1.5)

            // Sub-phase D: Destroy / detach safety
            session.injectGps(fixes[8].first.lat, fixes[8].first.lng, fixes[8].second, 12f)
            session.stepFrames(5)
            controller.pause().stop().destroy()
            assertEquals(0, session.countDirtyFrames(500L), "post-destroy must emit 0 redraws")
        } finally {
            session.close()
        }
    }

    // ==================== Test 6: Manual Gestures & UI Controls ====================

    @Test
    fun manualGesturesAndControls_preservedAlongsideGliding() {
        val road = buildArc(48.8566, 2.3522, radiusM = 120.0, startTangentDeg = 45.0, sweepDeg = 30.0, numPoints = 20)
        val fixes = sampleAtMeters(road, stepM = 12.0).take(5)
        val tiles = buildRoadTiles(road)
        val net = FakeNetwork(tiles = tiles)
        val container = installContainer(net, initialCamera = Camera(road[0].lat, road[0].lng, 17.0))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val session = PhoneSession(container, controller)
        try {
            session.awaitTilesIdle()
            session.injectGps(fixes[0].first.lat, fixes[0].first.lng, fixes[0].second, 10f)
            session.stepFrames(35)
            assertTrue(session.vm.following.value)

            // 1. onScroll + onFling
            dispatchDrag(session.mapView, 540f, 960f, 180f, 960f, steps = 5, stepMs = 10L)
            assertFalse(session.vm.following.value)
            val camDragEnd = session.mapView.camera()
            session.stepFrames(45)
            val camFlingEnd = session.mapView.camera()
            assertTrue(
                RouteTracker.metersBetween(camDragEnd.lat, camDragEnd.lon, camFlingEnd.lat, camFlingEnd.lon) > 10.0,
                "fling should coast camera beyond drag-end",
            )
            session.stepFrames(90)
            assertEquals(0, session.countDirtyFrames(300L), "fling should settle cleanly")

            // 2. LocationButton recenter & zoom cycle
            session.vm.startFollowing(if (session.mapView.zoom < 15.0) 16.5 else session.mapView.zoom)
            session.stepFrames(45)
            assertTrue(session.vm.following.value)
            val nextZ = RouteTracker.nextRecenterZoom(session.mapView.zoom)
            session.vm.startFollowing(nextZ)
            session.stepFrames(45)
            assertEquals(nextZ, session.mapView.zoom, 0.35)
            val distToPlayer = RouteTracker.metersBetween(fixes[0].first.lat, fixes[0].first.lng, session.mapView.camera().lat, session.mapView.camera().lon)
            assertTrue(distToPlayer <= 250.0, "recenter did not bring camera back near player: ${distToPlayer}m")

            // 3. Pinch zoom
            val zBeforePinch = session.mapView.zoom
            dispatchPinchOrTwist(session.mapView, 540f, 960f, startSpan = 280f, endSpan = 760f)
            session.stepFrames(5)
            assertFalse(session.vm.following.value)
            assertTrue(session.mapView.zoom > zBeforePinch + 0.3, "pinch zoom did not increase zoom: $zBeforePinch -> ${session.mapView.zoom}")

            // 4. Double tap
            val zBeforeDoubleTap = session.mapView.zoom
            val tDown = SystemClock.uptimeMillis()
            MotionEvent.obtain(tDown, tDown, MotionEvent.ACTION_DOWN, 300f, 400f, 0).also { session.mapView.dispatchTouchEvent(it); it.recycle() }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            MotionEvent.obtain(tDown, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 300f, 400f, 0).also { session.mapView.dispatchTouchEvent(it); it.recycle() }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            val tDown2 = SystemClock.uptimeMillis()
            MotionEvent.obtain(tDown2, tDown2, MotionEvent.ACTION_DOWN, 300f, 400f, 0).also { session.mapView.dispatchTouchEvent(it); it.recycle() }
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            MotionEvent.obtain(tDown2, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 300f, 400f, 0).also { session.mapView.dispatchTouchEvent(it); it.recycle() }
            session.stepFrames(25)
            assertFalse(session.vm.following.value)
            assertEquals(zBeforeDoubleTap + 1.0, session.mapView.zoom, 0.25)

            // 5. Two-finger twist + CompassButton reset
            val bBeforeTwist = session.mapView.bearing
            dispatchPinchOrTwist(session.mapView, 540f, 960f, startSpan = 300f, endSpan = 345f, startAngleDeg = 0f, endAngleDeg = 42f, steps = 8)
            session.stepFrames(5)
            assertTrue(abs(AngleMath.shortestDeltaDeg(bBeforeTwist, session.mapView.bearing)) > 5.0, "two-finger twist did not rotate map")
            assertTrue(session.vm.bearing.value in 0.5..359.5, "CompassButton visibility condition not met: ${session.vm.bearing.value}")
            session.mapView.animateBearing(0.0, 300L)
            session.stepFrames(25)
            assertTrue(abs(AngleMath.shortestDeltaDeg(0.0, session.mapView.bearing)) <= 1.5)
            assertEquals(0f, session.mapView.pitch, 0.5f)

            // 6. Zoom +/- while following == true & gliding (gliding must not clobber manual zoom)
            session.vm.startFollowing(16.5)
            session.stepFrames(40)
            session.injectGps(fixes[1].first.lat, fixes[1].first.lng, fixes[1].second, 10f)
            session.stepFrames(10)
            session.mapView.zoomBy(1.0)
            session.stepFrames(25)
            assertTrue(session.vm.following.value)
            assertEquals(17.5, session.mapView.zoom, 0.25)
            session.mapView.zoomBy(-1.0)
            session.stepFrames(25)
            assertEquals(16.5, session.mapView.zoom, 0.25)

            // 7. requestFlyTo while GPS continues arriving
            session.vm.onUserMoved()
            session.vm.requestFlyTo(Camera(48.8700, 2.3300, 16.5))
            session.stepFrames(20)
            session.injectGps(fixes[2].first.lat, fixes[2].first.lng, fixes[2].second, 10f)
            session.stepFrames(60)
            assertNull(session.vm.pendingFlyTarget.value)
            assertEquals(48.8700, session.mapView.camera().lat, 0.002)
            assertEquals(2.3300, session.mapView.camera().lon, 0.002)
        } finally {
            session.close()
        }
    }
}
