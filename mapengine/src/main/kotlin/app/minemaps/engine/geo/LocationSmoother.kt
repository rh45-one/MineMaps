package app.minemaps.engine.geo

import app.minemaps.engine.routing.RouteGeometryIndex
import app.minemaps.engine.routing.RoutePlan
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

object AngleMath {
    /** Normalizes [deg] into [0.0, 360.0); non-finite inputs return 0.0. */
    fun normalizeDeg(deg: Double): Double {
        if (!deg.isFinite()) return 0.0
        val m = deg % 360.0
        val r = if (m < 0.0) m + 360.0 else m
        val clean = if (r >= 360.0 || r == 0.0) 0.0 else r
        return clean
    }

    /** Normalizes [deg] into [0f, 360f); non-finite inputs return 0f. */
    fun normalizeDeg(deg: Float): Float {
        if (!deg.isFinite()) return 0f
        val r = normalizeDeg(deg.toDouble()).toFloat()
        return if (r >= 360f || r == 0f) 0f else r
    }

    /** Signed shortest angular difference `to - from` in (-180.0, 180.0]. */
    fun shortestDeltaDeg(from: Double, to: Double): Double {
        if (!from.isFinite() || !to.isFinite()) return 0.0
        var d = (to - from) % 360.0
        if (d > 180.0) d -= 360.0 else if (d <= -180.0) d += 360.0
        return if (d == 0.0) 0.0 else d
    }

    /** Signed shortest angular difference `to - from` in (-180f, 180f]. */
    fun shortestDeltaDeg(from: Float, to: Float): Float {
        if (!from.isFinite() || !to.isFinite()) return 0f
        val r = shortestDeltaDeg(from.toDouble(), to.toDouble()).toFloat()
        return if (r <= -180f) 180f else if (r == 0f) 0f else r
    }

    /** Circular linear interpolation from [from] to [to] along shortest arc, returning [0.0, 360.0). */
    fun lerpAngleDeg(from: Double, to: Double, t: Double): Double {
        val clamped = if (t.isFinite()) t.coerceIn(0.0, 1.0) else 0.0
        return normalizeDeg(from + shortestDeltaDeg(from, to) * clamped)
    }

    /** Circular linear interpolation in Float, returning [0f, 360f). */
    fun lerpAngleDeg(from: Float, to: Float, t: Float): Float {
        val clamped = if (t.isFinite()) t.coerceIn(0f, 1f) else 0f
        return normalizeDeg(lerpAngleDeg(from.toDouble(), to.toDouble(), clamped.toDouble()).toFloat())
    }
}

data class GpsFix(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val bearingDeg: Float?,
    val speedMps: Float?,
    val timestampMs: Long,
)

data class SmoothedPose(
    val lat: Double,
    val lon: Double,
    val headingDeg: Float,
    val accuracyM: Float,
    val speedMps: Float,
    val isAnimating: Boolean,
    val snappedToRoad: Boolean,
)

/**
 * Pure-JVM, deterministic, thread-safe trajectory and heading smoother for driving navigation
 * and free-driving map rendering.
 *
 * All motion is explicitly parameterized by caller-supplied timestamps (`nowMs`) so unit tests can
 * replay 60 Hz frames deterministically without wall-clock sleeps, and runtime loops can drive both
 * the location arrow and follow-camera coherently from a single [sample] call per frame.
 */
class LocationSmoother(private val config: Config = Config()) {
    data class Config(
        // Adaptive glide timing (F5)
        val defaultGlideMs: Long = 1000L,
        val minGlideMs: Long = 350L,
        val maxGlideMs: Long = 2500L,
        val cadenceMultiplier: Double = 1.15,
        val gapThresholdMs: Long = 3000L,
        val gapCatchUpMinMs: Long = 900L,
        val gapCatchUpMaxMs: Long = 1600L,

        // Teleport & stationary jitter (F6)
        val teleportDistanceM: Double = 300.0,
        val teleportImpliedSpeedMps: Double = 100.0,
        val teleportSpeedMinDistM: Double = 50.0,
        val stationaryEnterDistM: Double = 2.5,
        val stationaryEnterSpeedMps: Float = 0.6f,
        val stationarySettleMinMs: Long = 350L,
        val stationarySettleMaxMs: Long = 1000L,
        val stationaryExitMinDistM: Double = 4.5,
        val stationaryExitSpeedMps: Float = 1.2f,
        val stationaryExitMovingDistM: Double = 2.0,
        val stationaryCreepSpeedMps: Float = 0.7f,
        val stationaryCreepExitMinDistM: Double = 1.5,
        val stationaryNullCreepDistM: Double = 2.4,
        val stationaryNullCreepTwoStepDistM: Double = 3.2,
        val stationaryNullDwellMs: Long = 1500L,
        val stationaryHeadingDeadbandDeg: Double = 2.5,

        // Route snapping (F1)
        val routeBaseSnapDistM: Double = 25.0,
        val routeMinSnapDistM: Double = 35.0,
        val routeMaxSnapDistM: Double = 55.0,
        val routeBackwardSlopM: Double = 3.0,

        // Free-driving road matching (F2)
        val roadMinSpeedMps: Float = 1.2f,
        val roadMinDispM: Double = 3.5,
        val roadMaxAccuracyM: Float = 45f,
        val roadBaseSnapDistM: Double = 18.0,
        val roadMaxSnapDistM: Double = 26.0,
        val roadMaxAngleDiffDeg: Double = 45.0,
        val roadMaxEndTangentDiffDeg: Double = 60.0,
        val roadMaxJunctionGapM: Double = 8.0,

        // Heading smoothing (F4)
        val compassToDriveLowSpeedMps: Double = 1.2,
        val compassToDriveHighSpeedMps: Double = 2.5,
        val headingSettleMs: Long = 280L,
        val deviceHeadingGlideMs: Long = 200L,
    )

    private enum class GlideMode {
        ROUTE,
        ROAD,
        DIRECT,
        STATIONARY,
    }

    private class LocalPolyline(
        val wx: DoubleArray,
        val wy: DoubleArray,
        val cumDistM: DoubleArray,
        val segHeadingDeg: FloatArray,
    ) {
        val totalLengthM: Double get() = cumDistM[cumDistM.lastIndex]

        fun worldPosAt(sM: Double): Pair<Double, Double> {
            val s = sM.coerceIn(0.0, totalLengthM)
            if (totalLengthM <= 1e-6 || wx.size < 2) return wx[0] to wy[0]
            val seg = findSegIndex(s)
            val segLen = cumDistM[seg + 1] - cumDistM[seg]
            val t = if (segLen <= 1e-6) 0.0 else ((s - cumDistM[seg]) / segLen).coerceIn(0.0, 1.0)
            return (wx[seg] + (wx[seg + 1] - wx[seg]) * t) to (wy[seg] + (wy[seg + 1] - wy[seg]) * t)
        }

        fun tangentAt(sM: Double): Float {
            if (wx.size < 2) return 0f
            val s = sM.coerceIn(0.0, totalLengthM)
            if (totalLengthM <= 1e-6) return segHeadingDeg[0]
            val sBack = max(0.0, s - 3.0)
            val sFwd = min(totalLengthM, s + 5.0)
            val (bx, by) = worldPosAt(sBack)
            val (fx, fy) = worldPosAt(sFwd)
            val midLat = Mercator.yToLat(((by + fy) * 0.5).coerceIn(0.0, 1.0))
            val mPerWorld = metersPerWorldAtLat(midLat)
            val dxM = (fx - bx) * mPerWorld
            val dyM = (fy - by) * mPerWorld
            if (hypot(dxM, dyM) >= 1.5) {
                return AngleMath.normalizeDeg(Math.toDegrees(atan2(dxM, -dyM)).toFloat())
            }
            return segHeadingDeg[findSegIndex(s)]
        }

        private fun findSegIndex(s: Double): Int {
            val lastSeg = wx.size - 2
            if (s >= totalLengthM) {
                var idx = lastSeg
                while (idx > 0 && cumDistM[idx + 1] - cumDistM[idx] <= 1e-6) idx--
                return idx
            }
            var lo = 0
            var hi = wx.size - 1
            while (lo + 1 < hi) {
                val mid = (lo + hi) ushr 1
                if (cumDistM[mid] <= s) lo = mid else hi = mid
            }
            return lo.coerceIn(0, lastSeg)
        }

        companion object {
            fun fromUnwrappedPairs(coords: DoubleArray, count: Int): LocalPolyline {
                val n = max(2, count)
                val wx = DoubleArray(n)
                val wy = DoubleArray(n)
                val cum = DoubleArray(n)
                val segH = FloatArray(n - 1)
                for (i in 0 until n) {
                    wx[i] = coords[i * 2]
                    wy[i] = coords[i * 2 + 1]
                }
                cum[0] = 0.0
                for (i in 0 until n - 1) {
                    val midLat = Mercator.yToLat(((wy[i] + wy[i + 1]) * 0.5).coerceIn(0.0, 1.0))
                    val mPerWorld = metersPerWorldAtLat(midLat)
                    val dxM = (wx[i + 1] - wx[i]) * mPerWorld
                    val dyM = (wy[i + 1] - wy[i]) * mPerWorld
                    val len = hypot(dxM, dyM)
                    cum[i + 1] = cum[i] + len
                    segH[i] = if (len > 1e-3) AngleMath.normalizeDeg(Math.toDegrees(atan2(dxM, -dyM)).toFloat()) else Float.NaN
                }
                fillDegenerateHeadings(segH)
                return LocalPolyline(wx, wy, cum, segH)
            }
        }
    }

    private data class PolyProjection(
        val poly: RoadPolyline,
        val shiftWx: Double,
        val segIndex: Int,
        val t: Double,
        val wx: Double,
        val wy: Double,
        val sM: Double,
        val totalLenM: Double,
        val distM: Double,
        val segHeadingDeg: Float,
    )

