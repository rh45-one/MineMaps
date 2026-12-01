package app.minemaps.engine.routing

import app.minemaps.engine.geo.AngleMath
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.Mercator
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class TrafficSpeed { NORMAL, SLOW, TRAFFIC_JAM }

enum class TurnDirection { STRAIGHT, SLIGHT_LEFT, LEFT, SHARP_LEFT, SLIGHT_RIGHT, RIGHT, SHARP_RIGHT, U_TURN, ROUNDABOUT, ARRIVE, DEPART }

data class TrafficInterval(val startPointIndex: Int, val endPointIndex: Int, val speed: TrafficSpeed)

data class RouteStep(
    val instruction: String,
    val roadName: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val direction: TurnDirection,
    val maneuverPoint: LatLng,
)

data class RoutePlan(
    val points: List<LatLng>,
    val steps: List<RouteStep>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val trafficIntervals: List<TrafficInterval> = emptyList(),
    val providerLabel: String = "OSRM",
)

data class RouteProgress(
    val currentStep: RouteStep?,
    val distanceToNextStepMeters: Double,
    val remainingDistanceMeters: Double,
    val remainingDurationSeconds: Double,
    val offRouteMeters: Double,
    val arrived: Boolean,
)

/** Google's standard encoded polyline format (precision 1e-5, or 1e-6 for polyline6). */
object PolylineCodec {
    private const val MAX_POINTS = 50_000

    fun decode(encoded: String, precision: Double = 1e5): List<LatLng> {
        if (encoded.isBlank()) return emptyList()
        val out = ArrayList<LatLng>(min(encoded.length / 4 + 1, 4096))
        var index = 0
        val len = encoded.length
        var lat = 0L
        var lng = 0L
        while (index < len && out.size < MAX_POINTS) {
            var result = 0L
            var shift = 0
            while (true) {
                if (index >= len || shift > 60) return out
                val b = encoded[index++].code - 63
                if (b < 0) return out
                result = result or ((b.toLong() and 0x1fL) shl shift)
                shift += 5
                if (b < 0x20) break
            }
            lat += if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)

            result = 0L
            shift = 0
            while (true) {
                if (index >= len || shift > 60) return out
                val b = encoded[index++].code - 63
                if (b < 0) return out
                result = result or ((b.toLong() and 0x1fL) shl shift)
                shift += 5
                if (b < 0x20) break
            }
            lng += if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)

            val dLat = lat / precision
            val dLng = lng / precision
            if (dLat in -90.0..90.0 && dLng in -180.0..180.0) out.add(LatLng(dLat, dLng))
        }
        return out
    }
}

object RouteTracker {
    const val OFF_ROUTE_THRESHOLD_M = 85.0
    const val ARRIVAL_THRESHOLD_M = 30.0

    fun metersBetween(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dx = (bLon - aLon) * 111_320.0 * cos(Math.toRadians((aLat + bLat) * 0.5))
        val dy = (bLat - aLat) * 110_540.0
        return hypot(dx, dy)
    }

