package app.minemaps

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import app.minemaps.engine.art.TextureAtlas
import app.minemaps.engine.art.TexturePack
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.TileKey
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.layout.RenderProfile
import app.minemaps.map.MapEngine
import app.minemaps.map.MapOverlays
import app.minemaps.map.MapRenderer
import app.minemaps.map.PlayerMarker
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MapRendererLabelTest {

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

    private data class CitySpec(val name: String, val wx: Double, val wy: Double, val rank: Int)
    private data class PoiSpec(val name: String, val poiClass: String, val wx: Double, val wy: Double, val rank: Int = 1)

    private fun buildPlaceTiles(
        specs: List<CitySpec>,
        pois: List<PoiSpec> = emptyList(),
        vtZoom: Int = 14,
    ): Map<TileKey, ByteArray> {
        val n = 1 shl vtZoom
        val placeByTile = specs.groupBy { s ->
            TileKey(vtZoom, floor(s.wx * n).toInt().coerceIn(0, n - 1), floor(s.wy * n).toInt().coerceIn(0, n - 1))
        }
        val poiByTile = pois.groupBy { p ->
            TileKey(vtZoom, floor(p.wx * n).toInt().coerceIn(0, n - 1), floor(p.wy * n).toInt().coerceIn(0, n - 1))
        }
        val allKeys = (placeByTile.keys + poiByTile.keys).distinct()
        return allKeys.associateWith { vt ->
            val tilePb = Pb()
            placeByTile[vt]?.let { list ->
                val l = Pb()
                l.uint(15, 2)
                l.str(1, "place")
                val keys = listOf("name", "class", "rank")
                val values = ArrayList<ByteArray>()
                val keyIndex = keys.withIndex().associate { it.value to it.index }
                var id = 1L
                for (s in list) {
                    val px = ((s.wx * n - vt.x) * 4096.0).roundToInt()
                    val py = ((s.wy * n - vt.y) * 4096.0).roundToInt()
                    val nameIdx = values.size
                    values.add(Pb().apply { str(1, s.name) }.toBytes())
                    val clsIdx = values.size
                    values.add(Pb().apply { str(1, "city") }.toBytes())
                    val rankIdx = values.size
                    values.add(Pb().apply { uint(4, s.rank.toLong()) }.toBytes())

                    val f = Pb()
                    f.uint(1, id++)
                    f.packed(2, listOf(keyIndex.getValue("name"), nameIdx, keyIndex.getValue("class"), clsIdx, keyIndex.getValue("rank"), rankIdx))
                    f.uint(3, 1L) // POINT
                    f.packed(4, listOf(cmd(1, 1), zig(px), zig(py)))
                    l.bytes(2, f.toBytes())
                }
                for (k in keys) l.str(3, k)
                for (v in values) l.bytes(4, v)
                l.uint(5, 4096)
                tilePb.bytes(3, l.toBytes())
            }
            poiByTile[vt]?.let { list ->
                val l = Pb()
                l.uint(15, 2)
                l.str(1, "poi")
                val keys = listOf("name", "class", "rank")
                val values = ArrayList<ByteArray>()
                val keyIndex = keys.withIndex().associate { it.value to it.index }
                var id = 1L
                for (p in list) {
                    val px = ((p.wx * n - vt.x) * 4096.0).roundToInt()
                    val py = ((p.wy * n - vt.y) * 4096.0).roundToInt()
                    val nameIdx = values.size
                    values.add(Pb().apply { str(1, p.name) }.toBytes())
                    val clsIdx = values.size
                    values.add(Pb().apply { str(1, p.poiClass) }.toBytes())
                    val rankIdx = values.size
                    values.add(Pb().apply { uint(4, p.rank.toLong()) }.toBytes())

                    val f = Pb()
                    f.uint(1, id++)
                    f.packed(2, listOf(keyIndex.getValue("name"), nameIdx, keyIndex.getValue("class"), clsIdx, keyIndex.getValue("rank"), rankIdx))
                    f.uint(3, 1L) // POINT
                    f.packed(4, listOf(cmd(1, 1), zig(px), zig(py)))
                    l.bytes(2, f.toBytes())
                }
                for (k in keys) l.str(3, k)
                for (v in values) l.bytes(4, v)
                l.uint(5, 4096)
                tilePb.bytes(3, l.toBytes())
            }
            tilePb.toBytes()
        }
    }

    private data class DrawnLabel(
        val cx: Float,
        val cy: Float,
        val width: Int,
        val height: Int,
        val left: Float = cx - width / 2f,
        val top: Float = cy - height / 2f,
        val right: Float = cx + width / 2f,
        val bottom: Float = cy + height / 2f,
        val bitmapId: Int = 0,
    ) {
        fun rect(): RectF = RectF(left, top, right, bottom)
    }

    private class RecordingCanvas(
        bmp: Bitmap,
        private val playerArrowPixels: IntArray? = null,
    ) : Canvas(bmp) {
        val drawnLabels = ArrayList<DrawnLabel>()
        val drawnIcons = ArrayList<RectF>()
        var drawnArrowBounds: RectF? = null
            private set

        private val matrixStack = ArrayList<Matrix>()
        private var currentMatrix = Matrix()

        override fun save(): Int {
            matrixStack.add(Matrix(currentMatrix))
            return super.save()
        }

        override fun restore() {
            if (matrixStack.isNotEmpty()) {
                currentMatrix = matrixStack.removeAt(matrixStack.lastIndex)
            }
            super.restore()
        }

        override fun restoreToCount(saveCount: Int) {
            while (matrixStack.size >= saveCount && matrixStack.isNotEmpty()) {
                currentMatrix = matrixStack.removeAt(matrixStack.lastIndex)
            }
            super.restoreToCount(saveCount)
        }

        override fun translate(dx: Float, dy: Float) {
            currentMatrix.preTranslate(dx, dy)
            super.translate(dx, dy)
        }

        override fun rotate(degrees: Float) {
            currentMatrix.preRotate(degrees)
            super.rotate(degrees)
        }

        override fun scale(sx: Float, sy: Float) {
            currentMatrix.preScale(sx, sy)
            super.scale(sx, sy)
        }

        override fun concat(matrix: Matrix?) {
            if (matrix != null) currentMatrix.preConcat(matrix)
            super.concat(matrix)
        }

        private fun mapRect(r: RectF): RectF {
            val out = RectF(r)
            currentMatrix.mapRect(out)
            return out
        }

        private fun isPlayerArrow(bitmap: Bitmap): Boolean {
            val expected = playerArrowPixels ?: return false
            if (bitmap.width != 16 || bitmap.height != 16 || bitmap.config != Bitmap.Config.ARGB_8888) return false
            val px = IntArray(16 * 16)
            bitmap.getPixels(px, 0, 16, 0, 0, 16, 16)
            return px.contentEquals(expected)
        }

        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
            super.drawBitmap(bitmap, src, dst, paint)
            if (bitmap.width == 16 && bitmap.height == 16 && bitmap.config == Bitmap.Config.ARGB_8888) {
                val mapped = mapRect(RectF(dst))
                if (isPlayerArrow(bitmap)) {
                    drawnArrowBounds = mapped
                } else {
                    drawnIcons.add(mapped)
                }
            }
        }

        override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
            val mapped = mapRect(dst)
            if (isPlayerArrow(bitmap)) {
                drawnArrowBounds = mapped
            } else if (bitmap.width == 16 && bitmap.height == 16 && bitmap.config == Bitmap.Config.ARGB_8888) {
                drawnIcons.add(mapped)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            super.drawBitmap(bitmap, left, top, paint)
            val mapped = mapRect(RectF(left, top, left + bitmap.width, top + bitmap.height))
            drawnLabels.add(
                DrawnLabel(
                    mapped.centerX(),
                    mapped.centerY(),
                    bitmap.width,
                    bitmap.height,
                    mapped.left,
                    mapped.top,
                    mapped.right,
                    mapped.bottom,
                    System.identityHashCode(bitmap),
                ),
            )
        }
    }

    private fun fakeClient(tiles: Map<TileKey, ByteArray>): OkHttpClient {
        val tilePattern = Regex("""/(\d+)/(\d+)/(\d+)\.pbf$""")
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val m = tilePattern.find(path)
                if (m != null) {
                    val z = m.groupValues[1].toInt()
                    val x = m.groupValues[2].toInt()
                    val y = m.groupValues[3].toInt()
                    val bytes = tiles[TileKey(z, x, y)] ?: ByteArray(0)
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(bytes.toResponseBody("application/x-protobuf".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"tiles":["https://test.invalid/{z}/{x}/{y}.pbf"],"minzoom":0,"maxzoom":14}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()
    }

    private fun playerArrowPixels(engine: MapEngine, renderer: MapRenderer): IntArray =
        TextureAtlas.tintIcon(engine.atlas(TexturePack.ORIGINAL).icon("player")!!, renderer.arrowColor)

    private fun awaitRenderedLabels(
        renderer: MapRenderer,
        vp: Viewport,
        invalidations: AtomicInteger,
        overlays: MapOverlays = MapOverlays.EMPTY,
        playerPixels: IntArray? = null,
        condition: (List<DrawnLabel>) -> Boolean,
    ): List<DrawnLabel> {
        val bmp = Bitmap.createBitmap(vp.widthPx, vp.heightPx, Bitmap.Config.ARGB_8888)
        try {
            val deadline = System.currentTimeMillis() + 5_000L
            var lastSeen = -1
            var drewAtZeroPending = false
            while (System.currentTimeMillis() < deadline) {
                val cur = invalidations.get()
                val pending = renderer.pendingLabelCount()
                if (cur != lastSeen || (pending == 0 && !drewAtZeroPending)) {
                    lastSeen = cur
                    val canvas = RecordingCanvas(bmp, playerPixels)
                    renderer.draw(canvas, vp, overlays, night = false)
                    val stillPending = renderer.pendingLabelCount()
                    drewAtZeroPending = stillPending == 0
                    if (stillPending == 0 && condition(canvas.drawnLabels)) return canvas.drawnLabels
                } else if (pending > 0) {
                    drewAtZeroPending = false
                }
                Thread.sleep(15)
            }
            val finalCanvas = RecordingCanvas(bmp, playerPixels)
            renderer.draw(finalCanvas, vp, overlays, night = false)
            return finalCanvas.drawnLabels
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun panBufferRetainsEnteringLabelWithinHalfMarginReuseWindow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        val tileCenter = (8192 + 0.5) / 16384.0
        val vp0 = Viewport(tileCenter, tileCenter, 17.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
        val anchorPt = vp0.screenToWorld(640.0, 360.0)
        val enteringPt = vp0.screenToWorld(-65.0, 360.0)
        val tiles = buildPlaceTiles(
            listOf(
                CitySpec("Anchor", anchorPt.x, anchorPt.y, rank = 1),
                CitySpec("CityX", enteringPt.x, enteringPt.y, rank = 2),
            ),
        )
        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        try {
            val drawn0 = awaitRenderedLabels(renderer, vp0, invalidations) { labels ->
                labels.any { abs(it.cx - 640f) < 5f && abs(it.cy - 360f) < 5f }
            }
            assertTrue(drawn0.any { abs(it.cx - 640f) < 5f }, "Anchor must draw at 640: $drawn0")
            assertFalse(drawn0.any { it.cx < 100f }, "Entering CityX at -65 must not draw on vp0: $drawn0")

            // Pan 80 px (within LAYOUT_MARGIN_PX / 2 = 80 px reuse window) so CityX enters at x = +15 px.
            val panCenter = vp0.screenToWorld(640.0 - 80.0, 360.0)
            val vp1 = Viewport(panCenter.x, panCenter.y, 17.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
            val bmp1 = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            val canvas1 = RecordingCanvas(bmp1)
            renderer.draw(canvas1, vp1, MapOverlays.EMPTY, night = false)
            bmp1.recycle()

            assertTrue(
                canvas1.drawnLabels.any { abs(it.cx - 15f) < 5f && abs(it.cy - 360f) < 5f },
                "CityX must appear at x~=15 immediately during 80px pan reuse: ${canvas1.drawnLabels}",
            )
            assertTrue(
                canvas1.drawnLabels.any { abs(it.cx - 720f) < 5f && abs(it.cy - 360f) < 5f },
                "Anchor must pan to x~=720: ${canvas1.drawnLabels}",
            )
        } finally {
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun layoutKeyInvalidatesWhenPitchDegChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        val vpFlat = Viewport(0.5, 0.5, 17.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
        val vpTilted = Viewport(0.5, 0.5, 17.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 38f, tiltDensity = 1f)

        val anchorPt = vpFlat.screenToWorld(640.0, 360.0)
        // Pre-tilt y = -100 is off-screen flat, but projects post-tilt to y ~= 177.2 inside [0..720]
        val horizonPt = vpFlat.screenToWorld(640.0, -100.0)
        val expectedTiltedHorizonY = vpTilted.projectTilt(640.0, -100.0).y.toFloat()

        val tiles = buildPlaceTiles(
            listOf(
                CitySpec("Anchor", anchorPt.x, anchorPt.y, rank = 1),
                CitySpec("Horizon", horizonPt.x, horizonPt.y, rank = 2),
            ),
        )
        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        try {
            val drawnFlat = awaitRenderedLabels(renderer, vpFlat, invalidations) { labels ->
                labels.any { abs(it.cx - 640f) < 5f && abs(it.cy - 360f) < 5f }
            }
            assertFalse(drawnFlat.any { it.cy < 100f }, "Horizon must not draw flat: $drawnFlat")

            val bmpTilted = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            val canvasTilted = RecordingCanvas(bmpTilted)
            renderer.draw(canvasTilted, vpTilted, MapOverlays.EMPTY, night = false)
            bmpTilted.recycle()

            assertTrue(
                canvasTilted.drawnLabels.any {
                    abs(it.cx - 640f) < 5f && abs(it.cy - expectedTiltedHorizonY) < 5f
                },
                "LayoutKey must invalidate on pitchDeg change so Horizon draws at y~=$expectedTiltedHorizonY: ${canvasTilted.drawnLabels}",
            )
        } finally {
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun splitScreenTiltedDrawLabelsClipsPostTiltAndPreservesCarBudget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        val splitTilted = Viewport(
            0.5, 0.5, 17.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 38f,
            focalX = 388.0, focalY = 388.0, visLeft = 16.0, visTop = 96.0, visRight = 760.0, visBottom = 680.0,
            tiltDensity = 1f,
        )
        val specs = ArrayList<CitySpec>()
        // 30 high-priority labels inside pre-tilt visRight=760 (755, 670) that spill > 760 post-tilt
        for (i in 0 until 30) {
            val p = splitTilted.screenToWorld(755.0, 670.0)
            specs.add(CitySpec("S$i", p.x, p.y, rank = i + 1))
        }
        // 30 high-priority labels in the post-tilt obscured margin [820..920]
        for (i in 0 until 30) {
            val pre = splitTilted.inverseTilt(820.0 + (i % 3) * 35.0, 140.0 + (i / 3) * 45.0)
            val p = splitTilted.screenToWorld(pre.x, pre.y)
            specs.add(CitySpec("M$i", p.x, p.y, rank = i + 40))
        }
        val visPt = splitTilted.screenToWorld(388.0, 388.0)
        val expectedVis = splitTilted.projectTilt(388.0, 388.0)
        specs.add(CitySpec("VisibleCity", visPt.x, visPt.y, rank = 500))

        val tiles = buildPlaceTiles(specs)
        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        try {
            val drawn = awaitRenderedLabels(renderer, splitTilted, invalidations) { labels ->
                labels.isNotEmpty()
            }
            assertEquals(1, drawn.size, "only VisibleCity should render inside split-screen pane: $drawn")
            assertEquals(expectedVis.x.toFloat(), drawn.single().cx, 5f)
            assertEquals(expectedVis.y.toFloat(), drawn.single().cy, 5f)
            for (d in drawn) {
                assertTrue(d.cx + d.width / 2f >= 16f && d.cx - d.width / 2f <= 760f, "label spilled horizontally: $d")
                assertTrue(d.cy + d.height / 2f >= 96f && d.cy - d.height / 2f <= 680f, "label spilled vertically: $d")
            }
        } finally {
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun straightLine60HzGlideReusesLayoutAndEntersPanBufferLabelsCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        val pwx = (8192 + 0.5) / 16384.0
        val pwy0 = (8192 + 0.5) / 16384.0
        val worldSizePx = 256.0 * 2.0.pow(18.0)
        fun viewportAt(f: Int): Viewport {
            val pwy = pwy0 - f / worldSizePx
            val center = Viewport.forwardLookCenter(pwx, pwy, 18.0, 720, 1f, 0.0, 0.18)
            return Viewport(center.x, center.y, 18.0, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
        }
        fun overlaysAt(f: Int): MapOverlays {
            val pwy = pwy0 - f / worldSizePx
            return MapOverlays(player = PlayerMarker(Mercator.yToLat(pwy), Mercator.xToLon(pwx), 5f, 0f, 36f))
        }

        val vp0 = viewportAt(0)
        val anchorPt = vp0.screenToWorld(300.0, 360.0)
        val panBufferPt = vp0.screenToWorld(300.0, -50.0)
        val tiles = buildPlaceTiles(
            listOf(
                CitySpec("Anchor", anchorPt.x, anchorPt.y, rank = 1),
                CitySpec("PanBuffer", panBufferPt.x, panBufferPt.y, rank = 2),
            ),
        )
        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        val arrowPixels = playerArrowPixels(engine, renderer)
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        try {
            val warmLabels = awaitRenderedLabels(renderer, vp0, invalidations, overlaysAt(0), arrowPixels) { labels ->
                labels.any { abs(it.cx - 300f) < 5f && abs(it.cy - 360f) < 5f }
            }
            val anchorId = warmLabels.single { abs(it.cx - 300f) < 5f && abs(it.cy - 360f) < 5f }.bitmapId
            assertTrue(anchorId != 0)

            val layoutsBefore = renderer.labelLayoutCount
            var anchorCount = 0
            val panBufferPresent = BooleanArray(120)

            for (f in 0 until 120) {
                val canvas = RecordingCanvas(bmp, arrowPixels)
                renderer.draw(canvas, viewportAt(f), overlaysAt(f), night = false)
                val arrow = assertNotNull(canvas.drawnArrowBounds, "player arrow missing on frame $f")

                val anchor = canvas.drawnLabels.firstOrNull { it.bitmapId == anchorId }
                if (anchor != null) {
                    anchorCount++
                    assertEquals(300f, anchor.cx, 5f)
                    assertEquals(360f + f, anchor.cy, 5f)
                }

                val panBuf = canvas.drawnLabels.firstOrNull { it.bitmapId != anchorId }
                if (panBuf != null) {
                    panBufferPresent[f] = true
                    assertEquals(300f, panBuf.cx, 5f)
                    assertEquals(-50f + f, panBuf.cy, 5f)
                }

                for (d in canvas.drawnLabels) {
                    assertFalse(RectF.intersects(d.rect(), arrow), "label $d overlapped player arrow $arrow on frame $f")
                }
            }

            val layoutsDelta = renderer.labelLayoutCount - layoutsBefore
            assertTrue(layoutsDelta <= 4, "straight 60Hz glide recomputed layout $layoutsDelta times (expected <= 4)")
            assertEquals(120, anchorCount, "Anchor must draw on all 120 frames")
            assertFalse(panBufferPresent[0], "PanBuffer must not draw at y=-50 on frame 0")
            for (f in 65..119) {
                assertTrue(panBufferPresent[f], "PanBuffer missing on frame $f (flickered across pan-buffer/relayout boundary)")
            }
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }

    @Test
    fun curvedZoomRamp60HzGlideFollowOnLhdAndRhdSplitScreen() {
        runSplitScreenCurvedGlideTest(isRhd = false, followOn = true)
        runSplitScreenCurvedGlideTest(isRhd = true, followOn = true)
    }

    @Test
    fun curvedZoomRamp60HzGlideFollowOffNoArrowOverlapAndPoiCulling() {
        runSplitScreenCurvedGlideTest(isRhd = false, followOn = false)
        runSplitScreenCurvedGlideTest(isRhd = true, followOn = false)
        verifyPoiIconAndNameCulledUnderPlayerArrow()
    }

    private fun runSplitScreenCurvedGlideTest(isRhd: Boolean, followOn: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)

        val visLeft = if (isRhd) 520.0 else 16.0
        val visTop = 96.0
        val visRight = if (isRhd) 1264.0 else 760.0
        val visBottom = 680.0
        val focalX = if (isRhd) 892.0 else 388.0
        val focalY = 388.0

        val baseWx = (8192 + 0.5) / 16384.0
        val baseWy = (8192 + 0.5) / 16384.0
        val baseLat = Mercator.yToLat(baseWy)
        val metersPerWorld = Mercator.EARTH_CIRCUMFERENCE_M * cos(Math.toRadians(baseLat))
        val radiusWorld = 80.0 / metersPerWorld
        val arcCenterWx = baseWx + radiusWorld
        val arcCenterWy = baseWy

        fun trajectoryAt(t: Double): Triple<Double, Double, Double> {
            // Bearing sweeps 348 -> 12 deg clockwise across North (0 deg)
            val bearingDeg = (348.0 + 24.0 * t) % 360.0
            // Tangent direction at angle theta on circle: bearing = theta + 90 -> theta = bearing - 90
            val theta = Math.toRadians(bearingDeg - 90.0)
            val wx = arcCenterWx + radiusWorld * cos(theta)
            val wy = arcCenterWy + radiusWorld * sin(theta)
            return Triple(wx, wy, bearingDeg)
        }

        val midPos = trajectoryAt(0.5)
        val midZoom = 17.0
        val midCamCenter = Viewport.forwardLookCenter(midPos.first, midPos.second, midZoom, 720, 1f, midPos.third, 0.16)
        val vpMid = Viewport(
            midCamCenter.x, midCamCenter.y, midZoom, 1280, 720, 1f,
            bearingDeg = midPos.third, pitchDeg = 38f,
            focalX = focalX, focalY = focalY,
            visLeft = visLeft, visTop = visTop, visRight = visRight, visBottom = visBottom,
            tiltDensity = 1f,
        )

        fun viewportAt(f: Int): Viewport {
            val t = f / 119.0
            val zoom = 16.9 + 0.2 * t
            return if (followOn) {
                val (wx, wy, brg) = trajectoryAt(t)
                val c = Viewport.forwardLookCenter(wx, wy, zoom, 720, 1f, brg, 0.16)
                Viewport(
                    c.x, c.y, zoom, 1280, 720, 1f,
                    bearingDeg = brg, pitchDeg = 38f,
                    focalX = focalX, focalY = focalY,
                    visLeft = visLeft, visTop = visTop, visRight = visRight, visBottom = visBottom,
                    tiltDensity = 1f,
                )
            } else {
                Viewport(
                    midCamCenter.x, midCamCenter.y, zoom, 1280, 720, 1f,
                    bearingDeg = midPos.third, pitchDeg = 38f,
                    focalX = focalX, focalY = focalY,
                    visLeft = visLeft, visTop = visTop, visRight = visRight, visBottom = visBottom,
                    tiltDensity = 1f,
                )
            }
        }

        fun overlaysAt(f: Int): MapOverlays {
            val (wx, wy, brg) = trajectoryAt(f / 119.0)
            return MapOverlays(player = PlayerMarker(Mercator.yToLat(wy), Mercator.xToLon(wx), 5f, brg.toFloat(), 14f))
        }

        val specs = ArrayList<CitySpec>()
        // Visible interior anchor well away from arrow & edges
        val anchorPre = vpMid.inverseTilt(focalX - 150.0, 260.0)
        val anchorW = vpMid.screenToWorld(anchorPre.x, anchorPre.y)
        specs.add(CitySpec("AnchorVis", anchorW.x, anchorW.y, rank = 1))

        // Path-collision labels placed directly on trajectory
        listOf("PathStart" to 0.0, "PathMid" to 0.45, "PathEnd" to 0.85).forEachIndexed { idx, (name, tt) ->
            val p = trajectoryAt(tt)
            specs.add(CitySpec(name, p.first, p.second, rank = 2 + idx))
        }

        // Additional visible labels so CAR budget remains populated even when obscured labels exist
        val visOffsets = listOf(
            -160.0 to 160.0,
            160.0 to 160.0,
            -160.0 to 360.0,
            160.0 to 360.0,
            0.0 to 180.0,
            170.0 to 520.0,
        )
        visOffsets.forEachIndexed { idx, (dx, sy) ->
            val pre = vpMid.inverseTilt(focalX + dx, sy)
            val w = vpMid.screenToWorld(pre.x, pre.y)
            specs.add(CitySpec("Vis$idx", w.x, w.y, rank = 40 + idx))
        }

        // 25 high-priority obscured-pane labels (must not starve visible labels or draw in obscured pane)
        for (i in 0 until 25) {
            val obsX = if (isRhd) 60.0 + (i % 5) * 85.0 else 820.0 + (i % 5) * 85.0
            val obsY = 140.0 + (i / 5) * 95.0
            val pre = vpMid.inverseTilt(obsX, obsY)
            val w = vpMid.screenToWorld(pre.x, pre.y)
            specs.add(CitySpec("Obs$i", w.x, w.y, rank = 5 + i))
        }

        // Pre-tilt inside / post-tilt outside spill labels near bottom edge
        val spillSx = if (isRhd) visLeft + 5.0 else visRight - 5.0
        val spillW = vpMid.screenToWorld(spillSx, visBottom - 10.0)
        for (i in 0 until 5) {
            specs.add(CitySpec("Spill$i", spillW.x, spillW.y, rank = 30 + i))
        }

        val tiles = buildPlaceTiles(specs).toMutableMap()
        // Populate 3x3 z14 neighborhood so vts set stays warmed
        for (dy in -1..1) for (dx in -1..1) {
            tiles.putIfAbsent(TileKey(14, 8192 + dx, 8192 + dy), ByteArray(0))
        }

        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.CAR, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        val arrowPixels = playerArrowPixels(engine, renderer)
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        try {
            // Warm up all 3x3 z14 tiles around frame 0
            val vp0 = viewportAt(0)
            val warmLabels = awaitRenderedLabels(renderer, vp0, invalidations, overlaysAt(0), arrowPixels) { labels ->
                labels.isNotEmpty()
            }
            val anchorExpected = vp0.projectTilt(
                vp0.worldToScreen(anchorW.x, anchorW.y).x,
                vp0.worldToScreen(anchorW.x, anchorW.y).y,
            )
            val anchorLabel = warmLabels.minByOrNull { hypot(it.cx - anchorExpected.x, it.cy - anchorExpected.y) }
            val anchorBitmapId = assertNotNull(anchorLabel).bitmapId

            val layoutsBefore = renderer.labelLayoutCount
            var anchorFrames = 0
            val seenHistory = HashMap<Int, MutableList<Int>>()

            for (f in 0 until 120) {
                val vp = viewportAt(f)
                val canvas = RecordingCanvas(bmp, arrowPixels)
                renderer.draw(canvas, vp, overlaysAt(f), night = false)
                val arrow = assertNotNull(canvas.drawnArrowBounds, "arrow missing on frame $f")

                assertTrue(canvas.drawnLabels.size >= 4, "visible labels starved on frame $f (rhd=$isRhd, follow=$followOn): ${canvas.drawnLabels.size}")
                if (canvas.drawnLabels.any { it.bitmapId == anchorBitmapId }) anchorFrames++

                for (d in canvas.drawnLabels) {
                    assertFalse(RectF.intersects(d.rect(), arrow), "label $d overlapped arrow $arrow on frame $f")
                    assertTrue(
                        d.right >= visLeft.toFloat() && d.left <= visRight.toFloat() &&
                            d.bottom >= visTop.toFloat() && d.top <= visBottom.toFloat(),
                        "label spilled outside split pane [$visLeft..$visRight, $visTop..$visBottom]: $d",
                    )
                    // Track interior labels far from edges and arrow to ensure zero flicker
                    val interior = d.cx >= visLeft + 60f && d.cx <= visRight - 60f &&
                        d.cy >= visTop + 60f && d.cy <= visBottom - 60f
                    val farFromArrow = hypot(d.cx - arrow.centerX(), d.cy - arrow.centerY()) >= 90f
                    if (interior && farFromArrow) {
                        seenHistory.getOrPut(d.bitmapId) { ArrayList() }.add(f)
                    }
                }
            }

            val layoutsDelta = renderer.labelLayoutCount - layoutsBefore
            assertTrue(layoutsDelta <= 25, "curved+zoom glide recomputed layout $layoutsDelta times (expected <= 25)")
            assertEquals(120, anchorFrames, "AnchorVis must draw on all 120 frames (rhd=$isRhd, follow=$followOn)")
            for ((bmpId, frames) in seenHistory) {
                if (frames.size >= 5) {
                    for (i in 1 until frames.size) {
                        assertEquals(
                            frames[i - 1] + 1,
                            frames[i],
                            "interior label $bmpId flickered between frames ${frames[i - 1]} and ${frames[i]}",
                        )
                    }
                }
            }
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }

    private fun verifyPoiIconAndNameCulledUnderPlayerArrow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(256)
        val pwx = (8192 + 0.5) / 16384.0
        val pwy = (8192 + 0.5) / 16384.0
        val vp = Viewport(pwx, pwy, 18.5, 1280, 720, 1f, bearingDeg = 0.0, pitchDeg = 0f, tiltDensity = 1f)
        val tiles = buildPlaceTiles(
            specs = listOf(CitySpec("SafeCity", vp.screenToWorld(250.0, 250.0).x, vp.screenToWorld(250.0, 250.0).y, rank = 1)),
            pois = listOf(PoiSpec("RoadCafe", "cafe", pwx, pwy, rank = 1)),
        )
        val invalidations = AtomicInteger(0)
        val engine = MapEngine(context, fakeClient(tiles))
        engine.clearCache()
        val renderer = MapRenderer(engine, RenderProfile.PHONE, density = 1f, pixelRatioOverride = 1f) {
            invalidations.incrementAndGet()
        }
        val arrowPixels = playerArrowPixels(engine, renderer)
        val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        try {
            // Warm up with player far away so RoadCafe icon + name both appear
            val farPlayer = PlayerMarker(Mercator.yToLat(vp.screenToWorld(1000.0, 600.0).y), Mercator.xToLon(vp.screenToWorld(1000.0, 600.0).x), 5f, 0f, 0f)
            val farLabels = awaitRenderedLabels(renderer, vp, invalidations, MapOverlays(player = farPlayer), arrowPixels) { labels ->
                labels.size >= 2
            }
            assertEquals(2, farLabels.size, "expected SafeCity and RoadCafe POI name when arrow is far away: $farLabels")

            // Move player arrow directly on top of RoadCafe (while layout is still reused)
            val onPoi = PlayerMarker(Mercator.yToLat(pwy), Mercator.xToLon(pwx), 5f, 0f, 10f)
            val canvasHit = RecordingCanvas(bmp, arrowPixels)
            renderer.draw(canvasHit, vp, MapOverlays(player = onPoi), night = false)
            val arrow = assertNotNull(canvasHit.drawnArrowBounds)
            assertTrue(canvasHit.drawnIcons.isEmpty(), "POI icon overlapping player arrow must be culled: ${canvasHit.drawnIcons}")
            assertEquals(1, canvasHit.drawnLabels.size, "POI name overlapping player arrow must be culled: ${canvasHit.drawnLabels}")
            assertFalse(RectF.intersects(canvasHit.drawnLabels.single().rect(), arrow))
        } finally {
            bmp.recycle()
            renderer.close()
            engine.clearCache()
        }
    }
}