    private data class RoadMatch(
        val path: LocalPolyline,
        val endPoly: RoadPolyline,
        val endRoadClass: String,
        val endSegHeadingDeg: Float,
        val score: Double,
    )

    private data class CreepStreakUpdate(
        val streak: Int,
        val prevWx: Double,
        val prevWy: Double,
    )

    private class Trajectory(
        val mode: GlideMode,
        val startMs: Long,
        val posEndMs: Long,
        val headingStartMs: Long,
        val headingEndMs: Long,
        val startAccuracyM: Float,
        val targetAccuracyM: Float,
        val startSpeedMps: Float,
        val targetSpeedMps: Float,
        val startHeadingDeg: Float,
        val driveHeadingStaticDeg: Float?,
        val stationaryTargetHeadingDeg: Float,
        val deviceHeadingDeg: Float? = null,
        val useDynamicTangent: Boolean,
        val snappedToRoad: Boolean,
        val latDxWorld: Double,
        val latDyWorld: Double,
        val routeIndex: RouteGeometryIndex? = null,
        val routeStartS: Double = 0.0,
        val routeTargetS: Double = 0.0,
        val routeReverse: Boolean = false,
        val localPath: LocalPolyline? = null,
    )

    private val lock = Any()

    private var hasInitialized = false
    private var lastSampleNowMs = Long.MIN_VALUE
    private var prevFixTimestampMs = Long.MIN_VALUE
    private var prevFixNowMs = Long.MIN_VALUE
    private var prevFixWx = 0.0
    private var prevFixWy = 0.0
    private var emaIntervalMs = config.defaultGlideMs.toDouble()
    private var hasEma = false

    private var anchorWx = 0.0
    private var anchorWy = 0.0
    private var isStationary = false
    private var stationaryPrevFixWx = 0.0
    private var stationaryPrevFixWy = 0.0
    private var hasStationaryPrevFix = false
    private var stationaryMoveStreak = 0
    private var nullAnchorWx = 0.0
    private var nullAnchorWy = 0.0
    private var nullPrevFixWx = 0.0
    private var nullPrevFixWy = 0.0
    private var nullDwellStartMs = Long.MIN_VALUE
    private var nullDwellFixCount = 0
    private var nullCreepStreak = 0
    private var latestDeviceHeadingDeg: Float? = null

    private var lastRoutePlanRef: java.lang.ref.WeakReference<RoutePlan>? = null
    private var lastRouteIndex: RouteGeometryIndex? = null
    private var lastRouteS: Double? = null
    private var lastMatchedRoadClass: String? = null
    private var lastMatchedPoly: RoadPolyline? = null

    private var trajectory: Trajectory? = null

