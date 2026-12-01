package app.minemaps.engine.geo

import app.minemaps.engine.mvt.Feature
import app.minemaps.engine.mvt.MvtDecoder
import app.minemaps.engine.mvt.VectorTile
import app.minemaps.engine.routing.RouteTracker
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal object GeoTestSupport {
    val FIXTURE_KEY = TileKey(14, 8296, 5636)

    fun decodeFixture(): VectorTile =
        MvtDecoder.decode(app.minemaps.engine.TestSupport.fixtureBytes())

    fun fixtureTransportationFeature(index: Int, partIndex: Int = 0): Pair<Feature, List<LatLng>> {
        val tile = decodeFixture()
        val layer = tile.layers["transportation"]!!
        val feature = layer.features[index]
        val pts = mvtPathToLatLngs(FIXTURE_KEY, layer.extent, feature.geometry[partIndex])
        return feature to pts
    }

    fun mvtPathToLatLngs(key: TileKey, extent: Int, path: IntArray): List<LatLng> {
        val n = (1 shl key.z).toDouble()
        val invNExtent = 1.0 / (n * extent.toDouble())
        val out = ArrayList<LatLng>(path.size / 2)
        var i = 0
        while (i + 1 < path.size) {
            val wx = (key.x.toDouble() * extent + path[i]) * invNExtent
            val wy = (key.y.toDouble() * extent + path[i + 1]) * invNExtent
            out.add(LatLng(Mercator.yToLat(wy.coerceIn(0.0, 1.0)), Mercator.xToLon(wx)))
            i += 2
        }
        return out
    }

    fun roadPolylineToLatLngs(poly: RoadPolyline): List<LatLng> {
        val out = ArrayList<LatLng>(poly.vertexCount)
        for (i in 0 until poly.vertexCount) {
            val wx = poly.pointsWxWy[i * 2]
            val wy = poly.pointsWxWy[i * 2 + 1].coerceIn(0.0, 1.0)
            out.add(LatLng(Mercator.yToLat(wy), Mercator.xToLon(wx)))
        }
        return out
    }

    fun pointToSegmentDistM(
        pLat: Double,
        pLon: Double,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
    ): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians((aLat + bLat + pLat) / 3.0))
        val bx = (bLon - aLon) * 111_320.0 * cosLat
        val by = (bLat - aLat) * 110_540.0
        val px = (pLon - aLon) * 111_320.0 * cosLat
        val py = (pLat - aLat) * 110_540.0
        val lenSq = bx * bx + by * by
        val t = if (lenSq <= 1e-9) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val cx = t * bx
        val cy = t * by
        return hypot(px - cx, py - cy) to t
    }

    fun wrappedMetersBetween(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dLat = (bLat - aLat) * 110_540.0
        val dLonDeg = ((bLon - aLon + 540.0) % 360.0) - 180.0
        val dLon = dLonDeg * 111_320.0 * cos(Math.toRadians((aLat + bLat) * 0.5))
        return hypot(dLat, dLon)
    }

    fun wrappedPointToSegmentDistM(
        pLat: Double,
        pLon: Double,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double,
    ): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians((aLat + bLat + pLat) / 3.0))
        val dLonBA = ((bLon - aLon + 540.0) % 360.0) - 180.0
        val dLonPA = ((pLon - aLon + 540.0) % 360.0) - 180.0
        val bx = dLonBA * 111_320.0 * cosLat
        val by = (bLat - aLat) * 110_540.0
        val px = dLonPA * 111_320.0 * cosLat
        val py = (pLat - aLat) * 110_540.0
        val lenSq = bx * bx + by * by
        val t = if (lenSq <= 1e-9) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val cx = t * bx
        val cy = t * by
        return hypot(px - cx, py - cy) to t
    }

    fun wrappedPointToPolylineDistM(lat: Double, lon: Double, poly: List<LatLng>): Double {
        if (poly.isEmpty()) return Double.POSITIVE_INFINITY
        if (poly.size == 1) return wrappedMetersBetween(lat, lon, poly[0].lat, poly[0].lng)
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until poly.size - 1) {
            val (d, _) = wrappedPointToSegmentDistM(lat, lon, poly[i].lat, poly[i].lng, poly[i + 1].lat, poly[i + 1].lng)
            if (d < best) best = d
        }
        return best
    }

    fun pointToPolylineDistM(lat: Double, lon: Double, poly: List<LatLng>): Double {
        if (poly.isEmpty()) return Double.POSITIVE_INFINITY
        if (poly.size == 1) return RouteTracker.metersBetween(lat, lon, poly[0].lat, poly[0].lng)
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until poly.size - 1) {
            val (d, _) = pointToSegmentDistM(lat, lon, poly[i].lat, poly[i].lng, poly[i + 1].lat, poly[i + 1].lng)
            if (d < best) best = d
        }
        return best
    }

    fun projectProgressM(lat: Double, lon: Double, poly: List<LatLng>): Double {
        if (poly.size < 2) return 0.0
        var cum = 0.0
        var bestDist = Double.POSITIVE_INFINITY
        var bestS = 0.0
        for (i in 0 until poly.size - 1) {
            val a = poly[i]
            val b = poly[i + 1]
            val segLen = RouteTracker.metersBetween(a.lat, a.lng, b.lat, b.lng)
            val (d, t) = pointToSegmentDistM(lat, lon, a.lat, a.lng, b.lat, b.lng)
            if (d < bestDist) {
                bestDist = d
                bestS = cum + t * segLen
            }
            cum += segLen
        }
        return bestS
    }

    fun polylineTotalLengthM(poly: List<LatLng>): Double {
        var total = 0.0
        for (i in 0 until poly.size - 1) {
            total += RouteTracker.metersBetween(poly[i].lat, poly[i].lng, poly[i + 1].lat, poly[i + 1].lng)
        }
        return total
    }

    fun samplePolylineAtMeters(poly: List<LatLng>, targetM: Double): Pair<LatLng, Float> {
        val total = polylineTotalLengthM(poly)
        val s = targetM.coerceIn(0.0, total)
        var cum = 0.0
        for (i in 0 until poly.size - 1) {
            val a = poly[i]
            val b = poly[i + 1]
            val segLen = RouteTracker.metersBetween(a.lat, a.lng, b.lat, b.lng)
            if (cum + segLen >= s || i == poly.size - 2) {
                val t = if (segLen <= 1e-6) 0.0 else ((s - cum) / segLen).coerceIn(0.0, 1.0)
                val lat = a.lat + (b.lat - a.lat) * t
                val lon = a.lng + (b.lng - a.lng) * t
                val bearing = bearingBetween(a.lat, a.lng, b.lat, b.lng)
                return LatLng(lat, lon) to bearing
            }
            cum += segLen
        }
        return poly.last() to 0f
    }

    fun bearingBetween(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Float {
        val ax = Mercator.lonToX(aLon)
        val ay = Mercator.latToY(aLat)
        val bx = Mercator.lonToX(bLon)
        val by = Mercator.latToY(bLat)
        return AngleMath.normalizeDeg(Math.toDegrees(atan2(bx - ax, -(by - ay)))).toFloat()
    }

    fun shortestAngleDeltaDeg(fromDeg: Float, toDeg: Float): Double =
        AngleMath.shortestDeltaDeg(fromDeg.toDouble(), toDeg.toDouble())

    fun replay60Hz(
        smoother: LocationSmoother,
        startMs: Long,
        endMs: Long,
        stepMs: Long = 16L,
    ): List<Pair<Long, SmoothedPose>> {
        val out = ArrayList<Pair<Long, SmoothedPose>>()
        var t = startMs
        while (t <= endMs) {
            val pose = smoother.sample(t)
            assertNotNull(pose, "sample($t) must not be null during replay")
            assertTrue(pose.lat.isFinite() && pose.lon.isFinite(), "non-finite position at t=$t: $pose")
            assertTrue(pose.headingDeg.isFinite(), "non-finite heading at t=$t: $pose")
            assertTrue(pose.headingDeg >= 0f && pose.headingDeg < 360f, "heading out of [0, 360) at t=$t: ${pose.headingDeg}")
            assertTrue(pose.accuracyM.isFinite() && pose.speedMps.isFinite(), "non-finite acc/speed at t=$t: $pose")
            out.add(t to pose)
            if (t == endMs) break
            val next = t + stepMs
            t = if (next > endMs) endMs else next
        }
        return out
    }

    fun worldXY(lat: Double, lon: Double): Pair<Double, Double> {
        val rawX = Mercator.lonToX(lon)
        return (rawX - floor(rawX)) to Mercator.latToY(lat)
    }
}
