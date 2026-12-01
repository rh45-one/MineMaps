package app.minemaps.engine.geo

import app.minemaps.engine.mvt.GeomType
import app.minemaps.engine.mvt.VectorTile
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight centerline polyline extracted from an OpenMapTiles `transportation` `GeomType.LINE` feature
 * in Web Mercator world coordinates `[0, 1)` (unclipped across tile buffers so cross-tile tangents stay exact).
 *
 * When [isOneway] is `true`, vertex order `0 -> vertexCount - 1` is always normalized to the permitted travel
 * direction (`oneway == -1` features are reversed during extraction).
 */
class RoadPolyline private constructor(
    val pointsWxWy: DoubleArray,
    val roadClass: String,
    val isOneway: Boolean,
    val isTunnel: Boolean,
    val minWx: Double,
    val minWy: Double,
    val maxWx: Double,
    val maxWy: Double,
    val cumDistWorld: DoubleArray,
) {
    constructor(
        pointsWxWy: DoubleArray,
        roadClass: String,
        isOneway: Boolean = false,
        isTunnel: Boolean = false,
    ) : this(
        pointsWxWy = pointsWxWy,
        roadClass = roadClass,
        isOneway = isOneway,
        isTunnel = isTunnel,
        minWx = computeMinX(pointsWxWy),
        minWy = computeMinY(pointsWxWy),
        maxWx = computeMaxX(pointsWxWy),
        maxWy = computeMaxY(pointsWxWy),
        cumDistWorld = computeCumDist(pointsWxWy),
    )

    val vertexCount: Int get() = pointsWxWy.size / 2

    val totalLengthWorld: Double
        get() = if (cumDistWorld.isEmpty()) 0.0 else cumDistWorld[cumDistWorld.lastIndex]

    internal fun shiftedX(shiftWx: Double): RoadPolyline {
        if (shiftWx == 0.0) return this
        val shifted = pointsWxWy.copyOf()
        var i = 0
        while (i + 1 < shifted.size) {
            shifted[i] += shiftWx
            i += 2
        }
        return RoadPolyline(
            pointsWxWy = shifted,
            roadClass = roadClass,
            isOneway = isOneway,
            isTunnel = isTunnel,
            minWx = minWx + shiftWx,
            minWy = minWy,
            maxWx = maxWx + shiftWx,
            maxWy = maxWy,
            cumDistWorld = cumDistWorld,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RoadPolyline) return false
        return isOneway == other.isOneway &&
            isTunnel == other.isTunnel &&
            roadClass == other.roadClass &&
            pointsWxWy.contentEquals(other.pointsWxWy)
    }

    override fun hashCode(): Int {
        var result = pointsWxWy.contentHashCode()
        result = 31 * result + roadClass.hashCode()
        result = 31 * result + isOneway.hashCode()
        result = 31 * result + isTunnel.hashCode()
        return result
    }

    override fun toString(): String =
        "RoadPolyline(roadClass=$roadClass, vertices=$vertexCount, isOneway=$isOneway, isTunnel=$isTunnel)"

    private companion object {
        fun computeMinX(pts: DoubleArray): Double {
            if (pts.size < 2) return 0.0
            var m = Double.POSITIVE_INFINITY
            var i = 0
            while (i + 1 < pts.size) {
                m = min(m, pts[i])
                i += 2
            }
            return m
        }

        fun computeMaxX(pts: DoubleArray): Double {
            if (pts.size < 2) return 0.0
            var m = Double.NEGATIVE_INFINITY
            var i = 0
            while (i + 1 < pts.size) {
                m = max(m, pts[i])
                i += 2
            }
            return m
        }

        fun computeMinY(pts: DoubleArray): Double {
            if (pts.size < 2) return 0.0
            var m = Double.POSITIVE_INFINITY
            var i = 1
            while (i < pts.size) {
                m = min(m, pts[i])
                i += 2
            }
            return m
        }

        fun computeMaxY(pts: DoubleArray): Double {
            if (pts.size < 2) return 0.0
            var m = Double.NEGATIVE_INFINITY
            var i = 1
            while (i < pts.size) {
                m = max(m, pts[i])
                i += 2
            }
            return m
        }

        fun computeCumDist(pts: DoubleArray): DoubleArray {
            val n = pts.size / 2
            if (n == 0) return DoubleArray(0)
            val cum = DoubleArray(n)
            cum[0] = 0.0
            for (i in 1 until n) {
                val dx = pts[i * 2] - pts[(i - 1) * 2]
                val dy = pts[i * 2 + 1] - pts[(i - 1) * 2 + 1]
                cum[i] = cum[i - 1] + hypot(dx, dy)
            }
            return cum
        }
    }
}