    fun onLocationFix(
        fix: GpsFix,
        routePlan: RoutePlan? = null,
        roadCache: RoadNetworkCache? = null,
        deviceHeadingDeg: Float? = null,
        nowMs: Long = fix.timestampMs,
    ) {
        if (!fix.lat.isFinite() || !fix.lon.isFinite() || fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) {
            return
        }
        val cleanAccM = if (fix.accuracyM.isFinite() && fix.accuracyM >= 0f) fix.accuracyM else 20f
        val cleanBearing = fix.bearingDeg?.takeIf { it.isFinite() }?.let { AngleMath.normalizeDeg(it) }
        val cleanSpeed = fix.speedMps?.takeIf { it.isFinite() && it >= 0f }
        val cleanDevHeading = deviceHeadingDeg?.takeIf { it.isFinite() }?.let { AngleMath.normalizeDeg(it) }

        synchronized(lock) {
            if (cleanDevHeading != null) {
                latestDeviceHeadingDeg = cleanDevHeading
            }

            val effNowMs = if (lastSampleNowMs == Long.MIN_VALUE) nowMs else max(nowMs, lastSampleNowMs)
            lastSampleNowMs = effNowMs

            val rawFixWx = wrapWx(Mercator.lonToX(fix.lon))
            val fixWy = Mercator.latToY(fix.lat)

            val routeIdx = resolveRouteIndexLocked(routePlan)

            if (!hasInitialized) {
                hasInitialized = true
                prevFixTimestampMs = fix.timestampMs
                prevFixNowMs = effNowMs
                prevFixWx = rawFixWx
                prevFixWy = fixWy
                anchorWx = rawFixWx
                anchorWy = fixWy
                isStationary = cleanSpeed != null && cleanSpeed < config.stationaryEnterSpeedMps
                if (isStationary) {
                    stationaryPrevFixWx = rawFixWx
                    stationaryPrevFixWy = fixWy
                    hasStationaryPrevFix = true
                    stationaryMoveStreak = 0
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                } else if (cleanSpeed == null) {
                    stationaryPrevFixWx = 0.0
                    stationaryPrevFixWy = 0.0
                    hasStationaryPrevFix = false
                    stationaryMoveStreak = 0
                    nullAnchorWx = rawFixWx
                    nullAnchorWy = fixWy
                    nullPrevFixWx = rawFixWx
                    nullPrevFixWy = fixWy
                    nullDwellStartMs = effNowMs
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                } else {
                    stationaryPrevFixWx = 0.0
                    stationaryPrevFixWy = 0.0
                    hasStationaryPrevFix = false
                    stationaryMoveStreak = 0
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                }

                val routeSnap = if (routeIdx != null) {
                    val snapMax = snapThresholdM(cleanAccM)
                    routeIdx.snapGlobal(fix.lat, fix.lon, refHeadingDeg = cleanBearing, maxSnapDistM = snapMax)
                } else {
                    null
                }
                lastRouteS = routeSnap?.arcLengthM

                val initHeading = when {
                    cleanSpeed != null && cleanSpeed >= 1.5f && cleanBearing != null -> cleanBearing
                    latestDeviceHeadingDeg != null -> latestDeviceHeadingDeg!!
                    routeSnap != null -> routeSnap.tangentHeadingDeg
                    cleanBearing != null -> cleanBearing
                    else -> 0f
                }

                val initPos = doubleArrayOf(rawFixWx, fixWy, rawFixWx, fixWy)
                val initPath = LocalPolyline.fromUnwrappedPairs(initPos, 2)
                trajectory = Trajectory(
                    mode = if (isStationary) GlideMode.STATIONARY else GlideMode.DIRECT,
                    startMs = effNowMs,
                    posEndMs = effNowMs,
                    headingStartMs = effNowMs,
                    headingEndMs = effNowMs,
                    startAccuracyM = cleanAccM,
                    targetAccuracyM = cleanAccM,
                    startSpeedMps = cleanSpeed ?: 0f,
                    targetSpeedMps = cleanSpeed ?: 0f,
                    startHeadingDeg = initHeading,
                    driveHeadingStaticDeg = initHeading,
                    stationaryTargetHeadingDeg = initHeading,
                    deviceHeadingDeg = latestDeviceHeadingDeg,
                    useDynamicTangent = false,
                    snappedToRoad = false,
                    latDxWorld = 0.0,
                    latDyWorld = 0.0,
                    localPath = initPath,
                )
                return
            }

            val cur = sampleLocked(effNowMs)!!
            val curWx = wrapWx(Mercator.lonToX(cur.lon))
            val curWy = Mercator.latToY(cur.lat)
            val fixWxUnwrapped = unwrapNear(rawFixWx, curWx)
            val distFromCurM = worldDistanceM(curWx, curWy, fixWxUnwrapped, fixWy)
            val oldPrevFixWx = prevFixWx
            val oldPrevFixWy = prevFixWy
            val prevFixWxUnwrapped = unwrapNear(prevFixWx, rawFixWx)
            val distFromPrevFixM = worldDistanceM(prevFixWxUnwrapped, prevFixWy, rawFixWx, fixWy)

            val rawDtMs = if (prevFixTimestampMs != Long.MIN_VALUE && fix.timestampMs > prevFixTimestampMs) {
                fix.timestampMs - prevFixTimestampMs
            } else {
                (effNowMs - prevFixNowMs).coerceAtLeast(0L)
            }
            val dtFixSec = if (rawDtMs > 0L) rawDtMs / 1000.0 else 0.0
            val impliedSpeedMps = if (dtFixSec > 0.0) (distFromPrevFixM / dtFixSec).toFloat() else 0f
            val effectiveSpeedMps = cleanSpeed ?: impliedSpeedMps

            prevFixTimestampMs = fix.timestampMs
            prevFixNowMs = effNowMs
            prevFixWx = rawFixWx
            prevFixWy = fixWy

            // 1. Teleport check (highest priority)
            val isTeleport = distFromCurM > config.teleportDistanceM ||
                (dtFixSec > 0.0 && distFromPrevFixM > config.teleportSpeedMinDistM &&
                    (distFromPrevFixM / dtFixSec) > config.teleportImpliedSpeedMps)

            if (isTeleport) {
                isStationary = cleanSpeed != null && cleanSpeed < config.stationaryEnterSpeedMps
                if (isStationary) {
                    stationaryPrevFixWx = rawFixWx
                    stationaryPrevFixWy = fixWy
                    hasStationaryPrevFix = true
                    stationaryMoveStreak = 0
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                } else if (cleanSpeed == null) {
                    stationaryPrevFixWx = 0.0
                    stationaryPrevFixWy = 0.0
                    hasStationaryPrevFix = false
                    stationaryMoveStreak = 0
                    nullAnchorWx = rawFixWx
                    nullAnchorWy = fixWy
                    nullPrevFixWx = rawFixWx
                    nullPrevFixWy = fixWy
                    nullDwellStartMs = effNowMs
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                } else {
                    stationaryPrevFixWx = 0.0
                    stationaryPrevFixWy = 0.0
                    hasStationaryPrevFix = false
                    stationaryMoveStreak = 0
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                }
                lastMatchedRoadClass = null
                lastMatchedPoly = null

                val snapMax = snapThresholdM(cleanAccM)
                val teleportSnap = routeIdx?.snapGlobal(fix.lat, fix.lon, refHeadingDeg = cleanBearing, maxSnapDistM = snapMax)
                lastRouteS = teleportSnap?.arcLengthM

                val snapWx = teleportSnap?.wx ?: rawFixWx
                val snapWy = teleportSnap?.wy ?: fixWy
                anchorWx = snapWx
                anchorWy = snapWy

                val snapHeading = when {
                    teleportSnap != null -> teleportSnap.tangentHeadingDeg
                    cleanBearing != null && (cleanSpeed == null || cleanSpeed >= 1.2f) -> cleanBearing
                    latestDeviceHeadingDeg != null -> latestDeviceHeadingDeg!!
                    else -> cur.headingDeg
                }
                val snapPath = LocalPolyline.fromUnwrappedPairs(doubleArrayOf(snapWx, snapWy, snapWx, snapWy), 2)
                trajectory = Trajectory(
                    mode = if (isStationary) GlideMode.STATIONARY else GlideMode.DIRECT,
                    startMs = effNowMs,
                    posEndMs = effNowMs,
                    headingStartMs = effNowMs,
                    headingEndMs = effNowMs,
                    startAccuracyM = cleanAccM,
                    targetAccuracyM = cleanAccM,
                    startSpeedMps = cleanSpeed ?: 0f,
                    targetSpeedMps = cleanSpeed ?: 0f,
                    startHeadingDeg = snapHeading,
                    driveHeadingStaticDeg = snapHeading,
                    stationaryTargetHeadingDeg = snapHeading,
                    deviceHeadingDeg = latestDeviceHeadingDeg,
                    useDynamicTangent = false,
                    snappedToRoad = teleportSnap != null,
                    latDxWorld = 0.0,
                    latDyWorld = 0.0,
                    localPath = snapPath,
                )
                return
            }

            // 2. Stationary jitter hysteresis (F6)
            if (isStationary) {
                val anchorUnwrapped = unwrapNear(anchorWx, rawFixWx)
                val distFromAnchorM = worldDistanceM(anchorUnwrapped, anchorWy, rawFixWx, fixWy)
                if (hasStationaryPrevFix) {
                    val upd = updateOutwardCreepStreak(
                        anchorWx = anchorWx,
                        anchorWy = anchorWy,
                        prevWx = stationaryPrevFixWx,
                        prevWy = stationaryPrevFixWy,
                        fixWx = rawFixWx,
                        fixWy = fixWy,
                        currentStreak = stationaryMoveStreak,
                    )
                    stationaryMoveStreak = upd.streak
                    stationaryPrevFixWx = upd.prevWx
                    stationaryPrevFixWy = upd.prevWy
                } else {
                    stationaryPrevFixWx = rawFixWx
                    stationaryPrevFixWy = fixWy
                    hasStationaryPrevFix = true
                    stationaryMoveStreak = if (distFromAnchorM >= 0.3) 1 else 0
                }
                val exitDistM = max(
                    config.stationaryExitMinDistM,
                    min(cleanAccM.toDouble() * 0.45, 7.5),
                )
                val shouldExit =
                    (cleanSpeed != null && cleanSpeed >= config.stationaryExitSpeedMps &&
                        distFromAnchorM >= config.stationaryExitMovingDistM) ||
                    (cleanSpeed != null && cleanSpeed >= config.stationaryCreepSpeedMps &&
                        stationaryMoveStreak >= 2 &&
                        distFromAnchorM >= config.stationaryCreepExitMinDistM) ||
                    (cleanSpeed == null &&
                        ((stationaryMoveStreak >= 3 && distFromAnchorM >= config.stationaryNullCreepDistM) ||
                            (stationaryMoveStreak >= 2 && distFromAnchorM >= config.stationaryNullCreepTwoStepDistM))) ||
                    distFromAnchorM >= exitDistM

                if (!shouldExit) {
                    // Hold stationary anchor, update accuracy/compass only if valid & outside deadband
                    val prevTraj = trajectory!!
                    val posAnimating = effNowMs < prevTraj.posEndMs
                    val holdHeadingTarget = latestDeviceHeadingDeg ?: prevTraj.stationaryTargetHeadingDeg
                    val headingAnimating = effNowMs < prevTraj.headingEndMs
                    val targetChangedInFlight = headingAnimating && latestDeviceHeadingDeg != null &&
                        abs(AngleMath.shortestDeltaDeg(prevTraj.stationaryTargetHeadingDeg, holdHeadingTarget)) >=
                        config.stationaryHeadingDeadbandDeg
                    val hDiff = abs(AngleMath.shortestDeltaDeg(cur.headingDeg, holdHeadingTarget))

                    val newHeadingStartMs: Long
                    val newHeadingEndMs: Long
                    val newStartHeading: Float
                    val newTargetHeading: Float
                    if (headingAnimating && !targetChangedInFlight) {
                        newHeadingStartMs = prevTraj.headingStartMs
                        newHeadingEndMs = prevTraj.headingEndMs
                        newStartHeading = prevTraj.startHeadingDeg
                        newTargetHeading = prevTraj.stationaryTargetHeadingDeg
                    } else if (latestDeviceHeadingDeg != null &&
                        (targetChangedInFlight || hDiff >= config.stationaryHeadingDeadbandDeg)
                    ) {
                        newHeadingStartMs = effNowMs
                        newHeadingEndMs = effNowMs + config.deviceHeadingGlideMs
                        newStartHeading = cur.headingDeg
                        newTargetHeading = holdHeadingTarget
                    } else {
                        newHeadingStartMs = effNowMs
                        newHeadingEndMs = effNowMs
                        newStartHeading = cur.headingDeg
                        newTargetHeading = cur.headingDeg
                    }
                    val staticPath = if (posAnimating) {
                        prevTraj.localPath!!
                    } else {
                        LocalPolyline.fromUnwrappedPairs(doubleArrayOf(anchorWx, anchorWy, anchorWx, anchorWy), 2)
                    }
                    trajectory = Trajectory(
                        mode = GlideMode.STATIONARY,
                        startMs = if (posAnimating) prevTraj.startMs else effNowMs,
                        posEndMs = if (posAnimating) prevTraj.posEndMs else effNowMs,
                        headingStartMs = newHeadingStartMs,
                        headingEndMs = newHeadingEndMs,
                        startAccuracyM = if (posAnimating) prevTraj.startAccuracyM else cur.accuracyM,
                        targetAccuracyM = cleanAccM,
                        startSpeedMps = if (posAnimating) prevTraj.startSpeedMps else 0f,
                        targetSpeedMps = 0f,
                        startHeadingDeg = newStartHeading,
                        driveHeadingStaticDeg = null,
                        stationaryTargetHeadingDeg = newTargetHeading,
                        deviceHeadingDeg = latestDeviceHeadingDeg,
                        useDynamicTangent = false,
                        snappedToRoad = false,
                        latDxWorld = 0.0,
                        latDyWorld = 0.0,
                        localPath = staticPath,
                    )
                    return
                } else {
                    isStationary = false
                    stationaryMoveStreak = 0
                    hasStationaryPrevFix = false
                    nullAnchorWx = rawFixWx
                    nullAnchorWy = fixWy
                    nullPrevFixWx = rawFixWx
                    nullPrevFixWy = fixWy
                    nullDwellStartMs = effNowMs
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                }
            } else {
                var shouldEnterStationary = false
                var targetAnchorWx = curWx
                var targetAnchorWy = curWy

                if (cleanSpeed != null) {
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0
                    if (cleanSpeed < config.stationaryEnterSpeedMps && distFromCurM <= config.stationaryEnterDistM) {
                        shouldEnterStationary = true
                        val prevTraj = trajectory!!
                        val wasMoving = cur.speedMps >= config.stationaryEnterSpeedMps || effNowMs < prevTraj.posEndMs
                        if (wasMoving) {
                            targetAnchorWx = rawFixWx
                            targetAnchorWy = fixWy
                        }
                    }
                } else {
                    if (nullDwellStartMs == Long.MIN_VALUE) {
                        nullAnchorWx = rawFixWx
                        nullAnchorWy = fixWy
                        nullPrevFixWx = rawFixWx
                        nullPrevFixWy = fixWy
                        nullDwellStartMs = effNowMs
                        nullDwellFixCount = 0
                        nullCreepStreak = 0
                    } else {
                        val distFromNullAnchorM = worldDistanceM(
                            unwrapNear(nullAnchorWx, rawFixWx),
                            nullAnchorWy,
                            rawFixWx,
                            fixWy,
                        )
                        val upd = updateOutwardCreepStreak(
                            anchorWx = nullAnchorWx,
                            anchorWy = nullAnchorWy,
                            prevWx = nullPrevFixWx,
                            prevWy = nullPrevFixWy,
                            fixWx = rawFixWx,
                            fixWy = fixWy,
                            currentStreak = nullCreepStreak,
                        )
                        if (distFromNullAnchorM > config.stationaryEnterDistM || upd.streak >= 2) {
                            nullAnchorWx = rawFixWx
                            nullAnchorWy = fixWy
                            nullPrevFixWx = rawFixWx
                            nullPrevFixWy = fixWy
                            nullDwellStartMs = effNowMs
                            nullDwellFixCount = 0
                            nullCreepStreak = 0
                        } else {
                            nullPrevFixWx = upd.prevWx
                            nullPrevFixWy = upd.prevWy
                            nullCreepStreak = upd.streak
                            nullDwellFixCount++
                            if (effNowMs - nullDwellStartMs >= config.stationaryNullDwellMs && nullDwellFixCount >= 2) {
                                shouldEnterStationary = true
                                val oldPrevUnwrapped = unwrapNear(oldPrevFixWx, rawFixWx)
                                targetAnchorWx = wrapWx((oldPrevUnwrapped + rawFixWx) * 0.5)
                                targetAnchorWy = ((oldPrevFixWy + fixWy) * 0.5).coerceIn(0.0, 1.0)
                            }
                        }
                    }
                }

                if (shouldEnterStationary) {
                    isStationary = true
                    stationaryPrevFixWx = rawFixWx
                    stationaryPrevFixWy = fixWy
                    hasStationaryPrevFix = true
                    stationaryMoveStreak = 0
                    nullDwellStartMs = Long.MIN_VALUE
                    nullDwellFixCount = 0
                    nullCreepStreak = 0

                    anchorWx = targetAnchorWx
                    anchorWy = targetAnchorWy

                    val curUnwrappedWx = unwrapNear(curWx, targetAnchorWx)
                    val settleDistM = worldDistanceM(curUnwrappedWx, curWy, targetAnchorWx, targetAnchorWy)
                    val shouldSettle = settleDistM > 0.3 || cur.speedMps >= config.stationaryEnterSpeedMps
                    val settleMs = if (!shouldSettle) {
                        0L
                    } else {
                        val avgDecelSpeed = max(cur.speedMps.toDouble() * 0.5, 1.5)
                        (settleDistM / avgDecelSpeed * 1000.0).roundToLong()
                            .coerceIn(config.stationarySettleMinMs, config.stationarySettleMaxMs)
                    }

                    val holdTarget = latestDeviceHeadingDeg ?: cur.headingDeg
                    val hDiff = abs(AngleMath.shortestDeltaDeg(cur.headingDeg, holdTarget))
                    val shouldGlideHeading = latestDeviceHeadingDeg != null && hDiff >= config.stationaryHeadingDeadbandDeg
                    val newHEnd = if (shouldGlideHeading) effNowMs + config.deviceHeadingGlideMs else effNowMs
                    val staticPath = if (settleMs > 0L) {
                        LocalPolyline.fromUnwrappedPairs(
                            doubleArrayOf(curUnwrappedWx, curWy, targetAnchorWx, targetAnchorWy),
                            2,
                        )
                    } else {
                        LocalPolyline.fromUnwrappedPairs(doubleArrayOf(anchorWx, anchorWy, anchorWx, anchorWy), 2)
                    }
                    trajectory = Trajectory(
                        mode = GlideMode.STATIONARY,
                        startMs = effNowMs,
                        posEndMs = effNowMs + settleMs,
                        headingStartMs = effNowMs,
                        headingEndMs = newHEnd,
                        startAccuracyM = cur.accuracyM,
                        targetAccuracyM = cleanAccM,
                        startSpeedMps = if (settleMs > 0L) cur.speedMps else 0f,
                        targetSpeedMps = 0f,
                        startHeadingDeg = cur.headingDeg,
                        driveHeadingStaticDeg = null,
                        stationaryTargetHeadingDeg = if (shouldGlideHeading) holdTarget else cur.headingDeg,
                        deviceHeadingDeg = latestDeviceHeadingDeg,
                        useDynamicTangent = false,
                        snappedToRoad = false,
                        latDxWorld = 0.0,
                        latDyWorld = 0.0,
                        localPath = staticPath,
                    )
                    return
                }
            }

            // 3. Adaptive cadence calculation (F5)
            val glideDurMs = computeGlideDurationMs(rawDtMs)
            val motionBearing = if (distFromCurM >= 0.5) {
                worldBearingDeg(curWx, curWy, fixWxUnwrapped, fixWy)
            } else {
                null
            }

            // 4. Priority 1: Active Route Arc-Length Glide (F1)
            if (routeIdx != null) {
                val routeTraj = tryBuildRouteTrajectoryLocked(
                    fix = fix,
                    cleanAccM = cleanAccM,
                    cleanBearing = cleanBearing,
                    motionBearing = motionBearing,
                    effectiveSpeedMps = effectiveSpeedMps,
                    cur = cur,
                    curWx = curWx,
                    curWy = curWy,
                    distFromCurM = distFromCurM,
                    dtSec = dtFixSec,
                    effNowMs = effNowMs,
                    glideDurMs = glideDurMs,
                    routeIdx = routeIdx,
                )
                if (routeTraj != null) {
                    lastMatchedRoadClass = null
                    lastMatchedPoly = null
                    anchorWx = rawFixWx
                    anchorWy = fixWy
                    trajectory = routeTraj
                    return
                }
            } else {
                lastRouteS = null
            }

            // 5. Priority 2: Free-Driving Road Match via RoadNetworkCache (F2)
            if (roadCache != null &&
                cleanAccM <= config.roadMaxAccuracyM &&
                (effectiveSpeedMps >= config.roadMinSpeedMps || distFromCurM >= config.roadMinDispM)
            ) {
                val roadMatch = matchRoadPath(
                    roadCache = roadCache,
                    curWx = curWx,
                    curWy = curWy,
                    fixWx = fixWxUnwrapped,
                    fixWy = fixWy,
                    cleanAccM = cleanAccM,
                    cleanBearing = cleanBearing,
                    effectiveSpeedMps = effectiveSpeedMps,
                    dispFromCurM = distFromCurM,
                    motionBearing = motionBearing,
                )
                if (roadMatch != null) {
                    lastMatchedRoadClass = roadMatch.endRoadClass
                    lastMatchedPoly = roadMatch.endPoly
                    val path = roadMatch.path
                    val latDx = wrapDeltaWx(curWx - path.wx[0])
                    val latDy = curWy - path.wy[0]
                    anchorWx = wrapWx(path.wx[path.wx.lastIndex])
                    anchorWy = path.wy[path.wy.lastIndex].coerceIn(0.0, 1.0)
                    val alignedEndSegHeading = if (roadMatch.endPoly.isOneway ||
                        abs(AngleMath.shortestDeltaDeg(cur.headingDeg, roadMatch.endSegHeadingDeg)) <= 90f
                    ) {
                        roadMatch.endSegHeadingDeg
                    } else {
                        AngleMath.normalizeDeg(roadMatch.endSegHeadingDeg + 180f)
                    }
                    val roadStaticHeading = when {
                        cleanBearing != null && (effectiveSpeedMps >= 1.5f || distFromCurM < 2.0) -> cleanBearing
                        motionBearing != null -> motionBearing
                        else -> alignedEndSegHeading
                    }
                    trajectory = Trajectory(
                        mode = GlideMode.ROAD,
                        startMs = effNowMs,
                        posEndMs = effNowMs + glideDurMs,
                        headingStartMs = effNowMs,
                        headingEndMs = effNowMs + config.headingSettleMs,
                        startAccuracyM = cur.accuracyM,
                        targetAccuracyM = cleanAccM,
                        startSpeedMps = cur.speedMps,
                        targetSpeedMps = effectiveSpeedMps,
                        startHeadingDeg = cur.headingDeg,
                        driveHeadingStaticDeg = roadStaticHeading,
                        stationaryTargetHeadingDeg = cur.headingDeg,
                        deviceHeadingDeg = latestDeviceHeadingDeg,
                        useDynamicTangent = path.totalLengthM > 0.5,
                        snappedToRoad = true,
                        latDxWorld = latDx,
                        latDyWorld = latDy,
                        localPath = path,
                    )
                    return
                }
            }

            // 6. Priority 3: Direct Fallback Glide (F3)
            lastMatchedRoadClass = null
            lastMatchedPoly = null
            anchorWx = rawFixWx
            anchorWy = fixWy
            val directCoords = doubleArrayOf(curWx, curWy, fixWxUnwrapped, fixWy)
            val directPath = LocalPolyline.fromUnwrappedPairs(directCoords, 2)
            val driveH = when {
                cleanBearing != null && (effectiveSpeedMps >= 1.5f || distFromCurM < 2.0) -> cleanBearing
                motionBearing != null -> motionBearing
                else -> cur.headingDeg
            }
            trajectory = Trajectory(
                mode = GlideMode.DIRECT,
                startMs = effNowMs,
                posEndMs = effNowMs + glideDurMs,
                headingStartMs = effNowMs,
                headingEndMs = effNowMs + config.headingSettleMs,
                startAccuracyM = cur.accuracyM,
                targetAccuracyM = cleanAccM,
                startSpeedMps = cur.speedMps,
                targetSpeedMps = effectiveSpeedMps,
                startHeadingDeg = cur.headingDeg,
                driveHeadingStaticDeg = driveH,
                stationaryTargetHeadingDeg = cur.headingDeg,
                deviceHeadingDeg = latestDeviceHeadingDeg,
                useDynamicTangent = false,
                snappedToRoad = false,
                latDxWorld = 0.0,
                latDyWorld = 0.0,
                localPath = directPath,
            )
        }
    }

