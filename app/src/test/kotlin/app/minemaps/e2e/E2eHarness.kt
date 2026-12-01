package app.minemaps.e2e

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.car.app.HandshakeInfo
import androidx.car.app.SurfaceContainer
import androidx.car.app.testing.TestCarContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import app.minemaps.AppContainer
import app.minemaps.MainActivity
import app.minemaps.MineMapsApp
import app.minemaps.car.CarMapController
import app.minemaps.car.StableArea
import app.minemaps.data.ArrowColors
import app.minemaps.data.Camera
import app.minemaps.data.MapStateRepository
import app.minemaps.data.NavigationMode
import app.minemaps.data.SavedPlace
import app.minemaps.data.SavedPlacesRepository
import app.minemaps.data.SettingsRepository
import app.minemaps.engine.art.TextureAtlas
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.PointD
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.mvt.GeomType
import app.minemaps.engine.mvt.MvtDecoder
import app.minemaps.engine.routing.RoutePlan
import app.minemaps.engine.routing.RouteTracker
import app.minemaps.map.MapEngine
import app.minemaps.map.MapRenderer
import app.minemaps.map.MapView
import app.minemaps.ui.MainViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSensor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal object E2eGeo {
    fun normalize360(deg: Double): Double {
        val m = deg % 360.0
        return if (m < 0.0) m + 360.0 else m
    }

    fun normalize360(deg: Float): Float = normalize360(deg.toDouble()).toFloat()

    fun shortestAngleDelta(fromDeg: Double, toDeg: Double): Double {
        var d = (toDeg - fromDeg) % 360.0
        if (d > 180.0) d -= 360.0 else if (d <= -180.0) d += 360.0
        return d
    }

    fun metersBetween(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        var dLon = bLon - aLon
        if (dLon > 180.0) dLon -= 360.0 else if (dLon < -180.0) dLon += 360.0
        val dx = dLon * 111_320.0 * cos(Math.toRadians((aLat + bLat) * 0.5))
        val dy = (bLat - aLat) * 110_540.0
        return hypot(dx, dy)
    }

    fun bearingDeg(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Float {
        var dLon = bLon - aLon
        if (dLon > 180.0) dLon -= 360.0 else if (dLon < -180.0) dLon += 360.0
        val dx = dLon * 111_320.0 * cos(Math.toRadians((aLat + bLat) * 0.5))
        val dy = (bLat - aLat) * 110_540.0
        return normalize360(Math.toDegrees(atan2(dx, dy))).toFloat()
    }

    fun offsetPoint(lat: Double, lon: Double, eastM: Double, northM: Double): LatLng {
        val dLat = northM / 110_540.0
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(1e-6)
        val dLon = eastM / (111_320.0 * cosLat)
        var outLon = lon + dLon
        while (outLon > 180.0) outLon -= 360.0
        while (outLon < -180.0) outLon += 360.0
        return LatLng((lat + dLat).coerceIn(-85.0, 85.0), outLon)
    }

    fun destinationPoint(lat: Double, lon: Double, bearingDeg: Double, distM: Double): LatLng {
        val rad = Math.toRadians(bearingDeg)
        return offsetPoint(lat, lon, sin(rad) * distM, cos(rad) * distM)
    }

    /** Circular arc curving from [startBearingDeg] to [endBearingDeg] around a center offset perpendicular to startBearing. */
    fun buildCircularArc(
        startLat: Double,
        startLon: Double,
        radiusM: Double,
        startTangentDeg: Double,
        sweepDeg: Double,
        numPoints: Int,
    ): List<LatLng> {
        // Positive sweep = clockwise (right turn), center is +90 deg from startTangent
        val centerDir = if (sweepDeg >= 0.0) startTangentDeg + 90.0 else startTangentDeg - 90.0
        val center = destinationPoint(startLat, startLon, centerDir, radiusM)
        val radialStart = normalize360(centerDir + 180.0)
        return (0 until numPoints).map { i ->
            val frac = i.toDouble() / (numPoints - 1).coerceAtLeast(1)
            val ang = radialStart + sweepDeg * frac
            destinationPoint(center.lat, center.lng, ang, radiusM)
        }
    }

    /** S-curve: left turn of [sweepDeg] followed smoothly by right turn of [sweepDeg]. */
    fun buildSCurve(
        startLat: Double,
        startLon: Double,
        radiusM: Double,
        startTangentDeg: Double,
        firstSweepDeg: Double,
        secondSweepDeg: Double,
        pointsPerArc: Int,
    ): List<LatLng> {
        val first = buildCircularArc(startLat, startLon, radiusM, startTangentDeg, firstSweepDeg, pointsPerArc)
        val mid = first.last()
        val midTangent = normalize360(startTangentDeg + firstSweepDeg)
        val second = buildCircularArc(mid.lat, mid.lng, radiusM, midTangent, secondSweepDeg, pointsPerArc)
        return first + second.drop(1)
    }

    /** Samples points along [polyline] spaced by [stepM] meters. */
    fun samplePolylineAtMeters(polyline: List<LatLng>, stepM: Double): List<Pair<LatLng, Float>> {
        val out = ArrayList<Pair<LatLng, Float>>()
        if (polyline.size < 2) return out
        val cum = DoubleArray(polyline.size)
        for (i in 1 until polyline.size) {
            cum[i] = cum[i - 1] + metersBetween(polyline[i - 1].lat, polyline[i - 1].lng, polyline[i].lat, polyline[i].lng)
        }
        val total = cum.last()
        var s = 0.0
        var seg = 0
        while (s <= total + 1e-6) {
            val target = min(s, total)
            while (seg < polyline.size - 2 && cum[seg + 1] < target) seg++
            val segLen = (cum[seg + 1] - cum[seg]).coerceAtLeast(1e-6)
            val t = ((target - cum[seg]) / segLen).coerceIn(0.0, 1.0)
            val a = polyline[seg]
            val b = polyline[seg + 1]
            var dLon = b.lng - a.lng
            if (dLon > 180.0) dLon -= 360.0 else if (dLon < -180.0) dLon += 360.0
            var lon = a.lng + dLon * t
            if (lon > 180.0) lon -= 360.0 else if (lon < -180.0) lon += 360.0
            val p = LatLng(a.lat + (b.lat - a.lat) * t, lon)
            val brg = bearingDeg(a.lat, a.lng, b.lat, b.lng)
            out.add(p to brg)
            if (s >= total) break
            s += stepM
            if (s > total && total - (s - stepM) > stepM * 0.25) {
                s = total
            }
        }
        return out
    }

    fun crossTrackMeters(lat: Double, lon: Double, polyline: List<LatLng>): Double {
        if (polyline.isEmpty()) return Double.MAX_VALUE
        if (polyline.size == 1) return metersBetween(lat, lon, polyline[0].lat, polyline[0].lng)
        var best = Double.MAX_VALUE
        for (i in 0 until polyline.size - 1) {
            val a = polyline[i]
            val b = polyline[i + 1]
            val d = pointToSegMeters(lat, lon, a.lat, a.lng, b.lat, b.lng).first
            if (d < best) best = d
        }
        return best
    }

    /** Projects (lat, lon) onto [polyline] returning (arcLengthM, crossTrackM). */
    fun projectOntoPolyline(lat: Double, lon: Double, polyline: List<LatLng>): Pair<Double, Double> {
        if (polyline.size < 2) return 0.0 to 0.0
        var cum = 0.0
        var bestDist = Double.MAX_VALUE
        var bestS = 0.0
        for (i in 0 until polyline.size - 1) {
            val a = polyline[i]
            val b = polyline[i + 1]
            val segLen = metersBetween(a.lat, a.lng, b.lat, b.lng)
            val (d, t) = pointToSegMeters(lat, lon, a.lat, a.lng, b.lat, b.lng)
            if (d < bestDist) {
                bestDist = d
                bestS = cum + t * segLen
            }
            cum += segLen
        }
        return bestS to bestDist
    }

    private fun pointToSegMeters(
        pLat: Double,
        pLon: Double,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
    ): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians((aLat + bLat + pLat) / 3.0)).coerceAtLeast(1e-6)
        var dLonB = bLon - aLon
        if (dLonB > 180.0) dLonB -= 360.0 else if (dLonB < -180.0) dLonB += 360.0
        var dLonP = pLon - aLon
        if (dLonP > 180.0) dLonP -= 360.0 else if (dLonP < -180.0) dLonP += 360.0
        val bx = dLonB * 111_320.0 * cosLat
        val by = (bLat - aLat) * 110_540.0
        val px = dLonP * 111_320.0 * cosLat
        val py = (pLat - aLat) * 110_540.0
        val lenSq = bx * bx + by * by
        val t = if (lenSq <= 1e-6) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        return hypot(px - t * bx, py - t * by) to t
    }

    fun tileKeyAt(lat: Double, lon: Double, z: Int = 14): TileKey {
        val n = 1 shl z
        val wx = Mercator.lonToX(lon)
        val wy = Mercator.latToY(lat)
        val tx = floor(wx * n).toInt().coerceIn(0, n - 1)
        val ty = floor(wy * n).toInt().coerceIn(0, n - 1)
        return TileKey(z, tx, ty)
    }

    fun wrapDeltaWx(d: Double): Double = when {
        d > 0.5 -> d - 1.0
        d < -0.5 -> d + 1.0
        else -> d
    }
}

