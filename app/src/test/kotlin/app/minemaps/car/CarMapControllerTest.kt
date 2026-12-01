package app.minemaps.car

import app.minemaps.data.Camera
import app.minemaps.e2e.CarE2eSession
import app.minemaps.e2e.E2eTestEnv
import app.minemaps.engine.geo.AngleMath
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CarMapControllerTest {
    private lateinit var env: E2eTestEnv
    private lateinit var car: CarE2eSession

    @Before
    fun setUp() {
        env = E2eTestEnv().apply { setUp() }
        val container = env.createContainer(initialCamera = Camera(LAT, LON, 17.0), dynamicDrivingZoom = false)
        car = CarE2eSession(env, container, emptyMap(), widthPx = 640, heightPx = 480)
        car.injectGps(LAT, LON, 0f, 12f)
        env.stepVirtualMs(600L)
    }

    @After
    fun tearDown() {
        if (::car.isInitialized) car.close()
        env.tearDown()
    }

    @Test
    fun arrowRemainsAlignedWithHeadingUpCameraThroughTurn() {
        val start = car.surface.frames.size
        car.injectGps(LAT, LON, 70f, 12f)
        env.stepVirtualMs(500L)
        val turn = car.surface.frames.drop(start)
        assertTrue(turn.size >= 10)
        for (frame in turn) {
            val rotation = assertNotNull(frame.arrow).screenRotDeg
            assertEquals(0f, AngleMath.shortestDeltaDeg(0f, rotation), 0.1f)
        }

        car.controller.onScroll(10f, 0f)
        car.injectGps(LAT, LON, 0f, 12f)
        env.stepVirtualMs(500L)
        // Panning retains the map's 70° bearing while the player turns back north.
        val rotation = assertNotNull(car.surface.frames.last().arrow).screenRotDeg
        assertEquals(-70f, AngleMath.shortestDeltaDeg(0f, rotation), 0.1f)
    }

    @Test
    fun teleportInterruptsActiveRecenter() {
        val centerX = car.stableArea.exactCenterX()
        car.controller.onScroll(110f, 0f)
        env.stepVirtualMs(16L)
        car.controller.recenter()
        env.stepVirtualMs(48L)
        assertTrue(abs(assertNotNull(car.surface.frames.last().arrow).screenX - centerX) > 20f)

        val start = car.surface.frames.size
        car.injectGps(LAT + 0.014, LON, 0f, 12f)
        env.stepVirtualMs(16L)
        val arrow = assertNotNull(car.surface.frames.drop(start).firstOrNull()?.arrow)
        assertEquals(centerX, arrow.screenX, 1f)
        assertTrue(arrow.screenY in car.stableArea.exactCenterY()..car.stableArea.bottom.toFloat())
    }

    private companion object {
        const val LAT = 48.8566
        const val LON = 2.3522
    }
}
