package com.loomis.stream

import android.opengl.Matrix
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

class Element(var x: Float, var y: Float, var w: Float, var h: Float, val mode: Int) {
    var z = 0f
    var radius = 0f
    var tex = 0
    /** Front layer of the icon. */
    var front = 0
    var color = floatArrayOf(1f, 1f, 1f, 1f)
    var alpha = 1f
    /** How far it moves toward the viewer when gazed at (meters). */
    var lift = 0f
    /** Extra size at full hover (keycaps rise toward the pointer). */
    var grow = 0f
    var hitPad = 0f
    var blocks = mode == Shaders.GLASS
    var window: Window3D? = null
    var grab = false
    /** Window corner resize handle. */
    var corner = false
    var page = -1
    var onClick: (() -> Unit)? = null
    var onLong: (() -> Unit)? = null
    var hover = 0f
    var press = 0f
    /** Fade-in of this element alone (0..1); the keyboard staggers it so keys appear one after another. */
    var appear = 1f
    /** Extra live fade driven by the panel (0..1): the keyboard's cross glyph fades in with the dot's hover. */
    var fade = 1f
    /** Vertical offset while animating in (panel-local meters; negative = lower). */
    var rise = 0f
    /** Free shader parameter for modes other than KEYCAP (e.g. the keyboard's open progress). */
    var fx = 0f
    /** Hover applied by a parent (the keyboard drives its keycaps from one proximity value). */
    var driven = false
    /** Optional target colour: [color] eases toward it every frame (animated switches and tab highlights). */
    var colorTo: FloatArray? = null
    /** Target x of an element that slides (switch knobs); NaN = the element stays at [x]. */
    var xTarget = Float.NaN
    /** Current animated x of a sliding element (used when [xTarget] is not NaN). */
    var xNow = 0f

    val interactive get() = onClick != null || window != null || grab || corner
}

/**
 * A flat surface in space. Positive yaw is left, positive pitch is up (degrees).
 * UI panels follow the head ([anchor] + direction * [dist]); windows ([free]) stay at a fixed point in the room.
 */
class Panel(var yaw: Float = 0f, var pitch: Float = 0f, var dist: Float, var free: Boolean = false) {
    val elements = ArrayList<Element>()
    val matrix = FloatArray(16)
    var alpha = 0f
    var visible = false
    /** Soft pop-in while appearing: slides forward and down a little and grows into place. */
    var pop = false
    /** Targets for smooth transitions. */
    var targetYaw = yaw
    var targetPitch = pitch
    val pos = FloatArray(3)
    val targetPos = FloatArray(3)
    var scale = 1f
    var targetScale = 1f
    /**
     * Open progress 0..1 of panels that zoom in and out (app windows; 1 for every other panel). It follows a
     * spring in [update]: under-damped on the way in (a small overshoot settles like visionOS), critically
     * damped on the way out.
     */
    var zoom = 1f
    private var zoomV = 0f
    /** True for app windows: open with a spring zoom-in from small, close by zooming out. */
    var zoomAnim = false

    fun add(e: Element): Element = e.also(elements::add)

    /** Keep the gaze highlight from flickering when content is rebuilt, and let animated values continue from what was on screen. */
    fun rebuild(build: () -> Unit) {
        val old = ArrayList(elements)
        elements.clear()
        build()
        if (old.size == elements.size) for (i in old.indices) {
            val e = elements[i]
            val o = old[i]
            e.hover = o.hover
            // A rebuilt switch (flipped) or tab highlight eases from the colour it had a moment ago.
            if (e.colorTo != null) o.color.copyInto(e.color)
            // A rebuilt switch knob continues its slide from where it was.
            if (!e.xTarget.isNaN() && !o.xTarget.isNaN()) e.xNow = o.xNow
        }
    }

    /** Snap to the target without animating. */
    fun settle() {
        yaw = targetYaw
        pitch = targetPitch
        scale = targetScale
        targetPos.copyInto(pos)
        if (zoomAnim) { zoom = if (visible) 1f else 0f; zoomV = 0f }
    }

