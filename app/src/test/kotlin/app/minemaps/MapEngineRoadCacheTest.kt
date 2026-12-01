package app.minemaps

import android.app.ActivityManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.layout.RenderProfile
import app.minemaps.engine.search.PlaceIndex
import app.minemaps.map.MapEngine
import app.minemaps.map.MapRenderer
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MapEngineRoadCacheTest {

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

        fun sint(field: Int, v: Long) {
            tag(field, 0)
            varint((v shl 1) xor (v shr 63))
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

    private data class RoadSpec(
        val roadClass: String,
        val pointsPx: List<Pair<Int, Int>>,
        val oneway: Long? = null,
    )

    private data class PlaceSpec(
        val name: String,
        val px: Int,
        val py: Int,
        val rank: Int = 1,
    )

    private fun buildMvtTile(
        roads: List<RoadSpec> = emptyList(),
        places: List<PlaceSpec> = emptyList(),
    ): ByteArray {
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
                    if (idx == 0) {
                        geom.add(cmd(1, 1))
                    } else if (idx == 1) {
                        geom.add(cmd(2, r.pointsPx.size - 1))
                    }
                    geom.add(zig(px - curX))
                    geom.add(zig(py - curY))
                    curX = px
                    curY = py
                }
                val f = Pb()
                f.uint(1, id++)
                f.packed(2, tags)
                f.uint(3, 2L) // LINE
                f.packed(4, geom)
                layer.bytes(2, f.toBytes())
            }
            for (k in keys) layer.str(3, k)
            for (v in values) layer.bytes(4, v)
            layer.uint(5, 4096)
            tile.bytes(3, layer.toBytes())
        }

        if (places.isNotEmpty()) {
            val layer = Pb()
            layer.uint(15, 2)
            layer.str(1, "place")
            val keys = listOf("name", "class", "rank")
            val values = ArrayList<ByteArray>()
            var id = 1L
            for (p in places) {
                val nameIdx = values.size
                values.add(Pb().apply { str(1, p.name) }.toBytes())
                val clsIdx = values.size
                values.add(Pb().apply { str(1, "city") }.toBytes())
                val rankIdx = values.size
                values.add(Pb().apply { uint(4, p.rank.toLong()) }.toBytes())
                val f = Pb()
                f.uint(1, id++)
                f.packed(2, listOf(0, nameIdx, 1, clsIdx, 2, rankIdx))
                f.uint(3, 1L) // POINT
                f.packed(4, listOf(cmd(1, 1), zig(p.px), zig(p.py)))
                layer.bytes(2, f.toBytes())
            }
            for (k in keys) layer.str(3, k)
            for (v in values) layer.bytes(4, v)
            layer.uint(5, 4096)
            tile.bytes(3, layer.toBytes())
        }

        return tile.toBytes()
    }

    private class FakeTileNetwork(
        private val tiles: Map<TileKey, ByteArray>,
        private val maxZoom: Int = 14,
    ) {
        @Volatile
        var offline: Boolean = false

        @Volatile
        var pbfGate: CountDownLatch? = null

        val pbfRequests = ConcurrentHashMap<TileKey, AtomicInteger>()
        val totalAttempts = AtomicInteger(0)

        fun countFor(key: TileKey): Int = pbfRequests[key]?.get() ?: 0

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val m = Regex("""/(\d+)/(\d+)/(\d+)\.pbf$""").find(path)
                if (m != null) {
                    val key = TileKey(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
                    pbfRequests.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
                    totalAttempts.incrementAndGet()
                    pbfGate?.await(5, TimeUnit.SECONDS)
                    if (offline) throw IOException("offline")
                    val bytes = tiles[key] ?: ByteArray(0)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bytes.toResponseBody("application/x-protobuf".toMediaType()))
                        .build()
                } else {
                    if (offline) throw IOException("offline")
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"tiles":["https://test.invalid/{z}/{x}/{y}.pbf"],"minzoom":0,"maxzoom":$maxZoom}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15)
        }
        assertTrue(predicate(), "Condition timed out after ${timeoutMs}ms")
    }

    @Test
    fun roadCacheReceivesDecodedTilesWhenPlaceIndexIsNull() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val key = TileKey(14, 8192, 8192)
        val tileBytes = buildMvtTile(
            roads = listOf(
                RoadSpec("primary", listOf(1024 to 2048, 2048 to 2048, 3072 to 2048), oneway = -1L),
                RoadSpec("footway", listOf(1024 to 2060, 3072 to 2060), oneway = null),
            ),
        )
        val net = FakeTileNetwork(mapOf(key to tileBytes))
        val engine = MapEngine(context, net.client, placeIndex = null)
        engine.clearCache()
        try {
            assertFalse(engine.roadCache.hasTile(key))
            runBlocking { engine.repository.get(key) }
            assertTrue(engine.roadCache.hasTile(key))

            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0
            val roads = engine.roadCache.queryNear(midWx, midWy, 50.0)
            assertEquals(1, roads.size, "only drivable primary road should be indexed, got $roads")
            val road = roads.single()
            assertEquals("primary", road.roadClass)
            assertTrue(road.isOneway)
            assertEquals(3, road.vertexCount)
            // oneway == -1 reverses vertex order so travel direction runs east -> west (decreasing wx)
            assertTrue(road.pointsWxWy[0] > road.pointsWxWy[4], "oneway=-1 must reverse vertex order")
        } finally {
            engine.clearCache()
        }
    }

    @Test
    fun roadCacheAndPlaceIndexBothPopulatedWhenPlaceIndexProvided() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val key = TileKey(14, 8192, 8192)
        val tileBytes = buildMvtTile(
            roads = listOf(RoadSpec("secondary", listOf(1024 to 2048, 3072 to 2048))),
            places = listOf(PlaceSpec("RoadTown", 2048, 2048, rank = 1)),
        )
        val net = FakeTileNetwork(mapOf(key to tileBytes))
        val placeIndex = PlaceIndex()
        val engine = MapEngine(context, net.client, placeIndex = placeIndex)
        engine.clearCache()
        try {
            runBlocking { engine.repository.get(key) }
            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0

            assertTrue(engine.roadCache.hasTile(key))
            val roads = engine.roadCache.queryNear(midWx, midWy, 50.0)
            assertEquals(listOf("secondary"), roads.map { it.roadClass })
            assertTrue(placeIndex.query("RoadTown", midWx, midWy).isNotEmpty())
        } finally {
            engine.clearCache()
        }
    }

    @Test
    fun roadCacheSurvivesMapRendererTrimMemoryAndRepoClearMemory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val key = TileKey(14, 8192, 8192)
        val tileBytes = buildMvtTile(
            roads = listOf(RoadSpec("primary", listOf(1024 to 2048, 3072 to 2048))),
        )
        val net = FakeTileNetwork(mapOf(key to tileBytes))
        val engine = MapEngine(context, net.client, placeIndex = null)
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, 1f, 1f) {}
        try {
            runBlocking { engine.repository.get(key) }
            assertNotNull(engine.repository.peek(key))
            assertTrue(engine.roadCache.hasTile(key))

            renderer.trimMemory()

            assertNull(engine.repository.peek(key), "trimMemory must clear TileRepository memory")
            assertTrue(engine.roadCache.hasTile(key), "roadCache must survive MapRenderer.trimMemory()")
            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0
            assertEquals(listOf("primary"), engine.roadCache.queryNear(midWx, midWy, 50.0).map { it.roadClass })
        } finally {
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun ensureRoadTileFetchesMissingZ14TileAsynchronouslyWithoutBlockingAndDeduplicates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val warmupKey = TileKey(14, 8190, 8190)
        val targetKey = TileKey(14, 8192, 8192)
        val tileBytes = buildMvtTile(
            roads = listOf(RoadSpec("primary", listOf(1024 to 2048, 3072 to 2048))),
        )
        val net = FakeTileNetwork(mapOf(targetKey to tileBytes))
        val engine = MapEngine(context, net.client, placeIndex = null)
        engine.clearCache()
        try {
            // Resolve TileJSON first so pbfGate only blocks the target .pbf fetch
            runBlocking { engine.repository.get(warmupKey) }

            val gate = CountDownLatch(1)
            net.pbfGate = gate
            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0

            val t0 = System.nanoTime()
            engine.ensureRoadTile(midWx, midWy)
            engine.ensureRoadTile(midWx, midWy)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertTrue(elapsedMs < 150L, "ensureRoadTile must return without blocking, took ${elapsedMs}ms")
            assertFalse(engine.roadCache.hasTile(targetKey))
            awaitCondition { net.countFor(targetKey) == 1 }
            Thread.sleep(50)
            assertEquals(1, net.countFor(targetKey), "in-flight request must be deduplicated")

            gate.countDown()
            awaitCondition { engine.roadCache.hasTile(targetKey) }
            assertEquals(listOf("primary"), engine.roadCache.queryNear(midWx, midWy, 50.0).map { it.roadClass })

            // Subsequent call when already cached issues zero network requests
            engine.ensureRoadTile(midWx, midWy)
            Thread.sleep(40)
            assertEquals(1, net.countFor(targetKey))
        } finally {
            net.pbfGate?.countDown()
            engine.clearCache()
        }
    }

    @Test
    fun warmsFromDecodedTilesWithoutNetworkWhenRoadCacheCleared() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val key = TileKey(14, 8192, 8192)
        val tileBytes = buildMvtTile(
            roads = listOf(RoadSpec("primary", listOf(1024 to 2048, 3072 to 2048))),
        )
        val net = FakeTileNetwork(mapOf(key to tileBytes))
        val engine = MapEngine(context, net.client, placeIndex = null)
        engine.clearCache()
        try {
            runBlocking { engine.repository.get(key) }
            assertNotNull(engine.repository.peek(key))

            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0
            val requestsBefore = net.countFor(key)

            engine.roadCache.clear()
            assertFalse(engine.roadCache.hasTile(key))
            engine.ensureRoadTile(midWx, midWy)
            awaitCondition { engine.roadCache.hasTile(key) }
            assertEquals(requestsBefore, net.countFor(key))

            engine.roadCache.clear()
            runBlocking { engine.warmRoadsAt(midWx, midWy) }
            assertTrue(engine.roadCache.hasTile(key))
            assertEquals(requestsBefore, net.countFor(key))
        } finally {
            engine.clearCache()
        }
    }

    @Test
    fun roadWarmingDoesNotThrowOfflineAppliesCooldownAndClampsToSourceMaxZoom() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val z14Key = TileKey(14, 8192, 8192)
        val z12Key = TileKey(12, 2048, 2048)
        val z12Bytes = buildMvtTile(
            roads = listOf(RoadSpec("trunk", listOf(1024 to 2048, 3072 to 2048))),
        )

        // Part 1: Offline cooldown + invalid coordinates
        val netOffline = FakeTileNetwork(mapOf(z14Key to buildMvtTile(roads = listOf(RoadSpec("primary", listOf(1024 to 2048, 3072 to 2048))))))
        val engineOffline = MapEngine(context, netOffline.client, placeIndex = null)
        engineOffline.clearCache()
        var clockMs = 10_000L
        engineOffline.roadWarmClockMs = { clockMs }
        try {
            // Resolve TileJSON while online, then go offline before warming z14Key
            runBlocking { engineOffline.repository.get(TileKey(14, 8190, 8190)) }
            netOffline.offline = true
            val attemptsBefore = netOffline.totalAttempts.get()

            val midWx = (8192 + 0.5) / 16384.0
            val midWy = (8192 + 0.5) / 16384.0

            engineOffline.ensureRoadTile(Double.NaN, 0.5)
            engineOffline.ensureRoadTile(0.5, Double.POSITIVE_INFINITY)
            runBlocking {
                engineOffline.warmRoadsAt(Double.NaN, 0.5)
                engineOffline.warmRoadsAt(0.5, Double.NEGATIVE_INFINITY)
            }
            assertEquals(attemptsBefore, netOffline.totalAttempts.get())

            engineOffline.ensureRoadTile(midWx, midWy)
            awaitCondition { netOffline.countFor(z14Key) == 1 }
            // Wait for catch/finally to record retry cooldown and clear warmingRoadTiles
            Thread.sleep(100)
            assertFalse(engineOffline.roadCache.hasTile(z14Key))

            // Within 15_000 ms cooldown window: ensureRoadTile suppresses retry
            clockMs += 5_000L
            engineOffline.ensureRoadTile(midWx, midWy)
            Thread.sleep(80)
            assertEquals(1, netOffline.countFor(z14Key), "retry must be suppressed during 15s cooldown")

            // warmRoadsAt also stays safe offline without throwing
            runBlocking { engineOffline.warmRoadsAt(midWx, midWy) }
            assertFalse(engineOffline.roadCache.hasTile(z14Key))

            // After cooldown expires and connectivity returns, ensureRoadTile recovers
            clockMs += 11_000L
            netOffline.offline = false
            engineOffline.ensureRoadTile(midWx, midWy)
            awaitCondition { engineOffline.roadCache.hasTile(z14Key) }
        } finally {
            engineOffline.clearCache()
        }

        // Part 2: Clamping to source.maxZoom (12)
        val net12 = FakeTileNetwork(mapOf(z12Key to z12Bytes), maxZoom = 12)
        val engine12 = MapEngine(context, net12.client, placeIndex = null)
        engine12.clearCache()
        try {
            val wx = (2048 + 0.5) / (1 shl 12).toDouble()
            val wy = (2048 + 0.5) / (1 shl 12).toDouble()
            val unsupported = TileKey(14, (wx * (1 shl 14)).toInt(), (wy * (1 shl 14)).toInt())
            // The source reports z14 until the first request resolves TileJSON.
            runBlocking { engine12.warmRoadsAt(wx, wy) }
            assertEquals(12, engine12.source.maxZoom)
            assertFalse(engine12.roadCache.hasTile(unsupported), "an unsupported empty tile would hide lower-zoom roads")

            runBlocking { engine12.warmRoadsAt(wx, wy) }
            assertTrue(engine12.roadCache.hasTile(z12Key))
            assertEquals(0, net12.countFor(unsupported), "must not fetch beyond the source's max zoom")
            assertEquals(listOf("trunk"), engine12.roadCache.queryNear(wx, wy, 50.0).map { it.roadClass })
        } finally {
            engine12.clearCache()
        }
    }
}