    fun onDeviceHeading(headingDeg: Float, nowMs: Long) {
        if (!headingDeg.isFinite()) return
        val normalized = AngleMath.normalizeDeg(headingDeg)

        synchronized(lock) {
            latestDeviceHeadingDeg = normalized
            val traj = trajectory ?: return
            val effNowMs = if (lastSampleNowMs == Long.MIN_VALUE) nowMs else max(nowMs, lastSampleNowMs)
            lastSampleNowMs = effNowMs

            val cur = sampleLocked(effNowMs) ?: return
            // While driving fast, compass only updates background value without disturbing road tangent
            if (traj.mode != GlideMode.STATIONARY && cur.speedMps >= config.compassToDriveHighSpeedMps) {
                return
            }

            if (traj.mode == GlideMode.STATIONARY) {
                val currentTargetOrRendered = if (effNowMs < traj.headingEndMs) traj.stationaryTargetHeadingDeg else cur.headingDeg
                if (abs(AngleMath.shortestDeltaDeg(currentTargetOrRendered, normalized)) < config.stationaryHeadingDeadbandDeg) {
                    return
                }
                trajectory = Trajectory(
                    mode = GlideMode.STATIONARY,
                    startMs = traj.startMs,
                    posEndMs = traj.posEndMs,
                    headingStartMs = effNowMs,
                    headingEndMs = effNowMs + config.deviceHeadingGlideMs,
                    startAccuracyM = traj.startAccuracyM,
                    targetAccuracyM = traj.targetAccuracyM,
                    startSpeedMps = traj.startSpeedMps,
                    targetSpeedMps = traj.targetSpeedMps,
                    startHeadingDeg = cur.headingDeg,
                    driveHeadingStaticDeg = traj.driveHeadingStaticDeg,
                    stationaryTargetHeadingDeg = normalized,
                    deviceHeadingDeg = normalized,
                    useDynamicTangent = false,
                    snappedToRoad = traj.snappedToRoad,
                    latDxWorld = 0.0,
                    latDyWorld = 0.0,
                    localPath = traj.localPath,
                )
            } else {
                val refDevH = traj.deviceHeadingDeg ?: cur.headingDeg
                if (abs(AngleMath.shortestDeltaDeg(refDevH, normalized)) < config.stationaryHeadingDeadbandDeg) {
                    return
                }
                trajectory = Trajectory(
                    mode = traj.mode,
                    startMs = traj.startMs,
                    posEndMs = traj.posEndMs,
                    headingStartMs = effNowMs,
                    headingEndMs = effNowMs + config.deviceHeadingGlideMs,
                    startAccuracyM = traj.startAccuracyM,
                    targetAccuracyM = traj.targetAccuracyM,
                    startSpeedMps = traj.startSpeedMps,
                    targetSpeedMps = traj.targetSpeedMps,
                    startHeadingDeg = cur.headingDeg,
                    driveHeadingStaticDeg = traj.driveHeadingStaticDeg,
                    stationaryTargetHeadingDeg = normalized,
                    deviceHeadingDeg = normalized,
                    useDynamicTangent = traj.useDynamicTangent,
                    snappedToRoad = traj.snappedToRoad,
                    latDxWorld = traj.latDxWorld,
                    latDyWorld = traj.latDyWorld,
                    routeIndex = traj.routeIndex,
                    routeStartS = traj.routeStartS,
                    routeTargetS = traj.routeTargetS,
                    routeReverse = traj.routeReverse,
                    localPath = traj.localPath,
                )
            }
        }
    }