    /** [dt] (seconds) drives the zoom spring of app windows; the other panels only need [ease]. */
    fun update(ease: Float, anchor: FloatArray, dt: Float = 0f) {
        // Animated elements: sliding switch knobs and colours easing toward their target.
        for (i in elements.indices) {
            val e = elements[i]
            if (!e.xTarget.isNaN()) e.xNow += (e.xTarget - e.xNow) * ease
            val to = e.colorTo
            if (to != null) {
                val c = e.color
                c[0] += (to[0] - c[0]) * ease; c[1] += (to[1] - c[1]) * ease
                c[2] += (to[2] - c[2]) * ease; c[3] += (to[3] - c[3]) * ease
            }
        }
        // Rotate along the shortest path.
        yaw += (((targetYaw - yaw + 540f) % 360f + 360f) % 360f - 180f) * ease
        pitch += (targetPitch - pitch) * ease
        scale += (targetScale - scale) * ease
        val show = if (visible) 1f else 0f
        if (zoomAnim) {
            // App windows: quicker fade, and a spring for the zoom (fixed short substeps keep it stable on slow frames).
            alpha += (show - alpha) * (1f - exp(-dt * (if (visible) 13f else 17f)))
            var left = dt.coerceIn(0f, 0.05f)
            while (left > 0f) {
                val h = if (left > 0.008f) 0.008f else left
                left -= h
                val c = if (show > zoom) ZOOM_C_OPEN else ZOOM_C_CLOSE
                zoomV += ((show - zoom) * ZOOM_K - zoomV * c) * h
                zoom += zoomV * h
            }
            if (show == 1f && abs(zoom - 1f) < 0.0008f && abs(zoomV) < 0.01f) { zoom = 1f; zoomV = 0f }
            if (show == 0f && zoom < 0.0008f) { zoom = 0f; zoomV = 0f }
        } else alpha += (show - alpha) * ease
        if (visible && alpha > 0.995f) alpha = 1f
        if (free) for (i in 0..2) pos[i] += (targetPos[i] - pos[i]) * ease
        else {
            direction(yaw, pitch, pos)
            for (i in 0..2) pos[i] = anchor[i] + pos[i] * dist
        }
        Matrix.setIdentityM(matrix, 0)
        Matrix.translateM(matrix, 0, pos[0], pos[1], pos[2])
        Matrix.rotateM(matrix, 0, yaw, 0f, 1f, 0f)
        Matrix.rotateM(matrix, 0, pitch, 1f, 0f, 0f)
        var sc = scale
        if (zoomAnim) {
            // App window: grows from 62 % and slides forward and up into place while the spring settles.
            val z = zoom
            Matrix.translateM(matrix, 0, 0f, -0.035f * (1f - z), -0.12f * (1f - z))
            sc *= 0.62f + 0.38f * z
        } else {
            // Slides forward slightly while appearing. Pop panels use a quadratic ease-out (quick start, soft
            // landing) and settle from a touch lower and smaller, so opening and closing feel springy.
            val away = 1f - alpha
            val settle = if (pop) away * away else away
            Matrix.translateM(matrix, 0, 0f, -0.05f * settle, -0.25f * settle)
            if (pop) sc *= 1f - 0.07f * settle
        }
        Matrix.scaleM(matrix, 0, sc, sc, sc)
    }

    /** Where the ray hits the panel plane (x, y within the panel and distance along the ray); false if behind. */
    fun intersect(origin: FloatArray, dir: FloatArray, out: FloatArray): Boolean =
        intersectSurface(origin, dir, 0f, 0f, 0f, out)

    /**
     * Same as [intersect], but supports cylindrically curved windows ([curve] in 0..1, matching [WindowCurveMath]).
     * Falls back seamlessly to the flat plane when [curve] <= 0.005f.
     */
    fun intersectSurface(origin: FloatArray, dir: FloatArray, width: Float, height: Float, curve: Float, out: FloatArray): Boolean {
        val k = sqrt(matrix[0] * matrix[0] + matrix[1] * matrix[1] + matrix[2] * matrix[2])
        if (k < 0.0001f) return false
        val s = k * k
        val x = origin[0] - matrix[12]
        val y = origin[1] - matrix[13]
        val z = origin[2] - matrix[14]
        fun local(c: Int, a: Float, b: Float, d: Float) = (matrix[c] * a + matrix[c + 1] * b + matrix[c + 2] * d) / s
        val ox = local(0, x, y, z)
        val oy = local(4, x, y, z)
        val oz = local(8, x, y, z)
        val dx = local(0, dir[0], dir[1], dir[2])
        val dy = local(4, dir[0], dir[1], dir[2])
        val dz = local(8, dir[0], dir[1], dir[2])
        if (curve > 0.005f && width > 0.001f) {
            return WindowCurveMath.intersect(ox, oy, oz, dx, dy, dz, width, height, curve, out)
        }
        if (dz * k > -0.05f) return false
        val t = -oz / dz
        if (t <= 0f) return false
        out[0] = ox + dx * t
        out[1] = oy + dy * t
        out[2] = t
        return true
    }

    companion object {
        /** Zoom spring: stiffness 300, opening damping 20 (about 11 % overshoot), closing damping 34.6 (no bounce). */
        private const val ZOOM_K = 300f
        private const val ZOOM_C_OPEN = 20f
        private const val ZOOM_C_CLOSE = 34.6f

        fun direction(yaw: Float, pitch: Float, out: FloatArray) {
            val a = Math.toRadians(yaw.toDouble())
            val b = Math.toRadians(pitch.toDouble())
            out[0] = (-Math.sin(a) * Math.cos(b)).toFloat()
            out[1] = Math.sin(b).toFloat()
            out[2] = (-Math.cos(a) * Math.cos(b)).toFloat()
        }
    }
}
