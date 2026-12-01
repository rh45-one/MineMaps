package app.minemaps.engine.geo

import app.minemaps.engine.TestSupport
import app.minemaps.engine.data.TileRepository
import app.minemaps.engine.data.TileSource
import app.minemaps.engine.mvt.Feature
import app.minemaps.engine.mvt.GeomType
import app.minemaps.engine.mvt.VectorTile
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoadNetworkCacheTest {
    @Test
    fun extractsDrivableRoadsFromFixtureAndPreservesBufferCoords() {
        val cache = RoadNetworkCache()
        val key = GeoTestSupport.FIXTURE_KEY
        val tile = GeoTestSupport.decodeFixture()

        cache.onTileDecoded(key, tile)
        assertTrue(cache.hasTile(key))

        // Quai Jacques Chirac (primary)
        val (quaiWx, quaiWy) = GeoTestSupport.worldXY(48.855136, 2.289453)
        val quaiRoads = cache.queryNear(quaiWx, quaiWy, 40.0)
        assertTrue(quaiRoads.isNotEmpty(), "Expected roads near Quai Jacques Chirac")
        assertTrue(quaiRoads.any { it.roadClass == "primary" }, "Expected primary road class near Quai Jacques Chirac")

        // Avenue de Saxe (minor, oneway=1)
        val (saxeWx, saxeWy) = GeoTestSupport.worldXY(48.850375, 2.306818)
        val saxeRoads = cache.queryNear(saxeWx, saxeWy, 40.0)
        assertTrue(saxeRoads.any { it.roadClass == "minor" && it.isOneway }, "Expected oneway minor road on Avenue de Saxe")

        // Quai Jacques Chirac buffered endpoint v[21] at tileX = -64 (outside [0, extent])
        val endLat = 48.851645
        val endLon = 2.284813
        val (endWx, endWy) = GeoTestSupport.worldXY(endLat, endLon)
        val edgeRoads = cache.queryNear(endWx, endWy, 30.0)
        assertTrue(edgeRoads.isNotEmpty(), "Expected buffered polyline extending past x=0 tile edge")
        val minDistM = edgeRoads.minOf { poly ->
            GeoTestSupport.pointToPolylineDistM(endLat, endLon, GeoTestSupport.roadPolylineToLatLngs(poly))
        }
        assertTrue(minDistM < 5.0, "Expected buffered endpoint preserved within < 5 m, got $minDistM m")
    }

    @Test
    fun filtersNonDrivableClassesPolygonsAndKeepsRoadTunnels() {
        val cache = RoadNetworkCache()
        val key = TileKey(14, 1000, 1000)

        val drivableClasses = listOf("motorway", "trunk", "primary", "secondary", "tertiary", "minor", "service", "busway")
        val features = ArrayList<Feature>()
        for ((idx, cls) in drivableClasses.withIndex()) {
            val y = 500 + idx * 10
            features.add(TestSupport.line(intArrayOf(500, y, 1500, y), mapOf("class" to cls)))
        }
        features.add(TestSupport.line(intArrayOf(500, 700, 1500, 700), mapOf("class" to "primary", "brunnel" to "tunnel")))
        // Non-drivable features at the same coordinates
        features.add(TestSupport.polygon(TestSupport.rect(500, 500, 1500, 700), tags = mapOf("class" to "pedestrian")))
        for (nonDrivable in listOf("rail", "ferry", "pier", "transit", "path", "track", "bridleway")) {
            features.add(TestSupport.line(intArrayOf(500, 550, 1500, 550), mapOf("class" to nonDrivable)))
        }

        val synthTile = TestSupport.tile("transportation", *features.toTypedArray())
        cache.onTileDecoded(key, synthTile)

        val n = 1 shl key.z
        val qWx = (key.x + 1000.0 / 4096.0) / n
        val qWy = (key.y + 600.0 / 4096.0) / n
        val found = cache.queryNear(qWx, qWy, 500.0)
        val classes = found.map { it.roadClass }.toSet()

        for (cls in drivableClasses) {
            assertTrue(cls in classes, "Missing drivable class $cls")
        }
        assertTrue(found.any { it.roadClass == "primary" && it.isTunnel }, "Expected road tunnel to be retained")
        for (excluded in listOf("pedestrian", "rail", "ferry", "pier", "transit", "path", "track", "bridleway")) {
            assertFalse(excluded in classes, "Non-drivable class $excluded must be excluded")
        }

        // Real fixture checks: ferry, pier, subway transit tunnel excluded; primary road tunnel included
        val fixtureCache = RoadNetworkCache()
        fixtureCache.onTileDecoded(GeoTestSupport.FIXTURE_KEY, GeoTestSupport.decodeFixture())
        val (ferryWx, ferryWy) = GeoTestSupport.worldXY(48.863783, 2.307472)
        val (pierWx, pierWy) = GeoTestSupport.worldXY(48.860046, 2.293257)
        val (subwayWx, subwayWy) = GeoTestSupport.worldXY(48.855609, 2.307472)
        for ((wx, wy) in listOf(ferryWx to ferryWy, pierWx to pierWy, subwayWx to subwayWy)) {
            val res = fixtureCache.queryNear(wx, wy, 50.0)
            assertTrue(res.none { it.roadClass in setOf("ferry", "pier", "transit", "rail", "path") })
        }
        val (tunnelWx, tunnelWy) = GeoTestSupport.worldXY(48.859368, 2.293562)
        val tunnelRes = fixtureCache.queryNear(tunnelWx, tunnelWy, 25.0)
        assertTrue(tunnelRes.any { it.roadClass == "primary" && it.isTunnel }, "Expected fixture primary road tunnel")
    }

    @Test
    fun reversesOnewayMinusOnePolylinesDuringExtraction() {
        val cache = RoadNetworkCache()
        val key = TileKey(14, 500, 500)
        val tile = TestSupport.tile(
            "transportation",
            TestSupport.line(intArrayOf(100, 100, 200, 100), mapOf("class" to "minor", "oneway" to -1L)),
        )
        cache.onTileDecoded(key, tile)
        val n = 1 shl 14
        val res = cache.queryNear((500 + 150.0 / 4096.0) / n, (500 + 100.0 / 4096.0) / n, 100.0)
        assertEquals(1, res.size)
        val poly = res[0]
        assertTrue(poly.isOneway)
        // Reversed: vertex 0 has larger wx than vertex 1
        assertTrue(poly.pointsWxWy[0] > poly.pointsWxWy[2], "oneway=-1 should reverse vertex order")
    }

    @Test
    fun ignoresTilesAboveZoom14AndHandlesEmptyTiles() {
        val cache = RoadNetworkCache()
        val tile = GeoTestSupport.decodeFixture()
        val z15 = TileKey(15, 16592, 11272)
        val z16 = TileKey(16, 33184, 22544)
        val badX = TileKey(14, -1, 5636)

        cache.onTileDecoded(z15, tile)
        cache.onTileDecoded(z16, tile)
        cache.onTileDecoded(badX, tile)

        assertFalse(cache.hasTile(z15))
        assertFalse(cache.hasTile(z16))
        assertFalse(cache.hasTile(badX))

        val emptyKey = TileKey(14, 1, 1)
        cache.onTileDecoded(emptyKey, VectorTile.EMPTY)
        assertTrue(cache.hasTile(emptyKey))
        assertTrue(cache.queryNear(emptyKey.centerWorldX(), emptyKey.centerWorldY(), 50.0).isEmpty())
    }

    @Test
    fun lruEvictionRespectsMaxTilesAndAccessOrder() {
        val cache = RoadNetworkCache(maxTiles = 3)
        val t0 = TileKey(14, 10, 8192)
        val t1 = TileKey(14, 11, 8192)
        val t2 = TileKey(14, 12, 8192)
        val t3 = TileKey(14, 13, 8192)

        val roadTile = TestSupport.tile(
            "transportation",
            TestSupport.line(intArrayOf(1000, 2000, 3000, 2000), mapOf("class" to "minor")),
        )
        cache.onTileDecoded(t0, roadTile)
        cache.onTileDecoded(t1, roadTile)
        cache.onTileDecoded(t2, roadTile)

        // Touch t0 via queryNear so t1 becomes the least recently used tile
        val touched = cache.queryNear(t0.centerWorldX(), t0.centerWorldY(), 500.0)
        assertEquals(1, touched.size)

        cache.onTileDecoded(t3, roadTile)

        assertTrue(cache.hasTile(t0), "Recently queried t0 should remain")
        assertFalse(cache.hasTile(t1), "Least recently used t1 should be evicted")
        assertTrue(cache.hasTile(t2))
        assertTrue(cache.hasTile(t3))

        cache.clear()
        assertFalse(cache.hasTile(t0))
        assertFalse(cache.hasTile(t2))
        assertFalse(cache.hasTile(t3))
        assertTrue(cache.queryNear(t0.centerWorldX(), t0.centerWorldY(), 500.0).isEmpty())
    }

    @Test
    fun survivesTileRepositoryMemoryClear() = runBlocking {
        val fixtureBytes = TestSupport.fixtureBytes()
        val source = object : TileSource {
            override val maxZoom = 14
            override suspend fun fetch(key: TileKey): ByteArray = fixtureBytes
            override fun cachedKeys(z: Int): List<TileKey> = emptyList()
        }
        val cache = RoadNetworkCache()
        val repo = TileRepository(source = source, memoryBudgetBytes = 512 * 1024).apply {
            onDecoded = { key, tile -> cache.onTileDecoded(key, tile) }
        }

        val key = GeoTestSupport.FIXTURE_KEY
        repo.get(key)
        assertTrue(cache.hasTile(key))

        repo.clearMemory()
        assertEquals(0L, repo.memoryBytes())
        assertNull(repo.peek(key))

        assertTrue(cache.hasTile(key))
        val (wx, wy) = GeoTestSupport.worldXY(48.855136, 2.289453)
        assertTrue(cache.queryNear(wx, wy, 30.0).isNotEmpty())
    }

    @Test
    fun handlesAntimeridianWrapAndInvalidQueriesSafely() {
        val cache = RoadNetworkCache()
        val westEdge = TileKey(14, 16383, 8192)
        val eastEdge = TileKey(14, 0, 8192)

        cache.onTileDecoded(
            westEdge,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(4000, 2000, 4090, 2000), mapOf("class" to "primary"))),
        )
        cache.onTileDecoded(
            eastEdge,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(10, 2000, 100, 2000), mapOf("class" to "secondary"))),
        )

        val lineWy = (8192 + 2000.0 / 4096.0) / (1 shl 14)
        val nearEastFromWest = cache.queryNear(0.999998, lineWy, 100.0)
        assertTrue(nearEastFromWest.any { it.roadClass == "secondary" }, "Expected wrap to eastEdge (x=0)")

        val nearWestFromEast = cache.queryNear(0.000002, lineWy, 100.0)
        assertTrue(nearWestFromEast.any { it.roadClass == "primary" }, "Expected wrap to westEdge (x=16383)")

        // Invalid queries return empty without throwing
        assertTrue(cache.queryNear(Double.NaN, 0.5, 50.0).isEmpty())
        assertTrue(cache.queryNear(0.5, Double.POSITIVE_INFINITY, 50.0).isEmpty())
        assertTrue(cache.queryNear(0.5, 0.5, 0.0).isEmpty())
        assertTrue(cache.queryNear(0.5, 0.5, -10.0).isEmpty())
        assertTrue(cache.queryNear(0.5, 0.5, Double.NaN).isEmpty())
    }

    @Test
    fun concurrentReadsWritesAndClearAreThreadSafe() {
        val cache = RoadNetworkCache(maxTiles = 48)
        val fixtureTile = GeoTestSupport.decodeFixture()
        val roadTile = TestSupport.tile(
            "transportation",
            TestSupport.line(intArrayOf(100, 100, 3000, 3000), mapOf("class" to "minor")),
        )
        val startLatch = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        val threads = ArrayList<Thread>()

        repeat(4) { w ->
            threads.add(Thread {
                try {
                    startLatch.await()
                    for (i in 0 until 400) {
                        val key = if (i % 10 == 0) GeoTestSupport.FIXTURE_KEY else TileKey(14, 8200 + ((w * 37 + i) % 120), 5636)
                        cache.onTileDecoded(key, if (key == GeoTestSupport.FIXTURE_KEY) fixtureTile else roadTile)
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                }
            })
        }

        val (wx, wy) = GeoTestSupport.worldXY(48.855136, 2.289453)
        repeat(4) { r ->
            threads.add(Thread {
                try {
                    startLatch.await()
                    for (i in 0 until 500) {
                        cache.hasTile(TileKey(14, 8200 + ((r * 19 + i) % 120), 5636))
                        val list = cache.queryNear(wx, wy, 100.0)
                        for (poly in list) {
                            assertTrue(poly.pointsWxWy.size >= 4 && poly.pointsWxWy.size % 2 == 0)
                            for (v in poly.pointsWxWy) assertTrue(v.isFinite())
                        }
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                }
            })
        }

        threads.add(Thread {
            try {
                startLatch.await()
                repeat(40) {
                    cache.clear()
                    Thread.yield()
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            }
        })

        threads.forEach { it.start() }
        startLatch.countDown()
        for (t in threads) {
            t.join(TimeUnit.SECONDS.toMillis(20))
            assertFalse(t.isAlive, "Worker thread timed out")
        }
        assertNull(error.get(), "Unexpected concurrency exception: ${error.get()}")
    }

    @Test
    fun zoomFallbackStopsAtFinestCoveredZoomAndRespectsByteBudget() {
        val cache = RoadNetworkCache(maxTiles = 16, maxZoom = 14, maxBytes = 1024L)
        val z12Key = TileKey(12, 2074, 1409)
        val z14Key = TileKey(14, 8296, 5636)

        cache.onTileDecoded(
            z12Key,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(100, 100, 3900, 3900), mapOf("class" to "motorway"))),
        )
        val (wx, wy) = GeoTestSupport.worldXY(z14Key.centerLat(), Mercator.xToLon(z14Key.centerWorldX()))
        // z14 not loaded yet -> falls back to z12 motorway
        val fromZ12 = cache.queryNear(wx, wy, 5000.0)
        assertTrue(fromZ12.any { it.roadClass == "motorway" })

        // Load z14 covering the same spot -> stops at z14 without duplicating z12 motorway
        cache.onTileDecoded(
            z14Key,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(1000, 2000, 3000, 2000), mapOf("class" to "primary"))),
        )
        val fromZ14 = cache.queryNear(wx, wy, 5000.0)
        assertTrue(fromZ14.any { it.roadClass == "primary" })
        assertFalse(fromZ14.any { it.roadClass == "motorway" })

        // Byte budget eviction: load several multi-polyline tiles -> eldest gets evicted even under maxTiles=16
        val bigFeatures = (0 until 10).map { i ->
            TestSupport.line(intArrayOf(100, 200 + i * 20, 3000, 200 + i * 20), mapOf("class" to "minor"))
        }.toTypedArray()
        val heavyTile = TestSupport.tile("transportation", *bigFeatures)
        val k1 = TileKey(14, 10, 10)
        val k2 = TileKey(14, 11, 10)
        cache.onTileDecoded(k1, heavyTile)
        cache.onTileDecoded(k2, heavyTile)
        assertFalse(cache.hasTile(z12Key), "Eldest tile should be evicted by maxBytes budget")
        assertTrue(cache.hasTile(k2))
    }

    @Test
    fun coarseRadiusQueryIgnoresUnrelatedHighZoomTilesAndFallsBackToLowerZoom() {
        val cache = RoadNetworkCache()
        val parisZ12 = TileKey(12, 2074, 1409)
        val tokyoZ14 = TileKey(14, 14551, 6451)

        cache.onTileDecoded(
            parisZ12,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(100, 100, 3900, 3900), mapOf("class" to "motorway"))),
        )
        cache.onTileDecoded(
            tokyoZ14,
            TestSupport.tile("transportation", TestSupport.line(intArrayOf(100, 100, 3900, 3900), mapOf("class" to "primary"))),
        )

        val res = cache.queryNear(parisZ12.centerWorldX(), parisZ12.centerWorldY(), 20_000.0)
        assertTrue(res.any { it.roadClass == "motorway" }, "Expected fallback to Paris z=12 motorway despite unrelated z=14 tile")
        assertTrue(res.none { it.roadClass == "primary" }, "Unrelated Tokyo z=14 tile must not match Paris query")

        // An overlapping empty z=14 tile at Paris should still stop zoom fallback at z=14
        val parisZ14Empty = TileKey(14, 8296, 5636)
        cache.onTileDecoded(parisZ14Empty, VectorTile.EMPTY)
        val resAfterEmpty = cache.queryNear(parisZ12.centerWorldX(), parisZ12.centerWorldY(), 20_000.0)
        assertTrue(resAfterEmpty.isEmpty(), "Overlapping empty z=14 tile should preserve zoom-shadowing at z=14")
    }
}