    fun sample(nowMs: Long): SmoothedPose? = synchronized(lock) {
        if (!hasInitialized || trajectory == null) return@synchronized null
        val effNowMs = if (lastSampleNowMs == Long.MIN_VALUE) nowMs else max(nowMs, lastSampleNowMs)
        lastSampleNowMs = effNowMs
        sampleLocked(effNowMs)
    }

    fun reset() = synchronized(lock) {
        hasInitialized = false
        lastSampleNowMs = Long.MIN_VALUE
        prevFixTimestampMs = Long.MIN_VALUE
        prevFixNowMs = Long.MIN_VALUE
        prevFixWx = 0.0
        prevFixWy = 0.0
        emaIntervalMs = config.defaultGlideMs.toDouble()
        hasEma = false
        anchorWx = 0.0
        anchorWy = 0.0
        isStationary = false
        stationaryPrevFixWx = 0.0
        stationaryPrevFixWy = 0.0
        hasStationaryPrevFix = false
        stationaryMoveStreak = 0
        nullAnchorWx = 0.0
        nullAnchorWy = 0.0
        nullPrevFixWx = 0.0
        nullPrevFixWy = 0.0
        nullDwellStartMs = Long.MIN_VALUE
        nullDwellFixCount = 0
        nullCreepStreak = 0
        latestDeviceHeadingDeg = null
        lastRoutePlanRef = null
        lastRouteIndex = null
        lastRouteS = null
        lastMatchedRoadClass = null
        lastMatchedPoly = null
        trajectory = null
    }

    private fun sampleLocked(effNowMs: Long): SmoothedPose? {
        val traj = trajectory ?: return null
        val posDur = traj.posEndMs - traj.startMs
        val uPos = if (posDur <= 0L) 1.0 else ((effNowMs - traj.startMs).toDouble() / posDur).coerceIn(0.0, 1.0)
        val ePos = easeLinearTail(uPos)

        val outWx: Double
        val outWy: Double
        val driveHeading: Float?

        when (traj.mode) {
            GlideMode.ROUTE -> {
                val rIdx = traj.routeIndex!!
                val s = traj.routeStartS + (traj.routeTargetS - traj.routeStartS) * ePos
                val (rx, ry) = rIdx.unwrappedWorldPosAt(s)
                outWx = wrapWx(rx + traj.latDxWorld * (1.0 - ePos))
                outWy = (ry + traj.latDyWorld * (1.0 - ePos)).coerceIn(0.0, 1.0)
                driveHeading = if (traj.useDynamicTangent) {
                    val t = rIdx.sampleAt(s).tangentHeadingDeg
                    if (traj.routeReverse) AngleMath.normalizeDeg(t + 180f) else t
                } else {
                    traj.driveHeadingStaticDeg
                }
            }
            GlideMode.ROAD, GlideMode.DIRECT -> {
                val path = traj.localPath!!
                val (px, py) = path.worldPosAt(ePos * path.totalLengthM)
                outWx = wrapWx(px + traj.latDxWorld * (1.0 - ePos))
                outWy = (py + traj.latDyWorld * (1.0 - ePos)).coerceIn(0.0, 1.0)
                driveHeading = if (traj.useDynamicTangent) {
                    path.tangentAt(ePos * path.totalLengthM)
                } else {
                    traj.driveHeadingStaticDeg
                }
            }
            GlideMode.STATIONARY -> {
                val path = traj.localPath!!
                if (traj.posEndMs > traj.startMs && path.totalLengthM > 1e-6) {
                    val (px, py) = path.worldPosAt(ePos * path.totalLengthM)
                    outWx = wrapWx(px)
                    outWy = py.coerceIn(0.0, 1.0)
                } else {
                    outWx = wrapWx(path.wx[0])
                    outWy = path.wy[0].coerceIn(0.0, 1.0)
                }
                driveHeading = null
            }
        }

        val speedNow = (traj.startSpeedMps + (traj.targetSpeedMps - traj.startSpeedMps) * ePos).toFloat().coerceAtLeast(0f)
        val accNow = (traj.startAccuracyM + (traj.targetAccuracyM - traj.startAccuracyM) * ePos).toFloat().coerceAtLeast(0f)

        val targetHeadingNow: Float = if (traj.mode == GlideMode.STATIONARY) {
            traj.stationaryTargetHeadingDeg
        } else {
            val devH = traj.deviceHeadingDeg
            val drvH = driveHeading
            when {
                devH == null -> drvH ?: traj.startHeadingDeg
                drvH == null -> devH
                speedNow < config.compassToDriveLowSpeedMps -> devH
                speedNow >= config.compassToDriveHighSpeedMps -> drvH
                else -> {
                    val t = ((speedNow - config.compassToDriveLowSpeedMps) /
                        (config.compassToDriveHighSpeedMps - config.compassToDriveLowSpeedMps)).coerceIn(0.0, 1.0)
                    val wDrive = smoothstep(t).toFloat()
                    AngleMath.lerpAngleDeg(devH, drvH, wDrive)
                }
            }
        }

        val hDur = traj.headingEndMs - traj.headingStartMs
        val uHead = if (hDur <= 0L) 1.0 else ((effNowMs - traj.headingStartMs).toDouble() / hDur).coerceIn(0.0, 1.0)
        val hb = smoothstep(uHead).toFloat()
        val headingNow = AngleMath.lerpAngleDeg(traj.startHeadingDeg, targetHeadingNow, hb)

        val lat = Mercator.yToLat(outWy)
        val lon = Mercator.xToLon(outWx)
        val isAnimating = effNowMs < traj.posEndMs || effNowMs < traj.headingEndMs

        return SmoothedPose(
            lat = lat,
            lon = lon,
            headingDeg = headingNow,
            accuracyM = accNow,
            speedMps = speedNow,
            isAnimating = isAnimating,
            snappedToRoad = traj.snappedToRoad,
        )
    }

    private fun resolveRouteIndexLocked(plan: RoutePlan?): RouteGeometryIndex? {
        if (plan == null) {
            lastRoutePlanRef = null
            lastRouteIndex = null
            lastRouteS = null
            return null
        }
        val cachedPlan = lastRoutePlanRef?.get()
        val cachedIdx = lastRouteIndex
        if (cachedPlan === plan && cachedIdx != null) {
            return cachedIdx
        }
        val idx = RouteGeometryIndex.forPlan(plan)
        lastRoutePlanRef = java.lang.ref.WeakReference(plan)
        lastRouteIndex = idx
        lastRouteS = null
        return idx
    }

