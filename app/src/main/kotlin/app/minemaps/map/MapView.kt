package app.minemaps.map

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import app.minemaps.data.Camera
import app.minemaps.engine.geo.AngleMath
import app.minemaps.engine.geo.GpsFix
import app.minemaps.engine.geo.LocationSmoother
import app.minemaps.engine.geo.Mercator
import app.minemaps.engine.geo.PointD
import app.minemaps.engine.geo.SmoothedPose
import app.minemaps.engine.geo.Viewport
import app.minemaps.engine.routing.RoutePlan
import app.minemaps.engine.routing.RouteTracker
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

class MapView(context: Context, val renderer: MapRenderer) : View(context) {
    var centerX = 0.5
        private set
    var centerY = 0.5
        private set
    var zoom = 3.0
        private set
    var bearing = 0.0
        private set
    var pitch = 0f
        private set

    var overlays: MapOverlays = MapOverlays.EMPTY
        set(value) {
            if (field === value) return
            field = value
            redraw()
        }
    var night: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                redraw()
            }
        }

    var onCameraChanged: ((Camera) -> Unit)? = null
    var onUserMoved: (() -> Unit)? = null
    var onTap: ((Viewport, Float, Float) -> Unit)? = null
    var onLongPress: ((Viewport, Float, Float) -> Unit)? = null

    private val scroller = OverScroller(context)
    private var lastFlingX = 0
    private var lastFlingY = 0
    internal var clockMs: () -> Long = SystemClock::uptimeMillis
    private val smoother = LocationSmoother()
    private var lastPose: SmoothedPose? = null
    private var deviceHeading: Float? = null
    private var routePlan: RoutePlan? = null
    private var following = false
    private var navMode = false
    private var needsRecenter = false
    private var northUp = false
    private var recenter: Recenter? = null

    private var cameraAnimation: Animation? = null
    private var zoomAnimation: Animation? = null
    private var pitchAnimation: Animation? = null
    private var targetZoom: Double? = null
    private var targetPitch = 0f
    private var lastCamera: Camera? = null
    private val easing = DecelerateInterpolator(1.5f)
    private val choreographer = Choreographer.getInstance()
    private var frameScheduled = false
    @Volatile private var paused = false
    @Volatile private var detached = false
    private val suspended: Boolean get() = paused || detached
    private val frameCallback = Choreographer.FrameCallback {
        frameScheduled = false
        if (!suspended) stepFrame(clockMs())
    }

    private class Animation(val startMs: Long, val durationMs: Long, val step: (Float) -> Unit)

    // Let recenter catch up to the moving follow-camera rather than flying to an old fix.
    private class Recenter(val startMs: Long, val dx: Double, val dy: Double, val bearingOffset: Double)
    private var scaling = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private val rotation = RotationGesture(minSpanPx = RotationGesture.MIN_SPAN_DP * resources.displayMetrics.density)
    private var pendingRotation = 0.0

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scaling) return false
                disengageFollow()
                val before = worldAt((e2.x + dx).toDouble(), (e2.y + dy).toDouble())
                placeWorldAt(before.x, before.y, e2.x.toDouble(), e2.y.toDouble())
                cameraChanged()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scaling || following) return false
                lastFlingX = 0
                lastFlingY = 0
                scroller.fling(0, 0, -vx.toInt(), -vy.toInt(), -FLING_RANGE, FLING_RANGE, -FLING_RANGE, FLING_RANGE)
                scheduleFrame()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                disengageFollow()
                zoomAround(e.x, e.y, zoom + 1.0)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke(viewport(), e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                onLongPress?.invoke(viewport(), e.x, e.y)
            }
        },
    )

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaling = true
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                cancelCameraMotion()
                disengageFollow()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val before = worldAt(lastFocusX.toDouble(), lastFocusY.toDouble())
                val factor = detector.scaleFactor.toDouble()
                if (!factor.isFinite() || factor <= 0.0) return true
                if (pendingRotation != 0.0) {
                    bearing = normalizeBearing(bearing - pendingRotation)
                    pendingRotation = 0.0
                }
                zoom = (zoom + ln(factor) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                placeWorldAt(before.x, before.y, detector.focusX.toDouble(), detector.focusY.toDouble())
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                cameraChanged()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
            }
        },
    ).apply { isQuickScaleEnabled = false }

    fun viewport(): Viewport = Viewport(
        centerX, centerY, zoom, max(width, 1), max(height, 1),
        renderer.pixelRatio, bearing, pitch, tiltDensity = renderer.density,
    )

    private fun finite(vararg v: Double) = v.all { it.isFinite() }

    fun setCamera(camera: Camera) {
        val safe = Camera.sanitized(camera.lat, camera.lon, camera.zoom, camera.bearing) ?: return
        setFollowConfig(false, false)
        cancelCameraMotion()
        centerX = Mercator.lonToX(safe.lon)
        centerY = Mercator.latToY(safe.lat)
        zoom = safe.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        bearing = safe.bearing
        cameraChanged()
    }

    fun camera(): Camera = Camera(Mercator.yToLat(centerY), Mercator.xToLon(centerX), zoom, bearing)

    fun requestRedraw() {
        if (!suspended) postInvalidateOnAnimation()
    }

    fun setPaused(paused: Boolean) {
        if (this.paused == paused) return
        this.paused = paused
        if (paused) cancelFrame() else scheduleFrame()
    }

    private fun redraw() {
        if (!suspended) invalidate()
    }

    private fun worldAt(sx: Double, sy: Double): PointD {
        val vp = viewport()
        val flat = vp.inverseTilt(sx, sy)
        return vp.screenToWorld(flat.x, flat.y)
    }

    private fun placeWorldAt(wx: Double, wy: Double, sx: Double, sy: Double) {
        val at = worldAt(sx, sy)
        centerX = wrap(wx + (centerX - at.x))
        centerY = (wy + (centerY - at.y)).coerceIn(0.0, 1.0)
    }

    private fun wrap(x: Double): Double = x - Math.floor(x)

    private fun panBy(dxPx: Double, dyPx: Double) {
        val sx = width / 2.0
        val sy = height / 2.0
        val before = worldAt(sx + dxPx, sy + dyPx)
        placeWorldAt(before.x, before.y, sx, sy)
    }

    private fun cameraChanged() {
        redraw()
        emitCameraChanged()
    }

    private fun emitCameraChanged() {
        val current = camera()
        if (current == lastCamera) return
        lastCamera = current
        onCameraChanged?.invoke(current)
    }

    private fun advanceScroller() {
        if (!scroller.computeScrollOffset()) return
        val dx = scroller.currX - lastFlingX
        val dy = scroller.currY - lastFlingY
        lastFlingX = scroller.currX
        lastFlingY = scroller.currY
        if (dx != 0 || dy != 0) panBy(dx.toDouble(), dy.toDouble())
    }

    fun zoomBy(delta: Double) {
        val target = (targetZoom ?: zoom) + delta
        if (following) setFollowConfig(true, navMode, target)
        else zoomAround(width / 2f, height / 2f, target)
    }

    fun zoomAround(sx: Float, sy: Float, target: Double) {
        if (!finite(sx.toDouble(), sy.toDouble(), target)) return
        setFollowConfig(false, false)
        cancelCameraMotion()
        val focus = worldAt(sx.toDouble(), sy.toDouble())
        startZoom(target, clockMs()) {
            placeWorldAt(focus.x, focus.y, sx.toDouble(), sy.toDouble())
        }
        scheduleFrame()
    }

    fun animateTo(lat: Double, lon: Double, targetZoom: Double = zoom, durationMs: Long = 700L) {
        if (!finite(lat, lon, targetZoom)) return
        setFollowConfig(false, false)
        cancelCameraMotion()
        val x0 = centerX
        val y0 = centerY
        val z0 = zoom
        val lat = lat.coerceIn(-Camera.MAX_LAT, Camera.MAX_LAT)
        val dx = wrap(Mercator.lonToX(lon) - x0 + 0.5) - 0.5
        val dy = Mercator.latToY(lat) - y0
        val z1 = targetZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        cameraAnimation = Animation(clockMs(), durationMs) { f ->
            centerX = wrap(x0 + dx * f)
            centerY = (y0 + dy * f).coerceIn(0.0, 1.0)
            zoom = z0 + (z1 - z0) * f
        }
        scheduleFrame()
    }

    fun animateBearing(to: Double, durationMs: Long = 300L) {
        if (!to.isFinite()) return
        cancelCameraMotion()
        northUp = following
        targetPitch = 0f
        val b0 = bearing
        val p0 = pitch
        val delta = RotationGesture.angleDelta(b0, to)
        cameraAnimation = Animation(clockMs(), durationMs) { f ->
            bearing = normalizeBearing(b0 + delta * f)
            pitch = p0 * (1f - f)
        }
        scheduleFrame()
    }

    private fun normalizeBearing(b: Double): Double = AngleMath.normalizeDeg(b)

    fun follow(lat: Double, lon: Double, navMode: Boolean = false, headingDeg: Float? = null, targetZoom: Double? = null) {
        if (!finite(lat, lon)) return
        val player = overlays.player
        updateLocation(
            lat.coerceIn(-Camera.MAX_LAT, Camera.MAX_LAT), lon.coerceIn(-180.0, 180.0),
            player?.accuracyM ?: 5f, headingDeg ?: player?.bearingDeg,
            player?.speedMps ?: if (navMode) 10f else null,
        )
        setFollowConfig(true, navMode, targetZoom)
    }

    fun setRoutePlan(plan: RoutePlan?) {
        routePlan = plan
    }

    fun updateLocation(
        lat: Double,
        lon: Double,
        accuracyM: Float = 20f,
        bearingDeg: Float? = null,
        speedMps: Float? = null,
        timestampMs: Long = clockMs(),
        routePlan: RoutePlan? = this.routePlan,
    ) {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        val now = clockMs()
        renderer.engine.ensureRoadTile(Mercator.lonToX(lon), Mercator.latToY(lat))
        val fix = GpsFix(lat, lon, accuracyM, bearingDeg, speedMps, timestampMs.takeIf { it > 0 } ?: now)
        smoother.onLocationFix(fix, routePlan, renderer.engine.roadCache, deviceHeading, now)
        if (northUp && cameraAnimation == null) {
            northUp = false
            needsRecenter = true
            updateFollowPitch(now)
        }
        scheduleFrame()
    }

    fun clearLocation() {
        smoother.reset()
        lastPose = null
        recenter = null
        redraw()
    }

    fun updateDeviceHeading(headingDeg: Float?) {
        if (headingDeg == null || !headingDeg.isFinite()) return
        deviceHeading = headingDeg
        val now = clockMs()
        smoother.onDeviceHeading(headingDeg, now)
        if (!suspended && !frameScheduled && smoother.sample(now)?.isAnimating == true) scheduleFrame()
    }

    fun setFollowConfig(following: Boolean, navMode: Boolean, targetZoom: Double? = null) {
        val wasFollowing = this.following
        val wasNavigating = this.navMode
        this.following = following
        this.navMode = following && navMode
        if (!following) {
            if (wasFollowing) cancelCameraMotion()
            needsRecenter = false
            northUp = false
            return
        }
        if (!wasFollowing) {
            cancelCameraMotion()
            needsRecenter = true
        } else if (this.navMode && !wasNavigating) {
            needsRecenter = true
        }
        val now = clockMs()
        if (targetZoom != null && targetZoom.isFinite()) startZoom(targetZoom, now)
        updateFollowPitch(now)
        scheduleFrame()
    }

    private fun updateFollowPitch(now: Long) {
        val desired = if (navMode && !northUp && (targetZoom ?: zoom) >= NAV_TILT_MIN_ZOOM) DRIVING_PITCH else 0f
        if (pitchAnimation != null && targetPitch == desired) return
        targetPitch = desired
        val start = pitch
        pitchAnimation = if (start == desired) null else Animation(now, RECENTER_MS) { f ->
            pitch = start + (desired - start) * f
        }
    }

    private fun startZoom(to: Double, now: Long, keepFocus: () -> Unit = {}) {
        val z = to.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if ((targetZoom ?: zoom) == z) return
        targetZoom = z
        val start = zoom
        zoomAnimation = Animation(now, 250L) { f ->
            zoom = start + (z - start) * f
            keepFocus()
        }
    }

    fun fitBounds(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double, maxZoom: Double = 19.0) {
        if (!finite(minLat, minLon, maxLat, maxLon, maxZoom) || width == 0 || height == 0) return
        val x0 = Mercator.lonToX(minLon)
        val x1 = Mercator.lonToX(maxLon)
        val y0 = Mercator.latToY(maxLat)
        val y1 = Mercator.latToY(minLat)
        val spanX = max(abs(x1 - x0), 1e-9)
        val spanY = max(abs(y1 - y0), 1e-9)
        val px = 256.0 * renderer.pixelRatio
        val zx = ln(width * 0.8 / (px * spanX)) / ln(2.0)
        val zy = ln(height * 0.8 / (px * spanY)) / ln(2.0)
        val z = min(min(zx, zy), maxZoom)
        animateTo(Mercator.yToLat((y0 + y1) / 2), Mercator.xToLon((x0 + x1) / 2), z)
    }

    private fun stepFrame(now: Long) {
        val previous = lastPose
        val pose = smoother.sample(now)
        lastPose = pose
        val trackedPose = pose?.takeIf { following && width > 0 && height > 0 }
        if (trackedPose != null) {
            if (previous != null && !trackedPose.isAnimating &&
                (previous.lat != trackedPose.lat || previous.lon != trackedPose.lon) &&
                RouteTracker.metersBetween(previous.lat, previous.lon, trackedPose.lat, trackedPose.lon) > 200.0
            ) {
                needsRecenter = false
                recenter = null
            } else if (needsRecenter || previous == null) {
                startRecenter(trackedPose, now)
            }
        }
        cameraAnimation = cameraAnimation.advance(now)
        zoomAnimation = zoomAnimation.advance(now)
        if (zoomAnimation == null) targetZoom = null
        pitchAnimation = pitchAnimation.advance(now)
        advanceScroller()
        if (trackedPose != null) alignFollowCamera(trackedPose, now)
        cameraChanged()
        if (pose?.isAnimating == true || cameraAnimation != null || zoomAnimation != null ||
            pitchAnimation != null || (trackedPose != null && recenter != null) || !scroller.isFinished
        ) scheduleFrame()
    }

    private fun startRecenter(pose: SmoothedPose, now: Long) {
        needsRecenter = false
        val finalZoom = targetZoom ?: zoom
        val finalBearing = followBearing(pose)
        val target = followCenter(pose, finalZoom, targetPitch, finalBearing)
        val dx = wrap(target.x - centerX + 0.5) - 0.5
        val viewport = viewport()
        val screen = viewport.worldToScreen(centerX + dx, target.y)
        val off = max(abs(screen.x - width / 2.0), abs(screen.y - height / 2.0))
        if (off > max(width, height) || RouteTracker.metersBetween(
                pose.lat, pose.lon, Mercator.yToLat(centerY), Mercator.xToLon(centerX),
            ) > 250.0
        ) {
            zoom = finalZoom
            pitch = targetPitch
            zoomAnimation = null
            pitchAnimation = null
            recenter = null
            return
        }
        val base = followCenter(pose, zoom, pitch, bearing)
        val offsetX = wrap(centerX - base.x + 0.5) - 0.5
        val offsetB = RotationGesture.angleDelta(finalBearing, bearing)
        val offsetY = centerY - base.y
        val offsetPx = Math.hypot(offsetX, offsetY) * viewport.worldSizePx
        recenter = if (offsetPx >= 2.0 || abs(offsetB) >= 1.2) Recenter(now, offsetX, offsetY, offsetB) else null
    }

    private fun followBearing(pose: SmoothedPose): Double =
        if (navMode && !northUp) pose.headingDeg.toDouble() else bearing

    private fun followCenter(pose: SmoothedPose, zoom: Double, pitch: Float, bearing: Double): PointD =
        Viewport.forwardLookCenter(
            Mercator.lonToX(pose.lon), Mercator.latToY(pose.lat), zoom, height, renderer.pixelRatio,
            bearing, 0.18 * (pitch / DRIVING_PITCH).coerceIn(0f, 1f),
        )

    private fun alignFollowCamera(pose: SmoothedPose, now: Long) {
        val catchUp = recenter
        val remaining = if (catchUp == null) 0f else 1f - easing.getInterpolation(progress(now, catchUp.startMs, RECENTER_MS))
        if (navMode && !northUp) {
            bearing = normalizeBearing(pose.headingDeg.toDouble() + (catchUp?.bearingOffset ?: 0.0) * remaining)
        }
        val center = followCenter(pose, zoom, pitch, bearing)
        centerX = wrap(center.x + (catchUp?.dx ?: 0.0) * remaining)
        centerY = (center.y + (catchUp?.dy ?: 0.0) * remaining).coerceIn(0.0, 1.0)
        if (remaining == 0f) recenter = null
    }

    private fun progress(now: Long, start: Long, duration: Long): Float =
        if (duration <= 0L) 1f else ((now - start).toFloat() / duration).coerceIn(0f, 1f)

    private fun Animation?.advance(now: Long): Animation? {
        if (this == null) return null
        val progress = progress(now, startMs, durationMs)
        step(easing.getInterpolation(progress))
        return takeIf { progress < 1f }
    }

    private fun scheduleFrame() {
        if (suspended || frameScheduled) return
        frameScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun cancelFrame() {
        if (!frameScheduled) return
        frameScheduled = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun cancelCameraMotion() {
        scroller.forceFinished(true)
        cameraAnimation = null
        zoomAnimation = null
        targetZoom = null
        pitchAnimation = null
        recenter = null
    }

    private fun disengageFollow() {
        setFollowConfig(false, false)
        onUserMoved?.invoke()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // GestureDetector calls onDoubleTap before onDown for the second tap.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            if (!following) cancelCameraMotion()
        }
        trackRotation(event)
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount == 2 && pendingRotation != 0.0) {
            disengageFollow()
            val sx = (event.getX(0) + event.getX(1)) / 2.0
            val sy = (event.getY(0) + event.getY(1)) / 2.0
            val before = worldAt(sx, sy)
            bearing = normalizeBearing(bearing - pendingRotation)
            pendingRotation = 0.0
            placeWorldAt(before.x, before.y, sx, sy)
            cameraChanged()
        } else if (!scaleDetector.isInProgress) {
            gestures.onTouchEvent(event)
        }
        return true
    }

    private fun trackRotation(event: MotionEvent) {
        if (event.pointerCount < 2 || event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            rotation.end()
            pendingRotation = 0.0
            return
        }
        if (event.pointerCount > 2) return
        val dx = (event.getX(1) - event.getX(0)).toDouble()
        val dy = (event.getY(1) - event.getY(0)).toDouble()
        val angle = Math.toDegrees(kotlin.math.atan2(dy, dx))
        val span = RotationGesture.span(event.getX(0), event.getY(0), event.getX(1), event.getY(1))
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> rotation.start(angle, span)
            MotionEvent.ACTION_POINTER_UP -> rotation.reanchor(angle, span)
            MotionEvent.ACTION_MOVE -> pendingRotation += rotation.update(angle, span)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scheduleFrame()
    }

    override fun onDraw(canvas: Canvas) {
        // The frame callback aligned the camera using this exact pose.
        val pose = lastPose
        val drawOverlays = if (pose == null) overlays else MapOverlays(
            player = PlayerMarker(pose.lat, pose.lon, pose.accuracyM, pose.headingDeg, pose.speedMps),
            bookmarks = overlays.bookmarks,
            searchPin = overlays.searchPin,
            route = overlays.route,
            showTraffic = overlays.showTraffic,
            roadAlerts = overlays.roadAlerts,
        )
        renderer.draw(canvas, viewport(), drawOverlays, night)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        detached = false
        scheduleFrame()
    }

    override fun onDetachedFromWindow() {
        detached = true
        cancelFrame()
        super.onDetachedFromWindow()
    }

    companion object {
        const val MIN_ZOOM = 3.0
        const val MAX_ZOOM = 21.5
        private const val FLING_RANGE = 100_000_000
        private const val NAV_TILT_MIN_ZOOM = 15.2
        private const val DRIVING_PITCH = 38f
        private const val RECENTER_MS = 450L
    }
}
