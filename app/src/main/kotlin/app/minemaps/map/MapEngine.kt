package app.minemaps.map

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import app.minemaps.BuildConfig
import app.minemaps.engine.art.EngineResources
import app.minemaps.engine.art.TextureAtlas
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.art.importer.MinecraftImporter
import app.minemaps.engine.data.DiskTileCache
import app.minemaps.engine.data.OpenMapTilesSource
import app.minemaps.engine.data.TileRepository
import app.minemaps.engine.geo.RoadNetworkCache
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.labels.NameResolver
import app.minemaps.engine.search.PlaceIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import kotlin.math.floor

class MapEngine(context: Context, val client: OkHttpClient, placeIndex: PlaceIndex? = null) {
    val cache = DiskTileCache(File(context.cacheDir, "tiles"))
    val source = OpenMapTilesSource(BuildConfig.TILEJSON_URL, client, BuildConfig.USER_AGENT, cache)
    val transliterator = AndroidTransliterator()
    internal val roadCache = RoadNetworkCache()
    val repository = TileRepository(source).also { repo ->
        val resolver = NameResolver(NameResolver.Mode.ENGLISH, transliterator)
        repo.onDecoded = { key, tile ->
            runCatching { roadCache.onTileDecoded(key, tile) }
            placeIndex?.add(key, tile, resolver)
        }
    }
    private val roadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warmingRoadTiles = HashSet<TileKey>()
    private val roadRetryAt = object : LinkedHashMap<TileKey, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileKey, Long>?) = size > 64
    }

    internal var roadWarmClockMs: () -> Long = SystemClock::elapsedRealtime

    private fun roadTileKey(wx: Double, wy: Double): TileKey? {
        if (!wx.isFinite() || !wy.isFinite()) return null
        val z = repository.maxZoom.coerceIn(0, RoadNetworkCache.DEFAULT_MAX_ZOOM)
        val side = 1 shl z
        val x = ((wx - floor(wx)) * side).toInt().coerceIn(0, side - 1)
        val y = (wy.coerceIn(0.0, 1.0) * side).toInt().coerceIn(0, side - 1)
        return TileKey(z, x, y)
    }

    /** Reuse the normal tile pipeline even when the viewport isn't over the player. */
    internal fun ensureRoadTile(wx: Double, wy: Double) {
        val key = roadTileKey(wx, wy) ?: return
        if (roadCache.hasTile(key)) return
        repository.peek(key)?.let {
            roadCache.onTileDecoded(key, it)
            return
        }
        synchronized(warmingRoadTiles) {
            if (roadCache.hasTile(key) || warmingRoadTiles.size >= MAX_ROAD_REQUESTS ||
                roadWarmClockMs() < (roadRetryAt[key] ?: 0L) || !warmingRoadTiles.add(key)
            ) return
        }
        roadScope.launch {
            try {
                val tile = repository.get(key)
                // A decoded tile can outlive its road-cache entry.
                if (!roadCache.hasTile(key)) roadCache.onTileDecoded(key, tile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e !is Exception && e !is OutOfMemoryError) throw e
                synchronized(warmingRoadTiles) {
                    roadRetryAt[key] = roadWarmClockMs() + ROAD_RETRY_MS
                }
                if (e !is IOException) Log.w("MineMaps", "Road tile could not be indexed", e)
            } finally {
                synchronized(warmingRoadTiles) { warmingRoadTiles.remove(key) }
            }
        }
    }

    /** Awaits decoding and road extraction for the road tile covering world coordinate `(wx, wy)`. */
    internal suspend fun warmRoadsAt(wx: Double, wy: Double) {
        val key = roadTileKey(wx, wy) ?: return
        if (roadCache.hasTile(key)) return
        repository.peek(key)?.let {
            roadCache.onTileDecoded(key, it)
            return
        }
        try {
            val tile = repository.get(key)
            if (!roadCache.hasTile(key)) roadCache.onTileDecoded(key, tile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e !is Exception && e !is OutOfMemoryError) throw e
            if (e !is IOException) Log.w("MineMaps", "Road tile could not be indexed", e)
        }
    }

    private val atlases = HashMap<TexturePack, TextureAtlas>()
    val packStore = TexturePackStore(context.filesDir)

    @Volatile
    private var stored: StoredPack? = null
    val packRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun nameResolver(mode: NameResolver.Mode) = NameResolver(mode, transliterator)

    val typeface: Typeface = loadTypeface(context)
    val memoryClassMb: Int = context.getSystemService(ActivityManager::class.java).memoryClass

    private val requiredNames: Set<String> = run {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(EngineResources.atlasJson(TexturePack.ORIGINAL)).jsonObject
        (root["textures"]?.jsonObject?.keys.orEmpty().map { "t:$it" } + root["icons"]?.jsonObject?.keys.orEmpty().map { "i:$it" }).toSet()
    }

    init {
        reloadStoredPack(notify = false)
        atlas(TexturePack.ORIGINAL)
        if (isPackAvailable(TexturePack.VANILLA)) atlas(TexturePack.VANILLA)
    }

    val bundledVanilla: Boolean get() = EngineResources.isAvailable(TexturePack.VANILLA)

    val storedPack: StoredPack? get() = stored

    /** A stored pack exists on disk but is invalid or was made by an older importer. */
    val storedPackNeedsReimport: Boolean
        get() = !bundledVanilla && (stored == null && packStore.exists || (stored?.meta?.importerVersion ?: Int.MAX_VALUE) < MinecraftImporter.IMPORTER_VERSION)

    /** Re-reads the stored pack from disk (after an import or removal) and drops its cached atlas. */
    @Synchronized
    fun reloadStoredPack(notify: Boolean = true) {
        stored = packStore.load(requiredNames)?.takeIf { runCatching { decode(it.atlasPng, it.atlasJson) }.isSuccess }
        atlases.remove(TexturePack.VANILLA)
        if (notify) packRevision.value = packRevision.value + 1
    }

    /** Bundled pack (self-builds) wins over the imported one. */
    fun isPackAvailable(pack: TexturePack): Boolean = pack == TexturePack.ORIGINAL || bundledVanilla || stored != null

    /** The pack to actually use: the requested one if it is bundled, otherwise the original. */
    fun resolve(pack: TexturePack): TexturePack = if (isPackAvailable(pack)) pack else TexturePack.ORIGINAL

    @Synchronized
    fun atlas(pack: TexturePack): TextureAtlas = atlases.getOrPut(resolve(pack)) { decodeAtlas(resolve(pack)) }

    private fun decodeAtlas(pack: TexturePack): TextureAtlas {
        if (pack == TexturePack.VANILLA && !bundledVanilla) {
            val s = stored ?: error("no stored pack")
            return decode(s.atlasPng, s.atlasJson)
        }
        return decode(EngineResources.atlasPng(pack), EngineResources.atlasJson(pack))
    }

    private fun decode(bytes: ByteArray, json: String): TextureAtlas {
        val options = BitmapFactory.Options().apply {
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val atlas = TextureAtlas(bmp.width, bmp.height, pixels, json)
        bmp.recycle()
        return atlas
    }

    private fun loadTypeface(context: Context): Typeface = try {
        val target = File(context.filesDir, "Monocraft.ttf")
        val bytes = EngineResources.fontStream().use { it.readBytes() }
        if (!target.exists() || target.length() != bytes.size.toLong()) target.writeBytes(bytes)
        Typeface.createFromFile(target)
    } catch (e: Exception) {
        Typeface.MONOSPACE
    }

    fun clearCache() = cache.clear()

    private companion object {
        const val MAX_ROAD_REQUESTS = 2
        const val ROAD_RETRY_MS = 15_000L
    }
}