/** Pure-Kotlin MVT protobuf encoder for synthetic z14 road, label, and POI fixtures. */
internal object MvtRoadTileBuilder {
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
        fun uint(field: Int, v: Long) { tag(field, 0); varint(v) }
        fun bytes(field: Int, b: ByteArray) { tag(field, 2); varint(b.size.toLong()); out.write(b) }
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

    data class RoadSpec(
        val points: List<LatLng>,
        val roadClass: String = "primary",
        val name: String = "",
        val oneway: Boolean = false,
    )

    data class PlaceSpec(
        val name: String,
        val lat: Double,
        val lon: Double,
        val placeClass: String = "city",
        val rank: Int = 1,
    )

    data class PoiSpec(
        val name: String,
        val lat: Double,
        val lon: Double,
        val poiClass: String = "cafe",
        val subclass: String = "cafe",
        val rank: Int = 1,
    )

    fun buildTiles(
        tileKeys: Collection<TileKey>,
        roads: List<RoadSpec> = emptyList(),
        places: List<PlaceSpec> = emptyList(),
        pois: List<PoiSpec> = emptyList(),
        extent: Int = 4096,
    ): Map<TileKey, ByteArray> = tileKeys.distinct().associateWith { key ->
        buildSingleTile(key, roads, places, pois, extent)
    }

    fun buildSingleTile(
        key: TileKey,
        roads: List<RoadSpec> = emptyList(),
        places: List<PlaceSpec> = emptyList(),
        pois: List<PoiSpec> = emptyList(),
        extent: Int = 4096,
    ): ByteArray {
        val n = (1 shl key.z).toDouble()
        val tilePb = Pb()

        if (roads.isNotEmpty()) {
            tilePb.bytes(3, encodeRoadLayer("transportation", key, n, extent, roads, includeName = false))
            val named = roads.filter { it.name.isNotBlank() }
            if (named.isNotEmpty()) {
                tilePb.bytes(3, encodeRoadLayer("transportation_name", key, n, extent, named, includeName = true))
            }
        }
        if (places.isNotEmpty()) {
            tilePb.bytes(3, encodePlaceLayer(key, n, extent, places))
        }
        if (pois.isNotEmpty()) {
            tilePb.bytes(3, encodePoiLayer(key, n, extent, pois))
        }
        return tilePb.toBytes()
    }

    private fun encodeRoadLayer(
        layerName: String,
        key: TileKey,
        n: Double,
        extent: Int,
        roads: List<RoadSpec>,
        includeName: Boolean,
    ): ByteArray {
        val l = Pb()
        l.uint(15, 2)
        l.str(1, layerName)
        val keys = ArrayList<String>()
        val values = ArrayList<ByteArray>()
        val keyMap = HashMap<String, Int>()
        fun internKey(k: String): Int = keyMap.getOrPut(k) { keys.size.also { keys.add(k) } }
        fun addStrVal(s: String): Int = values.size.also { values.add(Pb().apply { str(1, s) }.toBytes()) }
        fun addIntVal(v: Long): Int = values.size.also { values.add(Pb().apply { uint(4, v) }.toBytes()) }

        var id = 1L
        for (r in roads) {
            if (r.points.size < 2) continue
            val tileCoords = r.points.map { pt ->
                val rawWx = Mercator.lonToX(pt.lng)
                val tileCenterWx = (key.x + 0.5) / n
                val unwrappedWx = tileCenterWx + E2eGeo.wrapDeltaWx(rawWx - tileCenterWx)
                val px = ((unwrappedWx * n - key.x) * extent).roundToInt()
                val py = ((Mercator.latToY(pt.lat) * n - key.y) * extent).roundToInt()
                px to py
            }
            // Skip only if completely far outside tile + buffer
            val minX = tileCoords.minOf { it.first }
            val maxX = tileCoords.maxOf { it.first }
            val minY = tileCoords.minOf { it.second }
            val maxY = tileCoords.maxOf { it.second }
            if (maxX < -extent || minX > 2 * extent || maxY < -extent || minY > 2 * extent) continue

            val tags = ArrayList<Int>()
            tags.add(internKey("class")); tags.add(addStrVal(r.roadClass))
            if (r.oneway) {
                tags.add(internKey("oneway")); tags.add(addIntVal(1L))
            }
            if (includeName && r.name.isNotBlank()) {
                tags.add(internKey("name")); tags.add(addStrVal(r.name))
            }
            val geom = ArrayList<Int>(tileCoords.size * 2 + 2)
            geom.add(cmd(1, 1))
            geom.add(zig(tileCoords[0].first))
            geom.add(zig(tileCoords[0].second))
            var cx = tileCoords[0].first
            var cy = tileCoords[0].second
            geom.add(cmd(2, tileCoords.size - 1))
            for (i in 1 until tileCoords.size) {
                val dx = tileCoords[i].first - cx
                val dy = tileCoords[i].second - cy
                geom.add(zig(dx))
                geom.add(zig(dy))
                cx = tileCoords[i].first
                cy = tileCoords[i].second
            }
            val f = Pb()
            f.uint(1, id++)
            f.packed(2, tags)
            f.uint(3, 2L) // LINE
            f.packed(4, geom)
            l.bytes(2, f.toBytes())
        }
        keys.forEach { l.str(3, it) }
        values.forEach { l.bytes(4, it) }
        l.uint(5, extent.toLong())
        return l.toBytes()
    }

    private fun encodePlaceLayer(key: TileKey, n: Double, extent: Int, places: List<PlaceSpec>): ByteArray {
        val l = Pb()
        l.uint(15, 2)
        l.str(1, "place")
        val keys = listOf("name", "class", "rank")
        val values = ArrayList<ByteArray>()
        var id = 1L
        for (p in places) {
            val px = ((Mercator.lonToX(p.lon) * n - key.x) * extent).roundToInt()
            val py = ((Mercator.latToY(p.lat) * n - key.y) * extent).roundToInt()
            if (px < -extent || px > 2 * extent || py < -extent || py > 2 * extent) continue
            val nameIdx = values.size.also { values.add(Pb().apply { str(1, p.name) }.toBytes()) }
            val clsIdx = values.size.also { values.add(Pb().apply { str(1, p.placeClass) }.toBytes()) }
            val rankIdx = values.size.also { values.add(Pb().apply { uint(4, p.rank.toLong()) }.toBytes()) }
            val f = Pb()
            f.uint(1, id++)
            f.packed(2, listOf(0, nameIdx, 1, clsIdx, 2, rankIdx))
            f.uint(3, 1L) // POINT
            f.packed(4, listOf(cmd(1, 1), zig(px), zig(py)))
            l.bytes(2, f.toBytes())
        }
        keys.forEach { l.str(3, it) }
        values.forEach { l.bytes(4, it) }
        l.uint(5, extent.toLong())
        return l.toBytes()
    }

    private fun encodePoiLayer(key: TileKey, n: Double, extent: Int, pois: List<PoiSpec>): ByteArray {
        val l = Pb()
        l.uint(15, 2)
        l.str(1, "poi")
        val keys = listOf("name", "class", "subclass", "rank")
        val values = ArrayList<ByteArray>()
        var id = 1L
        for (p in pois) {
            val px = ((Mercator.lonToX(p.lon) * n - key.x) * extent).roundToInt()
            val py = ((Mercator.latToY(p.lat) * n - key.y) * extent).roundToInt()
            if (px < -extent || px > 2 * extent || py < -extent || py > 2 * extent) continue
            val nameIdx = values.size.also { values.add(Pb().apply { str(1, p.name) }.toBytes()) }
            val clsIdx = values.size.also { values.add(Pb().apply { str(1, p.poiClass) }.toBytes()) }
            val subIdx = values.size.also { values.add(Pb().apply { str(1, p.subclass) }.toBytes()) }
            val rankIdx = values.size.also { values.add(Pb().apply { uint(4, p.rank.toLong()) }.toBytes()) }
            val f = Pb()
            f.uint(1, id++)
            f.packed(2, listOf(0, nameIdx, 1, clsIdx, 2, subIdx, 3, rankIdx))
            f.uint(3, 1L) // POINT
            f.packed(4, listOf(cmd(1, 1), zig(px), zig(py)))
            l.bytes(2, f.toBytes())
        }
        keys.forEach { l.str(3, it) }
        values.forEach { l.bytes(4, it) }
        l.uint(5, extent.toLong())
        return l.toBytes()
    }