    private fun tryBuildRouteTrajectoryLocked(
        fix: GpsFix,
        cleanAccM: Float,
        cleanBearing: Float?,
        motionBearing: Float?,
        effectiveSpeedMps: Float,
        cur: SmoothedPose,
        curWx: Double,
        curWy: Double,
        distFromCurM: Double,
        dtSec: Double,
        effNowMs: Long,
        glideDurMs: Long,
        routeIdx: RouteGeometryIndex,
    ): Trajectory? {
        val snapMax = snapThresholdM(cleanAccM)
        val refH = when {
            cleanBearing != null && effectiveSpeedMps >= 1.5f -> cleanBearing
            motionBearing != null && distFromCurM >= 4.0 && effectiveSpeedMps >= 1.5f -> motionBearing
            effectiveSpeedMps >= 1.5f -> cur.headingDeg
            else -> cleanBearing
        }
        val prevS = lastRouteS
        val snap = if (prevS != null) {
            val maxForwardM = max(150.0, effectiveSpeedMps * dtSec * 3.0 + 50.0).coerceAtMost(1500.0)
            val localSnap = routeIdx.snapLocal(
                lat = fix.lat,
                lon = fix.lon,
                prevArcLengthM = prevS,
                maxBackM = 35.0,
                maxForwardM = maxForwardM,
                refHeadingDeg = refH,
                maxSnapDistM = snapMax,
            )
            if (localSnap == null) {
                routeIdx.snapGlobal(
                    lat = fix.lat,
                    lon = fix.lon,
                    refHeadingDeg = refH,
                    maxSnapDistM = snapMax,
                )
            } else if (refH != null && shouldCheckGlobalRouteRecovery(localSnap, prevS, refH, effectiveSpeedMps, distFromCurM)) {
                val globalSnap = routeIdx.snapGlobal(
                    lat = fix.lat,
                    lon = fix.lon,
                    refHeadingDeg = refH,
                    maxSnapDistM = snapMax,
                )
                if (globalSnap != null && isBetterGlobalRouteRecovery(globalSnap, localSnap, refH)) {
                    globalSnap
                } else {
                    localSnap
                }
            } else {
                localSnap
            }
        } else {
            routeIdx.snapGlobal(
                lat = fix.lat,
                lon = fix.lon,
                refHeadingDeg = refH,
                maxSnapDistM = snapMax,
            )
        }

        if (snap == null) {
            lastRouteS = null
            return null
        }

        // Project curPose onto local route window around snap.arcLengthM for C0 continuity
        val prevMode = trajectory?.mode
        val curRefH = when {
            prevMode == GlideMode.ROUTE -> cur.headingDeg
            prevMode == GlideMode.ROAD && cur.speedMps >= config.compassToDriveHighSpeedMps -> cur.headingDeg
            effectiveSpeedMps >= 1.5f && cleanBearing != null -> cleanBearing
            effectiveSpeedMps >= 1.5f && motionBearing != null -> motionBearing
            else -> snap.tangentHeadingDeg
        }
        val window = max(120.0, distFromCurM + 50.0)
        val curSnap = routeIdx.snapLocal(
            lat = cur.lat,
            lon = cur.lon,
            prevArcLengthM = snap.arcLengthM,
            maxBackM = window,
            maxForwardM = window,
            refHeadingDeg = curRefH,
            maxSnapDistM = snapMax * 1.5,
            penalizeBackward = false,
        )

        if (curSnap == null) {
            // Returning from far off-route: let direct or road fallback glide in smoothly first
            lastRouteS = snap.arcLengthM
            return null
        }

        val startS = curSnap.arcLengthM
        var targetS = snap.arcLengthM
        if (effectiveSpeedMps >= 1.0f && targetS >= startS - config.routeBackwardSlopM && targetS < startS) {
            targetS = startS
        }

        val arcDelta = abs(targetS - startS)
        val maxRouteDetour = max(distFromCurM * 1.8 + 20.0, distFromCurM + 40.0)
        if (arcDelta > maxRouteDetour) {
            lastRouteS = snap.arcLengthM
            return null
        }

        lastRouteS = targetS
        val (startRouteWx, startRouteWy) = routeIdx.unwrappedWorldPosAt(startS)
        val curWxNearRoute = unwrapNear(curWx, startRouteWx)
        val latDx = curWxNearRoute - startRouteWx
        val latDy = curWy - startRouteWy
        val reverse = targetS < startS - config.routeBackwardSlopM

        return Trajectory(
            mode = GlideMode.ROUTE,
            startMs = effNowMs,
            posEndMs = effNowMs + glideDurMs,
            headingStartMs = effNowMs,
            headingEndMs = effNowMs + config.headingSettleMs,
            startAccuracyM = cur.accuracyM,
            targetAccuracyM = cleanAccM,
            startSpeedMps = cur.speedMps,
            targetSpeedMps = effectiveSpeedMps,
            startHeadingDeg = cur.headingDeg,
            driveHeadingStaticDeg = snap.tangentHeadingDeg,
            stationaryTargetHeadingDeg = cur.headingDeg,
            deviceHeadingDeg = latestDeviceHeadingDeg,
            useDynamicTangent = routeIdx.totalLengthM > 1.0,
            snappedToRoad = true,
            latDxWorld = latDx,
            latDyWorld = latDy,
            routeIndex = routeIdx,
            routeStartS = startS,
            routeTargetS = targetS,
            routeReverse = reverse,
        )
    }

    private fun shouldCheckGlobalRouteRecovery(
        localSnap: app.minemaps.engine.routing.RouteProjection,
        prevS: Double,
        refH: Float,
        effectiveSpeedMps: Float,
        distFromCurM: Double,
    ): Boolean {
        val localHDiff = abs(AngleMath.shortestDeltaDeg(refH, localSnap.tangentHeadingDeg))
        if (localHDiff > 75f) return true
        return effectiveSpeedMps >= 1.5f &&
            distFromCurM >= 4.0 &&
            localSnap.arcLengthM < prevS - config.routeBackwardSlopM &&
            localHDiff > 55f
    }

    private fun isBetterGlobalRouteRecovery(
        globalSnap: app.minemaps.engine.routing.RouteProjection,
        localSnap: app.minemaps.engine.routing.RouteProjection,
        refH: Float,
    ): Boolean {
        val globalHDiff = abs(AngleMath.shortestDeltaDeg(refH, globalSnap.tangentHeadingDeg))
        if (globalHDiff >= 50f) return false
        val localHDiff = abs(AngleMath.shortestDeltaDeg(refH, localSnap.tangentHeadingDeg))
        val localScore = localSnap.distanceM + RouteGeometryIndex.headingPenaltyM(localHDiff.toDouble())
        val globalScore = globalSnap.distanceM + RouteGeometryIndex.headingPenaltyM(globalHDiff.toDouble())
        return globalScore + 8.0 < localScore
    }

    private fun updateOutwardCreepStreak(
        anchorWx: Double,
        anchorWy: Double,
        prevWx: Double,
        prevWy: Double,
        fixWx: Double,
        fixWy: Double,
        currentStreak: Int,
    ): CreepStreakUpdate {
        val anchorUnwrappedWx = unwrapNear(anchorWx, fixWx)
        val prevUnwrappedWx = unwrapNear(prevWx, fixWx)
        val midLat = Mercator.yToLat(((anchorWy + fixWy) * 0.5).coerceIn(0.0, 1.0))
        val mPerWorld = metersPerWorldAtLat(midLat)

        val aToFixX = (fixWx - anchorUnwrappedWx) * mPerWorld
        val aToFixY = (fixWy - anchorWy) * mPerWorld
        val distFromAnchorM = hypot(aToFixX, aToFixY)
        if (distFromAnchorM < 0.3) {
            return CreepStreakUpdate(0, fixWx, fixWy)
        }

        val stepX = (fixWx - prevUnwrappedWx) * mPerWorld
        val stepY = (fixWy - prevWy) * mPerWorld
        val stepDistM = hypot(stepX, stepY)
        if (stepDistM < 0.25) {
            return CreepStreakUpdate(currentStreak, prevWx, prevWy)
        }

        val aToPrevX = (prevUnwrappedWx - anchorUnwrappedWx) * mPerWorld
        val aToPrevY = (prevWy - anchorWy) * mPerWorld
        val prevDistFromAnchorM = hypot(aToPrevX, aToPrevY)
        if (prevDistFromAnchorM < 0.3) {
            return CreepStreakUpdate(currentStreak + 1, fixWx, fixWy)
        }

        val cosOutward = (aToPrevX * stepX + aToPrevY * stepY) / (prevDistFromAnchorM * stepDistM)
        val nextStreak = if (cosOutward >= 0.5 && distFromAnchorM > prevDistFromAnchorM + 0.15) {
            currentStreak + 1
        } else {
            0
        }
        return CreepStreakUpdate(nextStreak, fixWx, fixWy)
    }

