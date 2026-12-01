package app.minemaps.engine.geo

import app.minemaps.engine.TestSupport
import app.minemaps.engine.routing.RouteGeometryIndex
import app.minemaps.engine.routing.RoutePlan
import app.minemaps.engine.routing.RouteTracker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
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
}