    fun loadRealParisTile14(): ByteArray {
        val candidates = listOf(
            File("mapengine/src/test/resources/fixtures/14_8296_5636.pbf"),
            File("../mapengine/src/test/resources/fixtures/14_8296_5636.pbf"),
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate 14_8296_5636.pbf from ${File(".").absolutePath}")
        return f.readBytes()
    }

    /** Real coordinates along Quai Branly / Quai Jacques Chirac inside tile 14/8296/5636. */
    fun extractRealCurvedRoadFromParisTile(bytes: ByteArray): List<LatLng> {
        val key = TileKey(14, 8296, 5636)
        val vt = MvtDecoder.decode(bytes)
        val layer = vt.layers["transportation"] ?: error("missing transportation layer in 14_8296_5636.pbf")
        val n = (1 shl 14).toDouble()
        val ext = layer.extent.toDouble()
        // Pick a primary/secondary curved multi-vertex road near Quai Branly (lon ~2.294..2.302, lat ~48.860..48.863)
        var bestPts: List<LatLng>? = null
        var bestScore = -1.0
        for (f in layer.features) {
            if (f.type != GeomType.LINE) continue
            val cls = f.tags["class"] as? String ?: continue
            if (cls !in setOf("primary", "secondary", "trunk")) continue
            for (path in f.geometry) {
                if (path.size < 10) continue // >= 5 vertices
                val pts = ArrayList<LatLng>(path.size / 2)
                var i = 0
                while (i + 1 < path.size) {
                    val wx = (key.x + path[i] / ext) / n
                    val wy = (key.y + path[i + 1] / ext) / n
                    pts.add(LatLng(Mercator.yToLat(wy), Mercator.xToLon(wx)))
                    i += 2
                }
                val start = pts.first()
                val end = pts.last()
                val lenM = (0 until pts.size - 1).sumOf { idx ->
                    E2eGeo.metersBetween(pts[idx].lat, pts[idx].lng, pts[idx + 1].lat, pts[idx + 1].lng)
                }
                val chordM = E2eGeo.metersBetween(start.lat, start.lng, end.lat, end.lng)
                val curvature = lenM - chordM
                if (lenM >= 120.0 && curvature > 3.0 && curvature > bestScore) {
                    bestScore = curvature
                    bestPts = pts
                }
            }
        }
        return bestPts ?: quaiBranlyRealFixes().map { it.first }
    }

    /** Real Quai Branly coordinates extracted from 14_8296_5636.pbf. */
    fun quaiBranlyRealFixes(): List<Pair<LatLng, Float>> = listOf(
        LatLng(48.862428, 2.301609) to 253.5f,
        LatLng(48.862382, 2.301318) to 265.2f,
        LatLng(48.862365, 2.301018) to 265.2f,
        LatLng(48.862347, 2.300719) to 263.5f,
        LatLng(48.862325, 2.300420) to 263.5f,
        LatLng(48.862295, 2.300123) to 259.5f,
        LatLng(48.862259, 2.299827) to 259.5f,
        LatLng(48.862213, 2.299535) to 253.9f,
        LatLng(48.862158, 2.299246) to 253.9f,
        LatLng(48.862096, 2.298961) to 249.7f,
        LatLng(48.862027, 2.298679) to 249.7f,
        LatLng(48.861958, 2.298397) to 249.7f,
        LatLng(48.861887, 2.298116) to 244.0f,
    )
}

internal object OsrmRouteJsonBuilder {
    fun encodePolyline5(points: List<LatLng>): String {
        val sb = StringBuilder()
        var prevLat = 0L
        var prevLon = 0L
        for (p in points) {
            val latE5 = (p.lat * 1e5).roundToInt().toLong()
            val lonE5 = (p.lng * 1e5).roundToInt().toLong()
            encodeSigned(latE5 - prevLat, sb)
            encodeSigned(lonE5 - prevLon, sb)
            prevLat = latE5
            prevLon = lonE5
        }
        return sb.toString()
    }

    private fun encodeSigned(value: Long, sb: StringBuilder) {
        var v = if (value < 0) (value shl 1).inv() else (value shl 1)
        while (v >= 0x20) {
            sb.append((((v and 0x1f) or 0x20) + 63).toInt().toChar())
            v = v ushr 5
        }
        sb.append((v + 63).toInt().toChar())
    }