    private fun matchRoadPath(
        roadCache: RoadNetworkCache,
        curWx: Double,
        curWy: Double,
        fixWx: Double,
        fixWy: Double,
        cleanAccM: Float,
        cleanBearing: Float?,
        effectiveSpeedMps: Float,
        dispFromCurM: Double,
        motionBearing: Float?,
    ): RoadMatch? {
        val midWxUnwrapped = (curWx + fixWx) * 0.5
        val midWxWrapped = wrapWx(midWxUnwrapped)
        val midWy = ((curWy + fixWy) * 0.5).coerceIn(0.0, 1.0)
        val queryRadiusM = (dispFromCurM * 0.6 + 45.0).coerceIn(50.0, 250.0)
        val candidates = roadCache.queryNear(midWxWrapped, midWy, queryRadiusM)
        if (candidates.isEmpty()) return null

        val midLat = Mercator.yToLat(midWy)
        val mPerWorld = metersPerWorldAtLat(midLat)
        val maxSnapDistM = (config.roadBaseSnapDistM + min(cleanAccM.toDouble(), 20.0) * 0.4)
            .coerceIn(config.roadBaseSnapDistM, config.roadMaxSnapDistM)

        val startCands = ArrayList<PolyProjection>(6)
        val endCands = ArrayList<PolyProjection>(6)
        val startLimit = maxSnapDistM * 1.4

        for (poly in candidates) {
            if (poly.vertexCount < 2) continue
            val shiftWx = unwrapNear(poly.pointsWxWy[0], midWxUnwrapped) - poly.pointsWxWy[0]
            val sp = projectOntoRoadPolyline(poly, shiftWx, curWx, curWy, mPerWorld)
            if (sp.distM <= startLimit) {
                insertTopK(startCands, sp, 6)
            }
            val ep = projectOntoRoadPolyline(poly, shiftWx, fixWx, fixWy, mPerWorld)
            if (ep.distM <= maxSnapDistM) {
                insertTopK(endCands, ep, 6)
            }
        }

        if (startCands.isEmpty() || endCands.isEmpty()) return null

        val refHeading: Float? = when {
            cleanBearing != null && effectiveSpeedMps >= 2.0f -> cleanBearing
            cleanBearing != null -> cleanBearing
            else -> null
        }

        var bestMatch: RoadMatch? = null

        // Type 1: Single polyline (and closed-loop seam wrap when endpoints meet)
        for (sp in startCands) {
            val ep = endCands.firstOrNull { it.poly === sp.poly } ?: continue
            val directAllowed = !(sp.poly.isOneway && ep.sM < sp.sM - 1.0)
            if (directAllowed) {
                val coords = extractSubPolyline(sp.poly, sp.shiftWx, sp.segIndex, sp.wx, sp.wy, sp.sM, ep.segIndex, ep.wx, ep.wy, ep.sM)
                val local = LocalPolyline.fromUnwrappedPairs(coords.first, coords.second)
                val candidate = evaluateRoadCandidate(
                    path = local,
                    startProj = sp,
                    endProj = ep,
                    isTwoSegment = false,
                    junctionGapM = 0.0,
                    dispFromCurM = dispFromCurM,
                    motionBearing = motionBearing,
                    refHeading = refHeading,
                    mPerWorld = mPerWorld,
                )
                if (candidate != null && (bestMatch == null || candidate.score < bestMatch.score)) {
                    bestMatch = candidate
                }
            }
            val closedLoop = tryStitchClosedLoop(sp, ep, mPerWorld)
            if (closedLoop != null) {
                val candidate = evaluateRoadCandidate(
                    path = closedLoop.first,
                    startProj = sp,
                    endProj = ep,
                    isTwoSegment = false,
                    junctionGapM = closedLoop.second,
                    dispFromCurM = dispFromCurM,
                    motionBearing = motionBearing,
                    refHeading = refHeading,
                    mPerWorld = mPerWorld,
                )
                if (candidate != null && (bestMatch == null || candidate.score < bestMatch.score)) {
                    bestMatch = candidate
                }
            }
        }

        // Type 2: 2-polyline stitch (tile seams and T-junctions)
        for (sp in startCands) {
            for (ep in endCands) {
                if (sp.poly === ep.poly) continue
                val stitched = tryStitchTwoPolylines(sp, ep, mPerWorld) ?: continue
                val candidate = evaluateRoadCandidate(
                    path = stitched.first,
                    startProj = sp,
                    endProj = ep,
                    isTwoSegment = true,
                    junctionGapM = stitched.second,
                    dispFromCurM = dispFromCurM,
                    motionBearing = motionBearing,
                    refHeading = refHeading,
                    mPerWorld = mPerWorld,
                )
                if (candidate != null && (bestMatch == null || candidate.score < bestMatch.score)) {
                    bestMatch = candidate
                }
            }
        }

        return bestMatch
    }

    private fun tryStitchClosedLoop(
        sp: PolyProjection,
        ep: PolyProjection,
        mPerWorld: Double,
    ): Pair<LocalPolyline, Double>? {
        val poly = sp.poly
        if (poly.vertexCount < 3 || poly.totalLengthWorld * mPerWorld <= 1.0) return null
        val pts = poly.pointsWxWy
        val lastIdx = poly.vertexCount - 1
        val v0x = pts[0] + sp.shiftWx
        val v0y = pts[1]
        val vNx = pts[lastIdx * 2] + sp.shiftWx
        val vNy = pts[lastIdx * 2 + 1]
        val loopGapM = hypot((vNx - v0x) * mPerWorld, (vNy - v0y) * mPerWorld)
        if (loopGapM > config.roadMaxJunctionGapM) return null

        val totalLenM = poly.totalLengthWorld * mPerWorld
        val combined = when {
            ep.sM < sp.sM - 1.0 -> {
                // Forward wrap across v_{N-1} -> v_0: [sp -> v_{N-1}] + [v_0 -> ep]
                val segA = extractSubPolyline(
                    poly, sp.shiftWx,
                    sp.segIndex, sp.wx, sp.wy, sp.sM,
                    lastIdx - 1, vNx, vNy, totalLenM,
                )
                val segB = extractSubPolyline(
                    poly, ep.shiftWx,
                    0, v0x, v0y, 0.0,
                    ep.segIndex, ep.wx, ep.wy, ep.sM,
                )
                concatCoords(segA.first, segA.second, segB.first, segB.second)
            }
            !poly.isOneway && sp.sM < ep.sM - 1.0 -> {
                // Reverse wrap across v_0 -> v_{N-1} on two-way closed loop: [sp -> v_0] + [v_{N-1} -> ep]
                val segA = extractSubPolyline(
                    poly, sp.shiftWx,
                    sp.segIndex, sp.wx, sp.wy, sp.sM,
                    0, v0x, v0y, 0.0,
                )
                val segB = extractSubPolyline(
                    poly, ep.shiftWx,
                    lastIdx - 1, vNx, vNy, totalLenM,
                    ep.segIndex, ep.wx, ep.wy, ep.sM,
                )
                concatCoords(segA.first, segA.second, segB.first, segB.second)
            }
            else -> return null
        }
        if (combined.second < 2) return null
        return LocalPolyline.fromUnwrappedPairs(combined.first, combined.second) to loopGapM
    }

    private fun tryStitchTwoPolylines(
        sp: PolyProjection,
        ep: PolyProjection,
        mPerWorld: Double,
    ): Pair<LocalPolyline, Double>? {
        val polyA = sp.poly
        val polyB = ep.poly
        var bestPath: LocalPolyline? = null
        var bestGap = Double.POSITIVE_INFINITY

        // Case 2a: exit endpoint of A projects onto B
        val exitIndices = if (polyA.isOneway) intArrayOf(polyA.vertexCount - 1) else intArrayOf(polyA.vertexCount - 1, 0)
        for (epAIdx in exitIndices) {
            val epAx = polyA.pointsWxWy[epAIdx * 2] + sp.shiftWx
            val epAy = polyA.pointsWxWy[epAIdx * 2 + 1]
            val epASm = polyA.cumDistWorld[epAIdx] * mPerWorld
            if (polyA.isOneway && epASm < sp.sM - 1.0) continue

            val projB = projectOntoRoadPolyline(polyB, ep.shiftWx, epAx, epAy, mPerWorld)
            if (projB.distM > config.roadMaxJunctionGapM) continue
            if (polyB.isOneway && ep.sM < projB.sM - 1.0) continue

            val segA = extractSubPolyline(polyA, sp.shiftWx, sp.segIndex, sp.wx, sp.wy, sp.sM, epAIdx.coerceAtMost(polyA.vertexCount - 2), epAx, epAy, epASm)
            val segB = extractSubPolyline(polyB, ep.shiftWx, projB.segIndex, projB.wx, projB.wy, projB.sM, ep.segIndex, ep.wx, ep.wy, ep.sM)
            val combined = concatCoords(segA.first, segA.second, segB.first, segB.second)
            if (combined.second >= 2 && projB.distM < bestGap) {
                bestGap = projB.distM
                bestPath = LocalPolyline.fromUnwrappedPairs(combined.first, combined.second)
            }
        }

        // Case 2b: entry endpoint of B projects onto A
        val entryIndices = if (polyB.isOneway) intArrayOf(0) else intArrayOf(0, polyB.vertexCount - 1)
        for (epBIdx in entryIndices) {
            val epBx = polyB.pointsWxWy[epBIdx * 2] + ep.shiftWx
            val epBy = polyB.pointsWxWy[epBIdx * 2 + 1]
            val epBSm = polyB.cumDistWorld[epBIdx] * mPerWorld
            if (polyB.isOneway && ep.sM < epBSm - 1.0) continue

            val projA = projectOntoRoadPolyline(polyA, sp.shiftWx, epBx, epBy, mPerWorld)
            if (projA.distM > config.roadMaxJunctionGapM) continue
            if (polyA.isOneway && projA.sM < sp.sM - 1.0) continue

            val segA = extractSubPolyline(polyA, sp.shiftWx, sp.segIndex, sp.wx, sp.wy, sp.sM, projA.segIndex, projA.wx, projA.wy, projA.sM)
            val segB = extractSubPolyline(polyB, ep.shiftWx, epBIdx.coerceAtMost(polyB.vertexCount - 2), epBx, epBy, epBSm, ep.segIndex, ep.wx, ep.wy, ep.sM)
            val combined = concatCoords(segA.first, segA.second, segB.first, segB.second)
            if (combined.second >= 2 && projA.distM < bestGap) {
                bestGap = projA.distM
                bestPath = LocalPolyline.fromUnwrappedPairs(combined.first, combined.second)
            }
        }

        return bestPath?.let { it to bestGap }
    }

    private fun evaluateRoadCandidate(
        path: LocalPolyline,
        startProj: PolyProjection,
        endProj: PolyProjection,
        isTwoSegment: Boolean,
        junctionGapM: Double,
        dispFromCurM: Double,
        motionBearing: Float?,
        refHeading: Float?,
        mPerWorld: Double,
    ): RoadMatch? {
        val pathLenM = path.totalLengthM
        val maxDetourM = max(dispFromCurM * 1.8 + 15.0, dispFromCurM + 35.0)
        if (pathLenM > maxDetourM) return null

        val sx = path.wx[0]
        val sy = path.wy[0]
        val ex = path.wx[path.wx.lastIndex]
        val ey = path.wy[path.wy.lastIndex]
        val chordM = hypot((ex - sx) * mPerWorld, (ey - sy) * mPerWorld)

        if (dispFromCurM >= 4.0 && motionBearing != null && chordM >= 1.0) {
            val chordBearing = worldBearingDeg(sx, sy, ex, ey)
            if (abs(AngleMath.shortestDeltaDeg(motionBearing, chordBearing)) > config.roadMaxAngleDiffDeg) {
                return null
            }
        }

        val pathEndTangent = if (pathLenM >= 1.0) {
            path.tangentAt(pathLenM)
        } else {
            endProj.segHeadingDeg
        }

        var endTangentDiff = 0.0
        if (refHeading != null && pathLenM >= 1.0) {
            endTangentDiff = abs(AngleMath.shortestDeltaDeg(refHeading, pathEndTangent)).toDouble()
            if (endTangentDiff > config.roadMaxEndTangentDiffDeg) {
                return null
            }
        } else if (motionBearing != null && dispFromCurM >= 4.0 && pathLenM >= 1.0) {
            // When GPS omits bearingDeg, still reject U-turn hooks (> 100 deg away from motion vector)
            val fallbackDiff = abs(AngleMath.shortestDeltaDeg(motionBearing, pathEndTangent)).toDouble()
            if (fallbackDiff > 100.0) return null
            endTangentDiff = fallbackDiff * 0.5
        }

        var score = 0.5 * startProj.distM + endProj.distM + (endTangentDiff / 45.0) * 5.0
        if (isTwoSegment) {
            score += 2.5 + junctionGapM * 1.5
        }
        if (lastMatchedRoadClass != null && endProj.poly.roadClass == lastMatchedRoadClass && startProj.distM < 6.0) {
            score -= 4.0
        }
        if (lastMatchedPoly != null && (startProj.poly === lastMatchedPoly || endProj.poly === lastMatchedPoly)) {
            score -= 1.5
        }
        if (endProj.poly.roadClass == "service") {
            score += 2.0
        }
        if (endProj.poly.isTunnel) {
            score += 1.5
        }

        return RoadMatch(
            path = path,
            endPoly = endProj.poly,
            endRoadClass = endProj.poly.roadClass,
            endSegHeadingDeg = endProj.segHeadingDeg,
            score = score,
        )
    }

