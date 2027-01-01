package com.loomis.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureEngineTest {
    @Test fun gestureParamsMaintainValidOrdering() {
        val p = GestureParams(
            pinchClose = 0.48f,
            pinchOpen = 0.20f,
            tapFire = 0.060f,
            tapRelease = 0.030f,
            tapArm = 0.040f,
            dwellSeconds = 0.1f,
            handSensitivity = 5f,
        ).clamped()
        assertTrue(p.pinchOpen >= p.pinchClose + 0.06f)
        assertTrue(p.tapRelease >= p.tapFire + 0.01f)
        assertTrue(p.tapArm >= p.tapRelease + 0.01f)
        assertEquals(0.5f, p.dwellSeconds, 1e-5f)
        assertEquals(1.8f, p.handSensitivity, 1e-5f)
    }

    @Test fun inertiaScrollDecaysSmoothlyAndStops() {
        val sc = InertiaScroller()
        val out = FloatArray(2)
        sc.begin(0f, 0f)
        repeat(5) { i -> sc.sample(0f, (i + 1) * 0.05f, 0.016f) }
        sc.release()
        assertTrue(sc.active)
        assertTrue(sc.step(0.016f, out))
        assertTrue(out[1] > 0f)
        val first = out[1]
        assertTrue(sc.step(0.016f, out))
        assertTrue(out[1] < first)
        sc.stop()
        assertFalse(sc.active)
        assertFalse(sc.step(0.016f, out))
    }

    @Test fun inertiaImpulseWorksWithoutDrag() {
        val sc = InertiaScroller()
        val out = FloatArray(2)
        sc.impulse(0f, 2f)
        assertTrue(sc.active)
        assertTrue(sc.step(0.016f, out))
        assertTrue(out[1] > 0f)
    }

    @Test fun twoHandTransformScalesAndRotates() {
        val th = TwoHandTransform()
        assertFalse(th.start(0f, 0f, 0.01f, 0f, 1f, 0f)) // span too small
        assertTrue(th.start(-0.2f, 0f, 0.2f, 0f, 1.0f, 10f))
        val out = th.update(-0.4f, 0f, 0.4f, 0f)
        assertNotNull(out)
        assertEquals(2.0f, out!!.scaleFactor, 1e-4f)
        assertEquals(2.0f, th.targetSize(out.scaleFactor), 1e-4f)
        assertEquals(0f, out.deltaYawDeg, 1e-3f)
        assertEquals(10f, th.targetYaw(out.deltaYawDeg), 1e-3f)

        // Snap deadzone pulls near-zero yaw cleanly to 0 degrees.
        assertEquals(0f, th.targetYaw(-8f, snapDeadZone = 4f), 1e-3f)
        th.reset()
        assertFalse(th.active)
    }

    @Test fun pinchDetectorRespectsCustomThresholds() {
        var clicks = 0
        val det = PinchDetector(object : PinchDetector.Sink {
            override fun onHand(tips: FloatArray, closeness: Float, depth: Float, palm: Float) = Unit
            override fun onPinchDown() { clicks++ }
            override fun onPinchUp() = Unit
            override fun onHandLost() = Unit
        })
        det.setThresholds(close = 0.45f, open = 0.58f)
        val tips = FloatArray(10)
        // gap = 0.40 wouldn't trigger default 0.34, but triggers custom 0.45!
        det.update(tips, 0.40f, 0.5f)
        det.update(tips, 0.40f, 0.5f)
        assertEquals(1, clicks)
    }

    @Test fun fingerTapRespectsConfiguredDepths() {
        val f = FingerTap()
        f.configure(fire = 0.055f, release = 0.075f, arm = 0.095f, cooldown = 0.05f)
        assertFalse(f.update(0.016f, true, 0.12f))
        assertTrue(f.armed)
        assertTrue(f.update(0.016f, true, 0.050f))
        assertTrue(f.down)
    }
}