    fun buildOsrmJson(points: List<LatLng>, distanceM: Double? = null, durationS: Double? = null): String {
        val dist = distanceM ?: (0 until points.size - 1).sumOf { i ->
            E2eGeo.metersBetween(points[i].lat, points[i].lng, points[i + 1].lat, points[i + 1].lng)
        }
        val dur = durationS ?: (dist / 12.0)
        val poly = encodePolyline5(points)
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        val first = points.first()
        val last = points.last()
        return """
            {
              "code": "Ok",
              "routes": [
                {
                  "geometry": "$poly",
                  "distance": $dist,
                  "duration": $dur,
                  "legs": [
                    {
                      "steps": [
                        {
                          "distance": $dist,
                          "duration": $dur,
                          "name": "Test Curve",
                          "maneuver": {
                            "type": "depart",
                            "location": [${first.lng}, ${first.lat}]
                          }
                        },
                        {
                          "distance": 0.0,
                          "duration": 0.0,
                          "name": "Destination",
                          "maneuver": {
                            "type": "arrive",
                            "location": [${last.lng}, ${last.lat}]
                          }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
    }
}

internal class E2eMockNetwork(
    val tiles: MutableMap<TileKey, ByteArray> = HashMap(),
    @Volatile var osrmResponseJson: String? = null,
    @Volatile var offline: Boolean = false,
    @Volatile var pbfGate: CompletableDeferred<Unit>? = null,
) {
    private val tilePattern = Regex("""/(\d+)/(\d+)/(\d+)\.pbf$""")

    fun client(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            if (offline) throw IOException("Simulated offline network")
            val host = req.url.host
            val path = req.url.encodedPath
            when {
                host == "router.project-osrm.org" -> {
                    val body = osrmResponseJson ?: throw IOException("No OSRM route mocked")
                    jsonResp(req, body)
                }
                host == "tiles.openfreemap.org" -> {
                    jsonResp(req, """{"tiles":["https://test.invalid/{z}/{x}/{y}.pbf"],"minzoom":0,"maxzoom":14}""")
                }
                host == "test.invalid" -> {
                    val m = tilePattern.find(path) ?: throw IOException("Bad tile path $path")
                    pbfGate?.let { gate -> runBlocking { gate.await() } }
                    if (offline) throw IOException("Simulated offline network")
                    val key = TileKey(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
                    val bytes = tiles[key] ?: ByteArray(0)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bytes.toResponseBody("application/x-protobuf".toMediaType()))
                        .build()
                }
                else -> throw IOException("Offline test mock for $host$path")
            }
        })
        .build()

    private fun jsonResp(req: okhttp3.Request, body: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}

internal data class RenderedArrowDraw(
    val screenX: Float,
    val screenY: Float,
    val screenRotDeg: Float,
    val sizePx: Float,
)

internal data class RenderedBookmarkDraw(
    val icon: String,
    val screenX: Float,
    val screenY: Float,
)

internal data class DrawnLabelDraw(
    val bitmapId: Int,
    val pixelHash: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cx: Float,
    val cy: Float,
)

internal data class DrawnCircleDraw(
    val cx: Float,
    val cy: Float,
    val radius: Float,
)

internal data class CanvasFrameCapture(
    val timestampMs: Long,
    val arrow: RenderedArrowDraw?,
    val bookmarks: List<RenderedBookmarkDraw>,
    val labels: List<DrawnLabelDraw>,
    val circles: List<DrawnCircleDraw>,
    val pathCount: Int,
    val alertCount: Int,
    val tileBearingDeg: Double?,
)

internal class E2eIconMatcher(atlas: TextureAtlas, arrowColor: Int = ArrowColors.DEFAULT) {
    private val byHash = HashMap<Int, List<Pair<String, IntArray>>>()
    private val cache = IdentityHashMap<Bitmap, String>()

    init {
        val iconsToIndex = (atlas.bookmarkIcons + "player").distinct()
        for (name in iconsToIndex) {
            val raw = atlas.icon(name) ?: continue
            val px = if (name in atlas.tintableIcons) TextureAtlas.tintIcon(raw, arrowColor) else raw
            val h = px.contentHashCode()
            byHash[h] = (byHash[h] ?: emptyList()) + (name to px)
        }
    }

    fun identify(bmp: Bitmap): String? {
        if (bmp.width != 16 || bmp.height != 16) return null
        cache[bmp]?.let { return if (it == UNKNOWN) null else it }
        val px = IntArray(256)
        bmp.getPixels(px, 0, 16, 0, 0, 16, 16)
        val candidates = byHash[px.contentHashCode()]
        val matched = candidates?.firstOrNull { it.second.contentEquals(px) }?.first
        cache[bmp] = matched ?: UNKNOWN
        return matched
    }

    private companion object {
        const val UNKNOWN = "__unknown__"
    }
}

/**
 * Pure-Kotlin 2D affine canvas recorder capturing rendered arrow screen coordinates, rotation,
 * reference bookmarks, tile bearing, circles, paths, and label bitmap bounding boxes.
 */
internal class E2eRecordingCanvas(
    bmp: Bitmap,
    private val iconMatcher: E2eIconMatcher,
    private val timestampMs: Long = SystemClock.uptimeMillis(),
) : Canvas(bmp) {
    private class AffineState(
        val saveCount: Int,
        var a: Float = 1f,
        var b: Float = 0f,
        var tx: Float = 0f,
        var c: Float = 0f,
        var d: Float = 1f,
        var ty: Float = 0f,
        var concatDepth: Int = 0,
    ) {
        fun copy(newSaveCount: Int) = AffineState(newSaveCount, a, b, tx, c, d, ty, concatDepth)
    }

    private val stack = ArrayList<AffineState>()
    private var cur = AffineState(0)

    var arrow: RenderedArrowDraw? = null
        private set
    val bookmarks = ArrayList<RenderedBookmarkDraw>()
    val labels = ArrayList<DrawnLabelDraw>()
    val circles = ArrayList<DrawnCircleDraw>()
    var pathCount = 0
        private set
    var alertCount = 0
        private set
    var tileBearingDeg: Double? = null
        private set

    override fun save(): Int {
        val count = super.save()
        stack.add(cur.copy(count))
        return count
    }

    override fun restore() {
        if (stack.isNotEmpty()) {
            cur = stack.removeAt(stack.lastIndex)
        }
        super.restore()
    }

    override fun restoreToCount(saveCount: Int) {
        while (stack.isNotEmpty() && stack.last().saveCount >= saveCount) {
            cur = stack.removeAt(stack.lastIndex)
        }
        super.restoreToCount(saveCount)
    }

    override fun translate(dx: Float, dy: Float) {
        cur.tx += cur.a * dx + cur.b * dy
        cur.ty += cur.c * dx + cur.d * dy
        super.translate(dx, dy)
    }

    override fun scale(sx: Float, sy: Float) {
        cur.a *= sx
        cur.c *= sx
        cur.b *= sy
        cur.d *= sy
        super.scale(sx, sy)
    }

    override fun rotate(degrees: Float) {
        val rad = Math.toRadians(degrees.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val na = cur.a * cosA + cur.b * sinA
        val nb = -cur.a * sinA + cur.b * cosA
        val nc = cur.c * cosA + cur.d * sinA
        val nd = -cur.c * sinA + cur.d * cosA
        cur.a = na
        cur.b = nb
        cur.c = nc
        cur.d = nd
        super.rotate(degrees)
    }

    @Suppress("DEPRECATION")
    override fun concat(matrix: Matrix?) {
        cur.concatDepth++
        super.concat(matrix)
    }

    private fun transformX(x: Float, y: Float): Float = cur.a * x + cur.b * y + cur.tx
    private fun transformY(x: Float, y: Float): Float = cur.c * x + cur.d * y + cur.ty
    private fun currentRotDeg(): Float = E2eGeo.normalize360(Math.toDegrees(atan2(cur.c.toDouble(), cur.a.toDouble()))).toFloat()

    override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
        // Record drawing commands; the assertions never read the canvas's rasterized pixels.
        if (bitmap.width == 256 && bitmap.height == 256 && cur.concatDepth > 0 && tileBearingDeg == null) {
            // MapRenderer rotates by -viewport.bearingDeg inside the tile scope
            tileBearingDeg = E2eGeo.normalize360(-currentRotDeg().toDouble())
        }
        val icon = iconMatcher.identify(bitmap)
        if (icon != null) {
            val sx = transformX(dst.exactCenterX(), dst.exactCenterY())
            val sy = transformY(dst.exactCenterX(), dst.exactCenterY())
            if (icon == "player") {
                arrow = RenderedArrowDraw(sx, sy, currentRotDeg(), dst.width().toFloat())
            } else {
                bookmarks.add(RenderedBookmarkDraw(icon, sx, sy))
            }
        } else if (bitmap.width == 16 && bitmap.height == 16) {
            // Road alert (speed camera / hazard)
            alertCount++
        }
    }

    override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: android.graphics.RectF, paint: Paint?) {
        val icon = iconMatcher.identify(bitmap) ?: return
        bookmarks.add(RenderedBookmarkDraw(icon, transformX(dst.centerX(), dst.centerY()), transformY(dst.centerX(), dst.centerY())))
    }

    @Deprecated("Deprecated in Java")
    override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
        val x0 = left
        val y0 = top
        val x1 = left + bitmap.width
        val y1 = top + bitmap.height
        val xs = floatArrayOf(transformX(x0, y0), transformX(x1, y0), transformX(x0, y1), transformX(x1, y1))
        val ys = floatArrayOf(transformY(x0, y0), transformY(x1, y0), transformY(x0, y1), transformY(x1, y1))
        val minX = xs.min()
        val maxX = xs.max()
        val minY = ys.min()
        val maxY = ys.max()
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        labels.add(
            DrawnLabelDraw(
                bitmapId = System.identityHashCode(bitmap),
                pixelHash = px.contentHashCode(),
                left = minX,
                top = minY,
                right = maxX,
                bottom = maxY,
                cx = (minX + maxX) * 0.5f,
                cy = (minY + maxY) * 0.5f,
            ),
        )
    }

    override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
        super.drawCircle(cx, cy, radius, paint)
        circles.add(DrawnCircleDraw(transformX(cx, cy), transformY(cx, cy), radius))
    }

    override fun drawPath(path: android.graphics.Path, paint: Paint) {
        super.drawPath(path, paint)
        pathCount++
    }

    fun toCapture(): CanvasFrameCapture = CanvasFrameCapture(
        timestampMs = timestampMs,
        arrow = arrow,
        bookmarks = bookmarks.toList(),
        labels = labels.toList(),
        circles = circles.toList(),
        pathCount = pathCount,
        alertCount = alertCount,
        tileBearingDeg = tileBearingDeg,
    )
}

internal class RecordingSurface(
    val widthPx: Int,
    val heightPx: Int,
    private val iconMatcher: E2eIconMatcher,
) : Surface(SurfaceTexture(0)) {
    private var valid = true
    private val backing = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val frames = ArrayList<CanvasFrameCapture>()
    private var activeCanvas: E2eRecordingCanvas? = null

    override fun isValid(): Boolean = valid

    override fun lockCanvas(dirty: Rect?): Canvas {
        if (!valid) throw IllegalStateException("Surface released")
        return E2eRecordingCanvas(backing, iconMatcher, SystemClock.uptimeMillis()).also { activeCanvas = it }
    }

    override fun unlockCanvasAndPost(canvas: Canvas) {
        val rec = activeCanvas ?: return
        activeCanvas = null
        frames.add(rec.toCapture())
    }

    override fun release() {
        valid = false
        backing.recycle()
        super.release()
    }
}

internal data class ReconstructedFrame(
    val timeMs: Long,
    val arrowLat: Double,
    val arrowLon: Double,
    val arrowWorldHeadingDeg: Float,
    val arrowScreenX: Float,
    val arrowScreenY: Float,
    val arrowScreenRotDeg: Float,
    val cameraLat: Double,
    val cameraLon: Double,
    val cameraZoom: Double,
    val cameraBearingDeg: Double,
    val cameraPitchDeg: Float,
    val wasDirty: Boolean,
    val capture: CanvasFrameCapture,
)

internal object PoseReconstructor {
    fun fromPhoneViewport(
        capture: CanvasFrameCapture,
        vp: Viewport,
        wasDirty: Boolean,
    ): ReconstructedFrame? {
        val arrow = capture.arrow ?: return null
        val pre = vp.inverseTilt(arrow.screenX.toDouble(), arrow.screenY.toDouble())
        val w = vp.screenToWorld(pre.x, pre.y)
        val lat = Mercator.yToLat(w.y.coerceIn(0.0, 1.0))
        val lon = Mercator.xToLon(w.x - floor(w.x))
        val worldHeading = E2eGeo.normalize360(arrow.screenRotDeg.toDouble() + vp.bearingDeg).toFloat()
        return ReconstructedFrame(
            timeMs = capture.timestampMs,
            arrowLat = lat,
            arrowLon = lon,
            arrowWorldHeadingDeg = worldHeading,
            arrowScreenX = arrow.screenX,
            arrowScreenY = arrow.screenY,
            arrowScreenRotDeg = arrow.screenRotDeg,
            cameraLat = Mercator.yToLat(vp.centerY),
            cameraLon = Mercator.xToLon(vp.centerX - floor(vp.centerX)),
            cameraZoom = vp.zoom,
            cameraBearingDeg = vp.bearingDeg,
            cameraPitchDeg = vp.pitchDeg,
            wasDirty = wasDirty,
            capture = capture,
        )
    }

    /**
     * Reconstructs full Car world pose & camera parameters solely from rendered reference bookmarks
     * (with known world coordinates) + rendered arrow screen coordinates + Surface geometry.
     */
    fun fromCarCapture(
        capture: CanvasFrameCapture,
        refBookmarks: Map<String, LatLng>,
        widthPx: Int,
        heightPx: Int,
        dpi: Int,
        visibleArea: Rect?,
        stableArea: Rect?,
    ): ReconstructedFrame? {
        val arrow = capture.arrow ?: return null
        val pairs = capture.bookmarks.mapNotNull { b ->
            val ll = refBookmarks[b.icon] ?: return@mapNotNull null
            Triple(ll, b.screenX.toDouble(), b.screenY.toDouble())
        }
        if (pairs.size < 3) return null

        val density = dpi / 160f
        val pr = max(1f, density)
        val area = StableArea.activeArea(visibleArea, stableArea)
        val fx = area?.exactCenterX()?.toDouble() ?: (widthPx / 2.0)
        val fy = area?.exactCenterY()?.toDouble() ?: (heightPx / 2.0)
        val vis = visibleArea?.takeIf { !it.isEmpty } ?: area
        val visL = (vis?.left ?: 0).toDouble()
        val visT = (vis?.top ?: 0).toDouble()
        val visR = (vis?.right ?: widthPx).toDouble()
        val visB = (vis?.bottom ?: heightPx).toDouble()

        val w0x = Mercator.lonToX(pairs[0].first.lng)
        val wxs = pairs.map { w0x + E2eGeo.wrapDeltaWx(Mercator.lonToX(it.first.lng) - w0x) }
        val wys = pairs.map { Mercator.latToY(it.first.lat) }
        val wBarX = wxs.average()
        val wBarY = wys.average()
        val dWx = wxs.map { it - wBarX }
        val dWy = wys.map { it - wBarY }
        val denomW = dWx.indices.sumOf { dWx[it] * dWx[it] + dWy[it] * dWy[it] }.coerceAtLeast(1e-24)

        fun evalPitch(pitchDeg: Float): DoubleArray {
            val vpTemplate = Viewport(0.5, 0.5, 17.0, widthPx, heightPx, pr, 0.0, pitchDeg, fx, fy, visL, visT, visR, visB, density)
            val pre = pairs.map { vpTemplate.inverseTilt(it.second, it.third) }
            val uBarX = pre.map { it.x }.average()
            val uBarY = pre.map { it.y }.average()
            val dUx = pre.map { it.x - uBarX }
            val dUy = pre.map { it.y - uBarY }
            var numA = 0.0
            var numB = 0.0
            for (i in dWx.indices) {
                numA += dWx[i] * dUx[i] + dWy[i] * dUy[i]
                numB += dWx[i] * dUy[i] - dWy[i] * dUx[i]
            }
            val a = numA / denomW
            val b = numB / denomW
            var errSq = 0.0
            for (i in dWx.indices) {
                val px = a * dWx[i] - b * dWy[i]
                val py = b * dWx[i] + a * dWy[i]
                val ex = px - dUx[i]
                val ey = py - dUy[i]
                errSq += ex * ex + ey * ey
            }
            val rms = kotlin.math.sqrt(errSq / pairs.size)
            return doubleArrayOf(rms, a, b, uBarX, uBarY)
        }

        // Coarse search 0..45 deg + fine refinement
        var bestPitch = 0f
        var bestRes = evalPitch(0f)
        for (p in 1..45) {
            val res = evalPitch(p.toFloat())
            if (res[0] < bestRes[0] - 1e-6) {
                bestRes = res
                bestPitch = p.toFloat()
            }
        }
        val loP = max(0f, bestPitch - 1f)
        val hiP = min(45f, bestPitch + 1f)
        var pCur = loP
        while (pCur <= hiP + 1e-3f) {
            val res = evalPitch(pCur)
            if (res[0] < bestRes[0] - 1e-6) {
                bestRes = res
                bestPitch = pCur
            }
            pCur += 0.05f
        }

        val a = bestRes[1]
        val b = bestRes[2]
        val uBarX = bestRes[3]
        val uBarY = bestRes[4]
        val det = a * a + b * b
        if (det <= 1e-12) return null

        val worldSize = hypot(a, b)
        val bearingDeg = E2eGeo.normalize360(Math.toDegrees(atan2(-b, a)))
        val zoom = ln(worldSize / (256.0 * pr)) / ln(2.0)

        fun preScreenToWorld(ux: Double, uy: Double): PointD {
            val dux = ux - uBarX
            val duy = uy - uBarY
            val wx = wBarX + (a * dux + b * duy) / det
            val wy = (wBarY + (-b * dux + a * duy) / det).coerceIn(0.0, 1.0)
            return PointD(wx - floor(wx), wy)
        }

        val camWorld = preScreenToWorld(fx, fy)
        val vpBest = Viewport(camWorld.x, camWorld.y, zoom, widthPx, heightPx, pr, bearingDeg, bestPitch, fx, fy, visL, visT, visR, visB, density)
        val arrowPre = vpBest.inverseTilt(arrow.screenX.toDouble(), arrow.screenY.toDouble())
        val arrowWorld = preScreenToWorld(arrowPre.x, arrowPre.y)
        val arrowLat = Mercator.yToLat(arrowWorld.y)
        val arrowLon = Mercator.xToLon(arrowWorld.x)
        val worldHeading = E2eGeo.normalize360(arrow.screenRotDeg.toDouble() + bearingDeg).toFloat()

        return ReconstructedFrame(
            timeMs = capture.timestampMs,
            arrowLat = arrowLat,
            arrowLon = arrowLon,
            arrowWorldHeadingDeg = worldHeading,
            arrowScreenX = arrow.screenX,
            arrowScreenY = arrow.screenY,
            arrowScreenRotDeg = arrow.screenRotDeg,
            cameraLat = Mercator.yToLat(camWorld.y),
            cameraLon = Mercator.xToLon(camWorld.x),
            cameraZoom = zoom,
            cameraBearingDeg = bearingDeg,
            cameraPitchDeg = bestPitch,
            wasDirty = true,
            capture = capture,
        )
    }
}

/** Manages Robolectric virtual 60 Hz clock, permissions, DataStores, Location & Sensor simulation. */
internal class E2eTestEnv {
    val app: MineMapsApp = ApplicationProvider.getApplicationContext()
    private val scopes = ArrayList<CoroutineScope>()
    private val containers = ArrayList<AppContainer>()
    private var rotSensor: Sensor? = null
    private var lastElapsedNs = 10_000_000_000L
    private var lastWallMs = 1_700_000_000_000L

    fun setUp() {
        // The test advances time one frame at a time; a new frame request must not advance it.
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
        val s = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR)
        Shadows.shadowOf(sm).addSensor(s)
        rotSensor = s
        lastElapsedNs = SystemClock.elapsedRealtimeNanos()
        lastWallMs = System.currentTimeMillis()
    }

    fun tearDown() {
        containers.forEach { it.appScope.cancel() }
        containers.clear()
        scopes.forEach { it.cancel() }
        scopes.clear()
        ShadowChoreographer.reset()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scopes.add(it) }

    fun tempStore(name: String): DataStore<Preferences> {
        val dir = Files.createTempDirectory("mm-e2e-$name")
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes.add(it) }
        return PreferenceDataStoreFactory.create(scope = s) { dir.resolve("$name.preferences_pb").toFile() }
    }

    fun createContainer(
        network: E2eMockNetwork = E2eMockNetwork(),
        initialCamera: Camera? = null,
        dynamicDrivingZoom: Boolean = true,
        showStreetNames: Boolean = true,
        showRoadAlerts: Boolean = true,
        navigationMode: NavigationMode = NavigationMode.STANDALONE,
        bookmarks: List<Triple<String, LatLng, String>> = emptyList(),
        isOnline: () -> Boolean = { !network.offline },
    ): AppContainer {
        app.container.appScope.cancel()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        app.getSystemService(LocationManager::class.java)?.let { lm ->
            val shadowLm = Shadows.shadowOf(lm)
            for (provider in lm.allProviders) {
                shadowLm.setLastKnownLocation(provider, null)
            }
        }
        val camStore = tempStore("cam")
        val setStore = tempStore("set")
        val placesStore = tempStore("places")
        runBlocking {
            if (initialCamera != null) {
                MapStateRepository(camStore).persist(initialCamera)
            }
            val sr = SettingsRepository(setStore)
            sr.setAutoUpdatePromptHandled(true)
            sr.setPermissionAsked()
            sr.setRationaleDismissed()
            sr.setDynamicDrivingZoom(dynamicDrivingZoom)
            sr.setShowStreetNames(showStreetNames)
            sr.setShowRoadAlerts(showRoadAlerts)
            sr.setNavigationMode(navigationMode)
            val pr = SavedPlacesRepository(placesStore)
            for ((name, ll, icon) in bookmarks) {
                pr.add(name, ll.lat, ll.lng, icon)
            }
        }
        val c = AppContainer(
            app = app,
            httpClientFactory = { network.client() },
            cameraStore = camStore,
            settingsStore = setStore,
            savedPlacesStore = placesStore,
            isOnline = isOnline,
            startFeeders = false,
        )
        app.container = c
        containers.add(c)
        return c
    }

    fun buildLocation(
        lat: Double,
        lon: Double,
        accuracyM: Float = 4f,
        bearingDeg: Float? = null,
        speedMps: Float? = null,
        provider: String = LocationManager.GPS_PROVIDER,
        elapsedNsOverride: Long? = null,
        wallMsOverride: Long? = null,
    ): Location {
        val sysElapsed = SystemClock.elapsedRealtimeNanos()
        val sysWall = System.currentTimeMillis()
        val eNs = elapsedNsOverride ?: max(sysElapsed, lastElapsedNs + 1_000_000L).also { lastElapsedNs = it }
        val wMs = wallMsOverride ?: max(sysWall, lastWallMs + 1L).also { lastWallMs = it }
        return Location(provider).apply {
            latitude = lat
            longitude = lon
            accuracy = accuracyM
            if (bearingDeg != null) bearing = bearingDeg
            if (speedMps != null) speed = speedMps
            elapsedRealtimeNanos = eNs
            time = wMs
        }
    }

    fun awaitLocationListener(timeoutMs: Long = 5_000L, provider: String = LocationManager.GPS_PROVIDER) {
        val shadowLm = Shadows.shadowOf(app.getSystemService(LocationManager::class.java)!!)
        val deadline = System.currentTimeMillis() + timeoutMs
        while ((shadowLm.requestLocationUpdateListeners.isEmpty() || shadowLm.getLocationRequests(provider).isEmpty()) &&
            System.currentTimeMillis() < deadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(
            shadowLm.requestLocationUpdateListeners.isNotEmpty() && shadowLm.getLocationRequests(provider).isNotEmpty(),
            "LocationRepository listener for $provider never registered",
        )
    }

    @Suppress("DEPRECATION")
    fun injectLocation(container: AppContainer, loc: Location, awaitState: Boolean = true, directListener: Boolean = false) {
        val lm = app.getSystemService(LocationManager::class.java)!!
        val shadowLm = Shadows.shadowOf(lm)
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        looper.idle()
        if (awaitState) awaitLocationListener(provider = loc.provider ?: LocationManager.GPS_PROVIDER)
        if (directListener) {
            shadowLm.requestLocationUpdateListeners.forEach { it.onLocationChanged(Location(loc)) }
        } else {
            shadowLm.simulateLocation(loc)
        }
        looper.idle()
        if (awaitState) {
            val startNs = System.nanoTime()
            val deadline = startNs + TimeUnit.SECONDS.toNanos(3)
            var nextPumpNs = startNs + TimeUnit.MILLISECONDS.toNanos(20)
            while (true) {
                val latest = container.location.state.replayCache.lastOrNull()?.location
                if (latest?.elapsedRealtimeNanos == loc.elapsedRealtimeNanos && latest.latitude == loc.latitude &&
                    latest.longitude == loc.longitude
                ) break
                val nowNs = System.nanoTime()
                assertTrue(nowNs < deadline, "Location fix was not delivered: $loc (last: $latest)")
                if (nowNs >= nextPumpNs) {
                    // A paused Choreographer traversal leaves a MainLooper sync barrier until a frame tick runs.
                    looper.idleFor(16, TimeUnit.MILLISECONDS)
                    nextPumpNs = nowNs + TimeUnit.MILLISECONDS.toNanos(20)
                } else {
                    looper.idle()
                }
                Thread.sleep(2)
            }
            looper.idle()
        }
    }

    fun injectCompassHeading(headingDeg: Float, settleEvents: Int = 12, onStep: () -> Unit = {}) {
        val sm = app.getSystemService(SensorManager::class.java)!!
        val shadowSm = Shadows.shadowOf(sm)
        val sensor = rotSensor ?: return
        val rad = Math.toRadians(headingDeg.toDouble())
        val qz = sin(-rad * 0.5).toFloat()
        val qw = cos(-rad * 0.5).toFloat()
        repeat(settleEvents) {
            val ev = SensorEventBuilder.newBuilder()
                .setSensor(sensor)
                .setValues(floatArrayOf(0f, 0f, qz, qw))
                .setTimestamp(SystemClock.elapsedRealtimeNanos())
                .build()
            shadowSm.sendSensorEventToListeners(ev)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            onStep()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun stepVirtualMs(ms: Long) {
        var rem = ms
        while (rem > 0L) {
            val step = min(16L, rem)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(step, TimeUnit.MILLISECONDS)
            rem -= step
        }
    }

    fun createRefBookmarksAround(points: List<LatLng>, offsetM: Double = 110.0): Pair<List<Triple<String, LatLng, String>>, Map<String, LatLng>> {
        val icons = listOf(
            "diamond", "star", "bell", "compass", "clock", "lantern",
            "apple", "bread", "meat", "emerald", "gold_ingot", "coal",
            "potion", "book", "sapling", "minecart", "bed", "mug",
            "pickaxe", "fish", "iron_ingot", "golden_apple", "redstone", "cake",
        )
        val list = ArrayList<Triple<String, LatLng, String>>()
        val map = LinkedHashMap<String, LatLng>()
        var idx = 0
        for (center in points) {
            if (idx + 3 > icons.size) break
            val p1 = E2eGeo.offsetPoint(center.lat, center.lng, -offsetM, -offsetM * 0.6)
            val p2 = E2eGeo.offsetPoint(center.lat, center.lng, offsetM, -offsetM * 0.6)
            val p3 = E2eGeo.offsetPoint(center.lat, center.lng, 0.0, offsetM)
            for (pt in listOf(p1, p2, p3)) {
                val ic = icons[idx++]
                list.add(Triple("", pt, ic))
                map[ic] = pt
            }
        }
        return list to map
    }
}

internal class PhoneE2eSession(
    private val env: E2eTestEnv,
    val container: AppContainer,
    val controller: ActivityController<MainActivity>,
) {
    val activity: MainActivity = controller.get()
    val vm: MainViewModel
    val mapView: MapView
    val engine: MapEngine = runBlocking { container.engine.await() }
    val iconMatcher = E2eIconMatcher(engine.atlas(TexturePack.ORIGINAL))
    private val backingBmp: Bitmap
    private var drawCount = 0
    private val onDrawListener = ViewTreeObserver.OnDrawListener { drawCount++ }

    init {
        val deadline = System.currentTimeMillis() + 8_000L
        while (findMapView(activity.window.decorView) == null && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        mapView = assertNotNull(findMapView(activity.window.decorView), "MapView was not mounted by MainActivity")
        vm = ViewModelProvider(activity)[MainViewModel::class.java]
        var layoutDeadline = System.currentTimeMillis() + 3_000L
        while ((mapView.width <= 0 || mapView.height <= 0) && System.currentTimeMillis() < layoutDeadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        if (mapView.width <= 0 || mapView.height <= 0) {
            mapView.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            mapView.layout(0, 0, 1080, 1920)
        }
        backingBmp = Bitmap.createBitmap(max(1, mapView.width), max(1, mapView.height), Bitmap.Config.ARGB_8888)
        mapView.viewTreeObserver.addOnDrawListener(onDrawListener)
        env.awaitLocationListener()
    }

    fun awaitTilesIdle(timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        drawOnce()
        while ((mapView.renderer.pendingTileCount() > 0 || mapView.renderer.pendingLabelCount() > 0) && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun drawOnce(wasDirty: Boolean = true): ReconstructedFrame? {
        val canvas = E2eRecordingCanvas(backingBmp, iconMatcher, SystemClock.uptimeMillis())
        mapView.draw(canvas)
        return PoseReconstructor.fromPhoneViewport(canvas.toCapture(), mapView.viewport(), wasDirty)
    }

    fun stepFrames(count: Int, stepMs: Long = 16L): List<ReconstructedFrame> {
        val out = ArrayList<ReconstructedFrame>(count)
        repeat(count) {
            Shadows.shadowOf(mapView).clearWasInvalidated()
            val prevDraws = drawCount
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            mapView.computeScroll()
            val dirty = Shadows.shadowOf(mapView).wasInvalidated() || drawCount > prevDraws
            val frame = drawOnce(dirty)
            if (frame != null) out.add(frame)
        }
        return out
    }

    fun countDirtyOnlyFrames(durationMs: Long): Int {
        val steps = (durationMs / 16L).toInt().coerceAtLeast(1)
        var dirtyCount = 0
        repeat(steps) {
            Shadows.shadowOf(mapView).clearWasInvalidated()
            val prevDraws = drawCount
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            if (Shadows.shadowOf(mapView).wasInvalidated() || drawCount > prevDraws) {
                dirtyCount++
            }
        }
        return dirtyCount
    }

    fun injectGps(
        lat: Double,
        lon: Double,
        bearingDeg: Float? = null,
        speedMps: Float? = null,
        accuracyM: Float = 4f,
        awaitState: Boolean = true,
        directListener: Boolean = false,
    ): Location {
        val loc = env.buildLocation(lat, lon, accuracyM, bearingDeg, speedMps)
        env.injectLocation(container, loc, awaitState, directListener)
        return loc
    }

    fun dispatchDrag(startX: Float, startY: Float, dx: Float, dy: Float, steps: Int = 10, stepMs: Long = 16L) {
        val downTime = SystemClock.uptimeMillis()
        var t = downTime
        mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_DOWN, startX, startY, 0))
        for (i in 1..steps) {
            t += stepMs
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            val f = i.toFloat() / steps
            mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, startX + dx * f, startY + dy * f, 0))
        }
        t += stepMs
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_UP, startX + dx, startY + dy, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun dispatchDoubleTap(x: Float, y: Float) {
        val d1 = SystemClock.uptimeMillis()
        mapView.onTouchEvent(MotionEvent.obtain(d1, d1, MotionEvent.ACTION_DOWN, x, y, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        mapView.onTouchEvent(MotionEvent.obtain(d1, d1 + 20, MotionEvent.ACTION_UP, x, y, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
        val d2 = SystemClock.uptimeMillis()
        mapView.onTouchEvent(MotionEvent.obtain(d2, d2, MotionEvent.ACTION_DOWN, x, y, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        mapView.onTouchEvent(MotionEvent.obtain(d2, d2 + 20, MotionEvent.ACTION_UP, x, y, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun dispatchTwoFingerGesture(
        cx: Float,
        cy: Float,
        startSpanPx: Float,
        endSpanPx: Float,
        startAngleDeg: Float = 0f,
        endAngleDeg: Float = 0f,
        steps: Int = 8,
    ) {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
        )
        fun coords(span: Float, angDeg: Float): Array<MotionEvent.PointerCoords> {
            val rad = Math.toRadians(angDeg.toDouble())
            val hx = (cos(rad) * span * 0.5).toFloat()
            val hy = (sin(rad) * span * 0.5).toFloat()
            return arrayOf(
                MotionEvent.PointerCoords().apply { x = cx - hx; y = cy - hy; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = cx + hx; y = cy + hy; pressure = 1f; size = 1f },
            )
        }
        val downTime = SystemClock.uptimeMillis()
        var t = downTime
        val c0 = coords(startSpanPx, startAngleDeg)
        mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_DOWN, 1, props, c0, 0, 0, 1f, 1f, 0, 0, 0, 0))
        t += 16L
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        mapView.onTouchEvent(
            MotionEvent.obtain(
                downTime, t,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, props, c0, 0, 0, 1f, 1f, 0, 0, 0, 0,
            ),
        )
        for (i in 1..steps) {
            t += 16L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            val f = i.toFloat() / steps
            val span = startSpanPx + (endSpanPx - startSpanPx) * f
            val ang = startAngleDeg + (endAngleDeg - startAngleDeg) * f
            mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, 2, props, coords(span, ang), 0, 0, 1f, 1f, 0, 0, 0, 0))
        }
        t += 16L
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        val cEnd = coords(endSpanPx, endAngleDeg)
        mapView.onTouchEvent(
            MotionEvent.obtain(
                downTime, t,
                MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, props, cEnd, 0, 0, 1f, 1f, 0, 0, 0, 0,
            ),
        )
        t += 16L
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        mapView.onTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_UP, 1, props, cEnd, 0, 0, 1f, 1f, 0, 0, 0, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    fun close() {
        runCatching { mapView.viewTreeObserver.removeOnDrawListener(onDrawListener) }
        runCatching { controller.pause().stop().destroy() }
        backingBmp.recycle()
    }

    companion object {
        fun launch(env: E2eTestEnv, container: AppContainer): PhoneE2eSession {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            return PhoneE2eSession(env, container, controller)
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
    }
}

internal class CarE2eSession(
    private val env: E2eTestEnv,
    val container: AppContainer,
    val refBookmarks: Map<String, LatLng>,
    val widthPx: Int = 1280,
    val heightPx: Int = 720,
    val dpi: Int = 160,
    initialVisible: Rect = Rect(0, 0, widthPx, heightPx),
    initialStable: Rect = Rect(16, 96, widthPx - 16, heightPx - 40),
) {
    val carContext: TestCarContext = TestCarContext.createCarContext(env.app).apply {
        updateHandshakeInfo(HandshakeInfo("test", 7))
    }
    val scope: CoroutineScope = env.newScope()
    val engine: MapEngine = runBlocking { container.engine.await() }
    val iconMatcher = E2eIconMatcher(engine.atlas(TexturePack.ORIGINAL))
    val surface = RecordingSurface(widthPx, heightPx, iconMatcher)
    val surfaceContainer = SurfaceContainer(surface, widthPx, heightPx, dpi)
    val controller = CarMapController(carContext, container, scope)
    var visibleArea: Rect = Rect(initialVisible)
        private set
    var stableArea: Rect = Rect(initialStable)
        private set

    init {
        controller.onSessionStarted()
        controller.onSurfaceAvailable(surfaceContainer)
        controller.onVisibleAreaChanged(visibleArea)
        controller.onStableAreaChanged(stableArea)
        val deadline = System.currentTimeMillis() + 5_000L
        while (surface.frames.isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue(surface.frames.isNotEmpty(), "CarMapController failed to draw initial frame")
        env.awaitLocationListener()
    }

    fun setAreas(visible: Rect, stable: Rect = stableArea) {
        visibleArea = Rect(visible)
        stableArea = Rect(stable)
        controller.onVisibleAreaChanged(visibleArea)
        controller.onStableAreaChanged(stableArea)
    }

    fun injectGps(
        lat: Double,
        lon: Double,
        bearingDeg: Float? = null,
        speedMps: Float? = null,
        accuracyM: Float = 4f,
        awaitState: Boolean = true,
        directListener: Boolean = false,
    ): Location {
        val loc = env.buildLocation(lat, lon, accuracyM, bearingDeg, speedMps)
        env.injectLocation(container, loc, awaitState, directListener)
        return loc
    }

    fun stepFrames(count: Int, stepMs: Long = 16L): List<ReconstructedFrame> {
        val out = ArrayList<ReconstructedFrame>(count)
        repeat(count) {
            val before = surface.frames.size
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            for (i in before until surface.frames.size) {
                PoseReconstructor.fromCarCapture(
                    surface.frames[i], refBookmarks, widthPx, heightPx, dpi, visibleArea, stableArea,
                )?.let { out.add(it) }
            }
        }
        return out
    }

    fun rawDrawCountDuring(durationMs: Long): Int {
        val before = surface.frames.size
        env.stepVirtualMs(durationMs)
        return surface.frames.size - before
    }

    fun lastFrame(): ReconstructedFrame? = surface.frames.lastOrNull()?.let {
        PoseReconstructor.fromCarCapture(it, refBookmarks, widthPx, heightPx, dpi, visibleArea, stableArea)
    }

    fun close() {
        runCatching { controller.onSurfaceDestroyed(surfaceContainer) }
        runCatching { controller.release() }
        runCatching { surface.release() }
    }
}

internal object E2eAssertions {
    fun assertFinitePose(frames: List<ReconstructedFrame>, label: String = "") {
        assertTrue(frames.isNotEmpty(), "$label: expected non-empty frames")
        for ((i, f) in frames.withIndex()) {
            assertTrue(f.arrowLat.isFinite() && f.arrowLon.isFinite(), "$label frame $i non-finite lat/lon")
            assertTrue(f.arrowWorldHeadingDeg.isFinite(), "$label frame $i non-finite heading")
            assertTrue(f.arrowScreenX.isFinite() && f.arrowScreenY.isFinite(), "$label frame $i non-finite screen xy")
            assertTrue(f.cameraLat.isFinite() && f.cameraLon.isFinite() && f.cameraZoom.isFinite() && f.cameraBearingDeg.isFinite(), "$label frame $i non-finite camera")
        }
    }

    fun assertRoadAligned(
        frames: List<ReconstructedFrame>,
        polyline: List<LatLng>,
        maxCrossTrackM: Double,
        minChordMidOffsetM: Double? = null,
        label: String = "",
    ) {
        assertFinitePose(frames, label)
        var maxErr = 0.0
        for ((i, f) in frames.withIndex()) {
            val d = E2eGeo.crossTrackMeters(f.arrowLat, f.arrowLon, polyline)
            if (d > maxErr) maxErr = d
            assertTrue(d <= maxCrossTrackM, "$label frame $i off road by ${"%.2f".format(d)}m > $maxCrossTrackM m")
        }
        if (minChordMidOffsetM != null) {
            assertTrue(maxErr < minChordMidOffsetM, "$label max cross-track $maxErr >= chord threshold $minChordMidOffsetM")
        }
    }

    fun assertContinuousMotion(
        frames: List<ReconstructedFrame>,
        maxSingleStepM: Double,
        minMovingFrames: Int = 20,
        maxJumpRatio: Double = 3.0,
        label: String = "",
    ) {
        assertFinitePose(frames, label)
        val steps = ArrayList<Double>(frames.size)
        for (i in 1 until frames.size) {
            val previous = frames[i - 1]
            val current = frames[i]
            val d = E2eGeo.metersBetween(previous.arrowLat, previous.arrowLon, current.arrowLat, current.arrowLon)
            val intervals = ((current.timeMs - previous.timeMs) / 16.0).coerceIn(1.0, 3.0)
            val step = d / intervals
            steps.add(step)
            assertTrue(step <= maxSingleStepM + 0.01, "$label frame $i moved ${"%.2f".format(step)}m per 16ms > $maxSingleStepM m")
        }
        val moving = steps.filter { it > 0.02 }.sorted()
        assertTrue(
            moving.size >= minMovingFrames,
            "$label expected >= $minMovingFrames intermediate moving frames, got ${moving.size} (arrow stayed frozen between polls!)",
        )
        val median = moving[moving.size / 2]
        val maxStep = steps.maxOrNull() ?: 0.0
        assertTrue(
            maxStep <= max(0.35, median * maxJumpRatio),
            "$label max step ${"%.2f".format(maxStep)}m exceeds $maxJumpRatio * median ${"%.2f".format(median)}m",
        )
    }

    fun assertMonotonicArcProgress(
        frames: List<ReconstructedFrame>,
        polyline: List<LatLng>,
        allowBackwardEpsM: Double = 1.0,
        label: String = "",
    ) {
        assertFinitePose(frames, label)
        var maxS = -1.0
        for ((i, f) in frames.withIndex()) {
            val (s, _) = E2eGeo.projectOntoPolyline(f.arrowLat, f.arrowLon, polyline)
            if (maxS >= 0.0) {
                assertTrue(
                    s >= maxS - allowBackwardEpsM,
                    "$label frame $i moved backwards along route: s=${"%.2f".format(s)}m < maxS=${"%.2f".format(maxS)}m",
                )
            }
            if (s > maxS) maxS = s
        }
        assertTrue(maxS > 5.0, "$label expected forward arc progress, got $maxS")
    }

    fun assertShortestAngleProgression(
        anglesDeg: List<Float>,
        expectedStartDeg: Float,
        expectedEndDeg: Float,
        maxStepDeg: Float = 8f,
        forbiddenInterval: ClosedFloatingPointRange<Float>? = null,
        minChangingFrames: Int = 5,
        label: String = "",
    ) {
        assertTrue(anglesDeg.isNotEmpty(), "$label empty angles")
        var changes = 0
        var totalSigned = 0.0
        for (i in 1 until anglesDeg.size) {
            val d = E2eGeo.shortestAngleDelta(anglesDeg[i - 1].toDouble(), anglesDeg[i].toDouble())
            assertTrue(abs(d) <= maxStepDeg, "$label frame $i heading jumped by ${"%.2f".format(d)} deg > $maxStepDeg")
            if (abs(d) > 0.05) changes++
            totalSigned += d
            if (forbiddenInterval != null) {
                val n = E2eGeo.normalize360(anglesDeg[i])
                assertTrue(n !in forbiddenInterval, "$label frame $i heading $n entered forbidden $forbiddenInterval (took wrong wrap path!)")
            }
        }
        assertTrue(changes >= minChangingFrames, "$label expected >= $minChangingFrames smooth heading steps, got $changes")
        val expectedDelta = E2eGeo.shortestAngleDelta(expectedStartDeg.toDouble(), expectedEndDeg.toDouble())
        assertTrue(
            abs(E2eGeo.shortestAngleDelta(anglesDeg.last().toDouble(), expectedEndDeg.toDouble())) <= 8.0,
            "$label final heading ${anglesDeg.last()} did not converge near $expectedEndDeg",
        )
        assertTrue(
            abs(totalSigned - expectedDelta) <= 20.0,
            "$label cumulative signed turn $totalSigned != shortest delta $expectedDelta",
        )
    }

    fun assertMidpointFollowsCurveNotChord(
        frames: List<ReconstructedFrame>,
        fixA: LatLng,
        fixB: LatLng,
        curvePolyline: List<LatLng>,
        label: String = "",
    ) {
        val midChord = LatLng((fixA.lat + fixB.lat) * 0.5, (fixA.lng + fixB.lng) * 0.5)
        val chordDistFromRoad = E2eGeo.crossTrackMeters(midChord.lat, midChord.lng, curvePolyline)
        assertTrue(chordDistFromRoad > 4.0, "$label test curve must diverge from chord by > 4 m (was $chordDistFromRoad)")
        val midFrame = frames.minByOrNull { f ->
            abs(E2eGeo.metersBetween(f.arrowLat, f.arrowLon, fixA.lat, fixA.lng) - E2eGeo.metersBetween(f.arrowLat, f.arrowLon, fixB.lat, fixB.lng))
        } ?: error("$label no frames")
        val arrowDistToRoad = E2eGeo.crossTrackMeters(midFrame.arrowLat, midFrame.arrowLon, curvePolyline)
        val arrowDistToChordMid = E2eGeo.metersBetween(midFrame.arrowLat, midFrame.arrowLon, midChord.lat, midChord.lng)
        assertTrue(
            arrowDistToRoad < chordDistFromRoad * 0.45 && arrowDistToRoad < arrowDistToChordMid,
            "$label midpoint frame cut chord! distToRoad=${"%.2f".format(arrowDistToRoad)}m, chordOffset=${"%.2f".format(chordDistFromRoad)}m",
        )
    }
}
