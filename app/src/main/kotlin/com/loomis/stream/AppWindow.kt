package com.loomis.stream

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/** A virtual display plus its 3D window. Texture work happens on the GL thread. */
class AppWindow(
    val app: AppEntry,
    startWide: Boolean,
    private val shell: ShellClient,
    initialDpi: Int = AppWindowProfile.DEFAULT_DPI,
) : Window3D() {
    private val texture = SurfaceTexture(tex)
    val surface = Surface(texture)
    private val frameReady = AtomicBoolean()

    @Volatile var displayId = -1
    var dpi: Int = initialDpi.coerceIn(AppWindowProfile.MIN_DPI, AppWindowProfile.MAX_DPI)
    val launchedAt = SystemClock.uptimeMillis()
    override val title get() = app.label
    private var lastFlip = 0L

    init {
        // An app window only counts as content once its app has actually drawn something.
        hadContent = false
        pixelW = if (startWide) LONG else SHORT
        pixelH = if (startWide) SHORT else LONG
        texture.setDefaultBufferSize(pixelW, pixelH)
        texture.setOnFrameAvailableListener { frameReady.set(true) }
    }

    override fun updateTexture() {
        if (frameReady.getAndSet(false)) {
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
            hasFrame = true
        }
    }

    /** Converts the requested size in meters to pixels; the app re-lays out for the new size. */
    override fun resizeTo(widthM: Float, heightM: Float) {
        val w = pixelsFor(widthM)
        val h = pixelsFor(heightM)
        if (w == pixelW && h == pixelH) return
        pixelW = w
        pixelH = h
        texture.setDefaultBufferSize(pixelW, pixelH)
        shell.call { it.resizeDisplay(displayId, pixelW, pixelH, dpi) }
    }

    /** Updates the virtual display's logical DPI live (160..420). */
    fun applyDpi(newDpi: Int) {
        val d = newDpi.coerceIn(AppWindowProfile.MIN_DPI, AppWindowProfile.MAX_DPI)
        if (d == dpi) return
        dpi = d
        if (displayId >= 0) shell.call { it.resizeDisplay(displayId, pixelW, pixelH, dpi) }
    }

    override fun restorePixels(width: Int, height: Int) {
        if (width == pixelW && height == pixelH) return
        pixelW = width
        pixelH = height
        texture.setDefaultBufferSize(pixelW, pixelH)
    }

    /** The window follows the app's requested orientation; rate-limited so it doesn't flip back and forth. */
    override fun flip(force: Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastFlip < 1200) return false
        lastFlip = now
        pixelW = pixelH.also { pixelH = pixelW }
        texture.setDefaultBufferSize(pixelW, pixelH)
        shell.call { it.resizeDisplay(displayId, pixelW, pixelH, dpi) }
        return true
    }

    private var downTime = 0L
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private var deadZone = 26f

    /** u,v: 0..1 inside the window, from the top-left corner. */
    override fun touchDown(u: Float, v: Float, hand: Boolean) {
        deadZone = if (hand) 44f else 26f
        downTime = SystemClock.uptimeMillis()
        startX = u * pixelW
        startY = v * pixelH
        dragging = false
        send(MotionEvent.ACTION_DOWN, startX, startY)
    }

    override fun touchMove(u: Float, v: Float) {
        val x = u * pixelW
        val y = v * pixelH
        // Natural head jitter must not turn a tap into a scroll.
        if (!dragging) {
            if (hypot(x - startX, y - startY) < deadZone) return
            dragging = true
        }
        send(MotionEvent.ACTION_MOVE, x, y)
        lastX = x
        lastY = y
    }

    private var lastX = 0f
    private var lastY = 0f

    override fun touchUp() = if (dragging) send(MotionEvent.ACTION_UP, lastX, lastY) else send(MotionEvent.ACTION_UP, startX, startY)

    private fun send(action: Int, x: Float, y: Float) {
        shell.call { it.touch(displayId, action, x.coerceIn(0f, pixelW - 1f), y.coerceIn(0f, pixelH - 1f), downTime) }
    }

    override fun scroll(u: Float, v: Float, h: Float, amount: Float) {
        shell.call { it.scroll(displayId, u * pixelW, v * pixelH, h, amount) }
    }

    override fun releaseTexture() {
        surface.release()
        texture.release()
        super.releaseTexture()
    }

    companion object {
        const val DPI = 270
    }
}