    /** Evaluates the user's current position against [plan] and returns step/ETA progress. */
    fun evaluate(plan: RoutePlan, lat: Double, lon: Double): RouteProgress {
        val pts = plan.points
        if (pts.isEmpty()) {
            return RouteProgress(plan.steps.firstOrNull(), 0.0, plan.distanceMeters, plan.durationSeconds, 0.0, false)
        }
        val dest = pts.last()
        val distToDest = metersBetween(lat, lon, dest.lat, dest.lng)
        if (distToDest <= ARRIVAL_THRESHOLD_M) {
            return RouteProgress(
                currentStep = RouteStep("Arrived at destination", "", 0.0, 0.0, TurnDirection.ARRIVE, dest),
                distanceToNextStepMeters = 0.0,
                remainingDistanceMeters = 0.0,
                remainingDurationSeconds = 0.0,
                offRouteMeters = 0.0,
                arrived = true,
            )
        }

        // Find the closest segment on the polyline.
        var bestDist = Double.MAX_VALUE
        var bestSeg = 0
        var bestT = 0.0
        for (i in 0 until max(1, pts.size - 1)) {
            val a = pts[i]
            val b = pts.getOrElse(i + 1) { a }
            val (d, t) = pointToSegmentMeters(lat, lon, a.lat, a.lng, b.lat, b.lng)
            if (d < bestDist) {
                bestDist = d
                bestSeg = i
                bestT = t
            }
        }

        // Compute remaining polyline distance from (bestSeg, bestT) to the end.
        var remDist = 0.0
        if (pts.size >= 2) {
            val a = pts[bestSeg]
            val b = pts[bestSeg + 1]
            remDist += metersBetween(a.lat, a.lng, b.lat, b.lng) * (1.0 - bestT)
            for (i in (bestSeg + 1) until (pts.size - 1)) {
                remDist += metersBetween(pts[i].lat, pts[i].lng, pts[i + 1].lat, pts[i + 1].lng)
            }
        } else {
            remDist = distToDest
        }
        val total = max(plan.distanceMeters, 1.0)
        val fraction = (remDist / total).coerceIn(0.0, 1.0)
        val remDuration = plan.durationSeconds * fraction

        // Pick the next upcoming maneuver step ahead of our position along the polyline.
        var nextStep: RouteStep? = null
        var distToNext = remDist
        if (plan.steps.isNotEmpty()) {
            var chosenIdx = -1
            var prevStepSeg = 0
            for (sIdx in plan.steps.indices) {
                val s = plan.steps[sIdx]
                val stepSeg = nearestPointIndex(pts, s.maneuverPoint.lat, s.maneuverPoint.lng, prevStepSeg)
                prevStepSeg = stepSeg
                if (s.direction == TurnDirection.DEPART && plan.steps.size > 1) continue
                if (stepSeg > bestSeg) {
                    chosenIdx = sIdx
                    break
                }
            }
            if (chosenIdx >= 0) {
                val step = plan.steps[chosenIdx]
                nextStep = step
                distToNext = metersBetween(lat, lon, step.maneuverPoint.lat, step.maneuverPoint.lng)
            } else {
                nextStep = RouteStep("Arrive at destination", "", remDist, remDuration, TurnDirection.ARRIVE, dest)
                distToNext = remDist
            }
        }

        return RouteProgress(
            currentStep = nextStep,
            distanceToNextStepMeters = distToNext,
            remainingDistanceMeters = remDist,
            remainingDurationSeconds = remDuration,
            offRouteMeters = bestDist,
            arrived = false,
        )
    }

