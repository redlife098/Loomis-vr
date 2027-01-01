package com.loomis.stream

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Pure-Kotlin gesture tuning, inertia scrolling, and two-hand pinch resize/rotate math.
 * Zero Android dependencies so every edge case is unit-tested.
 */
data class GestureParams(
    val pinchClose: Float = 0.34f,
    val pinchOpen: Float = 0.48f,
    val tapFire: Float = FingerTap.FIRE,
    val tapRelease: Float = FingerTap.RELEASE,
    val tapArm: Float = FingerTap.ARM,
    val dwellSeconds: Float = 1.1f,
    val handSensitivity: Float = 1.0f,
    val inertiaEnabled: Boolean = true,
    val twoHandEnabled: Boolean = true,
    val airDragEnabled: Boolean = false,
) {
    fun clamped(): GestureParams {
        val close = pinchClose.coerceIn(0.20f, 0.48f)
        val open = pinchOpen.coerceIn(close + 0.06f, 0.68f)
        val fire = tapFire.coerceIn(0.015f, 0.065f)
        val release = tapRelease.coerceIn(fire + 0.010f, 0.095f)
        val arm = tapArm.coerceIn(release + 0.010f, 0.140f)
        return copy(
            pinchClose = close,
            pinchOpen = open,
            tapFire = fire,
            tapRelease = release,
            tapArm = arm,
            dwellSeconds = dwellSeconds.coerceIn(0.5f, 2.5f),
            handSensitivity = handSensitivity.coerceIn(0.6f, 1.8f),
        )
    }
}

/**
 * Smooth momentum scrolling after a drag/scroll gesture releases.
 * Works in normalized window scroll units (positive v = scroll up, matching MotionEvent.AXIS_VSCROLL).
 */
class InertiaScroller {
    var vx = 0f
        private set
    var vy = 0f
        private set
    val active get() = hypot(vx, vy) > STOP_EPS

    private var lastX = 0f
    private var lastY = 0f
    private var tracking = false

    fun begin(x: Float, y: Float) {
        lastX = x
        lastY = y
        vx = 0f
        vy = 0f
        tracking = true
    }

    /** Records a sample while dragging; [dt] is seconds since the previous sample. */
    fun sample(x: Float, y: Float, dt: Float) {
        if (!tracking) {
            begin(x, y)
            return
        }
        val d = dt.coerceIn(0.004f, 0.1f)
        val ivx = ((x - lastX) / d).coerceIn(-MAX_VEL, MAX_VEL)
        val ivy = ((y - lastY) / d).coerceIn(-MAX_VEL, MAX_VEL)
        val blend = 0.35f
        vx = vx * (1f - blend) + ivx * blend
        vy = vy * (1f - blend) + ivy * blend
        lastX = x
        lastY = y
    }

    /** Adds an impulse (e.g., wheel scroll event). */
    fun impulse(dx: Float, dy: Float) {
        vx = (vx + dx * IMPULSE_GAIN).coerceIn(-MAX_VEL, MAX_VEL)
        vy = (vy + dy * IMPULSE_GAIN).coerceIn(-MAX_VEL, MAX_VEL)
    }

    fun release() {
        tracking = false
        if (hypot(vx, vy) < START_EPS) {
            vx = 0f
            vy = 0f
        }
    }

    fun stop() {
        tracking = false
        vx = 0f
        vy = 0f
    }

    /**
     * Advances inertia by [dt] seconds and writes (dx, dy) step into [out].
     * Returns true when a non-zero scroll step was produced.
     */
    fun step(dt: Float, out: FloatArray): Boolean {
        if (tracking || !active) {
            out[0] = 0f
            out[1] = 0f
            return false
        }
        val d = dt.coerceIn(0.001f, 0.05f)
        out[0] = vx * d
        out[1] = vy * d
        val decay = exp(-FRICTION * d)
        vx *= decay
        vy *= decay
        if (hypot(vx, vy) <= STOP_EPS) {
            vx = 0f
            vy = 0f
        }
        return out[0] != 0f || out[1] != 0f
    }

    companion object {
        const val FRICTION = 5.2f
        const val START_EPS = 0.25f
        const val STOP_EPS = 0.03f
        const val MAX_VEL = 18f
        const val IMPULSE_GAIN = 2.5f
    }
}

/**
 * Computes window scale, yaw, and midpoint shifts when both hands are pinched simultaneously.
 * Coordinates (x1, y1), (x2, y2) are view-angle tangents.
 */
class TwoHandTransform {
    data class Output(val scaleFactor: Float, val deltaYawDeg: Float, val midX: Float, val midY: Float)

    var active = false
        private set
    private var startSpan = 0f
    private var startAngle = 0f
    private var startMidX = 0f
    private var startMidY = 0f
    private var baseSize = 1f
    private var baseYaw = 0f

    fun start(x1: Float, y1: Float, x2: Float, y2: Float, currentSize: Float, currentYaw: Float): Boolean {
        val span = hypot(x2 - x1, y2 - y1)
        if (span < MIN_SPAN) return false
        startSpan = span
        startAngle = atan2(y2 - y1, x2 - x1)
        startMidX = (x1 + x2) * 0.5f
        startMidY = (y1 + y2) * 0.5f
        baseSize = currentSize
        baseYaw = currentYaw
        active = true
        return true
    }

    /** Returns updated size multiplier, delta yaw (degrees), and midpoint tangent shift from start. */
    fun update(x1: Float, y1: Float, x2: Float, y2: Float): Output? {
        if (!active) return null
        val span = hypot(x2 - x1, y2 - y1).coerceAtLeast(MIN_SPAN * 0.5f)
        val rawScale = (span / startSpan).coerceIn(0.45f, 2.6f)
        val ang = atan2(y2 - y1, x2 - x1)
        var dRad = ang - startAngle
        while (dRad > PI) dRad -= (2.0 * PI).toFloat()
        while (dRad < -PI) dRad += (2.0 * PI).toFloat()
        val dDeg = (dRad * 180.0 / PI).toFloat()
        val midX = (x1 + x2) * 0.5f - startMidX
        val midY = (y1 + y2) * 0.5f - startMidY
        return Output(rawScale, dDeg, midX, midY)
    }

    /** Target size relative to the window size captured in [start]. */
    fun targetSize(scaleFactor: Float): Float = (baseSize * scaleFactor).coerceIn(AppWindowProfile.MIN_SIZE, AppWindowProfile.MAX_SIZE)

    /** Target yaw relative to [start], with gentle snap to 0 degrees when close to straight ahead. */
    fun targetYaw(deltaYawDeg: Float, snapDeadZone: Float = 0f): Float {
        val y = baseYaw + deltaYawDeg
        return if (snapDeadZone > 0f && abs(y) < snapDeadZone) 0f else y
    }

    fun reset() {
        active = false
    }

    companion object {
        const val MIN_SPAN = 0.08f
    }
}
