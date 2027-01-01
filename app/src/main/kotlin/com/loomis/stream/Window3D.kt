package com.loomis.stream

/**
 * A window floating in the room. It owns an external texture and the placement state;
 * app windows and the PC screen window differ only in where the texture comes from and what touches do.
 */
abstract class Window3D {
    // App windows zoom in with a spring when they open and zoom out when they close (see Panel.zoomAnim).
    val panel = Panel(dist = 2f, free = true).apply { pop = true; zoomAnim = true; zoom = 0f }
    val tex = Gl.externalTexture()
    val texMatrix = FloatArray(16)
    var closed = false
    var hasFrame = false
        protected set
    /** False until the window has shown real content (an app that never draws is closed again). */
    var hadContent = true
    var size = 1f
    /** Window opacity (0.35..1.0); lets room/environment show behind active windows. */
    var opacity = 1f
    /** Cylindrical curvature factor (0 = flat, 1 = curved wrap ~60 deg). */
    var curve = 0f
    /** True once the window has been placed in the room: recentering, room scanning and closing other windows never move it. */
    var pinned = false
    /** Distance when placed (meters). */
    var distance = 2f
    /** Size shown while dragging the corner, until released (meters). */
    var preview: FloatArray? = null
    /**
     * What the window is anchored to in the room, set by Scene.place(): [ANCHOR_NONE] floats freely,
     * [ANCHOR_WALL] keeps its back against a scanned wall, [ANCHOR_TOP] stands with its bottom edge on a
     * floor, table or desk top. Anchored windows never drift off their surface: dragging slides them along it
     * and pushing makes them bigger or smaller instead of moving them away.
     */
    var anchor = ANCHOR_NONE
    /** The point on the anchored surface under the window center (scene meters). */
    val anchorPoint = FloatArray(3)
    /** Height of the surface a standing window rests on (scene meters, y of [anchorPoint]). */
    val anchorY get() = anchorPoint[1]
    /** Scale when the window was anchored: pushing scales relative to it. */
    var anchorScale = 1f
    /** Face direction of the wall a [ANCHOR_WALL] window is attached to (unit, scene space). */
    val anchorNormal = FloatArray(3)

    /** Logical pixel size: turns meters into the panel's width and height. */
    var pixelW = LONG
        protected set
    var pixelH = SHORT
        protected set
    val wide get() = pixelW > pixelH
    val width get() = preview?.get(0) ?: (pixelW * METERS_PER_PX * size)
    val height get() = preview?.get(1) ?: (pixelH * METERS_PER_PX * size)

    /** Title under the icon while the window has no picture yet. */
    abstract val title: String

    /** GL thread: pulls the newest frame into [tex]. */
    abstract fun updateTexture()

    /** Converts a requested size in meters into the window's pixel size. */
    abstract fun resizeTo(widthM: Float, heightM: Float)

    /** Closest size within limits (meters). */
    fun clampMeters(m: Float) = pixelsFor(m) * METERS_PER_PX * size

    protected fun pixelsFor(m: Float) = ((m / (METERS_PER_PX * size)).toInt().coerceIn(MIN_PX, MAX_PX) / 2) * 2

    /** True once after the logical size changed, so the window's panel can be rebuilt. */
    open fun consumeResize(): Boolean = false

    /** Restores the logical size a window had when it was saved (before its app has drawn anything). */
    open fun restorePixels(width: Int, height: Int) {}

    /** Rotates the content (app windows follow their app's orientation); false if nothing changed. */
    open fun flip(force: Boolean): Boolean = false

    /** u,v: 0..1 inside the window, from the top-left corner. */
    open fun touchDown(u: Float, v: Float, hand: Boolean) {}
    open fun touchMove(u: Float, v: Float) {}
    open fun touchUp() {}
    open fun scroll(u: Float, v: Float, h: Float, amount: Float) {}

    open fun releaseTexture() = Gl.delete(tex)

    companion object {
        const val LONG = 1200
        const val SHORT = 720
        const val METERS_PER_PX = 0.00132f
        const val MIN_PX = 400
        const val MAX_PX = 2000
        const val ANCHOR_NONE = 0
        const val ANCHOR_WALL = 1
        const val ANCHOR_TOP = 2
    }
}
