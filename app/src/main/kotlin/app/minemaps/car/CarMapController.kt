package app.minemaps.car

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import app.minemaps.AppContainer
import app.minemaps.data.Camera
import app.minemaps.data.SavedPlace
import app.minemaps.engine.data.NetState
import app.minemaps.engine.geo.AngleMath
import app.minemaps.engine.geo.GpsFix
import app.minemaps.engine.geo.LatLng
import app.minemaps.engine.geo.LocationSmoother
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.PointD
import app.minemaps.engine.geo.SmoothedPose
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.labels.NameResolver
import app.minemaps.engine.layout.RenderProfile
import app.minemaps.engine.routing.RouteTracker
import app.minemaps.location.LocationState
import app.minemaps.location.LocationStatus
import app.minemaps.map.Bookmark
import app.minemaps.map.MapOverlays
import app.minemaps.map.MapRenderer
import app.minemaps.map.PlayerMarker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

interface CarMapActions {
    val following: StateFlow<Boolean>
    val networkState: StateFlow<NetState>
    val streetNames: StateFlow<Boolean>
    val traffic: StateFlow<Boolean> get() = MutableStateFlow(true)
    val roadAlertsEnabled: StateFlow<Boolean> get() = MutableStateFlow(true)

    fun zoomIn()

    fun zoomOut()

    fun recenter()

    fun flyTo(lat: Double, lon: Double)

    fun toggleStreetNames()

    fun toggleTraffic() {}

    fun toggleRoadAlerts() {}

    /** Centres the map on a place and marks it with the search pin (and starts routing if enabled). */
    fun showPlace(lat: Double, lon: Double, title: String = "Destination")
}