    private fun projectOntoRoadPolyline(
        poly: RoadPolyline,
        shiftWx: Double,
        targetWx: Double,
        targetWy: Double,
        mPerWorld: Double,
    ): PolyProjection {
        val pts = poly.pointsWxWy
        val n = poly.vertexCount
        var bestDistSq = Double.POSITIVE_INFINITY
        var bestSeg = 0
        var bestT = 0.0
        var bestPx = pts[0] + shiftWx
        var bestPy = pts[1]

        for (i in 0 until n - 1) {
            val ax = pts[i * 2] + shiftWx
            val ay = pts[i * 2 + 1]
            val bx = pts[(i + 1) * 2] + shiftWx
            val by = pts[(i + 1) * 2 + 1]
            val sx = bx - ax
            val sy = by - ay
            val lenSq = sx * sx + sy * sy
            val t = if (lenSq <= 1e-24) 0.0 else (((targetWx - ax) * sx + (targetWy - ay) * sy) / lenSq).coerceIn(0.0, 1.0)
            val px = ax + t * sx
            val py = ay + t * sy
            val dx = targetWx - px
            val dy = targetWy - py
            val dSq = dx * dx + dy * dy
            if (dSq < bestDistSq) {
                bestDistSq = dSq
                bestSeg = i
                bestT = t
                bestPx = px
                bestPy = py
            }
        }

        val segStartW = poly.cumDistWorld[bestSeg]
        val segEndW = poly.cumDistWorld[bestSeg + 1]
        val sWorld = segStartW + bestT * (segEndW - segStartW)
        val ax = pts[bestSeg * 2] + shiftWx
        val ay = pts[bestSeg * 2 + 1]
        val bx = pts[(bestSeg + 1) * 2] + shiftWx
        val by = pts[(bestSeg + 1) * 2 + 1]
        val segH = if (hypot(bx - ax, by - ay) > 1e-12) worldBearingDeg(ax, ay, bx, by) else 0f

        return PolyProjection(
            poly = poly,
            shiftWx = shiftWx,
            segIndex = bestSeg,
            t = bestT,
            wx = bestPx,
            wy = bestPy,
            sM = sWorld * mPerWorld,
            totalLenM = poly.totalLengthWorld * mPerWorld,
            distM = kotlin.math.sqrt(bestDistSq) * mPerWorld,
            segHeadingDeg = segH,
        )
    }

    private fun extractSubPolyline(
        poly: RoadPolyline,
        shiftWx: Double,
        startSeg: Int,
        startWx: Double,
        startWy: Double,
        startSM: Double,
        endSeg: Int,
        endWx: Double,
        endWy: Double,
        endSM: Double,
    ): Pair<DoubleArray, Int> {
        val pts = poly.pointsWxWy
        val maxVertices = poly.vertexCount + 2
        val buf = DoubleArray(maxVertices * 2)
        var count = 0

        fun addPoint(x: Double, y: Double) {
            if (count > 0 && abs(x - buf[(count - 1) * 2]) < 1e-10 && abs(y - buf[(count - 1) * 2 + 1]) < 1e-10) {
                return
            }
            buf[count * 2] = x
            buf[count * 2 + 1] = y
            count++
        }

        addPoint(startWx, startWy)
        if (endSM >= startSM) {
            for (v in (startSeg + 1)..endSeg) {
                addPoint(pts[v * 2] + shiftWx, pts[v * 2 + 1])
            }
        } else {
            for (v in startSeg downTo (endSeg + 1)) {
                addPoint(pts[v * 2] + shiftWx, pts[v * 2 + 1])
            }
        }
        addPoint(endWx, endWy)

        if (count < 2) {
            buf[0] = startWx
            buf[1] = startWy
            buf[2] = endWx
            buf[3] = endWy
            count = 2
        }
        return buf to count
    }

    private fun concatCoords(
        a: DoubleArray,
        aCount: Int,
        b: DoubleArray,
        bCount: Int,
    ): Pair<DoubleArray, Int> {
        val out = DoubleArray((aCount + bCount) * 2)
        var count = 0
        for (i in 0 until aCount) {
            val x = a[i * 2]
            val y = a[i * 2 + 1]
            if (count == 0 || abs(x - out[(count - 1) * 2]) >= 1e-10 || abs(y - out[(count - 1) * 2 + 1]) >= 1e-10) {
                out[count * 2] = x
                out[count * 2 + 1] = y
                count++
            }
        }
        for (i in 0 until bCount) {
            val x = b[i * 2]
            val y = b[i * 2 + 1]
            if (count == 0 || abs(x - out[(count - 1) * 2]) >= 1e-10 || abs(y - out[(count - 1) * 2 + 1]) >= 1e-10) {
                out[count * 2] = x
                out[count * 2 + 1] = y
                count++
            }
        }
        return out to count
    }

    private fun insertTopK(list: MutableList<PolyProjection>, item: PolyProjection, k: Int) {
        var idx = list.size
        for (i in list.indices) {
            if (item.distM < list[i].distM) {
                idx = i
                break
            }
        }
        if (idx < k) {
            list.add(idx, item)
            if (list.size > k) list.removeAt(list.lastIndex)
        } else if (list.size < k) {
            list.add(item)
        }
    }

    private fun computeGlideDurationMs(rawDtMs: Long): Long {
        if (rawDtMs > config.gapThresholdMs) {
            return (emaIntervalMs * 1.5).roundToLong().coerceIn(config.gapCatchUpMinMs, config.gapCatchUpMaxMs)
        }
        if (rawDtMs in 200L..config.gapThresholdMs) {
            emaIntervalMs = if (!hasEma) {
                hasEma = true
                rawDtMs.toDouble()
            } else {
                emaIntervalMs * 0.7 + rawDtMs * 0.3
            }
        }
        return (emaIntervalMs * config.cadenceMultiplier).roundToLong().coerceIn(config.minGlideMs, config.maxGlideMs)
    }

    private fun snapThresholdM(accuracyM: Float): Double =
        (config.routeBaseSnapDistM + accuracyM.coerceIn(0f, 30f)).coerceIn(config.routeMinSnapDistM, config.routeMaxSnapDistM)

    private fun easeLinearTail(u: Double): Double {
        val c = u.coerceIn(0.0, 1.0)
        return if (c <= 0.85) {
            c * (2.0 / 1.85)
        } else {
            val r = 1.0 - c
            1.0 - (r * r) / (1.0 - 0.85 * 0.85)
        }
    }

    private fun smoothstep(t: Double): Double {
        val c = t.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    private companion object {
        const val MIN_COS_LAT = 1e-6

        fun wrapWx(wx: Double): Double = wx - floor(wx)

        fun wrapDeltaWx(d: Double): Double = when {
            d > 0.5 -> d - 1.0
            d < -0.5 -> d + 1.0
            else -> d
        }

        fun unwrapNear(wx: Double, refWx: Double): Double = refWx + wrapDeltaWx(wrapWx(wx) - wrapWx(refWx))

        fun metersPerWorldAtLat(lat: Double): Double {
            val cosLat = cos(Math.toRadians(Mercator.clampLat(lat))).coerceAtLeast(MIN_COS_LAT)
            return Mercator.EARTH_CIRCUMFERENCE_M * cosLat
        }

        fun worldDistanceM(ax: Double, ay: Double, bx: Double, by: Double): Double {
            val midLat = Mercator.yToLat(((ay + by) * 0.5).coerceIn(0.0, 1.0))
            val mPerWorld = metersPerWorldAtLat(midLat)
            val dx = wrapDeltaWx(bx - ax) * mPerWorld
            val dy = (by - ay) * mPerWorld
            return hypot(dx, dy)
        }

        fun worldBearingDeg(ax: Double, ay: Double, bx: Double, by: Double): Float {
            val dWx = wrapDeltaWx(bx - ax)
            val dWy = by - ay
            return AngleMath.normalizeDeg(Math.toDegrees(atan2(dWx, -dWy)).toFloat())
        }

        fun fillDegenerateHeadings(segH: FloatArray) {
            var lastValid = Float.NaN
            for (i in segH.indices) {
                if (!segH[i].isNaN()) lastValid = segH[i] else if (!lastValid.isNaN()) segH[i] = lastValid
            }
            lastValid = Float.NaN
            for (i in segH.indices.reversed()) {
                if (!segH[i].isNaN()) lastValid = segH[i] else if (!lastValid.isNaN()) segH[i] = lastValid else segH[i] = 0f
            }
        }
    }
}