    private fun nearestPointIndex(pts: List<LatLng>, lat: Double, lon: Double, startIdx: Int = 0): Int {
        val from = startIdx.coerceIn(0, (pts.size - 1).coerceAtLeast(0))
        var best = from
        var bestD = Double.MAX_VALUE
        for (i in from until pts.size) {
            val d = metersBetween(lat, lon, pts[i].lat, pts[i].lng)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    private fun pointToSegmentMeters(pLat: Double, pLon: Double, aLat: Double, aLon: Double, bLat: Double, bLon: Double): Pair<Double, Double> {
        val cosLat = cos(Math.toRadians((aLat + bLat + pLat) / 3.0))
        val ax = 0.0
        val ay = 0.0
        val bx = (bLon - aLon) * 111_320.0 * cosLat
        val by = (bLat - aLat) * 110_540.0
        val px = (pLon - aLon) * 111_320.0 * cosLat
        val py = (pLat - aLat) * 110_540.0
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        val t = if (lenSq <= 1e-6) 0.0 else ((px * dx + py * dy) / lenSq).coerceIn(0.0, 1.0)
        val cx = ax + t * dx
        val cy = ay + t * dy
        return hypot(px - cx, py - cy) to t
    }

    fun formatDistance(meters: Double): String {
        val m = max(0.0, meters)
        return when {
            m < 950 -> "${((m / 10.0).toInt() * 10).coerceAtLeast(10)} m"
            m < 10_000 -> String.format(java.util.Locale.US, "%.1f km", m / 1000.0)
            else -> "${(m / 1000.0).toInt()} km"
        }
    }

    fun formatDuration(seconds: Double): String {
        val mins = max(1, (seconds / 60.0).toInt())
        return if (mins < 60) "$mins min" else "${mins / 60} h ${mins % 60} min"
    }

    /** Cycles through zoom presets (Overview 14.5 -> Street 16.5 -> Block Close-up 18.5) when tapping the recenter button repeatedly while already following. */
    fun nextRecenterZoom(currentZoom: Double): Double = when {
        currentZoom < 15.8 -> 16.5
        currentZoom < 17.8 -> 18.5
        else -> 14.5
    }

    /** Computes the Google-Maps-style dynamic driving zoom based on speed (m/s) and optional OpenMapTiles road class. */
    fun targetDrivingZoom(speedMps: Float, roadClass: String? = null): Double? {
        if (!speedMps.isFinite() || speedMps < 1.5f) return null
        val kmh = speedMps * 3.6
        val bySpeed = when {
            kmh >= 100.0 -> 16.1
            kmh >= 70.0 -> 16.5
            kmh >= 40.0 -> 17.0
            kmh >= 15.0 -> 17.4
            else -> 17.8
        }
        val byRoad = when (roadClass) {
            "motorway" -> 16.0
            "trunk" -> 16.4
            "primary" -> 16.8
            "secondary", "tertiary" -> 17.2
            "minor", "service" -> 17.6
            "path", "track", "pedestrian" -> 18.0
            else -> null
        }
        return if (byRoad != null) (bySpeed * 0.6 + byRoad * 0.4) else bySpeed
    }
}

data class RouteSample(
    val lat: Double,
    val lon: Double,
    val wx: Double,
    val wy: Double,
    val arcLengthM: Double,
    val tangentHeadingDeg: Float,
)

data class RouteProjection(
    val segIndex: Int,
    val t: Double,
    val arcLengthM: Double,
    val distanceM: Double,
    val lat: Double,
    val lon: Double,
    val wx: Double,
    val wy: Double,
    val tangentHeadingDeg: Float,
)

/**
 * Precomputed Web Mercator arc-length index over [RoutePlan.points] providing O(log N) route
 * sampling and windowed/global projection without O(N) `RoutePlan` equality/hashing.
 */
class RouteGeometryIndex private constructor(
    val pointCount: Int,
    private val sourcePointCount: Int,
    val totalLengthM: Double,
    private val wx: DoubleArray,
    private val wy: DoubleArray,
    private val cumDistM: DoubleArray,
    private val segHeadingDeg: FloatArray,
) {
    fun sampleAt(arcLengthM: Double): RouteSample {
        val s = if (arcLengthM.isFinite()) arcLengthM.coerceIn(0.0, totalLengthM) else 0.0
        val segIdx = findSegIndex(s)
        val (px, py) = worldPosOnSeg(segIdx, s)
        val tangent = tangentAt(s, segIdx)
        val normWx = wrapWx(px)
        val clampedWy = py.coerceIn(0.0, 1.0)
        return RouteSample(
            lat = Mercator.yToLat(clampedWy),
            lon = Mercator.xToLon(normWx),
            wx = normWx,
            wy = clampedWy,
            arcLengthM = s,
            tangentHeadingDeg = tangent,
        )
    }

    internal fun unwrappedWorldPosAt(arcLengthM: Double): Pair<Double, Double> {
        val s = if (arcLengthM.isFinite()) arcLengthM.coerceIn(0.0, totalLengthM) else 0.0
        return worldPosOnSeg(findSegIndex(s), s)
    }

    fun snapLocal(
        lat: Double,
        lon: Double,
        prevArcLengthM: Double?,
        maxBackM: Double = 35.0,
        maxForwardM: Double = 300.0,
        refHeadingDeg: Float? = null,
        maxSnapDistM: Double = 45.0,
    ): RouteProjection? = snapLocal(
        lat = lat,
        lon = lon,
        prevArcLengthM = prevArcLengthM,
        maxBackM = maxBackM,
        maxForwardM = maxForwardM,
        refHeadingDeg = refHeadingDeg,
        maxSnapDistM = maxSnapDistM,
        penalizeBackward = true,
    )

    internal fun snapLocal(
        lat: Double,
        lon: Double,
        prevArcLengthM: Double?,
        maxBackM: Double = 35.0,
        maxForwardM: Double = 300.0,
        refHeadingDeg: Float? = null,
        maxSnapDistM: Double = 45.0,
        penalizeBackward: Boolean = true,
    ): RouteProjection? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (!maxSnapDistM.isFinite() || maxSnapDistM < 0.0) return null
        if (!maxBackM.isFinite() || maxBackM < 0.0 || !maxForwardM.isFinite() || maxForwardM < 0.0) return null
        if (prevArcLengthM == null) {
            return snapGlobal(lat, lon, refHeadingDeg, maxSnapDistM)
        }
        if (!prevArcLengthM.isFinite()) return null
        val minS = max(0.0, prevArcLengthM - maxBackM)
        val maxS = min(totalLengthM, prevArcLengthM + maxForwardM)
        val startSeg = findSegIndex(minS)
        var endSeg = findSegIndex(maxS)
        while (endSeg < pointCount - 2 && cumDistM[endSeg + 1] <= maxS) {
            endSeg++
        }
        return snapInRange(
            lat = lat,
            lon = lon,
            startSeg = startSeg,
            endSeg = endSeg,
            prevArcLengthM = if (penalizeBackward) prevArcLengthM else null,
            refHeadingDeg = refHeadingDeg,
            maxSnapDistM = maxSnapDistM,
        )
    }

    fun snapGlobal(
        lat: Double,
        lon: Double,
        refHeadingDeg: Float? = null,
        maxSnapDistM: Double = 45.0,
    ): RouteProjection? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (!maxSnapDistM.isFinite() || maxSnapDistM < 0.0) return null
        return snapInRange(lat, lon, 0, pointCount - 2, null, refHeadingDeg, maxSnapDistM)
    }

