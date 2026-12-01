package app.minemaps.engine.geo

import app.minemaps.engine.TestSupport
import app.minemaps.engine.routing.RouteGeometryIndex
import app.minemaps.engine.routing.RoutePlan
import app.minemaps.engine.routing.RouteTracker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocationSmootherTest {
    @Test
    fun angleMathNormalizesAndTakesShortestPath() {
        assertEquals(0.0, AngleMath.normalizeDeg(360.0), 1e-9)
        assertEquals(0.0, AngleMath.normalizeDeg(-360.0), 1e-9)
        assertEquals(350.0, AngleMath.normalizeDeg(-10.0), 1e-9)
        assertEquals(5.0, AngleMath.normalizeDeg(725.0), 1e-9)
        assertEquals(0.0, AngleMath.normalizeDeg(Double.NaN), 1e-9)
        assertEquals(0f, AngleMath.normalizeDeg(Float.POSITIVE_INFINITY))

        assertEquals(20.0, AngleMath.shortestDeltaDeg(350.0, 10.0), 1e-9)
        assertEquals(-20.0, AngleMath.shortestDeltaDeg(10.0, 350.0), 1e-9)
        assertEquals(180.0, AngleMath.shortestDeltaDeg(0.0, 180.0), 1e-9)
        assertEquals(180.0, AngleMath.shortestDeltaDeg(180.0, 0.0), 1e-9)
        assertEquals(2.0f, AngleMath.shortestDeltaDeg(359f, 1f), 1e-4f)
        assertEquals(-2.0f, AngleMath.shortestDeltaDeg(1f, 359f), 1e-4f)
        assertEquals(0.0, AngleMath.lerpAngleDeg(350.0, 10.0, 0.5), 1e-9)
        assertEquals(0f, AngleMath.lerpAngleDeg(10f, 350f, 0.5f), 1e-4f)
    }

    @Test
    fun curvedRouteAdherenceAt60Hz() {
        // Subcase A: Synthetic 90-degree quarter-circle RoutePlan (R = 45 m, 60 vertices)
        val centerLat = 48.855
        val centerLon = 2.290
        val radiusM = 45.0
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))

        val arcPts = (0..60).map { i ->
            val theta = (PI * 0.5) * (i / 60.0)
            val eastM = radiusM * sin(theta)
            val northM = radiusM * cos(theta)
            LatLng(centerLat + northM / mPerDegLat, centerLon + eastM / mPerDegLon)
        }
        val totalArcLenM = GeoTestSupport.polylineTotalLengthM(arcPts)
        val arcPlan = RoutePlan(arcPts, emptyList(), totalArcLenM, totalArcLenM / 20.0)

        val smootherA = LocationSmoother()
        // 2 s polls at ~20 m/s across the curve so the straight chord deviates ~13 m from the arc
        val arcPolls = listOf(0.0, 35.0, 70.0).mapIndexed { idx, s ->
            val (pt, brg) = GeoTestSupport.samplePolylineAtMeters(arcPts, s)
            GpsFix(pt.lat, pt.lng, 5f, brg, 20f, idx * 2000L)
        }

        val framesA = ArrayList<Pair<Long, SmoothedPose>>()
        smootherA.onLocationFix(arcPolls[0], routePlan = arcPlan, nowMs = 0L)
        for (k in 1 until arcPolls.size) {
            val prevT = arcPolls[k - 1].timestampMs
            val curFix = arcPolls[k]
            framesA.addAll(GeoTestSupport.replay60Hz(smootherA, prevT, curFix.timestampMs - 16L, 16L))
            smootherA.onLocationFix(curFix, routePlan = arcPlan, nowMs = curFix.timestampMs)
        }
        framesA.addAll(GeoTestSupport.replay60Hz(smootherA, 4000L, 6500L, 16L))

        val maxCrossTrackA = framesA.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, arcPts) }
        assertTrue(maxCrossTrackA < 1.5, "Synthetic arc cross-track error $maxCrossTrackA m exceeded 1.5 m")
        val midChordDistA = framesA.filter { it.first in 2800L..3200L }
            .maxOf { (_, p) ->
                GeoTestSupport.pointToSegmentDistM(p.lat, p.lon, arcPolls[0].lat, arcPolls[0].lon, arcPolls[1].lat, arcPolls[1].lon).first
            }
        assertTrue(midChordDistA > 3.0, "Expected curved route to stay off straight chord (~3.36 m sagitta), got chord dist $midChordDistA m")
        assertTrue(framesA.filter { it.first >= 2000L }.all { (_, p) -> p.snappedToRoad })

        var prevSA = -1.0
        var prevFrameA: SmoothedPose? = null
        for ((t, p) in framesA) {
            val s = GeoTestSupport.projectProgressM(p.lat, p.lon, arcPts)
            if (prevSA >= 0.0) {
                assertTrue(s >= prevSA - 0.05, "Arc progress reversed at t=$t: $prevSA -> $s")
            }
            prevSA = s
            prevFrameA?.let { prev ->
                val step = RouteTracker.metersBetween(prev.lat, prev.lon, p.lat, p.lon)
                assertTrue(step < 0.8, "16 ms step $step m exceeded 0.8 m at t=$t")
            }
            prevFrameA = p
        }

        // Subcase B: Real fixture RoutePlan (Boulevard de Grenelle feat[405].part[10] + Avenue de Saxe feat[600].part[0])
        for (fixtureSpec in listOf(405 to 10, 600 to 0)) {
            val (_, pts) = GeoTestSupport.fixtureTransportationFeature(fixtureSpec.first, fixtureSpec.second)
            val lenM = GeoTestSupport.polylineTotalLengthM(pts)
            val plan = RoutePlan(pts, emptyList(), lenM, lenM / 20.0)
            val smoother = LocationSmoother()

            val polls = ArrayList<GpsFix>()
            var s = 0.0
            var tMs = 0L
            while (s <= lenM) {
                val (pt, brg) = GeoTestSupport.samplePolylineAtMeters(pts, s)
                polls.add(GpsFix(pt.lat, pt.lng, 5f, brg, 20f, tMs))
                if (s >= lenM) break
                s = (s + 20.0).coerceAtMost(lenM)
                tMs += 1000L
            }

            val frames = ArrayList<Pair<Long, SmoothedPose>>()
            smoother.onLocationFix(polls[0], routePlan = plan, nowMs = polls[0].timestampMs)
            for (k in 1 until polls.size) {
                frames.addAll(GeoTestSupport.replay60Hz(smoother, polls[k - 1].timestampMs, polls[k].timestampMs - 16L, 16L))
                smoother.onLocationFix(polls[k], routePlan = plan, nowMs = polls[k].timestampMs)
            }
            val endTime = polls.last().timestampMs + 2000L
            frames.addAll(GeoTestSupport.replay60Hz(smoother, polls.last().timestampMs, endTime, 16L))

            val maxErr = frames.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, pts) }
            assertTrue(maxErr < 2.5, "Fixture route ${fixtureSpec.first}/${fixtureSpec.second} max error $maxErr m >= 2.5 m")
            assertTrue(frames.filter { it.first >= polls[1].timestampMs }.all { (_, p) -> p.snappedToRoad })
            assertFalse(frames.last().second.isAnimating, "Route glide should converge to isAnimating=false")

            var prevS = -1.0
            var prevP: SmoothedPose? = null
            for ((t, p) in frames) {
                val projS = GeoTestSupport.projectProgressM(p.lat, p.lon, pts)
                if (prevS >= 0.0) {
                    assertTrue(projS >= prevS - 0.05, "Fixture route progress reversed at t=$t: $prevS -> $projS")
                }
                prevS = projS
                prevP?.let { prev ->
                    val step = RouteTracker.metersBetween(prev.lat, prev.lon, p.lat, p.lon)
                    assertTrue(step < 0.8, "Fixture 16 ms step $step m exceeded 0.8 m at t=$t")
                }
                prevP = p
            }
        }
    }

    @Test
    fun curvedFreeDriveAdherenceFromMvtTileWithoutRoute() {
        val tile = GeoTestSupport.decodeFixture()
        val cache = RoadNetworkCache()
        cache.onTileDecoded(GeoTestSupport.FIXTURE_KEY, tile)

        // Subcase A: Avenue de Saxe feat[600].part[0] (17 vertices, crossing 0/360 and competing service road near v[8])
        val (saxeFeat, saxePts) = GeoTestSupport.fixtureTransportationFeature(600, 0)
        assertEquals("minor", saxeFeat.tags["class"])
        val saxeIndices = listOf(0, 3, 6, 9, 12, 15, 16)
        val saxeTimes = listOf(0L, 2600L, 4600L, 7000L, 10200L, 13300L, 14300L)
        val saxePolls = saxeIndices.zip(saxeTimes).map { (vi, tMs) ->
            val p = saxePts[vi]
            val nextP = saxePts[(vi + 1).coerceAtMost(saxePts.lastIndex)]
            val prevP = saxePts[(vi - 1).coerceAtLeast(0)]
            val brg = if (vi < saxePts.lastIndex) {
                GeoTestSupport.bearingBetween(p.lat, p.lng, nextP.lat, nextP.lng)
            } else {
                GeoTestSupport.bearingBetween(prevP.lat, prevP.lng, p.lat, p.lng)
            }
            GpsFix(p.lat, p.lng, 5f, brg, 16f, tMs)
        }

        val smootherA = LocationSmoother()
        smootherA.onLocationFix(saxePolls[0], routePlan = null, roadCache = cache, nowMs = 0L)
        val framesA = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until saxePolls.size) {
            framesA.addAll(GeoTestSupport.replay60Hz(smootherA, saxePolls[k - 1].timestampMs, saxePolls[k].timestampMs - 16L, 16L))
            smootherA.onLocationFix(saxePolls[k], routePlan = null, roadCache = cache, nowMs = saxePolls[k].timestampMs)
        }
        framesA.addAll(GeoTestSupport.replay60Hz(smootherA, saxePolls.last().timestampMs, saxePolls.last().timestampMs + 2500L, 16L))

        val saxeErrors = framesA.map { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, saxePts) }
        assertTrue(saxeErrors.max() < 3.0, "Avenue de Saxe max road error ${saxeErrors.max()} m >= 3.0 m")
        assertTrue(saxeErrors.average() < 1.5, "Avenue de Saxe mean road error ${saxeErrors.average()} m >= 1.5 m")
        assertTrue(framesA.filter { it.first >= saxePolls[1].timestampMs }.all { (_, p) -> p.snappedToRoad })

        // Subcase B: Quai Jacques Chirac feat[709].part[4] (22 vertices, extending to x=-64 buffer)
        val (quaiFeat, quaiPts) = GeoTestSupport.fixtureTransportationFeature(709, 4)
        assertEquals("primary", quaiFeat.tags["class"])
        val quaiIndices = listOf(0, 5, 9, 13, 17, 21)
        val quaiSmoother = LocationSmoother()
        var quaiT = 0L
        var prevQuaiPt = quaiPts[quaiIndices[0]]
        val quaiPolls = quaiIndices.mapIndexed { idx, vi ->
            val p = quaiPts[vi]
            if (idx > 0) {
                val dist = RouteTracker.metersBetween(prevQuaiPt.lat, prevQuaiPt.lng, p.lat, p.lng)
                quaiT += ((dist / 18.0) * 1000.0).toLong().coerceAtLeast(1000L)
                prevQuaiPt = p
            }
            val brg = if (vi < quaiPts.lastIndex) {
                GeoTestSupport.bearingBetween(p.lat, p.lng, quaiPts[vi + 1].lat, quaiPts[vi + 1].lng)
            } else {
                GeoTestSupport.bearingBetween(quaiPts[vi - 1].lat, quaiPts[vi - 1].lng, p.lat, p.lng)
            }
            GpsFix(p.lat, p.lng, 5f, brg, 18f, quaiT)
        }
        quaiSmoother.onLocationFix(quaiPolls[0], routePlan = null, roadCache = cache, nowMs = 0L)
        val quaiFrames = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until quaiPolls.size) {
            quaiFrames.addAll(GeoTestSupport.replay60Hz(quaiSmoother, quaiPolls[k - 1].timestampMs, quaiPolls[k].timestampMs - 16L, 16L))
            quaiSmoother.onLocationFix(quaiPolls[k], routePlan = null, roadCache = cache, nowMs = quaiPolls[k].timestampMs)
        }
        quaiFrames.addAll(GeoTestSupport.replay60Hz(quaiSmoother, quaiPolls.last().timestampMs, quaiPolls.last().timestampMs + 2500L, 16L))
        val quaiMaxErr = quaiFrames.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, quaiPts) }
        assertTrue(quaiMaxErr < 3.0, "Quai Jacques Chirac max error $quaiMaxErr m >= 3.0 m")
        assertTrue(quaiFrames.filter { it.first >= quaiPolls[1].timestampMs }.all { (_, p) -> p.snappedToRoad })

        // Subcase C: Boulevard de Grenelle feat[405].part[10] sharp 90-degree bend (chord error > 25 m vs curve error < 3 m)
        val (_, grenPts) = GeoTestSupport.fixtureTransportationFeature(405, 10)
        val (pBefore, bBefore) = GeoTestSupport.samplePolylineAtMeters(grenPts, 148.0)
        val (pAfter, bAfter) = GeoTestSupport.samplePolylineAtMeters(grenPts, 228.0)
        val grenSmoother = LocationSmoother()
        grenSmoother.onLocationFix(GpsFix(pBefore.lat, pBefore.lng, 5f, bBefore, 20f, 0L), roadCache = cache, nowMs = 0L)
        // Establish 2 s cadence
        val (pMid, bMid) = GeoTestSupport.samplePolylineAtMeters(grenPts, 168.0)
        grenSmoother.onLocationFix(GpsFix(pMid.lat, pMid.lng, 5f, bMid, 20f, 1000L), roadCache = cache, nowMs = 1000L)
        GeoTestSupport.replay60Hz(grenSmoother, 1000L, 2200L, 16L)
        grenSmoother.onLocationFix(GpsFix(pAfter.lat, pAfter.lng, 5f, bAfter, 20f, 4000L), roadCache = cache, nowMs = 4000L)
        val bendFrames = GeoTestSupport.replay60Hz(grenSmoother, 4000L, 6000L, 16L)

        val bendCurveErr = bendFrames.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, grenPts) }
        assertTrue(bendCurveErr < 3.0, "Boulevard de Grenelle bend error $bendCurveErr m >= 3.0 m")
        val maxChordDeviation = bendFrames.maxOf { (_, p) ->
            GeoTestSupport.pointToSegmentDistM(p.lat, p.lon, pMid.lat, pMid.lng, pAfter.lat, pAfter.lng).first
        }
        assertTrue(maxChordDeviation > 10.0, "Expected bend trajectory to follow road corner (>10 m from chord), got $maxChordDeviation m")
        assertTrue(bendFrames.all { (_, p) -> p.snappedToRoad })
    }

    @Test
    fun freeDrivingCurvedTileSeamAndTJunctionStitch() {
        // Synthetic road split across two adjacent z14 tiles (x=8296 -> x=8297 at Paris latitude, ~1609 m/tile)
        // with a buffered overlap and a 90-degree turn at a T-junction (~55 m total drive in 2.5 s)
        val seamCache = RoadNetworkCache()
        val kLeft = TileKey(14, 8296, 5636)
        val kRight = TileKey(14, 8297, 5636)
        // Left tile: horizontal segment from u=4000..4120 (buffered past 4096 edge) at v=2048
        seamCache.onTileDecoded(
            kLeft,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(4000, 2048, 4120, 2048), mapOf("class" to "primary"))),
        )
        // Right tile: overlapping horizontal from u=-20..50 at v=2048, then turning south to (50, 2130)
        seamCache.onTileDecoded(
            kRight,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(-20, 2048, 50, 2048, 50, 2130), mapOf("class" to "primary"))),
        )

        val leftPts = GeoTestSupport.mvtPathToLatLngs(kLeft, 4096, intArrayOf(4000, 2048, 4120, 2048))
        val rightPts = GeoTestSupport.mvtPathToLatLngs(kRight, 4096, intArrayOf(-20, 2048, 50, 2048, 50, 2130))
        val combinedCornerPts = listOf(leftPts[0], rightPts[1], rightPts[2])

        val smoother = LocationSmoother()
        val p0 = leftPts[0]
        val pEnd = rightPts[2]
        val brg0 = GeoTestSupport.bearingBetween(leftPts[0].lat, leftPts[0].lng, leftPts[1].lat, leftPts[1].lng)
        val brgEnd = GeoTestSupport.bearingBetween(rightPts[1].lat, rightPts[1].lng, rightPts[2].lat, rightPts[2].lng)

        smoother.onLocationFix(GpsFix(p0.lat, p0.lng, 4f, brg0, 22f, 0L), roadCache = seamCache, nowMs = 0L)
        smoother.onLocationFix(GpsFix(pEnd.lat, pEnd.lng, 4f, brgEnd, 22f, 2500L), roadCache = seamCache, nowMs = 2500L)
        val frames = GeoTestSupport.replay60Hz(smoother, 2500L, 5000L, 16L)

        val maxSeamErr = frames.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, combinedCornerPts) }
        assertTrue(maxSeamErr < 2.0, "Stitched tile-seam corner error $maxSeamErr m >= 2.0 m")
        assertTrue(frames.all { (_, p) -> p.snappedToRoad })
    }

    @Test
    fun freeDrivingRejectsParkingLotAndWrongWayOneway() {
        val cache = RoadNetworkCache()
        val k = TileKey(14, 8296, 5636)
        // Oneway road pointing due east (u=1000..3000, v=2048)
        cache.onTileDecoded(
            k,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(1000, 2048, 3000, 2048), mapOf("class" to "primary", "oneway" to 1L))),
        )
        val roadPts = GeoTestSupport.mvtPathToLatLngs(k, 4096, intArrayOf(1000, 2048, 3000, 2048))

        // 1. Driving backwards (west) along a oneway eastbound road must reject snap
        val reverseSmoother = LocationSmoother()
        val (eastPt, _) = GeoTestSupport.samplePolylineAtMeters(roadPts, 400.0)
        val (westPt, _) = GeoTestSupport.samplePolylineAtMeters(roadPts, 360.0)
        reverseSmoother.onLocationFix(GpsFix(eastPt.lat, eastPt.lng, 5f, 270f, 15f, 0L), roadCache = cache, nowMs = 0L)
        reverseSmoother.onLocationFix(GpsFix(westPt.lat, westPt.lng, 5f, 270f, 15f, 1000L), roadCache = cache, nowMs = 1000L)
        val wrongWayPose = reverseSmoother.sample(1500L)!!
        assertFalse(wrongWayPose.snappedToRoad, "Wrong-way oneway motion must not snap to road")

        // 2. Diagonal parking-lot motion crossing perpendicular to the road must reject snap
        val diagSmoother = LocationSmoother()
        val midRoad = GeoTestSupport.samplePolylineAtMeters(roadPts, 200.0).first
        diagSmoother.onLocationFix(GpsFix(midRoad.lat - 0.0001, midRoad.lng - 0.0001, 5f, 35f, 8f, 0L), roadCache = cache, nowMs = 0L)
        diagSmoother.onLocationFix(GpsFix(midRoad.lat + 0.00015, midRoad.lng + 0.0001, 5f, 35f, 8f, 1000L), roadCache = cache, nowMs = 1000L)
        val diagPose = diagSmoother.sample(1500L)!!
        assertFalse(diagPose.snappedToRoad, "Diagonal parking-lot crossing must fall back to direct glide")
    }

    @Test
    fun offRoadAndOffRouteTransitionFallback() {
        val cache = RoadNetworkCache()
        cache.onTileDecoded(GeoTestSupport.FIXTURE_KEY, GeoTestSupport.decodeFixture())

        // Subcase A: Champ de Mars lawn (> 80 m from any drivable road)
        val lawnSmoother = LocationSmoother()
        val lawnFixes = (0..4).map { i ->
            GpsFix(48.8558 - i * 0.00015, 2.2980 + i * 0.00025, 6f, 120f, 12f, i * 1000L)
        }
        lawnSmoother.onLocationFix(lawnFixes[0], roadCache = cache, nowMs = 0L)
        val lawnFrames = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until lawnFixes.size) {
            lawnFrames.addAll(GeoTestSupport.replay60Hz(lawnSmoother, lawnFixes[k - 1].timestampMs, lawnFixes[k].timestampMs - 16L, 16L))
            lawnSmoother.onLocationFix(lawnFixes[k], roadCache = cache, nowMs = lawnFixes[k].timestampMs)
        }
        lawnFrames.addAll(GeoTestSupport.replay60Hz(lawnSmoother, 4000L, 5500L, 16L))

        assertTrue(lawnFrames.all { (_, p) -> !p.snappedToRoad }, "Champ de Mars lawn must remain off-road")
        for (i in 1 until lawnFrames.size) {
            val step = RouteTracker.metersBetween(
                lawnFrames[i - 1].second.lat,
                lawnFrames[i - 1].second.lon,
                lawnFrames[i].second.lat,
                lawnFrames[i].second.lon,
            )
            assertTrue(step < 1.5, "Off-road 16 ms step $step m exceeded 1.5 m")
        }

        // Subcase B: On-route (Quai Jacques Chirac) -> diverge 120 m off-route -> return onto road
        val (_, quaiPts) = GeoTestSupport.fixtureTransportationFeature(709, 4)
        val plan = RoutePlan(quaiPts, emptyList(), GeoTestSupport.polylineTotalLengthM(quaiPts), 40.0)
        val smoother = LocationSmoother()

        val (on0, b0) = GeoTestSupport.samplePolylineAtMeters(quaiPts, 40.0)
        val (on1, b1) = GeoTestSupport.samplePolylineAtMeters(quaiPts, 75.0)
        val (on2, b2) = GeoTestSupport.samplePolylineAtMeters(quaiPts, 110.0)
        // Diverge laterally ~40 m per 2 s poll (20 m/s, well below teleport speed) to 120 m off-route, then return
        val dLon40m = 40.0 / (111_320.0 * cos(Math.toRadians(on2.lat)))
        val off1 = GpsFix(on2.lat, on2.lng + dLon40m, 5f, 90f, 20f, 4000L)
        val off2 = GpsFix(on2.lat, on2.lng + 2 * dLon40m, 5f, 90f, 20f, 6000L)
        val off3 = GpsFix(on2.lat, on2.lng + 3 * dLon40m, 5f, 90f, 20f, 8000L)
        val ret1 = GpsFix(on2.lat, on2.lng + 1.2 * dLon40m, 5f, 270f, 20f, 10000L)
        val (on3, b3) = GeoTestSupport.samplePolylineAtMeters(quaiPts, 125.0)
        val ret2 = GpsFix(on3.lat, on3.lng, 5f, b3, 20f, 12000L)
        val (on4, b4) = GeoTestSupport.samplePolylineAtMeters(quaiPts, 160.0)
        val ret3 = GpsFix(on4.lat, on4.lng, 5f, b4, 20f, 14000L)

        val seq = listOf(
            GpsFix(on0.lat, on0.lng, 5f, b0, 20f, 0L),
            GpsFix(on1.lat, on1.lng, 5f, b1, 20f, 2000L),
            GpsFix(on2.lat, on2.lng, 5f, b2, 20f, 3500L),
            off1, off2, off3, ret1, ret2, ret3,
        )
        smoother.onLocationFix(seq[0], routePlan = plan, nowMs = seq[0].timestampMs)
        val frames = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until seq.size) {
            frames.addAll(GeoTestSupport.replay60Hz(smoother, seq[k - 1].timestampMs, seq[k].timestampMs - 16L, 16L))
            smoother.onLocationFix(seq[k], routePlan = plan, nowMs = seq[k].timestampMs)
        }
        frames.addAll(GeoTestSupport.replay60Hz(smoother, seq.last().timestampMs, seq.last().timestampMs + 2500L, 16L))

        assertTrue(frames.any { (t, p) -> t in 2000L..3500L && p.snappedToRoad }, "Expected snappedToRoad=true on-route")
        assertTrue(frames.any { (t, p) -> t in 8000L..9500L && !p.snappedToRoad }, "Expected snappedToRoad=false when 120 m off-route")
        assertTrue(frames.any { (t, p) -> t >= 14000L && p.snappedToRoad }, "Expected snappedToRoad=true after returning onto route")

        for (i in 1 until frames.size) {
            val step = RouteTracker.metersBetween(
                frames[i - 1].second.lat,
                frames[i - 1].second.lon,
                frames[i].second.lat,
                frames[i].second.lon,
            )
            assertTrue(step < 1.5, "Transition 16 ms step $step m exceeded 1.5 m at t=${frames[i].first}")
        }
    }

    @Test
    fun irregularLatePollsAdaptCadenceAndNeverOvershoot() {
        val smoother = LocationSmoother()
        val baseLat = 48.850
        val lon = 2.300
        val mPerDegLat = 110_540.0
        val speedMps = 15.0
        val times = listOf(0L, 500L, 1500L, 3500L, 7500L, 8000L, 9000L)
        val fixes = times.map { t ->
            GpsFix(baseLat + (speedMps * (t / 1000.0)) / mPerDegLat, lon, 5f, 0f, speedMps.toFloat(), t)
        }

        smoother.onLocationFix(fixes[0], nowMs = 0L)
        var prevLat = fixes[0].lat
        for (k in 1 until fixes.size) {
            val prevFix = fixes[k - 1]
            val nextFix = fixes[k]
            val segFrames = GeoTestSupport.replay60Hz(smoother, prevFix.timestampMs, nextFix.timestampMs - 16L, 16L)
            for ((t, p) in segFrames) {
                assertTrue(p.lat <= prevFix.lat + 1e-7, "Overshoot past latest fix at t=$t: ${p.lat} > ${prevFix.lat}")
                assertTrue(p.lat >= prevLat - 1e-7, "Backward jump at t=$t: ${p.lat} < $prevLat")
                prevLat = p.lat
            }
            smoother.onLocationFix(nextFix, nowMs = nextFix.timestampMs)
        }

        val tailFrames = GeoTestSupport.replay60Hz(smoother, 9000L, 12000L, 16L)
        for ((t, p) in tailFrames) {
            assertTrue(p.lat <= fixes.last().lat + 1e-7, "Tail overshoot at t=$t: ${p.lat} > ${fixes.last().lat}")
            assertTrue(p.lat >= prevLat - 1e-7, "Tail backward jump at t=$t")
            prevLat = p.lat
        }
        val finalPose = tailFrames.last().second
        assertEquals(fixes.last().lat, finalPose.lat, 1e-6)
        assertFalse(finalPose.isAnimating, "Should converge to isAnimating=false after final fix")

        // Out-of-order sample(t < lastT) clamps without backward jump
        val oooPose = smoother.sample(11_500L)!!
        assertEquals(finalPose.lat, oooPose.lat, 1e-9)

        // Mid-flight retargeting at u ~ 0.3..0.6 has zero jump
        val retargetSmoother = LocationSmoother()
        retargetSmoother.onLocationFix(GpsFix(48.8500, 2.3000, 5f, 0f, 15f, 0L), nowMs = 0L)
        retargetSmoother.onLocationFix(GpsFix(48.850135, 2.3000, 5f, 0f, 15f, 1000L), nowMs = 1000L)
        val beforeRetarget = retargetSmoother.sample(1300L)!!
        retargetSmoother.onLocationFix(GpsFix(48.850270, 2.3000, 5f, 0f, 15f, 2000L), nowMs = 1300L)
        val atRetarget = retargetSmoother.sample(1300L)!!
        val discontinuity = RouteTracker.metersBetween(beforeRetarget.lat, beforeRetarget.lon, atRetarget.lat, atRetarget.lon)
        assertTrue(discontinuity < 0.5, "Mid-flight retarget discontinuity $discontinuity m >= 0.5 m")
    }

    @Test
    fun largeJumpAndHighImpliedSpeedSnapImmediately() {
        // (a) 400 m jump in 1.0 s (> teleportDistanceM = 300 m)
        val smootherA = LocationSmoother()
        smootherA.onLocationFix(GpsFix(48.8550, 2.2900, 5f, 0f, 15f, 0L), nowMs = 0L)
        smootherA.onLocationFix(GpsFix(48.855135, 2.2900, 5f, 0f, 15f, 1000L), nowMs = 1000L)
        smootherA.sample(1500L)

        val jump400m = GpsFix(48.8588, 2.2900, 5f, 0f, 15f, 2000L)
        smootherA.onLocationFix(jump400m, nowMs = 2000L)
        val snappedA = smootherA.sample(2000L)!!
        assertEquals(jump400m.lat, snappedA.lat, 1e-6)
        assertEquals(jump400m.lon, snappedA.lon, 1e-6)
        assertFalse(snappedA.isAnimating, "Teleport snap should immediately converge (isAnimating=false)")

        // Subsequent driving glides smoothly from jumped location
        val afterJump = GpsFix(48.858935, 2.2900, 5f, 0f, 15f, 3000L)
        smootherA.onLocationFix(afterJump, nowMs = 3000L)
        val midGlide = smootherA.sample(3500L)!!
        assertTrue(midGlide.isAnimating)
        assertTrue(midGlide.lat > jump400m.lat && midGlide.lat < afterJump.lat)

        // (b) 180 m jump in 0.5 s (implied 360 m/s > teleportImpliedSpeedMps = 100 m/s)
        val smootherB = LocationSmoother()
        smootherB.onLocationFix(GpsFix(48.8550, 2.2900, 5f, 0f, 15f, 0L), nowMs = 0L)
        val fastJump = GpsFix(48.85663, 2.2900, 5f, 0f, 15f, 500L)
        smootherB.onLocationFix(fastJump, nowMs = 500L)
        val snappedB = smootherB.sample(500L)!!
        assertEquals(fastJump.lat, snappedB.lat, 1e-6)
        assertEquals(fastJump.lon, snappedB.lon, 1e-6)
        assertFalse(snappedB.isAnimating, "High implied speed teleport must snap immediately")
    }

    @Test
    fun stationaryGpsJitterSuppressesDriftAndIdles() {
        val anchorLat = 48.8584
        val anchorLon = 2.2945
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(anchorLat))
        val wildBearings = listOf(355f, 15f, 175f, 260f, 5f)

        for (reportedSpeed in listOf<Float?>(0.2f, null)) {
            val smoother = LocationSmoother()
            smoother.onLocationFix(GpsFix(anchorLat, anchorLon, 10f, 30f, 0f, 0L), nowMs = 0L)

            val allFrames = ArrayList<SmoothedPose>()
            for (i in 1..15) {
                val sign = if (i % 2 == 0) 1.0 else -1.0
                val dLat = (sign * 1.7) / mPerDegLat
                val dLon = (-sign * 1.7) / mPerDegLon
                val fix = GpsFix(
                    lat = anchorLat + dLat,
                    lon = anchorLon + dLon,
                    accuracyM = (8 + (i % 8)).toFloat(),
                    bearingDeg = wildBearings[i % wildBearings.size],
                    speedMps = reportedSpeed,
                    timestampMs = i * 1000L,
                )
                smoother.onLocationFix(fix, nowMs = i * 1000L)
                val frames = GeoTestSupport.replay60Hz(smoother, i * 1000L, i * 1000L + 992L, 16L)
                allFrames.addAll(frames.map { it.second })
            }

            val maxDriftM = allFrames.maxOf { p -> RouteTracker.metersBetween(anchorLat, anchorLon, p.lat, p.lon) }
            assertTrue(maxDriftM < 2.5, "Stationary jitter drift $maxDriftM m >= 2.5 m (speed=$reportedSpeed)")
            val maxHeadingDrift = allFrames.maxOf { p -> abs(GeoTestSupport.shortestAngleDeltaDeg(30f, p.headingDeg)) }
            assertTrue(maxHeadingDrift < 10.0, "Stationary heading drift $maxHeadingDrift deg >= 10 deg")
            assertFalse(allFrames.last().isAnimating, "Stationary smoother must converge to isAnimating=false")
        }
    }

    @Test
    fun stationaryDeviceHeadingSmoothlyRotatesAcrossWrapWithoutPositionDrift() {
        val smoother = LocationSmoother()
        val lat = 48.8584
        val lon = 2.2945
        smoother.onLocationFix(GpsFix(lat, lon, 6f, 350f, 0f, 0L), deviceHeadingDeg = 350f, nowMs = 0L)
        val p0 = smoother.sample(0L)!!
        assertFalse(p0.isAnimating)

        // Small jitter below 2.5 deg deadband should not animate
        smoother.onDeviceHeading(351.5f, 50L)
        assertFalse(smoother.sample(50L)!!.isAnimating, "Heading delta < deadband should not start animation")

        // Rotate clockwise across 0 deg: 350 -> 15
        smoother.onDeviceHeading(15f, 100L)
        val cwFrames = GeoTestSupport.replay60Hz(smoother, 100L, 400L, 16L)
        for ((_, p) in cwFrames) {
            assertEquals(lat, p.lat, 1e-7)
            assertEquals(lon, p.lon, 1e-7)
            assertTrue(p.headingDeg >= 350f || p.headingDeg <= 15f, "CW wrap went the long way: ${p.headingDeg}")
        }
        assertEquals(15f, cwFrames.last().second.headingDeg, 0.2f)
        assertFalse(cwFrames.last().second.isAnimating)

        // Rotate counter-clockwise across 0 deg: 15 -> 350
        smoother.onDeviceHeading(350f, 2000L)
        val ccwFrames = GeoTestSupport.replay60Hz(smoother, 2000L, 2300L, 16L)
        for ((_, p) in ccwFrames) {
            assertEquals(lat, p.lat, 1e-7)
            assertEquals(lon, p.lon, 1e-7)
            assertTrue(p.headingDeg >= 350f || p.headingDeg <= 15f, "CCW wrap went the long way: ${p.headingDeg}")
        }
        assertEquals(350f, ccwFrames.last().second.headingDeg, 0.2f)
        assertFalse(ccwFrames.last().second.isAnimating)
    }

    @Test
    fun headingWrapAroundAndSpeedBlendAreSmoothAndShortestPath() {
        // (a) CW 350 -> 10 with non-normalized input 725 -> 10
        val smootherCw = LocationSmoother()
        smootherCw.onLocationFix(GpsFix(48.8500, 2.3000, 5f, -10f, 15f, 0L), nowMs = 0L)
        smootherCw.onLocationFix(GpsFix(48.850135, 2.30002, 5f, 10f, 15f, 1000L), nowMs = 1000L)
        val cwFrames = GeoTestSupport.replay60Hz(smootherCw, 1000L, 2000L, 16L)
        for ((_, p) in cwFrames) {
            assertTrue(p.headingDeg >= 350f - 0.1f || p.headingDeg <= 10.1f, "Expected [350,360)U[0,10], got ${p.headingDeg}")
        }

        // (b) CCW 10 -> 350 with non-normalized input 710
        val smootherCcw = LocationSmoother()
        smootherCcw.onLocationFix(GpsFix(48.8500, 2.3000, 5f, 370f, 15f, 0L), nowMs = 0L)
        smootherCcw.onLocationFix(GpsFix(48.850135, 2.29998, 5f, 710f, 15f, 1000L), nowMs = 1000L)
        val ccwFrames = GeoTestSupport.replay60Hz(smootherCcw, 1000L, 2000L, 16L)
        for ((_, p) in ccwFrames) {
            assertTrue(p.headingDeg >= 350f - 0.1f || p.headingDeg <= 10.1f, "Expected [350,360)U[0,10], got ${p.headingDeg}")
        }

        // (c) Real Avenue de Saxe curve crossing 1.6 -> 349.6 -> 312.0 deg
        val cache = RoadNetworkCache()
        cache.onTileDecoded(GeoTestSupport.FIXTURE_KEY, GeoTestSupport.decodeFixture())
        val (_, saxePts) = GeoTestSupport.fixtureTransportationFeature(600, 0)
        val saxeSmoother = LocationSmoother()
        val saxeIndices = listOf(0, 3, 6, 9, 12, 15, 16)
        val saxeTimes = listOf(0L, 2000L, 4000L, 6000L, 8000L, 10000L, 11000L)
        val saxePolls = saxeIndices.zip(saxeTimes).map { (vi, tMs) ->
            val p = saxePts[vi]
            val brg = if (vi < saxePts.lastIndex) {
                GeoTestSupport.bearingBetween(p.lat, p.lng, saxePts[vi + 1].lat, saxePts[vi + 1].lng)
            } else {
                GeoTestSupport.bearingBetween(saxePts[vi - 1].lat, saxePts[vi - 1].lng, p.lat, p.lng)
            }
            GpsFix(p.lat, p.lng, 5f, brg, 16f, tMs)
        }
        saxeSmoother.onLocationFix(saxePolls[0], roadCache = cache, nowMs = 0L)
        val saxeFrames = ArrayList<SmoothedPose>()
        for (k in 1 until saxePolls.size) {
            saxeFrames.addAll(GeoTestSupport.replay60Hz(saxeSmoother, saxePolls[k - 1].timestampMs, saxePolls[k].timestampMs - 16L, 16L).map { it.second })
            saxeSmoother.onLocationFix(saxePolls[k], roadCache = cache, nowMs = saxePolls[k].timestampMs)
        }
        saxeFrames.addAll(GeoTestSupport.replay60Hz(saxeSmoother, 11000L, 12500L, 16L).map { it.second })
        for (i in 1 until saxeFrames.size) {
            val stepDeg = abs(GeoTestSupport.shortestAngleDeltaDeg(saxeFrames[i - 1].headingDeg, saxeFrames[i].headingDeg))
            assertTrue(stepDeg < 15.0, "Heading jump $stepDeg deg >= 15 deg at frame $i")
        }

        // (d) Speed ramp 0.5 -> 3.0 m/s blends deviceHeading (90 deg) to GPS/road bearing (0 deg) smoothly without 2.5 m/s jump
        val blendSmoother = LocationSmoother()
        blendSmoother.onLocationFix(GpsFix(48.8500, 2.3000, 5f, 0f, 0.5f, 0L), deviceHeadingDeg = 90f, nowMs = 0L)
        blendSmoother.onLocationFix(GpsFix(48.85003, 2.3000, 5f, 0f, 3.0f, 1000L), deviceHeadingDeg = 90f, nowMs = 1000L)
        val blendFrames = GeoTestSupport.replay60Hz(blendSmoother, 1000L, 2200L, 16L).map { it.second }
        assertTrue(blendFrames.first().headingDeg in 80f..91f, "Expected compass weight at low speed start, got ${blendFrames.first().headingDeg}")
        assertEquals(0f, blendFrames.last().headingDeg, 1.0f)
        for (i in 1 until blendFrames.size) {
            val d = abs(GeoTestSupport.shortestAngleDeltaDeg(blendFrames[i - 1].headingDeg, blendFrames[i].headingDeg))
            assertTrue(d < 10.0, "Speed blend step $d deg >= 10 deg at frame $i")
        }
    }

    @Test
    fun loopingRoute50kPerformanceAndDefensiveInvalidInputs() {
        // 1. Closed-loop square RoutePlan (p0 -> p1 -> p2 -> p3 -> p0)
        val p0 = LatLng(41.8900, 12.4900)
        val p1 = LatLng(41.8900, 12.4950)
        val p2 = LatLng(41.8950, 12.4950)
        val p3 = LatLng(41.8950, 12.4900)
        val loopPts = listOf(p0, p1, p2, p3, p0)
        val loopPlan = RoutePlan(loopPts, emptyList(), GeoTestSupport.polylineTotalLengthM(loopPts), 200.0)
        val loopIdx = RouteGeometryIndex.forPlan(loopPlan)!!

        // Walk around the loop past p3 back toward p0
        val loopSmoother = LocationSmoother()
        val sampleDists = (0..18).map { it * (loopIdx.totalLengthM / 18.0) }
        for ((i, s) in sampleDists.withIndex()) {
            val sample = loopIdx.sampleAt(s)
            loopSmoother.onLocationFix(
                GpsFix(sample.lat, sample.lon, 5f, sample.tangentHeadingDeg, 20f, i * 2500L),
                routePlan = loopPlan,
                nowMs = i * 2500L,
            )
            val pose = loopSmoother.sample(i * 2500L + 500L)!!
            assertTrue(pose.lat.isFinite() && pose.lon.isFinite())
        }
        // On final leg (p3 -> p0, heading ~180 deg South), ensure smoother did not jump backward to p0 -> p1 (East)
        val onFinalLegSample = loopIdx.sampleAt(loopIdx.totalLengthM * 0.90)
        val finalLegPose = loopSmoother.sample(17 * 2500L + 1000L)!!
        assertTrue(finalLegPose.snappedToRoad)
        assertTrue(
            abs(GeoTestSupport.shortestAngleDeltaDeg(onFinalLegSample.tangentHeadingDeg, finalLegPose.headingDeg)) < 45.0,
            "Loop route jumped onto wrong leg: expected ~${onFinalLegSample.tangentHeadingDeg}, got ${finalLegPose.headingDeg}",
        )

        // 2. 50,000-point RoutePlan performance & identity cache hit
        val bigPts = ArrayList<LatLng>(50_000)
        for (i in 0 until 50_000) {
            bigPts.add(LatLng(48.0 + i * 0.00001, 2.0 + sin(i * 0.01) * 0.0005))
        }
        val bigPlan = RoutePlan(bigPts, emptyList(), 55_000.0, 2_000.0)
        val startNs = System.nanoTime()
        val bigIdx1 = RouteGeometryIndex.forPlan(bigPlan)
        val bigIdx2 = RouteGeometryIndex.forPlan(bigPlan)
        assertNotNull(bigIdx1)
        assertSame(bigIdx1, bigIdx2, "RouteGeometryIndex.forPlan should cache by referential identity")
        for (i in 0 until 1000) {
            val s = (i / 999.0) * bigIdx1.totalLengthM
            val sample = bigIdx1.sampleAt(s)
            assertTrue(sample.lat.isFinite() && sample.lon.isFinite())
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue(elapsedMs < 1500L, "50k index + 1000 samples took ${elapsedMs} ms")

        // 3. Invalid inputs, degenerate RoutePlans, and reset()
        assertNull(RouteGeometryIndex.forPlan(RoutePlan(emptyList(), emptyList(), 0.0, 0.0)))
        assertNull(RouteGeometryIndex.forPlan(RoutePlan(listOf(p0), emptyList(), 0.0, 0.0)))

        val defSmoother = LocationSmoother()
        defSmoother.onLocationFix(GpsFix(Double.NaN, 2.3, 5f, 0f, 10f, 0L))
        assertNull(defSmoother.sample(0L), "Invalid lat fix must be ignored")

        defSmoother.onLocationFix(GpsFix(48.85, Double.POSITIVE_INFINITY, 5f, 0f, 10f, 0L))
        assertNull(defSmoother.sample(0L), "Invalid lon fix must be ignored")

        defSmoother.onLocationFix(GpsFix(48.85, 2.30, Float.NaN, Float.POSITIVE_INFINITY, Float.NaN, 1000L))
        defSmoother.onDeviceHeading(Float.NaN, 1100L)
        val safePose = defSmoother.sample(1100L)
        assertNotNull(safePose)
        assertTrue(safePose.lat.isFinite() && safePose.lon.isFinite() && safePose.headingDeg.isFinite())
        assertTrue(safePose.accuracyM.isFinite() && safePose.speedMps.isFinite())

        defSmoother.reset()
        assertNull(defSmoother.sample(2000L), "reset() must clear active trajectory")
    }

    @Test
    fun concurrentLocationUpdatesHeadingsAndSamplesAreThreadSafe() {
        val cache = RoadNetworkCache()
        cache.onTileDecoded(GeoTestSupport.FIXTURE_KEY, GeoTestSupport.decodeFixture())
        val (_, pts) = GeoTestSupport.fixtureTransportationFeature(709, 4)
        val plan = RoutePlan(pts, emptyList(), GeoTestSupport.polylineTotalLengthM(pts), 40.0)

        val smoother = LocationSmoother()
        val latch = java.util.concurrent.CountDownLatch(1)
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val threads = ArrayList<Thread>()

        threads.add(Thread {
            try {
                latch.await()
                for (i in 0 until 200) {
                    val (pt, brg) = GeoTestSupport.samplePolylineAtMeters(pts, (i * 3.0) % 600.0)
                    smoother.onLocationFix(
                        GpsFix(pt.lat, pt.lng, 5f, brg, 15f, i * 100L),
                        routePlan = if (i % 2 == 0) plan else null,
                        roadCache = cache,
                        nowMs = i * 100L,
                    )
                }
            } catch (t: Throwable) {
                err.compareAndSet(null, t)
            }
        })

        threads.add(Thread {
            try {
                latch.await()
                for (i in 0 until 300) {
                    smoother.onDeviceHeading(((i * 17) % 360).toFloat(), i * 70L)
                }
            } catch (t: Throwable) {
                err.compareAndSet(null, t)
            }
        })

        repeat(2) {
            threads.add(Thread {
                try {
                    latch.await()
                    for (i in 0 until 500) {
                        smoother.sample(i * 40L)?.let { p ->
                            assertTrue(p.lat.isFinite() && p.lon.isFinite() && p.headingDeg.isFinite())
                            assertTrue(p.headingDeg >= 0f && p.headingDeg < 360f)
                        }
                    }
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            })
        }

        threads.forEach { it.start() }
        latch.countDown()
        for (t in threads) {
            t.join(java.util.concurrent.TimeUnit.SECONDS.toMillis(20))
            assertFalse(t.isAlive)
        }
        assertNull(err.get(), "Concurrency error in LocationSmoother: ${err.get()}")
    }

    @Test
    fun irregularGapFollowedByShortPollAtHighwaySpeedDoesNotFalseTeleport() {
        val smoother = LocationSmoother()
        val baseLat = 48.850
        val lon = 2.300
        val mPerDegLat = 110_540.0
        val speed = 25f

        val fix0 = GpsFix(baseLat, lon, 5f, 0f, speed, 0L)
        val fix1000 = GpsFix(baseLat + 25.0 / mPerDegLat, lon, 5f, 0f, speed, 1000L)
        val fix4000 = GpsFix(baseLat + 100.0 / mPerDegLat, lon, 5f, 0f, speed, 4000L)
        val fix4500 = GpsFix(baseLat + 112.5 / mPerDegLat, lon, 5f, 0f, speed, 4500L)

        smoother.onLocationFix(fix0, nowMs = 0L)
        smoother.onLocationFix(fix1000, nowMs = 1000L)
        GeoTestSupport.replay60Hz(smoother, 1000L, 3984L, 16L)
        smoother.onLocationFix(fix4000, nowMs = 4000L)
        GeoTestSupport.replay60Hz(smoother, 4000L, 4484L, 16L)

        val before = smoother.sample(4484L)!!
        smoother.onLocationFix(fix4500, nowMs = 4500L)
        val atFix = smoother.sample(4500L)!!

        assertTrue(atFix.isAnimating, "Short poll after 3s gap must continue smooth catch-up, not false-teleport")
        val jumpAtFixM = RouteTracker.metersBetween(before.lat, before.lon, atFix.lat, atFix.lon)
        assertTrue(jumpAtFixM < 1.5, "False teleport jump at t=4500: $jumpAtFixM m")
        val remainingCatchUpM = RouteTracker.metersBetween(atFix.lat, atFix.lon, fix4500.lat, fix4500.lon)
        assertTrue(remainingCatchUpM > 20.0, "Expected smooth catch-up remaining > 20 m, got $remainingCatchUpM m")

        val frames = GeoTestSupport.replay60Hz(smoother, 4500L, 7000L, 16L)
        var prevLat = before.lat
        for ((t, p) in frames) {
            assertTrue(p.lat >= prevLat - 1e-7, "Position moved backward during catch-up at t=$t")
            assertTrue(p.lat <= fix4500.lat + 1e-7, "Overshot fix4500 at t=$t")
            prevLat = p.lat
        }
        assertFalse(frames.last().second.isAnimating, "Catch-up should converge to isAnimating=false")
        assertEquals(fix4500.lat, frames.last().second.lat, 1e-5)
    }

    @Test
    fun antimeridianEastboundAndWestboundFreeDrivingFollowsCurvedRoad() {
        val cache = RoadNetworkCache()
        val westEdge = TileKey(14, 16383, 8192)
        val eastEdge = TileKey(14, 0, 8192)
        val westCoords = intArrayOf(3996, 2048, 4096, 2030, 4196, 2048)
        val eastCoords = intArrayOf(-100, 2048, 0, 2030, 100, 2048)
        cache.onTileDecoded(
            westEdge,
            TestSupport.tile("transportation", TestSupport.line(westCoords, mapOf("class" to "primary"))),
        )
        cache.onTileDecoded(
            eastEdge,
            TestSupport.tile("transportation", TestSupport.line(eastCoords, mapOf("class" to "primary"))),
        )

        val roadPts = GeoTestSupport.mvtPathToLatLngs(westEdge, 4096, westCoords)
        fun roadLatAtLon(lon: Double): Double {
            val wx = Mercator.lonToX(lon).let { if (it < 0.5) it + 1.0 else it }
            val westWx = 1.0 - (4096 - 3996) / (16384.0 * 4096.0)
            val seamWx = 1.0
            val eastWx = 1.0 + (4196 - 4096) / (16384.0 * 4096.0)
            val wy = if (wx <= seamWx) {
                val t = ((wx - westWx) / (seamWx - westWx)).coerceIn(0.0, 1.0)
                (8192.0 + (2048.0 - 18.0 * t) / 4096.0) / 16384.0
            } else {
                val t = ((wx - seamWx) / (eastWx - seamWx)).coerceIn(0.0, 1.0)
                (8192.0 + (2030.0 + 18.0 * t) / 4096.0) / 16384.0
            }
            return Mercator.yToLat(wy)
        }

        data class CrossingCase(val startLon: Double, val endLon: Double, val bearing: Float, val label: String)
        val cases = listOf(
            CrossingCase(179.99985, -179.99965, 90f, "eastbound mid>1"),
            CrossingCase(179.99965, -179.99985, 90f, "eastbound mid<1"),
            CrossingCase(-179.99985, 179.99965, 270f, "westbound mid<0"),
            CrossingCase(-179.99965, 179.99985, 270f, "westbound mid>=0"),
        )

        for (c in cases) {
            val smoother = LocationSmoother()
            smoother.onLocationFix(GpsFix(roadLatAtLon(c.startLon), c.startLon, 5f, c.bearing, 25f, 0L), roadCache = cache, nowMs = 0L)
            smoother.onLocationFix(GpsFix(roadLatAtLon(c.endLon), c.endLon, 5f, c.bearing, 25f, 2000L), roadCache = cache, nowMs = 2000L)
            val frames = GeoTestSupport.replay60Hz(smoother, 2000L, 4500L, 16L)

            assertTrue(frames.all { (_, p) -> p.snappedToRoad }, "${c.label}: expected snappedToRoad=true on all frames")
            for (i in frames.indices) {
                val p = frames[i].second
                assertTrue(p.lon in -180.0..180.0, "${c.label}: lon out of bounds ${p.lon}")
                assertTrue(p.lat.isFinite())
                val xte = GeoTestSupport.wrappedPointToPolylineDistM(p.lat, p.lon, roadPts)
                assertTrue(xte < 3.0, "${c.label}: curve error $xte m >= 3.0 m")
                if (i > 0) {
                    val prev = frames[i - 1].second
                    val step = GeoTestSupport.wrappedMetersBetween(prev.lat, prev.lon, p.lat, p.lon)
                    assertTrue(step < 1.0, "${c.label}: 16ms step $step m >= 1.0 m")
                }
            }
        }
    }

    @Test
    fun closedLoopOnewayRoundaboutFreeDrivingStaysSnappedAcrossClosingSeam() {
        val tileKey = TileKey(14, 8296, 5636)
        val centerLat = tileKey.centerLat()
        val centerLon = Mercator.xToLon(tileKey.centerWorldX())
        val radiusM = 25.0
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(centerLat))
        val n = 1 shl tileKey.z
        val tileWidthM = Mercator.EARTH_CIRCUMFERENCE_M * cos(Math.toRadians(centerLat)) / n
        val radiusMvt = radiusM / tileWidthM * 4096.0

        // (A) Exact closure v[36] == v[0], plus (B) small ~2 m closing gap between v[N-1] and v[0]
        for (withGap in listOf(false, true)) {
            val vertexCount = 36
            val coords = IntArray((vertexCount + 1) * 2)
            for (i in 0..vertexCount) {
                val theta = when {
                    i == vertexCount && withGap -> 2.0 * PI * (1.0 - 2.0 / (2.0 * PI * radiusM))
                    i == vertexCount -> 0.0
                    else -> (2.0 * PI * i) / vertexCount
                }
                coords[i * 2] = (2048.0 + radiusMvt * sin(theta)).roundToInt()
                coords[i * 2 + 1] = (2048.0 - radiusMvt * cos(theta)).roundToInt()
            }
            val cache = RoadNetworkCache()
            cache.onTileDecoded(
                tileKey,
                TestSupport.tile(
                    "transportation",
                    TestSupport.line(coords, mapOf("class" to "secondary", "oneway" to 1L)),
                ),
            )
            val decodedPts = GeoTestSupport.mvtPathToLatLngs(tileKey, 4096, coords)
            val roadPts = if (withGap) decodedPts + decodedPts.first() else decodedPts

            val smoother = LocationSmoother()
            val speedMps = 13.0
            val pollDtMs = 1500L
            val degPerPoll = Math.toDegrees((speedMps * (pollDtMs / 1000.0)) / radiusM) // ~44.7 deg
            val polls = ArrayList<GpsFix>()
            var angleDeg = 240.0
            var tMs = 0L
            repeat(7) {
                val rad = Math.toRadians(angleDeg)
                val lat = centerLat + (radiusM * cos(rad)) / mPerDegLat
                val lon = centerLon + (radiusM * sin(rad)) / mPerDegLon
                val brg = AngleMath.normalizeDeg(angleDeg + 90.0).toFloat()
                polls.add(GpsFix(lat, lon, 5f, brg, speedMps.toFloat(), tMs))
                angleDeg += degPerPoll
                tMs += pollDtMs
            }

            smoother.onLocationFix(polls[0], roadCache = cache, nowMs = 0L)
            val frames = ArrayList<Pair<Long, SmoothedPose>>()
            for (k in 1 until polls.size) {
                frames.addAll(GeoTestSupport.replay60Hz(smoother, polls[k - 1].timestampMs, polls[k].timestampMs - 16L, 16L))
                smoother.onLocationFix(polls[k], roadCache = cache, nowMs = polls[k].timestampMs)
            }
            frames.addAll(GeoTestSupport.replay60Hz(smoother, polls.last().timestampMs, polls.last().timestampMs + 1500L, 16L))

            val movingFrames = frames.filter { it.first >= polls[1].timestampMs }
            assertTrue(movingFrames.all { (_, p) -> p.snappedToRoad }, "withGap=$withGap: dropped snappedToRoad across roundabout seam")
            val maxXte = movingFrames.maxOf { (_, p) -> GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, roadPts) }
            assertTrue(maxXte < 1.5, "withGap=$withGap: roundabout maxXTE $maxXte m >= 1.5 m")
            val maxRadialErr = movingFrames.maxOf { (_, p) ->
                abs(RouteTracker.metersBetween(centerLat, centerLon, p.lat, p.lon) - radiusM)
            }
            assertTrue(maxRadialErr < 1.5, "withGap=$withGap: roundabout radial error $maxRadialErr m >= 1.5 m")
        }
    }

    @Test
    fun noisyFigure8RoutesAndOutAndBackUTurnMaintainCorrectBranch() {
        val crossLat = 48.855
        val crossLon = 2.290
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(crossLat))
        fun ptAt(eastM: Double, northM: Double) = LatLng(crossLat + northM / mPerDegLat, crossLon + eastM / mPerDegLon)

        // Subcase A: 90-degree Figure-8, 7 m alternating lateral noise, valid bearingDeg = 45f
        run {
            val d = 150.0 / kotlin.math.sqrt(2.0) // ~106.07 m along 45 deg
            val leg1 = listOf(ptAt(-d, -d), ptAt(0.0, 0.0), ptAt(d, d))
            val fig8Pts = listOf(
                ptAt(-d, -d),
                ptAt(0.0, 0.0),
                ptAt(d, d),
                ptAt(160.0, 0.0),
                ptAt(d, -d), // start of Leg 2 heading 315 deg (NW)
                ptAt(0.0, 0.0),
                ptAt(-d, d),
                ptAt(-160.0, 0.0),
                ptAt(-d, -d),
            )
            val plan = RoutePlan(fig8Pts, emptyList(), GeoTestSupport.polylineTotalLengthM(fig8Pts), 50.0)
            val smoother = LocationSmoother()
            // Start near crossing (s = 150 m) with +7 m SE noise (places Fix 0 directly on Leg 2!), alternating +-7 m
            val frames = ArrayList<Pair<Long, SmoothedPose>>()
            for (k in 0..5) {
                val alongM = k * 15.0 // 0..75 m from crossing along Leg 1 (45 deg NE)
                val base = alongM / kotlin.math.sqrt(2.0)
                val noiseSign = if (k % 2 == 0) 1.0 else -1.0 // +1 = SE (perpendicular right of 45 deg)
                val latOff = noiseSign * (-7.0 / kotlin.math.sqrt(2.0))
                val lonOff = noiseSign * (7.0 / kotlin.math.sqrt(2.0))
                val p = ptAt(base + lonOff, base + latOff)
                val fix = GpsFix(p.lat, p.lng, 5f, 45f, 15f, k * 1000L)
                if (k > 0) {
                    frames.addAll(GeoTestSupport.replay60Hz(smoother, (k - 1) * 1000L, k * 1000L - 16L, 16L))
                }
                smoother.onLocationFix(fix, routePlan = plan, nowMs = k * 1000L)
            }
            frames.addAll(GeoTestSupport.replay60Hz(smoother, 5000L, 6000L, 16L))

            assertTrue(frames.filter { it.first >= 1000L }.all { (_, p) -> p.snappedToRoad })
            for ((t, p) in frames) {
                val hErr = abs(GeoTestSupport.shortestAngleDeltaDeg(45f, p.headingDeg))
                assertTrue(hErr < 35.0, "90-deg Figure-8 wrong branch heading ${p.headingDeg} at t=$t (err=$hErr)")
                val xte = GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, leg1)
                assertTrue(xte < 8.5, "90-deg Figure-8 XTE to Leg 1 $xte m >= 8.5 m at t=$t")
            }
        }

        // Subcase B: Shallow 25-degree Figure-8, 6 m lateral noise at t=0, bearingDeg = null
        run {
            val r = 150.0
            val rad135 = Math.toRadians(135.0)
            val rad290 = Math.toRadians(290.0)
            val leg1Start = ptAt(-r * sin(rad135), -r * cos(rad135))
            val leg1End = ptAt(r * sin(rad135), r * cos(rad135))
            val leg2Start = ptAt(-r * sin(rad290), -r * cos(rad290))
            val leg2End = ptAt(r * sin(rad290), r * cos(rad290))
            val leg1 = listOf(leg1Start, ptAt(0.0, 0.0), leg1End)
            val fig8Shallow = listOf(leg1Start, ptAt(0.0, 0.0), leg1End, leg2Start, ptAt(0.0, 0.0), leg2End, leg1Start)
            val plan = RoutePlan(fig8Shallow, emptyList(), GeoTestSupport.polylineTotalLengthM(fig8Shallow), 50.0)

            val smoother = LocationSmoother()
            val frames = ArrayList<Pair<Long, SmoothedPose>>()
            for (k in 0..5) {
                val alongM = k * 15.0
                val eastBase = alongM * sin(rad135)
                val northBase = alongM * cos(rad135)
                // At k=0, push +6 m SW (perpendicular right of 135 deg) near Leg 2; then clean on Leg 1
                val lateralM = if (k == 0) 6.0 else 0.0
                val p = ptAt(eastBase - lateralM * cos(rad135), northBase + lateralM * sin(rad135))
                val fix = GpsFix(p.lat, p.lng, 5f, null, 15f, k * 1000L)
                if (k > 0) {
                    frames.addAll(GeoTestSupport.replay60Hz(smoother, (k - 1) * 1000L, k * 1000L - 16L, 16L))
                }
                smoother.onLocationFix(fix, routePlan = plan, nowMs = k * 1000L)
            }
            frames.addAll(GeoTestSupport.replay60Hz(smoother, 5000L, 6000L, 16L))

            val recoveredFrames = frames.filter { it.first in 1300L..5000L }
            assertTrue(recoveredFrames.isNotEmpty())
            for ((t, p) in recoveredFrames) {
                if (t >= 1750L) {
                    val hErr = abs(GeoTestSupport.shortestAngleDeltaDeg(135f, p.headingDeg))
                    assertTrue(hErr < 40.0, "Shallow 25-deg Figure-8 failed recovery at t=$t: heading=${p.headingDeg}")
                }
                val xte = GeoTestSupport.pointToPolylineDistM(p.lat, p.lon, leg1)
                assertTrue(xte < 8.0, "Shallow 25-deg Figure-8 XTE $xte m >= 8.0 m at t=$t")
            }
            val recoveryTurn = frames.filter { it.first in 1000L..1750L }
            for (i in 1 until recoveryTurn.size) {
                val step = abs(GeoTestSupport.shortestAngleDeltaDeg(recoveryTurn[i - 1].second.headingDeg, recoveryTurn[i].second.headingDeg))
                assertTrue(step <= 8.0, "Shallow 25-deg Figure-8 heading step $step deg > 8.0 deg")
            }
        }

        // Subcase C: Out-and-back overlapping U-turn curSnap preserves apex instead of jumping to return leg
        run {
            val p0 = LatLng(crossLat, crossLon)
            val p1 = ptAt(0.0, 100.0)
            val outAndBackPts = listOf(p0, p1, p0)
            val plan = RoutePlan(outAndBackPts, emptyList(), GeoTestSupport.polylineTotalLengthM(outAndBackPts), 15.0)
            val idx = RouteGeometryIndex.forPlan(plan)!!

            val smoother = LocationSmoother()
            val s50 = idx.sampleAt(50.0)
            val s80 = idx.sampleAt(80.0)
            val s110 = idx.sampleAt(110.0)

            smoother.onLocationFix(GpsFix(s50.lat, s50.lon, 5f, 0f, 15f, 0L), routePlan = plan, nowMs = 0L)
            smoother.onLocationFix(GpsFix(s80.lat, s80.lon, 5f, 0f, 15f, 2000L), routePlan = plan, nowMs = 2000L)
            val framesBeforeTurn = GeoTestSupport.replay60Hz(smoother, 2000L, 3984L, 16L)
            smoother.onLocationFix(GpsFix(s110.lat, s110.lon, 5f, 180f, 15f, 4000L), routePlan = plan, nowMs = 4000L)
            val framesAfterTurn = GeoTestSupport.replay60Hz(smoother, 4000L, 6000L, 16L)

            val minDistToApexM = framesAfterTurn.minOf { (_, p) -> RouteTracker.metersBetween(p.lat, p.lon, p1.lat, p1.lng) }
            assertTrue(minDistToApexM < 2.0, "Expected U-turn glide to reach apex within < 2 m, min dist was $minDistToApexM m")
            assertTrue(framesBeforeTurn.all { (_, p) -> p.snappedToRoad })
            assertTrue(framesAfterTurn.all { (_, p) -> p.snappedToRoad })
        }
    }

    @Test
    fun suddenDecelerationConvergesToStopFixWithoutBehindFreeze() {
        val smoother = LocationSmoother()
        val baseLat = 48.850
        val lon = 2.300
        val mPerDegLat = 110_540.0
        fun fixAt(distM: Double, speed: Float, tMs: Long) =
            GpsFix(baseLat + distM / mPerDegLat, lon, 5f, 0f, speed, tMs)

        val stopFix = fixAt(82.0, 0f, 7000L)
        smoother.onLocationFix(fixAt(0.0, 20f, 0L), nowMs = 0L)
        smoother.onLocationFix(fixAt(40.0, 20f, 2000L), nowMs = 2000L)
        GeoTestSupport.replay60Hz(smoother, 2000L, 3984L, 16L)
        smoother.onLocationFix(fixAt(80.0, 20f, 4000L), nowMs = 4000L)
        GeoTestSupport.replay60Hz(smoother, 4000L, 5984L, 16L)

        smoother.onLocationFix(fixAt(82.0, 0f, 6000L), nowMs = 6000L)
        val decelFrames1 = GeoTestSupport.replay60Hz(smoother, 6000L, 6984L, 16L)
        val speedBefore7000 = decelFrames1.last().second.speedMps

        smoother.onLocationFix(stopFix, nowMs = 7000L)
        val at7000 = smoother.sample(7000L)!!
        assertTrue(abs(at7000.speedMps - speedBefore7000) < 1.0f, "Instant speed drop at t=7000: $speedBefore7000 -> ${at7000.speedMps}")

        val decelFrames2 = GeoTestSupport.replay60Hz(smoother, 7000L, 8000L, 16L)
        for (i in 1 until decelFrames2.size) {
            val prevS = decelFrames2[i - 1].second.speedMps
            val curS = decelFrames2[i].second.speedMps
            assertTrue(curS <= prevS + 1e-4f, "Speed increased during decel settle: $prevS -> $curS")
            assertTrue(abs(prevS - curS) < 1.0f, "Sudden 16ms speed drop during decel settle: $prevS -> $curS")
        }

        // Subsequent stationary jitter fixes around 82 m should keep settled stop near 82 m
        for (i in 8..11) {
            val jitter = if (i % 2 == 0) 0.4 else -0.4
            smoother.onLocationFix(fixAt(82.0 + jitter, 0f, i * 1000L), nowMs = i * 1000L)
            GeoTestSupport.replay60Hz(smoother, i * 1000L, i * 1000L + 984L, 16L)
        }
        val settled = smoother.sample(12_000L)!!
        val errM = RouteTracker.metersBetween(settled.lat, settled.lon, stopFix.lat, stopFix.lon)
        assertTrue(errM < 0.05, "Settled stop fix frozen $errM m away from 82 m target")
        assertFalse(settled.isAnimating, "Settled stop should idle with isAnimating=false")
        assertEquals(0f, settled.speedMps, 1e-4f)
    }

    @Test
    fun completedSlowApproachGlidesToStopInDirectRouteAndRoadModes() {
        val tileKey = TileKey(14, 8296, 5636)
        val coords = intArrayOf(2048, 3500, 2048, 500)
        val points = GeoTestSupport.mvtPathToLatLngs(tileKey, 4096, coords)
        val route = RoutePlan(points, emptyList(), GeoTestSupport.polylineTotalLengthM(points), 60.0)
        val cache = RoadNetworkCache()
        cache.onTileDecoded(
            tileKey,
            TestSupport.tile("transportation", TestSupport.line(coords, mapOf("class" to "primary"))),
        )
        fun fixAt(distanceM: Double, speed: Float, timeMs: Long): GpsFix {
            val (point, heading) = GeoTestSupport.samplePolylineAtMeters(points, 20.0 + distanceM)
            return GpsFix(point.lat, point.lng, 5f, heading, speed, timeMs)
        }

        for ((plan, roads) in listOf(null to null, route to null, null to cache)) {
            val smoother = LocationSmoother()
            val approachM = if (roads == null) 2.6 else 4.0
            smoother.onLocationFix(fixAt(0.0, 1f, 0L), routePlan = plan, roadCache = roads)
            smoother.onLocationFix(fixAt(approachM, 0.55f, 2000L), routePlan = plan, roadCache = roads)
            val before = smoother.sample(5000L)!!
            assertFalse(before.isAnimating)
            assertEquals(0.55f, before.speedMps)
            assertEquals(plan != null || roads != null, before.snappedToRoad)

            val stop = fixAt(approachM + 2.4, 0f, 5000L)
            smoother.onLocationFix(stop, routePlan = plan, roadCache = roads)
            val frames = GeoTestSupport.replay60Hz(smoother, 5000L, 6920L, 16L).map { it.second }
            assertEquals(before.lat, frames.first().lat, 1e-9)
            assertTrue(frames.first().isAnimating)
            for ((prev, next) in frames.zipWithNext()) {
                assertTrue(next.lat >= prev.lat - 1e-9 && next.lat <= stop.lat + 1e-9)
                assertTrue(next.speedMps <= prev.speedMps)
                assertTrue(RouteTracker.metersBetween(prev.lat, prev.lon, next.lat, next.lon) < 0.15)
            }

            smoother.onLocationFix(fixAt(approachM + 2.7, 0f, 7000L), routePlan = plan, roadCache = roads)
            val settled = smoother.sample(8000L)!!
            assertTrue(RouteTracker.metersBetween(stop.lat, stop.lon, settled.lat, settled.lon) < 0.05)
            assertFalse(settled.isAnimating)
            assertEquals(0f, settled.speedMps)
        }
    }

    @Test
    fun stopDeadbandAndColdStartDoNotShiftTheStationaryAnchor() {
        val baseLat = 48.850
        val lon = 2.300
        fun fixAt(northM: Double, speed: Float?, timeMs: Long, eastM: Double = 0.0) = GpsFix(
            baseLat + northM / 110_540.0,
            lon + eastM / (111_320.0 * cos(Math.toRadians(baseLat))),
            10f, null, speed, timeMs,
        )

        val approaching = LocationSmoother()
        approaching.onLocationFix(fixAt(0.0, 1f, 0L))
        approaching.onLocationFix(fixAt(2.6, 0.55f, 2000L))
        val before = approaching.sample(5000L)!!
        approaching.onLocationFix(fixAt(2.8, 0f, 5000L))
        val stopped = approaching.sample(5000L)!!
        assertTrue(RouteTracker.metersBetween(before.lat, before.lon, stopped.lat, stopped.lon) < 0.01)
        assertFalse(stopped.isAnimating)

        val coldStart = LocationSmoother()
        coldStart.onLocationFix(fixAt(0.0, null, 0L))
        for (sec in 1..8) {
            val jitterM = if (sec % 2 == 0) 1.7 else -1.7
            coldStart.onLocationFix(fixAt(jitterM, 0.2f, sec * 1000L, -jitterM))
            val pose = coldStart.sample(sec * 1000L + 900L)!!
            assertTrue(RouteTracker.metersBetween(baseLat, lon, pose.lat, pose.lon) < 0.01)
            assertFalse(pose.isAnimating)
        }
    }

    @Test
    fun slowRollingStartExitsStationaryPromptlyWhileJitterStaysLocked() {
        val baseLat = 48.8584
        val baseLon = 2.2945
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(baseLat))

        // Subcase A: 0 -> 0.8 m/s (1..4 s) -> 1.5 -> 5.0 m/s rolling start exits by t <= 3000 ms
        run {
            val smoother = LocationSmoother()
            smoother.onLocationFix(GpsFix(baseLat, baseLon, 6f, 0f, 0f, 0L), nowMs = 0L)
            var distM = 0.0
            for (sec in 1..6) {
                val spd = when {
                    sec <= 4 -> 0.8f
                    sec == 5 -> 1.5f
                    else -> 5.0f
                }
                distM += spd
                smoother.onLocationFix(
                    GpsFix(baseLat + distM / mPerDegLat, baseLon, 6f, 0f, spd, sec * 1000L),
                    nowMs = sec * 1000L,
                )
                GeoTestSupport.replay60Hz(smoother, sec * 1000L, sec * 1000L + 984L, 16L)
            }
            val at3s = smoother.sample(2984L)!!
            val movedBy3s = RouteTracker.metersBetween(baseLat, baseLon, at3s.lat, at3s.lon)
            assertTrue(movedBy3s >= 1.2, "0.8 m/s rolling start stayed frozen at t=3s: moved $movedBy3s m")
        }

        // Subcase B: 1.0 m/s creep from stop with accuracyM = 20f exits by t <= 2500 ms with smooth steps
        run {
            val smoother = LocationSmoother()
            smoother.onLocationFix(GpsFix(baseLat, baseLon, 20f, 0f, 0f, 0L), nowMs = 0L)
            val allFrames = ArrayList<Pair<Long, SmoothedPose>>()
            for (sec in 1..8) {
                smoother.onLocationFix(
                    GpsFix(baseLat + sec * 1.0 / mPerDegLat, baseLon, 20f, 0f, 1.0f, sec * 1000L),
                    nowMs = sec * 1000L,
                )
                allFrames.addAll(GeoTestSupport.replay60Hz(smoother, sec * 1000L, sec * 1000L + 984L, 16L))
            }
            val at2500 = allFrames.first { it.first >= 2500L }.second
            val movedBy2500 = RouteTracker.metersBetween(baseLat, baseLon, at2500.lat, at2500.lon)
            assertTrue(at2500.isAnimating && movedBy2500 >= 0.5, "1.0 m/s creep (acc=20m) frozen at 2.5s: moved $movedBy2500 m")
            val at4000 = allFrames.first { it.first >= 4000L }.second
            val movedBy4000 = RouteTracker.metersBetween(baseLat, baseLon, at4000.lat, at4000.lon)
            assertTrue(movedBy4000 >= 2.0, "1.0 m/s creep (acc=20m) did not advance by 4s: moved $movedBy4000 m")
            val maxStep = (1 until allFrames.size).maxOf { i ->
                RouteTracker.metersBetween(allFrames[i - 1].second.lat, allFrames[i - 1].second.lon, allFrames[i].second.lat, allFrames[i].second.lon)
            }
            assertTrue(maxStep < 1.5, "1.0 m/s creep lurch step $maxStep m >= 1.5 m")
        }

        // Subcase C: 0.8 m/s creep with speedMps = null (1 Hz and 0.5 Hz) exits promptly without re-locking
        run {
            // 1 Hz
            val smoother1Hz = LocationSmoother()
            smoother1Hz.onLocationFix(GpsFix(baseLat, baseLon, 8f, 0f, 0f, 0L), nowMs = 0L)
            val posesAtSec = ArrayList<Double>()
            for (sec in 1..12) {
                smoother1Hz.onLocationFix(
                    GpsFix(baseLat + (sec * 0.8) / mPerDegLat, baseLon, 8f, null, null, sec * 1000L),
                    nowMs = sec * 1000L,
                )
                GeoTestSupport.replay60Hz(smoother1Hz, sec * 1000L, sec * 1000L + 984L, 16L)
                val p = smoother1Hz.sample(sec * 1000L + 984L)!!
                posesAtSec.add(RouteTracker.metersBetween(baseLat, baseLon, p.lat, p.lon))
            }
            assertTrue(posesAtSec[3] >= 1.8, "speed=null 1Hz 0.8 m/s creep failed to exit by t=3.5-4s: ${posesAtSec[3]} m")
            val moved6to11 = posesAtSec[10] - posesAtSec[5]
            assertTrue(moved6to11 >= 3.0, "speed=null 1Hz creep re-locked between 6s and 11s: moved $moved6to11 m")
            for (sec in 4 until posesAtSec.size) {
                assertTrue(posesAtSec[sec] > posesAtSec[sec - 1] + 0.3, "speed=null 1Hz re-froze at sec=$sec: ${posesAtSec[sec - 1]} -> ${posesAtSec[sec]}")
            }

            // 0.5 Hz (2 s polls moving 1.6 m each -> 0.8 m/s)
            val smootherHalfHz = LocationSmoother()
            smootherHalfHz.onLocationFix(GpsFix(baseLat, baseLon, 8f, 0f, 0f, 0L), nowMs = 0L)
            val posesHalfHz = ArrayList<Double>()
            for (step in 1..7) {
                val tMs = step * 2000L
                smootherHalfHz.onLocationFix(
                    GpsFix(baseLat + (step * 1.6) / mPerDegLat, baseLon, 8f, null, null, tMs),
                    nowMs = tMs,
                )
                GeoTestSupport.replay60Hz(smootherHalfHz, tMs, tMs + 1984L, 16L)
                val p = smootherHalfHz.sample(tMs + 1984L)!!
                posesHalfHz.add(RouteTracker.metersBetween(baseLat, baseLon, p.lat, p.lon))
            }
            assertTrue(posesHalfHz.last() >= 8.0, "speed=null 0.5Hz 0.8 m/s creep stalled: final ${posesHalfHz.last()} m")
        }

        // Subcase D: Stationary +-1.7 m oscillating jitter starting with speedMps = null and 0f stays locked
        for (initSpeed in listOf<Float?>(null, 0f)) {
            val smoother = LocationSmoother()
            smoother.onLocationFix(GpsFix(baseLat, baseLon, 10f, 30f, initSpeed, 0L), nowMs = 0L)
            val allFrames = ArrayList<SmoothedPose>()
            for (i in 1..15) {
                val sign = if (i % 2 == 0) 1.0 else -1.0
                val fix = GpsFix(
                    lat = baseLat + (sign * 1.7) / mPerDegLat,
                    lon = baseLon + (-sign * 1.7) / mPerDegLon,
                    accuracyM = 10f,
                    bearingDeg = 30f,
                    speedMps = null,
                    timestampMs = i * 1000L,
                )
                smoother.onLocationFix(fix, nowMs = i * 1000L)
                allFrames.addAll(GeoTestSupport.replay60Hz(smoother, i * 1000L, i * 1000L + 984L, 16L).map { it.second })
            }
            val maxDrift = allFrames.maxOf { p -> RouteTracker.metersBetween(baseLat, baseLon, p.lat, p.lon) }
            assertTrue(maxDrift < 2.5, "Cold-start initSpeed=$initSpeed jitter drifted $maxDrift m >= 2.5 m")
            assertFalse(allFrames.last().isAnimating, "Cold-start initSpeed=$initSpeed jitter must idle")
        }
    }

    @Test
    fun jitteredCreepMovesPromptlyWithoutLurchingOrRelocking() {
        val stepMs = 20L
        val framesPerSecond = (1000L / stepMs).toInt()
        data class CreepCase(
            val actualSpeed: Double,
            val reportedSpeed: Float?,
            val jitterAmpM: Double,
            val pollIntervalMs: Long,
        )
        val cases = listOf(
            CreepCase(0.8, 0.8f, 0.35, 1000L),
            CreepCase(0.8, null, 0.35, 1000L),
            CreepCase(1.0, null, 0.35, 1000L),
            CreepCase(0.8, 0.8f, 0.45, 1000L),
            CreepCase(0.8, null, 0.35, 500L),
        )
        for (c in cases) {
            for (phase in listOf(1.0, -1.0)) {
                val smoother = LocationSmoother()
                val lat = 0.0
                val startLon = 179.99999
                val totalPolls = (15_000L / c.pollIntervalMs).toInt()
                val stationaryPolls = (2_000L / c.pollIntervalMs).toInt()
                val poses = (0..totalPolls).flatMap { poll ->
                    val jitterM = when {
                        poll <= stationaryPolls -> 0.0
                        poll % 2 == 0 -> phase * c.jitterAmpM
                        else -> -phase * c.jitterAmpM
                    }
                    val elapsedMoveSec = ((poll - stationaryPolls).coerceAtLeast(0) * c.pollIntervalMs) / 1000.0
                    val eastM = elapsedMoveSec * c.actualSpeed + jitterM
                    val lon = startLon + eastM / 111_320.0
                    val speed = if (poll <= stationaryPolls && c.reportedSpeed != null) 0f else c.reportedSpeed
                    val nowMs = poll * c.pollIntervalMs
                    smoother.onLocationFix(
                        GpsFix(lat + jitterM / 111_320.0, if (lon > 180.0) lon - 360.0 else lon, 20f, null, speed, nowMs),
                    )
                    GeoTestSupport.replay60Hz(smoother, nowMs, nowMs + c.pollIntervalMs - stepMs, stepMs).map { it.second }
                }
                val label = "actual=${c.actualSpeed}, reported=${c.reportedSpeed}, jitter=${c.jitterAmpM}, dt=${c.pollIntervalMs}, phase=$phase"
                fun progressAt(sec: Int): Double {
                    val pose = poses[sec * framesPerSecond]
                    return GeoTestSupport.wrappedMetersBetween(lat, startLon, pose.lat, pose.lon)
                }
                val deadlineSec = 7
                assertTrue(progressAt(deadlineSec) >= 1.5, "$label: frozen at ${deadlineSec}s (${progressAt(deadlineSec)} m)")
                for (sec in 8..13) {
                    assertTrue(progressAt(sec + 2) - progressAt(sec) >= 0.5, "$label: stalled at ${sec}s")
                }
                val maxOneSecondStepM = (framesPerSecond until poses.size).maxOf { i ->
                    val prev = poses[i - framesPerSecond]
                    val pose = poses[i]
                    GeoTestSupport.wrappedMetersBetween(prev.lat, prev.lon, pose.lat, pose.lon)
                }
                assertTrue(maxOneSecondStepM < 3.5, "$label: moved $maxOneSecondStepM m in one second")
            }
        }
    }

    @Test
    fun missingSpeedJitterStaysLockedWithoutSustainedOutwardProgress() {
        val lat = 48.8584
        val lon = 2.2945
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(lat))
        fun fixAt(sec: Int, eastM: Double, northM: Double, bearing: Float? = null) =
            GpsFix(lat + northM / 110_540.0, lon + eastM / mPerDegLon, 20f, bearing, null, sec * 1000L)
        fun checkJitter(fixes: List<GpsFix>, driftLimitM: Double, minSettleSec: Int = 6, label: String = "") {
            val smoother = LocationSmoother()
            for ((sec, fix) in fixes.withIndex()) {
                smoother.onLocationFix(fix)
                val pose = smoother.sample(fix.timestampMs + 900L)!!
                val drift = RouteTracker.metersBetween(lat, lon, pose.lat, pose.lon)
                assertTrue(drift <= driftLimitM, "$label sec=$sec drift $drift m > $driftLimitM m")
                if (sec >= minSettleSec) assertFalse(pose.isAnimating, "$label stationary jitter restarted animation at ${sec}s")
            }
        }

        val random = Random(42)
        val randomJitter = List(121) { sec ->
            val angle = random.nextDouble() * 2.0 * PI
            val distanceM = random.nextDouble() * 1.4
            fixAt(sec, distanceM * cos(angle), distanceM * sin(angle), (random.nextDouble() * 360.0).toFloat())
        }
        checkJitter(randomJitter, 1.5, minSettleSec = 6, label = "seed=42")

        for (seed in 1..50) {
            val rng = Random(seed)
            val seq = List(121) { sec ->
                val angle = rng.nextDouble() * 2.0 * PI
                val distanceM = rng.nextDouble() * 1.4
                fixAt(sec, distanceM * cos(angle), distanceM * sin(angle), (rng.nextDouble() * 360.0).toFloat())
            }
            checkJitter(seq, 1.5, minSettleSec = 15, label = "seed=$seed")
        }

        val oscillatingJitter = listOf(0.0, 0.0, 0.0, 1.8, 0.4, 2.0, 0.4, 2.1, 0.5, 2.0, 0.4, 2.1, 0.5)
        checkJitter(oscillatingJitter.mapIndexed { sec, northM -> fixAt(sec, 0.0, northM) }, 0.01)
    }

    @Test
    fun shortRoadSegmentAndMidSpeedDeviceHeadingPreserveSmoothHeading() {
        // Subcase A: Short ROAD path (<= 0.5 m) at 15 m/s keeps road/bearing heading, not compass 180f
        run {
            val cache = RoadNetworkCache()
            val tileKey = TileKey(14, 8296, 5636)
            cache.onTileDecoded(
                tileKey,
                TestSupport.tile(
                    "transportation",
                    TestSupport.line(intArrayOf(500, 2048, 3500, 2048), mapOf("class" to "primary", "oneway" to 1L)),
                ),
            )
            val roadPts = GeoTestSupport.mvtPathToLatLngs(tileKey, 4096, intArrayOf(500, 2048, 3500, 2048))

            for (bearing in listOf<Float?>(90f, null)) {
                val smoother = LocationSmoother()
                val p0 = GeoTestSupport.samplePolylineAtMeters(roadPts, 50.0).first
                val p1 = GeoTestSupport.samplePolylineAtMeters(roadPts, 65.0).first
                val p2 = GeoTestSupport.samplePolylineAtMeters(roadPts, 80.0).first
                val p3 = GeoTestSupport.samplePolylineAtMeters(roadPts, 80.2).first
                smoother.onLocationFix(GpsFix(p0.lat, p0.lng, 5f, bearing, 15f, 0L), roadCache = cache, deviceHeadingDeg = 180f, nowMs = 0L)
                smoother.onLocationFix(GpsFix(p1.lat, p1.lng, 5f, bearing, 15f, 1000L), roadCache = cache, deviceHeadingDeg = 180f, nowMs = 1000L)
                GeoTestSupport.replay60Hz(smoother, 1000L, 1984L, 16L)
                smoother.onLocationFix(GpsFix(p2.lat, p2.lng, 5f, bearing, 15f, 2000L), roadCache = cache, deviceHeadingDeg = 180f, nowMs = 2000L)
                GeoTestSupport.replay60Hz(smoother, 2000L, 2016L, 16L)
                smoother.onLocationFix(GpsFix(p3.lat, p3.lng, 5f, bearing, 15f, 2020L), roadCache = cache, deviceHeadingDeg = 180f, nowMs = 2020L)
                val frames = GeoTestSupport.replay60Hz(smoother, 2020L, 2500L, 16L)
                for ((t, p) in frames) {
                    assertTrue(p.snappedToRoad, "bearing=$bearing short road path lost snap at t=$t")
                    val err = abs(GeoTestSupport.shortestAngleDeltaDeg(90f, p.headingDeg))
                    assertTrue(err < 15.0, "bearing=$bearing short road path snapped toward compass (${p.headingDeg}) at t=$t")
                }
            }
        }

        // Subcase B: onDeviceHeading in [1.2, 2.5) m/s glides smoothly instead of snapping in 1 frame
        run {
            val smoother = LocationSmoother()
            val mPerDegLat = 110_540.0
            smoother.onLocationFix(GpsFix(48.850, 2.300, 5f, 0f, 1.8f, 0L), deviceHeadingDeg = 0f, nowMs = 0L)
            smoother.onLocationFix(GpsFix(48.850 + 1.8 / mPerDegLat, 2.300, 5f, 0f, 1.8f, 1000L), deviceHeadingDeg = 0f, nowMs = 1000L)
            GeoTestSupport.replay60Hz(smoother, 1000L, 3000L, 16L)
            assertFalse(smoother.sample(3000L)!!.isAnimating)

            smoother.onDeviceHeading(90f, 3000L)
            val atStart = smoother.sample(3000L)!!
            assertTrue(atStart.isAnimating, "Compass change at 1.8 m/s must start smooth heading glide")
            assertTrue(abs(GeoTestSupport.shortestAngleDeltaDeg(0f, atStart.headingDeg)) < 5.0, "1-frame jump at 1.8 m/s: ${atStart.headingDeg}")

            val glideFrames = GeoTestSupport.replay60Hz(smoother, 3000L, 3500L, 16L)
            assertFalse(glideFrames.last().second.isAnimating)
            for (i in 1 until glideFrames.size) {
                val step = abs(GeoTestSupport.shortestAngleDeltaDeg(glideFrames[i - 1].second.headingDeg, glideFrames[i].second.headingDeg))
                assertTrue(step < 10.0, "Mid-speed compass step $step deg >= 10 deg")
            }

            // Sub-deadband update after convergence must stay idle
            smoother.onDeviceHeading(90.5f, 4000L)
            assertFalse(smoother.sample(4000L)!!.isAnimating, "Sub-deadband compass jitter at 1.8 m/s must not animate")
        }

        // Subcase C: onDeviceHeading < 1.2 m/s preserves driveHeadingStaticDeg when accelerating >= 2.5 m/s
        run {
            val smoother = LocationSmoother()
            val mPerDegLat = 110_540.0
            smoother.onLocationFix(GpsFix(48.850, 2.300, 5f, 0f, 0.8f, 0L), deviceHeadingDeg = 90f, nowMs = 0L)
            smoother.onLocationFix(GpsFix(48.850 + 0.8 / mPerDegLat, 2.300, 5f, 0f, 0.8f, 1000L), deviceHeadingDeg = 90f, nowMs = 1000L)
            smoother.onDeviceHeading(120f, 1100L)
            smoother.onLocationFix(GpsFix(48.850 + 3.8 / mPerDegLat, 2.300, 5f, 0f, 3.0f, 2000L), deviceHeadingDeg = 120f, nowMs = 2000L)
            val frames = GeoTestSupport.replay60Hz(smoother, 2000L, 3500L, 16L)
            assertEquals(0f, frames.last().second.headingDeg, 1.0f)
        }

        // Subcase D: Stationary mid-heading-glide onLocationFix re-anchoring & moving-to-stationary entry
        run {
            for ((newHeading, maxStepDeg) in listOf(120f to 15.0, 91f to 15.0, null to 15.0, 180f to 20.5)) {
                val smoother = LocationSmoother()
                smoother.onLocationFix(GpsFix(48.8584, 2.2945, 6f, 0f, 0f, 0L), deviceHeadingDeg = 0f, nowMs = 0L)
                smoother.onDeviceHeading(90f, 100L)
                val before = smoother.sample(150L)!!
                smoother.onLocationFix(GpsFix(48.8584, 2.2945, 6f, 0f, 0f, 150L), deviceHeadingDeg = newHeading, nowMs = 150L)
                val atFix = smoother.sample(150L)!!
                val jump = abs(GeoTestSupport.shortestAngleDeltaDeg(before.headingDeg, atFix.headingDeg))
                assertTrue(jump < 0.01, "newHeading=$newHeading mid-glide re-anchor jumped $jump deg")
                val tail = GeoTestSupport.replay60Hz(smoother, 150L, 500L, 16L)
                for (i in 1 until tail.size) {
                    val step = abs(GeoTestSupport.shortestAngleDeltaDeg(tail[i - 1].second.headingDeg, tail[i].second.headingDeg))
                    assertTrue(step < maxStepDeg, "newHeading=$newHeading step $step deg >= $maxStepDeg deg")
                }
            }

            // Moving heading glide interrupted by stationary stop fix has zero jump
            val stopSmoother = LocationSmoother()
            stopSmoother.onLocationFix(GpsFix(48.8500, 2.3000, 5f, 0f, 2.0f, 0L), deviceHeadingDeg = 0f, nowMs = 0L)
            stopSmoother.onLocationFix(GpsFix(48.85002, 2.3000, 5f, 90f, 2.0f, 1000L), deviceHeadingDeg = 90f, nowMs = 1000L)
            val beforeStop = stopSmoother.sample(1100L)!!
            stopSmoother.onLocationFix(GpsFix(48.85002, 2.3000, 5f, 0f, 0f, 1100L), deviceHeadingDeg = 180f, nowMs = 1100L)
            val atStop = stopSmoother.sample(1100L)!!
            val stopJump = abs(GeoTestSupport.shortestAngleDeltaDeg(beforeStop.headingDeg, atStop.headingDeg))
            assertTrue(stopJump < 1.0, "Moving-to-stationary entry jumped $stopJump deg")
        }
    }

    @Test
    fun angleMathAndRouteTangentRemainStrictlyBelow360f() {
        val tiny = AngleMath.lerpAngleDeg(0f, 359f, 1e-8f)
        assertTrue(tiny >= 0f && tiny < 360f, "lerpAngleDeg(0f, 359f, 1e-8f) returned $tiny")
        assertEquals(0f, tiny)

        val wrapEdge = AngleMath.lerpAngleDeg(359.99997f, 0f, 1e-7f)
        assertTrue(wrapEdge >= 0f && wrapEdge < 360f, "lerpAngleDeg near 360 returned $wrapEdge")

        for (v in listOf(-1e-9f, -0f, 359.999999f, 360f, 720f)) {
            val n = AngleMath.normalizeDeg(v)
            assertTrue(n >= 0f && n < 360f, "normalizeDeg($v) returned $n")
        }

        val plan = RoutePlan(
            listOf(LatLng(48.850, 2.300), LatLng(48.851, 2.300 - 1e-9)),
            emptyList(),
            110.0,
            10.0,
        )
        val idx = RouteGeometryIndex.forPlan(plan)!!
        val tangent = idx.sampleAt(50.0).tangentHeadingDeg
        assertTrue(tangent >= 0f && tangent < 360f, "RouteGeometryIndex tangent out of [0, 360): $tangent")
    }

    @Test
    fun routeGeometryIndexRejectsNaNAndNegativeSnapBounds() {
        val plan = RoutePlan(
            listOf(LatLng(48.85, 2.30), LatLng(48.86, 2.30)),
            emptyList(),
            1105.4,
            50.0,
        )
        val idx = RouteGeometryIndex.forPlan(plan)!!

        assertNull(idx.snapGlobal(49.85, 2.30, maxSnapDistM = Double.NaN))
        assertNull(idx.snapGlobal(48.855, 2.30, maxSnapDistM = Double.NaN))
        assertNull(idx.snapGlobal(48.855, 2.30, maxSnapDistM = Double.POSITIVE_INFINITY))
        assertNull(idx.snapGlobal(48.855, 2.30, maxSnapDistM = -1.0))

        assertNull(idx.snapLocal(48.855, 2.30, 50.0, maxBackM = Double.NaN))
        assertNull(idx.snapLocal(48.855, 2.30, 50.0, maxForwardM = Double.NaN))
        assertNull(idx.snapLocal(48.855, 2.30, 50.0, maxBackM = -1.0))
        assertNull(idx.snapLocal(48.855, 2.30, 50.0, maxForwardM = Double.POSITIVE_INFINITY))
        assertNull(idx.snapLocal(48.855, 2.30, 50.0, maxSnapDistM = Double.NaN))
        assertNull(idx.snapLocal(48.855, 2.30, Double.NaN))

        assertNull(idx.snapGlobal(95.0, 2.30))
        assertNull(idx.snapGlobal(48.85, 185.0))
        assertNull(idx.snapLocal(Double.NaN, 2.30, 50.0))
    }

    @Test
    fun coldStartEmaBlendsSmoothlyOnShortFirstDeltaAndAdaptsToHighRate() {
        val baseLat = 48.850
        val lon = 2.300
        val mPerDegLat = 110_540.0

        // Subcase A: 560 ms warmup delta before 30 m jump followed by 1 Hz 12 m segments (f3_t1_03 kinematics)
        val smootherA = LocationSmoother()
        val scheduleA = listOf(
            0L to 0.0,
            560L to 30.0,
            1560L to 42.0,
            2560L to 54.0,
            3560L to 66.0,
        )
        smootherA.onLocationFix(GpsFix(baseLat, lon, 5f, 0f, 12f, 0L), nowMs = 0L)
        val framesA = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until scheduleA.size) {
            val prevT = scheduleA[k - 1].first
            val (tMs, northM) = scheduleA[k]
            framesA.addAll(GeoTestSupport.replay60Hz(smootherA, prevT, tMs - 16L, 16L))
            smootherA.onLocationFix(
                GpsFix(baseLat + northM / mPerDegLat, lon, 5f, 0f, 12f, tMs),
                nowMs = tMs,
            )
        }
        framesA.addAll(GeoTestSupport.replay60Hz(smootherA, 3560L, 5000L, 16L))

        val movingSteps = (1 until framesA.size).map { i ->
            RouteTracker.metersBetween(
                framesA[i - 1].second.lat,
                framesA[i - 1].second.lon,
                framesA[i].second.lat,
                framesA[i].second.lon,
            )
        }.filter { it > 0.02 }.sorted()
        assertTrue(movingSteps.isNotEmpty())
        val medianStep = movingSteps[movingSteps.size / 2]
        val maxStep = movingSteps.last()
        assertTrue(maxStep < 0.60, "560 ms first-delta max step $maxStep m >= 0.60 m (expected blended EMA, not cold-start snap)")
        assertTrue(maxStep <= 3.0 * medianStep, "Max step $maxStep m exceeded 3.0 * median $medianStep m")

        // Subcase B: Steady 5 Hz stream (200 ms polls) still adapts cadence down promptly
        val smootherB = LocationSmoother()
        smootherB.onLocationFix(GpsFix(baseLat, lon, 5f, 0f, 15f, 0L), nowMs = 0L)
        for (i in 1..15) {
            val tMs = i * 200L
            GeoTestSupport.replay60Hz(smootherB, (i - 1) * 200L, tMs - 16L, 16L)
            smootherB.onLocationFix(
                GpsFix(baseLat + (i * 3.0) / mPerDegLat, lon, 5f, 0f, 15f, tMs),
                nowMs = tMs,
            )
        }
        val atEndOfStream = smootherB.sample(3000L)!!
        val lagAtEnd = RouteTracker.metersBetween(
            atEndOfStream.lat,
            atEndOfStream.lon,
            baseLat + 45.0 / mPerDegLat,
            lon,
        )
        assertTrue(lagAtEnd < 7.5, "5 Hz stream lag $lagAtEnd m >= 7.5 m (EMA failed to adapt down)")
        val settled = GeoTestSupport.replay60Hz(smootherB, 3000L, 4200L, 16L).last().second
        assertFalse(settled.isAnimating)
    }

    @Test
    fun ninetyDegreeOffRouteTurnReleasesImmediatelyWithoutRubberBandFreeze() {
        val baseLat = 48.850
        val baseLon = 2.300
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(baseLat))
        fun pt(eastM: Double, northM: Double) =
            LatLng(baseLat + northM / mPerDegLat, baseLon + eastM / mPerDegLon)

        val northRoute = listOf(pt(0.0, 0.0), pt(0.0, 30.0), pt(0.0, 60.0))
        val plan = RoutePlan(northRoute, emptyList(), GeoTestSupport.polylineTotalLengthM(northRoute), 10.0)
        val smoother = LocationSmoother()

        val fixes = listOf(
            GpsFix(pt(0.0, 0.0).lat, pt(0.0, 0.0).lng, 4f, 0f, 12f, 0L),
            GpsFix(pt(0.0, 15.0).lat, pt(0.0, 15.0).lng, 4f, 0f, 12f, 1000L),
            GpsFix(pt(0.0, 30.0).lat, pt(0.0, 30.0).lng, 4f, 0f, 12f, 2000L),
            GpsFix(pt(16.0, 30.0).lat, pt(16.0, 30.0).lng, 4f, 90f, 12f, 3000L),
            GpsFix(pt(32.0, 30.0).lat, pt(32.0, 30.0).lng, 4f, 90f, 12f, 4000L),
            GpsFix(pt(48.0, 30.0).lat, pt(48.0, 30.0).lng, 4f, 90f, 12f, 5000L),
            GpsFix(pt(64.0, 30.0).lat, pt(64.0, 30.0).lng, 4f, 90f, 12f, 6000L),
        )

        smoother.onLocationFix(fixes[0], routePlan = plan, nowMs = 0L)
        val frames = ArrayList<Pair<Long, SmoothedPose>>()
        for (k in 1 until fixes.size) {
            frames.addAll(GeoTestSupport.replay60Hz(smoother, fixes[k - 1].timestampMs, fixes[k].timestampMs - 16L, 16L))
            smoother.onLocationFix(fixes[k], routePlan = plan, nowMs = fixes[k].timestampMs)
        }
        frames.addAll(GeoTestSupport.replay60Hz(smoother, 6000L, 7500L, 16L))

        val firstOffRouteFrame = frames.first { it.first >= 3000L }.second
        assertFalse(firstOffRouteFrame.snappedToRoad, "90-deg off-route fix at 16 m must release snap immediately")
        val at4000 = frames.first { it.first >= 4000L }.second
        val eastProgressBy4s = RouteTracker.metersBetween(baseLat + 30.0 / mPerDegLat, baseLon, at4000.lat, at4000.lon)
        assertTrue(eastProgressBy4s >= 8.0, "Arrow held frozen on route during 90-deg turn: moved only $eastProgressBy4s m East by 4 s")

        val movingSteps = (1 until frames.size).map { i ->
            RouteTracker.metersBetween(
                frames[i - 1].second.lat,
                frames[i - 1].second.lon,
                frames[i].second.lat,
                frames[i].second.lon,
            )
        }.filter { it > 0.02 }.sorted()
        val medianStep = movingSteps[movingSteps.size / 2]
        val maxStep = movingSteps.last()
        assertTrue(maxStep <= 3.0 * medianStep, "90-deg off-route max step $maxStep m > 3.0 * median $medianStep m")
    }

    @Test
    fun largeStationaryToDrivingTurnMaintainsSmoothAngularStepAt60Hz() {
        val baseLat = 48.855
        val baseLon = 2.295
        val mPerDegLat = 110_540.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(baseLat))

        // Subcase A: 270 -> 20 deg (+110 deg clockwise) stationary-to-driving turn (f4_t2_02)
        run {
            val smoother = LocationSmoother()
            smoother.onLocationFix(
                GpsFix(baseLat, baseLon, 5f, null, 0f, 0L),
                deviceHeadingDeg = 270f,
                nowMs = 0L,
            )
            val preFrames = GeoTestSupport.replay60Hz(smoother, 0L, 544L, 16L)
            assertEquals(270f, preFrames.last().second.headingDeg, 0.5f)

            val rad20 = Math.toRadians(20.0)
            val p1Lat = baseLat + (10.0 * cos(rad20)) / mPerDegLat
            val p1Lon = baseLon + (10.0 * sin(rad20)) / mPerDegLon
            smoother.onLocationFix(
                GpsFix(p1Lat, p1Lon, 5f, 20f, 8f, 560L),
                deviceHeadingDeg = 270f,
                nowMs = 560L,
            )
            val turnFrames = GeoTestSupport.replay60Hz(smoother, 560L, 2200L, 16L)

            var maxStepDeg = 0.0
            for (i in turnFrames.indices) {
                val h = turnFrames[i].second.headingDeg
                assertTrue(h >= 269f || h <= 21f, "110-deg turn went the long way at t=${turnFrames[i].first}: $h")
                if (i > 0) {
                    val stepDeg = abs(GeoTestSupport.shortestAngleDeltaDeg(turnFrames[i - 1].second.headingDeg, h))
                    if (stepDeg > maxStepDeg) maxStepDeg = stepDeg
                }
            }
            assertTrue(maxStepDeg <= 8.0, "60 Hz heading step $maxStepDeg deg exceeded 8.0 deg")
            assertEquals(20f, turnFrames.last().second.headingDeg, 1.0f)
            assertFalse(turnFrames.last().second.isAnimating)
        }

        // Subcase B: 180 -> 0 deg stationary-to-driving turn onto an active RoutePlan
        run {
            val routePts = listOf(
                LatLng(baseLat, baseLon),
                LatLng(baseLat + 50.0 / mPerDegLat, baseLon),
            )
            val plan = RoutePlan(routePts, emptyList(), 50.0, 6.0)
            val smoother = LocationSmoother()
            smoother.onLocationFix(
                GpsFix(baseLat, baseLon, 5f, null, 0f, 0L),
                routePlan = plan,
                deviceHeadingDeg = 180f,
                nowMs = 0L,
            )
            GeoTestSupport.replay60Hz(smoother, 0L, 544L, 16L)
            smoother.onLocationFix(
                GpsFix(baseLat + 10.0 / mPerDegLat, baseLon, 5f, 0f, 9f, 560L),
                routePlan = plan,
                deviceHeadingDeg = 180f,
                nowMs = 560L,
            )
            val frames = GeoTestSupport.replay60Hz(smoother, 560L, 2600L, 16L)
            var maxStepDeg = 0.0
            for (i in 1 until frames.size) {
                val stepDeg = abs(GeoTestSupport.shortestAngleDeltaDeg(frames[i - 1].second.headingDeg, frames[i].second.headingDeg))
                if (stepDeg > maxStepDeg) maxStepDeg = stepDeg
            }
            assertTrue(maxStepDeg <= 8.0, "180-deg route-start heading step $maxStepDeg deg exceeded 8.0 deg")
            assertEquals(0f, frames.last().second.headingDeg, 1.0f)
            assertFalse(frames.last().second.isAnimating)
        }
    }
}