/**
 * Pure-JVM, thread-safe, bounded LRU cache of drivable road centerlines extracted from decoded
 * OpenMapTiles `VectorTile`s (`transportation` layer, `z <= maxZoom`).
 *
 * Isolated from `TileRepository` memory evictions so free-driving road-following continues working
 * across low-memory tile trims with synchronous, sub-millisecond [queryNear] lookups.
 */
class RoadNetworkCache(
    private val maxTiles: Int = DEFAULT_MAX_TILES,
    private val maxZoom: Int = DEFAULT_MAX_ZOOM,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    init {
        require(maxTiles > 0) { "maxTiles must be positive: $maxTiles" }
        require(maxZoom in 0..20) { "maxZoom out of range: $maxZoom" }
        require(maxBytes >= 0L) { "maxBytes must be non-negative: $maxBytes" }
    }

    private class TileEntry(
        val polylines: Array<RoadPolyline>,
        val estimatedBytes: Long,
    )

    private val lock = Any()
    private val tiles = LinkedHashMap<TileKey, TileEntry>(maxTiles.coerceAtLeast(16), 0.75f, true)
    private val zoomCounts = IntArray(maxZoom + 1)
    private var totalPolylines = 0
    private var totalBytes = 0L

    fun onTileDecoded(key: TileKey, tile: VectorTile) {
        if (key.z !in 0..maxZoom) return
        val n = 1 shl key.z
        if (key.x !in 0 until n || key.y !in 0 until n) return

        val entry = extractEntry(key, n, tile)
        synchronized(lock) {
            val prev = tiles.put(key, entry)
            if (prev == null) {
                zoomCounts[key.z]++
            } else {
                totalPolylines -= prev.polylines.size
                totalBytes -= prev.estimatedBytes
            }
            totalPolylines += entry.polylines.size
            totalBytes += entry.estimatedBytes

            val it = tiles.entries.iterator()
            while ((tiles.size > maxTiles || totalBytes > maxBytes) && tiles.size > 1 && it.hasNext()) {
                val eldest = it.next()
                zoomCounts[eldest.key.z]--
                totalPolylines -= eldest.value.polylines.size
                totalBytes -= eldest.value.estimatedBytes
                it.remove()
            }
        }
    }

    fun hasTile(key: TileKey): Boolean = synchronized(lock) { tiles.containsKey(key) }

    fun clear() = synchronized(lock) {
        tiles.clear()
        zoomCounts.fill(0)
        totalPolylines = 0
        totalBytes = 0L
    }

    fun queryNear(wx: Double, wy: Double, radiusMeters: Double): List<RoadPolyline> {
        if (!wx.isFinite() || !wy.isFinite() || !radiusMeters.isFinite() || radiusMeters <= 0.0) {
            return emptyList()
        }

        val normWx = wx - floor(wx)
        val clampedWy = wy.coerceIn(0.0, 1.0)
        val lat = Mercator.yToLat(clampedWy)
        val cosLat = cos(Math.toRadians(Mercator.clampLat(lat))).coerceAtLeast(MIN_COS_LAT)
        val metersPerWorldUnit = Mercator.EARTH_CIRCUMFERENCE_M * cosLat
        val halfSpanW = (radiusMeters / metersPerWorldUnit).coerceAtMost(0.25)

        val qMinWx = normWx - halfSpanW
        val qMaxWx = normWx + halfSpanW
        val qMinWy = wy - halfSpanW
        val qMaxWy = wy + halfSpanW
        if (qMaxWy < 0.0 || qMinWy > 1.0) return emptyList()

        val result = ArrayList<RoadPolyline>()
        val matchedEntries = ArrayList<TileEntry>(4)
        val matchedShifts = ArrayList<Int>(4)

        for (z in maxZoom downTo 0) {
            matchedEntries.clear()
            matchedShifts.clear()
            var foundAtZoom = false

            val n = 1 shl z
            val tx0 = floor(qMinWx * n - TILE_BUFFER_PAD).toInt()
            val tx1 = floor(qMaxWx * n + TILE_BUFFER_PAD).toInt()
            val ty0 = floor(qMinWy * n - TILE_BUFFER_PAD).toInt().coerceIn(0, n - 1)
            val ty1 = floor(qMaxWy * n + TILE_BUFFER_PAD).toInt().coerceIn(0, n - 1)
            val cellCount = (tx1.toLong() - tx0.toLong() + 1L) * (ty1.toLong() - ty0.toLong() + 1L)

            synchronized(lock) {
                if (zoomCounts[z] == 0) return@synchronized
                if (cellCount <= DIRECT_LOOKUP_CELL_LIMIT) {
                    for (ty in ty0..ty1) {
                        for (rawTx in tx0..tx1) {
                            val tx = Math.floorMod(rawTx, n)
                            val entry = tiles[TileKey(z, tx, ty)]
                            if (entry != null) {
                                foundAtZoom = true
                                if (entry.polylines.isNotEmpty()) {
                                    matchedEntries.add(entry)
                                    matchedShifts.add(floor(rawTx.toDouble() / n).toInt())
                                }
                            }
                        }
                    }
                } else {
                    for ((k, entry) in tiles) {
                        if (k.z != z) continue
                        val tileMinY = (k.y - TILE_BUFFER_PAD) / n
                        val tileMaxY = (k.y + 1 + TILE_BUFFER_PAD) / n
                        if (tileMaxY < qMinWy || tileMinY > qMaxWy) continue
                        var overlapsX = false
                        for (shift in -1..1) {
                            val tileMinX = (k.x + shift * n - TILE_BUFFER_PAD) / n
                            val tileMaxX = (k.x + 1 + shift * n + TILE_BUFFER_PAD) / n
                            if (tileMaxX >= qMinWx && tileMinX <= qMaxWx) {
                                overlapsX = true
                                if (entry.polylines.isNotEmpty()) {
                                    matchedEntries.add(entry)
                                    matchedShifts.add(shift)
                                }
                            }
                        }
                        if (overlapsX) {
                            foundAtZoom = true
                        }
                    }
                }
            }

            if (foundAtZoom) {
                for (i in matchedEntries.indices) {
                    val entry = matchedEntries[i]
                    val wrapShift = matchedShifts[i]
                    val sMinWx = qMinWx - wrapShift
                    val sMaxWx = qMaxWx - wrapShift
                    val polylines = entry.polylines
                    for (j in polylines.indices) {
                        val p = polylines[j]
                        if (p.maxWx >= sMinWx && p.minWx <= sMaxWx && p.maxWy >= qMinWy && p.minWy <= qMaxWy) {
                            result.add(if (wrapShift == 0) p else p.shiftedX(wrapShift.toDouble()))
                        }
                    }
                }
                break
            }
        }

        return result
    }

    private fun extractEntry(key: TileKey, n: Int, tile: VectorTile): TileEntry {
        val layer = tile.layers["transportation"] ?: return EMPTY_ENTRY
        if (layer.extent <= 0 || layer.features.isEmpty()) return EMPTY_ENTRY

        val invNExtent = 1.0 / (n.toDouble() * layer.extent.toDouble())
        val baseX = key.x.toDouble() * layer.extent
        val baseY = key.y.toDouble() * layer.extent
        val out = ArrayList<RoadPolyline>(layer.features.size / 2 + 4)
        var estBytes = 64L

        for (f in layer.features) {
            if (f.type != GeomType.LINE) continue
            val roadClass = canonicalDrivableClass(f.tags["class"]) ?: continue
            val onewayDir = parseOneway(f.tags["oneway"])
            val isOneway = onewayDir != 0
            val reverse = onewayDir < 0
            val isTunnel = (f.tags["brunnel"] as? String) == "tunnel"

            for (path in f.geometry) {
                if (path.size < 4) continue
                val pts = extractDeduplicatedWorldCoords(path, baseX, baseY, invNExtent, reverse) ?: continue
                val poly = RoadPolyline(
                    pointsWxWy = pts,
                    roadClass = roadClass,
                    isOneway = isOneway,
                    isTunnel = isTunnel,
                )
                out.add(poly)
                // RoadPolyline + pointsWxWy + cumDistWorld + object overheads
                estBytes += POLYLINE_OBJECT_OVERHEAD + pts.size * 8L + (pts.size / 2) * 8L
            }
        }

        if (out.isEmpty()) return EMPTY_ENTRY
        return TileEntry(out.toTypedArray(), estBytes)
    }

    private fun extractDeduplicatedWorldCoords(
        path: IntArray,
        baseX: Double,
        baseY: Double,
        invNExtent: Double,
        reverse: Boolean,
    ): DoubleArray? {
        val pairCount = path.size / 2
        if (pairCount < 2) return null

        val buf = DoubleArray(pairCount * 2)
        var count = 0
        var prevU = 0
        var prevV = 0
        var hasPrev = false

        var i = 0
        while (i + 1 < path.size) {
            val u = path[i]
            val v = path[i + 1]
            if (!hasPrev || u != prevU || v != prevV) {
                val wx = (baseX + u) * invNExtent
                val wy = (baseY + v) * invNExtent
                if (wx.isFinite() && wy.isFinite()) {
                    buf[count * 2] = wx
                    buf[count * 2 + 1] = wy
                    count++
                    prevU = u
                    prevV = v
                    hasPrev = true
                }
            }
            i += 2
        }

        if (count < 2) return null
        val result = if (count == pairCount) buf else buf.copyOf(count * 2)
        if (reverse) {
            var lo = 0
            var hi = count - 1
            while (lo < hi) {
                val loX = result[lo * 2]
                val loY = result[lo * 2 + 1]
                result[lo * 2] = result[hi * 2]
                result[lo * 2 + 1] = result[hi * 2 + 1]
                result[hi * 2] = loX
                result[hi * 2 + 1] = loY
                lo++
                hi--
            }
        }
        return result
    }

    private fun canonicalDrivableClass(raw: Any?): String? = when (raw as? String) {
        "motorway" -> "motorway"
        "trunk" -> "trunk"
        "primary" -> "primary"
        "secondary" -> "secondary"
        "tertiary" -> "tertiary"
        "minor" -> "minor"
        "busway" -> "busway"
        "service" -> "service"
        else -> null
    }

    private fun parseOneway(raw: Any?): Int = when (raw) {
        is Number -> when (raw.toLong()) {
            1L -> 1
            -1L -> -1
            else -> 0
        }
        is Boolean -> if (raw) 1 else 0
        is String -> when (raw.trim().lowercase()) {
            "1", "yes", "true" -> 1
            "-1" -> -1
            else -> 0
        }
        else -> 0
    }

    companion object {
        const val DEFAULT_MAX_TILES = 64
        const val DEFAULT_MAX_ZOOM = 14
        const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024

        private const val TILE_BUFFER_PAD = 0.125
        private const val MIN_COS_LAT = 1e-6
        private const val DIRECT_LOOKUP_CELL_LIMIT = 256L
        private const val POLYLINE_OBJECT_OVERHEAD = 112L
        private val EMPTY_ENTRY = TileEntry(emptyArray(), 0L)
    }
}