    private fun snapInRange(
        lat: Double,
        lon: Double,
        startSeg: Int,
        endSeg: Int,
        prevArcLengthM: Double?,
        refHeadingDeg: Float?,
        maxSnapDistM: Double,
    ): RouteProjection? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (!maxSnapDistM.isFinite() || maxSnapDistM < 0.0) return null
        if (startSeg < 0 || endSeg >= pointCount - 1 || startSeg > endSeg) return null

        val rawFixWx = wrapWx(Mercator.lonToX(lon))
        val fixWy = Mercator.latToY(lat)
        val cosLat = cos(Math.toRadians(Mercator.clampLat(lat))).coerceAtLeast(1e-6)
        val metersPerWorld = Mercator.EARTH_CIRCUMFERENCE_M * cosLat
        val validRefH = refHeadingDeg?.takeIf { it.isFinite() }

        var bestScore = Double.POSITIVE_INFINITY
        var bestSeg = -1
        var bestT = 0.0
        var bestDistM = 0.0
        var bestS = 0.0

        for (i in startSeg..endSeg) {
            val ax = wx[i]
            val ay = wy[i]
            val targetWx = ax + wrapDeltaWx(rawFixWx - wrapWx(ax))
            val sx = wx[i + 1] - ax
            val sy = wy[i + 1] - ay
            val lenSq = sx * sx + sy * sy
            val t = if (lenSq <= 1e-24) 0.0 else (((targetWx - ax) * sx + (fixWy - ay) * sy) / lenSq).coerceIn(0.0, 1.0)
            val px = ax + t * sx
            val py = ay + t * sy
            val distM = hypot((targetWx - px) * metersPerWorld, (fixWy - py) * metersPerWorld)
            if (distM > maxSnapDistM) continue

            val segLenM = cumDistM[i + 1] - cumDistM[i]
            val sCand = cumDistM[i] + t * segLenM

            var score = distM
            if (validRefH != null) {
                val hDiff = abs(AngleMath.shortestDeltaDeg(validRefH.toDouble(), segHeadingDeg[i].toDouble()))
                score += headingPenaltyM(hDiff)
            }
            if (prevArcLengthM != null && sCand < prevArcLengthM - 3.0) {
                score += min(15.0, (prevArcLengthM - sCand) * 0.25)
            }

            if (score < bestScore) {
                bestScore = score
                bestSeg = i
                bestT = t
                bestDistM = distM
                bestS = sCand
            }
        }