class CarMapController(
    private val carContext: CarContext,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = SystemClock::uptimeMillis,
) : SurfaceCallback, CarMapActions {
    override val following = MutableStateFlow(false)
    override val networkState = MutableStateFlow(NetState.OK)
    override val streetNames = MutableStateFlow(true)
    override val traffic = MutableStateFlow(true)
    override val roadAlertsEnabled = MutableStateFlow(true)
    private var searchPin: LatLng? = null
    private var activeRoute: app.minemaps.engine.routing.RoutePlan? = null
    private var roadAlerts: List<app.minemaps.engine.routing.RoadAlert> = emptyList()

    private val main = Handler(Looper.getMainLooper())
    private var renderer: MapRenderer? = null
    private var surface: SurfaceContainer? = null
    private var visibleArea: Rect? = null
    private var stableArea: Rect? = null

    private var cx = Mercator.lonToX(0.0)
    private var cy = Mercator.latToY(30.0)
    private var zoom = 17.0
    private var bearing = 0.0
    private var pitch = 0f

    private class Anim(
        val startMs: Long,
        val durationMs: Long,
        val fromCenter: PointD?,
        // Recenter blends toward the live follow center instead of a fixed destination.
        val fixedCenter: PointD?,
        val fromZoom: Double,
        val toZoom: Double,
    )

    private class HeadingEntry(val startMs: Long, val offsetDeg: Double)

    private var anim: Anim? = null
    private var headingEntry: HeadingEntry? = null
    private var followZoom: Double? = null
    private var flingVx = 0.0
    private var flingVy = 0.0
    private var lastFrameMs: Long? = null

    private val smoother = LocationSmoother()
    private var lastFix: GpsFix? = null
    private var lastRenderedPlayer: PlayerMarker? = null
    private var savedPlaces: List<SavedPlace> = emptyList()
    private var night = carContext.isDarkMode
    private var released = false
    private var frameQueued = false
    private var collectJob: Job? = null
    private var rendererJob: Job? = null
    private var persistJob: Job? = null
    private var lastPersisted: Camera? = null
    @Volatile
    private var texturePack: app.minemaps.engine.art.TexturePack = app.minemaps.engine.art.TexturePack.ORIGINAL

    @Volatile
    private var nameMode = NameResolver.Mode.ENGLISH

    @Volatile
    private var showStreetNames = true

    private fun names(s: app.minemaps.data.Settings) = if (s.labelNames == app.minemaps.data.LabelNames.LOCAL) NameResolver.Mode.LOCAL else NameResolver.Mode.ENGLISH

    @Volatile
    private var arrowColor: Int = app.minemaps.data.ArrowColors.DEFAULT
    @Volatile
    private var cameraLoaded = false
    private var dynamicZoom = true
    private var showTraffic = true
    private var showRoadAlerts = true
    private var lastManualZoomMs: Long? = null
    private var lastRoadProbeMs: Long? = null
    private var detectedRoadClass: String? = null
    private var lastDrawMs: Long? = null

    private val frameRunnable = Runnable {
        frameQueued = false
        if (canDraw()) renderFrame(clockMs()) else lastFrameMs = null
    }

    internal fun viewportForTest(): Viewport? = viewport()

    internal fun playerMarkerForTest(): PlayerMarker? = lastRenderedPlayer

    internal fun isFrameLoopActiveForTest(): Boolean = frameQueued

    init {
        following.value = container.location.hasPermission()
        scope.launch {
            val saved = withContext(Dispatchers.IO) { container.mapState.current ?: container.mapState.load() }?.let { Camera.sanitized(it.lat, it.lon, it.zoom) }
            if (!cameraLoaded && saved != null) {
                cx = Mercator.lonToX(saved.lon)
                cy = Mercator.latToY(saved.lat)
                zoom = saved.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
            }
            cameraLoaded = true
            lastPersisted = camera()
            requestRender()
        }
    }

    private fun ensureRenderer() {
        if (rendererJob != null || released) return
        val initialSurface = surface ?: return
        rendererJob = scope.launch {
            val engine = container.engine.await()
            val dpi = (surface ?: initialSurface).dpi.takeIf { it > 0 } ?: DEFAULT_DPI
            val density = dpi / 160f
            val r = MapRenderer(engine, RenderProfile.CAR, density, max(1f, density), texturePack) { requestRender() }
            r.arrowColor = arrowColor
            r.nameMode = nameMode
            r.showStreetNames = showStreetNames
            container.register(r)
            renderer = r
            lastFix?.let { engine.ensureRoadTile(Mercator.lonToX(it.lon), Mercator.latToY(it.lat)) }
            launch { r.networkState.collect { networkState.value = it } }
            launch { engine.packRevision.collect { r.pack = texturePack } }
            requestRender()
        }
    }

    private var sessionActive = true

    fun onSessionStarted() {
        if (released) return
        sessionActive = true
        collectJob?.cancel()
        collectJob = scope.launch {
            launch {
                container.location.state.collect { onLocation(it) }
            }
            launch {
                container.location.headingDeg.collect { next ->
                    if (next == null || !next.isFinite()) return@collect
                    val now = clockMs()
                    smoother.onDeviceHeading(next, now)
                    if (!frameQueued && canDraw() && smoother.sample(now)?.isAnimating == true) requestRender()
                }
            }
            launch {
                container.settings.settings.collect {
                    arrowColor = it.arrowColor
                    texturePack = it.texturePack
                    renderer?.pack = it.texturePack
                    nameMode = names(it)
                    showStreetNames = it.showStreetNames
                    dynamicZoom = it.dynamicDrivingZoom
                    showTraffic = it.showTraffic
                    showRoadAlerts = it.showRoadAlerts
                    streetNames.value = it.showStreetNames
                    traffic.value = it.showTraffic
                    roadAlertsEnabled.value = it.showRoadAlerts
                    renderer?.nameMode = names(it)
                    renderer?.showStreetNames = it.showStreetNames
                    renderer?.arrowColor = it.arrowColor
                    requestRender()
                }
            }
            launch {
                container.savedPlaces.places.collect {
                    savedPlaces = it
                    requestRender()
                }
            }
            launch {
                container.navigation.activePlan.collect {
                    activeRoute = it
                    requestRender()
                }
            }
            launch {
                container.roadAlerts.collect {
                    roadAlerts = it
                    requestRender()
                }
            }
        }
        requestRender()
    }

    fun onSessionStopped() {
        sessionActive = false
        stopFrames()
        collectJob?.cancel()
        collectJob = null
    }

    fun onNightChanged(dark: Boolean) {
        if (released) return
        night = dark
        requestRender()
    }

    fun release() {
        Log.d(TAG, "release")
        released = true
        stopFrames()
        stopMotion()
        headingEntry = null
        smoother.reset()
        lastFix = null
        lastRenderedPlayer = null
        collectJob?.cancel()
        rendererJob?.cancel()
        persistJob?.cancel()
        surface = null
        renderer?.close()
        renderer = null
    }

    private fun onLocation(state: LocationState) {
        if (released) return
        val l = state.location
        if (state.status == LocationStatus.NO_PERMISSION || l == null ||
            l.latitude !in -90.0..90.0 || l.longitude !in -180.0..180.0
        ) {
            if (lastFix != null || lastRenderedPlayer != null) {
                lastFix = null
                lastRenderedPlayer = null
                smoother.reset()
                headingEntry = null
                requestRender()
            }
            return
        }

        val fix = GpsFix(
            lat = l.latitude,
            lon = l.longitude,
            accuracyM = if (l.hasAccuracy()) l.accuracy else 0f,
            bearingDeg = l.bearing.takeIf { l.hasBearing() && it.isFinite() },
            speedMps = l.speed.takeIf { l.hasSpeed() && it.isFinite() && it >= 0f },
            timestampMs = l.elapsedRealtimeNanos / 1_000_000L,
        )
        // The shared flow can replay a fix when the session restarts or the provider status changes.
        if (fix == lastFix) return
        val first = lastFix == null
        lastFix = fix
        val now = clockMs()
        val wx = Mercator.lonToX(fix.lon)
        val wy = Mercator.latToY(fix.lat)
        val engine = renderer?.engine
        engine?.ensureRoadTile(wx, wy)
        val before = if (following.value && anim?.fromCenter != null) smoother.sample(now) else null
        smoother.onLocationFix(
            fix = if (fix.timestampMs > 0L) fix else fix.copy(timestampMs = SystemClock.elapsedRealtime()),
            routePlan = container.navigation.activePlan.value,
            roadCache = engine?.roadCache,
            deviceHeadingDeg = container.location.headingDeg.value,
            nowMs = now,
        )
        if (before != null) {
            val after = smoother.sample(now)
            if (after != null && !after.isAnimating) {
                // A glide starts at the same position; a teleport moves the pose at this instant.
                val lon = before.lon + AngleMath.shortestDeltaDeg(before.lon, after.lon)
                if (RouteTracker.metersBetween(before.lat, before.lon, after.lat, lon) > 1.0) {
                    anim = null
                    headingEntry = HeadingEntry(now, 0.0)
                }
            }
        }
        if (following.value) {
            cameraLoaded = true
            if (first && (followZoom ?: zoom) < 14.0) followZoom = FOLLOW_ZOOM
            fix.speedMps?.let { updateDrivingZoom(it, wx, wy, now) }
        }
        requestRender()
    }

    private fun updateDrivingZoom(speed: Float, wx: Double, wy: Double, now: Long) {
        if (!dynamicZoom || speed < 1.5f || lastManualZoomMs?.let { now - it <= 12_000L } == true) return
        val r = renderer
        if (r != null && lastRoadProbeMs?.let { now - it <= 5_000L } != true) {
            lastRoadProbeMs = now
            scope.launch {
                detectedRoadClass = runCatching { r.inspect(wrap(wx), wy, 17.0)?.roadClass }.getOrNull()
            }
        }
        RouteTracker.targetDrivingZoom(speed, detectedRoadClass)?.let { target ->
            if (abs((followZoom ?: zoom) - target) >= 0.35) followZoom = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        }
    }

    private fun camera() = Camera(Mercator.yToLat(cy), Mercator.xToLon(cx), zoom, bearing)

    private fun wrap(x: Double) = x - Math.floor(x)

    private fun animateTo(to: PointD?, tz: Double, durationMs: Long, moveCenter: Boolean = true) {
        if (released) return
        cameraLoaded = true
        stopMotion()
        val from = if (moveCenter) PointD(cx, cy) else null
        val targetZoom = tz.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (targetZoom != zoom || to != from) {
            anim = Anim(clockMs(), durationMs, from, to, zoom, targetZoom)
        }
        requestRender()
    }

    override fun zoomIn() = zoomBy(1.0)

    override fun zoomOut() = zoomBy(-1.0)

    private fun zoomBy(delta: Double) {
        if (released) return
        if (following.value) {
            val target = ((followZoom ?: zoom) + delta).coerceIn(MIN_ZOOM, MAX_ZOOM)
            followZoom = target
            lastManualZoomMs = clockMs()
            animateTo(null, target, 300L, moveCenter = anim?.fromCenter != null)
        } else {
            animateTo(anim?.fixedCenter ?: PointD(cx, cy), (anim?.toZoom ?: zoom) + delta, 300L)
        }
    }

    override fun recenter() {
        if (released) return
        val wasFollowing = following.value
        following.value = true
        val targetZ = if (wasFollowing) {
            lastManualZoomMs = clockMs()
            RouteTracker.nextRecenterZoom(followZoom ?: zoom)
        } else {
            if (zoom < 14.0) FOLLOW_ZOOM else zoom
        }
        followZoom = targetZ
        if (lastFix != null || targetZ != zoom) {
            animateTo(null, targetZ, if (wasFollowing) 300L else 420L, moveCenter = !wasFollowing || anim?.fromCenter != null)
        } else {
            stopMotion()
            requestRender()
        }
    }

    override fun toggleStreetNames() {
        scope.launch { container.settings.setShowStreetNames(!showStreetNames) }
    }

    override fun toggleTraffic() {
        scope.launch { container.settings.setShowTraffic(!showTraffic) }
    }

    override fun toggleRoadAlerts() {
        scope.launch { container.settings.setShowRoadAlerts(!showRoadAlerts) }
    }

    override fun showPlace(lat: Double, lon: Double, title: String) {
        if (released || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        searchPin = LatLng(lat, lon)
        leaveFollow()
        animateTo(PointD(wrap(Mercator.lonToX(lon)), Mercator.latToY(lat).coerceIn(0.0, 1.0)), FOLLOW_ZOOM, 700L)
        container.navigation.startNavigation(lat, lon, title)
    }

    override fun flyTo(lat: Double, lon: Double) {
        if (released || !lat.isFinite() || !lon.isFinite()) return
        leaveFollow()
        animateTo(PointD(wrap(Mercator.lonToX(lon)), Mercator.latToY(lat).coerceIn(0.0, 1.0)), FOLLOW_ZOOM, 700L)
        container.navigation.startNavigation(lat, lon, "Saved place")
    }

    // --- SurfaceCallback ---

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        if (released) return
        Log.d(TAG, "onSurfaceAvailable ${surfaceContainer.width}x${surfaceContainer.height} dpi=${surfaceContainer.dpi}")
        surface = surfaceContainer
        ensureRenderer()
        requestRender()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        Log.d(TAG, "onSurfaceDestroyed")
        surface = null
        stopFrames()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        if (released) return
        Log.d(TAG, "visibleArea=$visibleArea surface=${surface?.width}x${surface?.height}")
        this.visibleArea = Rect(visibleArea)
        requestRender()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (released) return
        Log.d(TAG, "stableArea=$stableArea surface=${surface?.width}x${surface?.height}")
        this.stableArea = Rect(stableArea)
        requestRender()
    }

    private fun stopMotion() {
        anim = null
        flingVx = 0.0
        flingVy = 0.0
    }

    private fun leaveFollow() {
        following.value = false
        headingEntry = null
        followZoom = null
        stopMotion()
    }

    private fun panByScreenDelta(dxPx: Double, dyPx: Double) {
        val rad = Math.toRadians(bearing)
        val cosB = kotlin.math.cos(rad)
        val sinB = kotlin.math.sin(rad)
        val size = worldSize()
        cx = wrap(cx + (dxPx * cosB - dyPx * sinB) / size)
        cy = (cy + (dxPx * sinB + dyPx * cosB) / size).coerceIn(0.0, 1.0)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (released || !distanceX.isFinite() || !distanceY.isFinite()) return
        cameraLoaded = true
        leaveFollow()
        panByScreenDelta(distanceX.toDouble(), distanceY.toDouble())
        requestRender()
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        if (released || !velocityX.isFinite() || !velocityY.isFinite()) return
        cameraLoaded = true
        leaveFollow()
        flingVx = -velocityX.toDouble()
        flingVy = -velocityY.toDouble()
        requestRender()
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (released || !scaleFactor.isFinite() || scaleFactor <= 0f || !focusX.isFinite() || !focusY.isFinite()) return
        cameraLoaded = true
        val newZoom = (zoom + ln(scaleFactor.toDouble()) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (focusX < 0f || focusY < 0f) {
            stopMotion()
            zoom = newZoom
            if (following.value) {
                followZoom = newZoom
                lastManualZoomMs = clockMs()
            }
        } else {
            leaveFollow()
            val vp = viewport() ?: return
            val focus = vp.inverseTilt(focusX.toDouble(), focusY.toDouble())
            val w = vp.screenToWorld(focus.x, focus.y)
            zoom = newZoom
            val vp2 = viewport() ?: return
            val w2 = vp2.screenToWorld(focus.x, focus.y)
            cx = wrap(cx + (w.x - w2.x))
            cy = (cy + (w.y - w2.y)).coerceIn(0.0, 1.0)
        }
        requestRender()
    }

    override fun onClick(x: Float, y: Float) {}

    // --- rendering ---

    private fun worldSize(): Double = 256.0 * max(1f, (surface?.dpi ?: DEFAULT_DPI) / 160f) * 2.0.pow(zoom)

    private fun activeArea(): Rect? = StableArea.activeArea(visibleArea, stableArea)

    private fun viewport(area: Rect? = activeArea()): Viewport? {
        val s = surface ?: return null
        val w = s.width
        val h = s.height
        if (w <= 0 || h <= 0) return null
        val dpi = s.dpi.takeIf { it > 0 } ?: DEFAULT_DPI
        val density = dpi / 160f
        val pr = max(1f, density)
        val fx = area?.exactCenterX()?.toDouble() ?: (w / 2.0)
        val fy = area?.exactCenterY()?.toDouble() ?: (h / 2.0)
        val vis = visibleArea?.takeIf { !it.isEmpty } ?: area
        return Viewport(
            centerX = cx,
            centerY = cy,
            zoom = zoom,
            widthPx = w,
            heightPx = h,
            pixelRatio = pr,
            bearingDeg = bearing,
            pitchDeg = pitch,
            focalX = fx,
            focalY = fy,
            visLeft = (vis?.left ?: 0).toDouble(),
            visTop = (vis?.top ?: 0).toDouble(),
            visRight = (vis?.right ?: w).toDouble(),
            visBottom = (vis?.bottom ?: h).toDouble(),
            tiltDensity = density,
        )
    }

    fun requestRender() {
        if (Looper.myLooper() == Looper.getMainLooper()) postFrame() else main.post { postFrame() }
    }

    private fun canDraw(): Boolean {
        if (released || !sessionActive || renderer == null) return false
        val s = surface ?: return false
        return s.width > 0 && s.height > 0 && s.surface?.isValid == true
    }

    private fun stopFrames() {
        frameQueued = false
        lastFrameMs = null
        lastDrawMs = null
        main.removeCallbacks(frameRunnable)
    }

    private fun postFrame() {
        if (frameQueued || !canDraw()) return
        frameQueued = true
        val elapsed = lastDrawMs?.let { clockMs() - it } ?: 16L
        val delayMs = (16L - elapsed).coerceIn(1L, 16L)
        main.postDelayed(frameRunnable, delayMs)
    }

    private fun renderFrame(now: Long) {
        lastDrawMs = now
        val dt = lastFrameMs?.let { ((now - it) / 1000.0).coerceIn(0.0, 0.1) } ?: 0.016
        val pose = smoother.sample(now)
        var more = pose?.isAnimating == true
        val move = anim
        val t = move?.let { ((now - it.startMs).toDouble() / it.durationMs).coerceIn(0.0, 1.0) } ?: 1.0
        val eased = 1.0 - (1.0 - t).pow(3)
        if (move != null) {
            zoom = move.fromZoom + (move.toZoom - move.fromZoom) * eased
            if (t >= 1.0) anim = null else more = true
        }

        val area = activeArea()
        val center = if (following.value && pose != null) {
            val navMode = activeRoute != null || (lastFix?.speedMps ?: pose.speedMps) >= 2.0f
            val targetZoom = followZoom ?: zoom
            val targetPitch = if (navMode && targetZoom >= 15.2) DRIVING_PITCH else 0f
            if (move == null) zoom = approach(zoom, targetZoom, dt, 0.12, 0.004)
            if (navMode) {
                val heading = pose.headingDeg.toDouble()
                // Ease out the initial offset, so later turns use the pose's heading directly.
                val entry = headingEntry ?: HeadingEntry(now, AngleMath.shortestDeltaDeg(heading, bearing))
                    .also { headingEntry = it }
                val remaining = (1.0 - (now - entry.startMs) / 300.0).coerceIn(0.0, 1.0).pow(3)
                val offset = entry.offsetDeg * remaining
                bearing = AngleMath.normalizeDeg(heading + offset)
                more = more || offset != 0.0
            } else {
                headingEntry = null
            }
            pitch = approach(pitch.toDouble(), targetPitch.toDouble(), dt, 0.075, 0.15).toFloat()
            more = more || zoom != targetZoom || pitch != targetPitch
            followCenter(pose, area)
        } else {
            if (pitch != 0f) {
                pitch = approach(pitch.toDouble(), 0.0, dt, 0.075, 0.15).toFloat()
                if (pitch != 0f) more = true
            }
            move?.fixedCenter
        }
        if (center != null) {
            val from = move?.fromCenter
            if (from != null && t < 1.0) {
                val dx = wrap(center.x - from.x + 0.5) - 0.5
                cx = wrap(from.x + dx * eased)
                cy = from.y + (center.y - from.y) * eased
            } else {
                cx = center.x
                cy = center.y
            }
        }

        if (flingVx * flingVx + flingVy * flingVy > 400.0) {
            panByScreenDelta(flingVx * dt, flingVy * dt)
            val decay = exp(-dt * 3.5)
            flingVx *= decay
            flingVy *= decay
            more = true
        } else {
            flingVx = 0.0
            flingVy = 0.0
        }
        draw(pose, area)
        if (more) {
            lastFrameMs = now
            postFrame()
        } else {
            lastFrameMs = null
            scheduleSave()
        }
    }

    private fun approach(current: Double, target: Double, dt: Double, tau: Double, epsilon: Double): Double =
        if (abs(target - current) <= epsilon) target else current + (target - current) * (1.0 - exp(-dt / tau))

    private fun followCenter(pose: SmoothedPose, area: Rect?): PointD {
        val wx = Mercator.lonToX(pose.lon)
        val wy = Mercator.latToY(pose.lat)
        val height = area?.height() ?: surface?.height ?: 0
        val pixelRatio = max(1f, (surface?.dpi ?: DEFAULT_DPI) / 160f)
        return Viewport.forwardLookCenter(wx, wy, zoom, height, pixelRatio, bearing, 0.16 * pitch / DRIVING_PITCH)
    }

    private fun overlays(pose: SmoothedPose?): MapOverlays {
        val player = pose?.let { PlayerMarker(it.lat, it.lon, it.accuracyM, it.headingDeg, it.speedMps) }
        lastRenderedPlayer = player
        return MapOverlays(
            player = player,
            bookmarks = savedPlaces.map { Bookmark(it.lat, it.lon, it.icon, it.name) },
            searchPin = searchPin,
            route = activeRoute,
            showTraffic = showTraffic,
            roadAlerts = if (showRoadAlerts) roadAlerts else emptyList(),
        )
    }

    private fun draw(pose: SmoothedPose?, area: Rect?) {
        val r = renderer ?: return
        val container = surface ?: return
        val s = container.surface ?: return
        if (!s.isValid) return
        val vp = viewport(area) ?: return
        val canvas = try {
            s.lockCanvas(null)
        } catch (e: IllegalStateException) {
            logDrawFailure(e)
            return
        } catch (e: IllegalArgumentException) {
            logDrawFailure(e)
            return
        }
        try {
            r.draw(canvas, vp, overlays(pose), night)
        } finally {
            try {
                s.unlockCanvasAndPost(canvas)
            } catch (e: IllegalStateException) {
            } catch (e: IllegalArgumentException) {
            }
        }
    }

    private var lastFailureLogMs: Long? = null

    private fun logDrawFailure(e: Exception) {
        val now = clockMs()
        if (lastFailureLogMs?.let { now - it <= 5_000L } != true) {
            lastFailureLogMs = now
            Log.w(TAG, "lockCanvas failed: ${e.javaClass.simpleName}")
        }
    }

    private fun scheduleSave() {
        val cam = camera()
        if (cam == lastPersisted || !cameraLoaded) return
        persistJob?.cancel()
        persistJob = scope.launch {
            delay(1000)
            lastPersisted = cam
            withContext(Dispatchers.IO) { container.mapState.persist(cam) }
        }
    }

    companion object {
        const val MIN_ZOOM = 10.0
        const val MAX_ZOOM = 19.0
        const val FOLLOW_ZOOM = 17.0
        private const val DRIVING_PITCH = 38f
        private const val DEFAULT_DPI = 160
        private const val TAG = "MineMapsCar"
    }
}