        if (bestSeg < 0) return null
        val sample = sampleAt(bestS)
        return RouteProjection(
            segIndex = bestSeg,
            t = bestT,
            arcLengthM = bestS,
            distanceM = bestDistM,
            lat = sample.lat,
            lon = sample.lon,
            wx = sample.wx,
            wy = sample.wy,
            tangentHeadingDeg = sample.tangentHeadingDeg,
        )
    }

    private fun findSegIndex(s: Double): Int {
        val lastSeg = pointCount - 2
        if (lastSeg <= 0) return 0
        if (s >= totalLengthM) {
            var idx = lastSeg
            while (idx > 0 && cumDistM[idx + 1] - cumDistM[idx] <= 1e-6) idx--
            return idx
        }
        var lo = 0
        var hi = pointCount - 1
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (cumDistM[mid] <= s) lo = mid else hi = mid
        }
        return lo.coerceIn(0, lastSeg)
    }

    private fun worldPosOnSeg(segIdx: Int, s: Double): Pair<Double, Double> {
        val segLen = cumDistM[segIdx + 1] - cumDistM[segIdx]
        val t = if (segLen <= 1e-6) 0.0 else ((s - cumDistM[segIdx]) / segLen).coerceIn(0.0, 1.0)
        return (wx[segIdx] + (wx[segIdx + 1] - wx[segIdx]) * t) to (wy[segIdx] + (wy[segIdx + 1] - wy[segIdx]) * t)
    }

    private fun tangentAt(s: Double, segIdx: Int): Float {
        if (totalLengthM <= 1e-6) return segHeadingDeg[segIdx]
        val sBack = max(0.0, s - 3.0)
        val sFwd = min(totalLengthM, s + 5.0)
        val (bx, by) = worldPosOnSeg(findSegIndex(sBack), sBack)
        val (fx, fy) = worldPosOnSeg(findSegIndex(sFwd), sFwd)
        val midLat = Mercator.yToLat(((by + fy) * 0.5).coerceIn(0.0, 1.0))
        val cosLat = cos(Math.toRadians(Mercator.clampLat(midLat))).coerceAtLeast(1e-6)
        val metersPerWorld = Mercator.EARTH_CIRCUMFERENCE_M * cosLat
        val dxM = (fx - bx) * metersPerWorld
        val dyM = (fy - by) * metersPerWorld
        return if (hypot(dxM, dyM) >= 1.5) {
            AngleMath.normalizeDeg(Math.toDegrees(atan2(dxM, -dyM)).toFloat())
        } else {
            segHeadingDeg[segIdx]
        }
    }

    companion object {
        private val cacheLock = Any()
        private val cache = arrayOfNulls<Pair<WeakReference<RoutePlan>, RouteGeometryIndex>>(2)
        private var nextSlot = 0

        internal fun headingPenaltyM(hDiffDeg: Double): Double = if (hDiffDeg <= 45.0) {
            (hDiffDeg / 45.0) * 4.0
        } else {
            val excess = (hDiffDeg - 45.0) / 45.0
            4.0 + excess * excess * 22.0
        }

        fun forPlan(plan: RoutePlan): RouteGeometryIndex? {
            val sourceCount = plan.points.size
            if (sourceCount < 2) return null

            synchronized(cacheLock) {
                for (slot in cache) {
                    if (slot != null && slot.first.get() === plan && slot.second.sourcePointCount == sourceCount) {
                        return slot.second
                    }
                }
            }

            val built = build(plan) ?: return null
            synchronized(cacheLock) {
                for (slot in cache) {
                    if (slot != null && slot.first.get() === plan && slot.second.sourcePointCount == sourceCount) {
                        return slot.second
                    }
                }
                cache[nextSlot] = WeakReference(plan) to built
                nextSlot = (nextSlot + 1) and 1
            }
            return built
        }

        private fun build(plan: RoutePlan): RouteGeometryIndex? {
            val rawPts = plan.points
            val filtered = ArrayList<LatLng>(rawPts.size)
            for (p in rawPts) {
                if (p.lat.isFinite() && p.lng.isFinite() && p.lat in -90.0..90.0 && p.lng in -180.0..180.0) {
                    filtered.add(p)
                }
            }
            val n = filtered.size
            if (n < 2) return null

            val wx = DoubleArray(n)
            val wy = DoubleArray(n)
            val cumDistM = DoubleArray(n)
            val segHeadingDeg = FloatArray(n - 1)

            wx[0] = wrapWx(Mercator.lonToX(filtered[0].lng))
            wy[0] = Mercator.latToY(filtered[0].lat)
            cumDistM[0] = 0.0

            for (i in 1 until n) {
                val rawWx = wrapWx(Mercator.lonToX(filtered[i].lng))
                val prevWx = wx[i - 1]
                val dWx = wrapDeltaWx(rawWx - wrapWx(prevWx))
                wx[i] = prevWx + dWx
                wy[i] = Mercator.latToY(filtered[i].lat)

                val midLat = (filtered[i - 1].lat + filtered[i].lat) * 0.5
                val cosLat = cos(Math.toRadians(Mercator.clampLat(midLat))).coerceAtLeast(1e-6)
                val metersPerWorld = Mercator.EARTH_CIRCUMFERENCE_M * cosLat
                val dxM = dWx * metersPerWorld
                val dyM = (wy[i] - wy[i - 1]) * metersPerWorld
                val segLen = hypot(dxM, dyM)
                cumDistM[i] = cumDistM[i - 1] + segLen
                segHeadingDeg[i - 1] = if (segLen > 1e-3) {
                    AngleMath.normalizeDeg(Math.toDegrees(atan2(dxM, -dyM)).toFloat())
                } else {
                    Float.NaN
                }
            }

            var lastValid = Float.NaN
            for (i in segHeadingDeg.indices) {
                if (!segHeadingDeg[i].isNaN()) lastValid = segHeadingDeg[i] else if (!lastValid.isNaN()) segHeadingDeg[i] = lastValid
            }
            lastValid = Float.NaN
            for (i in segHeadingDeg.indices.reversed()) {
                if (!segHeadingDeg[i].isNaN()) lastValid = segHeadingDeg[i] else if (!lastValid.isNaN()) segHeadingDeg[i] = lastValid else segHeadingDeg[i] = 0f
            }

            return RouteGeometryIndex(
                pointCount = n,
                sourcePointCount = rawPts.size,
                totalLengthM = cumDistM[n - 1],
                wx = wx,
                wy = wy,
                cumDistM = cumDistM,
                segHeadingDeg = segHeadingDeg,
            )
        }

        private fun wrapWx(wx: Double): Double = wx - floor(wx)

        private fun wrapDeltaWx(d: Double): Double = when {
            d > 0.5 -> d - 1.0
            d < -0.5 -> d + 1.0
            else -> d
        }
    }
}

