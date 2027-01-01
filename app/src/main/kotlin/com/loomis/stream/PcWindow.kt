package com.loomis.stream

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The PC screen as a floating window. The picture arrives as H.264 over the local network
 * (see [PcStream]) and lands in the same kind of external texture app windows use.
 * GL thread only; worker callbacks are posted back to the GL thread through [post].
 */
class PcWindow(
    private val host: String,
    private val port: Int,
    private val post: (() -> Unit) -> Unit,
    var interactive: Boolean = true,
) : Window3D() {
    private val texture = SurfaceTexture(tex)
    private val surface = Surface(texture)
    private val frameReady = AtomicBoolean()
    private var client: PcStream? = null
    /** Bumped whenever a connection is stopped, so late callbacks from an old worker are ignored. */
    private var generation = 0
    private var resized = false
    private var active = false
    /** When true, primary clicks/taps on the PC window send right-click instead of left-click. */
    var rightClickMode = false
    private var pointerButtonDown = -1
    private var lastMoveAt = 0L
    @Volatile private var state = PcStream.State.CONNECTING
    @Volatile private var detail = "Not connected"
    /** Counts failed connection attempts, so the UI can tell a new failure from an old one. */
    var failures = 0
        private set
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile var statsFps = 0
        private set
    @Volatile var statsDropped = 0
        private set
    @Volatile var statsDecodeMs = 0
        private set
    @Volatile var statsDecodeMaxMs = 0
        private set
    private var lastU = 0.5f
    private var lastV = 0.5f

    /** Called on the GL thread whenever the connection state or the video size changes. */
    var onChanged: (() -> Unit)? = null

    override val title get() = "PC screen"
    val status get() = detail
    val streaming get() = state == PcStream.State.STREAMING
    val videoWidth get() = videoW
    val videoHeight get() = videoH

    init {
        texture.setOnFrameAvailableListener { frameReady.set(true) }
    }

    override fun updateTexture() {
        if (frameReady.getAndSet(false)) {
            try {
                texture.updateTexImage()
                texture.getTransformMatrix(texMatrix)
                hasFrame = true
            } catch (e: RuntimeException) {
                Log.w("Loomis", "pc screen texture", e)
            }
        }
    }

    /** The stream's aspect ratio is fixed by the PC, so the corner drag scales the window using its width. */
    override fun resizeTo(widthM: Float, heightM: Float) {
        size = (widthM / (pixelW * METERS_PER_PX)).coerceIn(0.5f, 2.5f)
    }

    override fun consumeResize(): Boolean = resized.also { resized = false }

    /** Starts receiving while VR is visible; stops when VR goes to the background so nothing runs behind it. */
    fun setActive(on: Boolean) {
        if (closed || on == active) return
        active = on
        // On pause, wait briefly for the worker to let go of the surface before a later resume can reuse it.
        if (on) startStream() else stop(join = true, reset = true)
    }

    /** Drops the current connection and connects again (applies interactive toggle changes too). */
    fun reconnect() {
        if (closed) return
        stop(join = true, reset = false)
        if (active) startStream()
    }

    /** Sends a remote mouse move onto the captured monitor (normalized 0..1). */
    fun sendMouseMove(u: Float, v: Float) {
        if (!interactive) return
        lastU = u.coerceIn(0f, 1f)
        lastV = v.coerceIn(0f, 1f)
        client?.sendControl(PcControlCodec.mouseMove(lastU, lastV))
    }

    /** Sends a relative trackpad cursor delta onto the PC monitor. */
    fun sendRelativeMove(du: Float, dv: Float) {
        sendMouseMove(lastU + du, lastV + dv)
    }

    fun sendMouseButton(button: Int, down: Boolean, u: Float = lastU, v: Float = lastV) {
        if (!interactive) return
        lastU = u.coerceIn(0f, 1f)
        lastV = v.coerceIn(0f, 1f)
        client?.sendControl(PcControlCodec.mouseButton(button, down, lastU, lastV))
    }

    fun sendKey(down: Boolean, keyCode: Int, metaState: Int = 0): Boolean {
        if (!interactive || client == null) return false
        client?.sendControl(PcControlCodec.key(down, keyCode, metaState))
        return true
    }

    fun switchMonitor(monitorIndex: Int) {
        if (!interactive) return
        client?.sendControl(PcControlCodec.switchMonitor(monitorIndex))
    }

    fun applyQuality(preset: PcStreamProtocol.QualityPreset) {
        if (!interactive) return
        client?.sendControl(PcControlCodec.setQuality(preset.fps, preset.maxWidth, preset.maxHeight, preset.avgMbpsX10, preset.maxMbpsX10))
    }

    fun requestKeyframe() {
        if (!interactive) return
        client?.sendControl(PcControlCodec.requestKeyframe())
    }

    override fun touchDown(u: Float, v: Float, hand: Boolean) {
        if (!interactive) return
        val btn = if (rightClickMode) PcStreamProtocol.BUTTON_RIGHT else PcStreamProtocol.BUTTON_LEFT
        pointerButtonDown = btn
        lastMoveAt = android.os.SystemClock.uptimeMillis()
        sendMouseButton(btn, true, u, v)
    }

    override fun touchMove(u: Float, v: Float) {
        if (!interactive) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMoveAt < 12L) return
        lastMoveAt = now
        sendMouseMove(u, v)
    }

    override fun touchUp() {
        if (!interactive) return
        val btn = if (pointerButtonDown >= 0) pointerButtonDown else PcStreamProtocol.BUTTON_LEFT
        pointerButtonDown = -1
        sendMouseButton(btn, false, lastU, lastV)
        // One-shot right click returns cleanly to left click for the next tap.
        if (rightClickMode) {
            rightClickMode = false
            onChanged?.invoke()
        }
    }

    override fun scroll(u: Float, v: Float, h: Float, amount: Float) {
        if (!interactive) return
        lastU = u.coerceIn(0f, 1f)
        lastV = v.coerceIn(0f, 1f)
        client?.sendControl(PcControlCodec.mouseScroll(h, amount, lastU, lastV))
    }

    private fun startStream() {
        if (host.isEmpty()) {
            state = PcStream.State.FAILED
            detail = "No PC address. Set it on the start screen"
            onChanged?.invoke()
            return
        }
        if (client != null) return
        frameReady.set(false)
        hasFrame = false
        val id = ++generation
        state = PcStream.State.CONNECTING
        detail = if (PcStreamProtocol.isUsb(host)) "Connecting over USB cable" else "Connecting to $host:$port"
        videoW = 0
        videoH = 0
        val stream = PcStream(host, port, surface, object : PcStream.Listener {
            override fun onState(state: PcStream.State, detail: String) = post {
                if (closed || id != generation) return@post
                if (state == PcStream.State.FAILED && this@PcWindow.state != PcStream.State.FAILED) failures++
                this@PcWindow.state = state
                this@PcWindow.detail = detail
                onChanged?.invoke()
            }

            override fun onVideoSize(width: Int, height: Int) = post {
                if (closed || id != generation) return@post
                if (width == videoW && height == videoH) return@post
                videoW = width
                videoH = height
                runCatching { texture.setDefaultBufferSize(width, height) }
                val (lw, lh) = PcStreamProtocol.logicalSize(width, height)
                if (lw != pixelW || lh != pixelH) {
                    pixelW = lw
                    pixelH = lh
                    resized = true
                }
                onChanged?.invoke()
            }

            override fun onStats(fps: Int, dropped: Int, decodeAvgMs: Int, decodeMaxMs: Int) {
                if (closed || id != generation) return
                statsFps = fps
                statsDropped = dropped
                statsDecodeMs = decodeAvgMs
                statsDecodeMaxMs = decodeMaxMs
            }
        }, interactive = interactive)
        client = stream
        stream.start()
        onChanged?.invoke()
    }

    private fun stop(join: Boolean, reset: Boolean) {
        generation++
        val c = client
        client = null
        if (c != null) {
            if (join) c.stopAndWait() else c.stop()
        }
        if (reset) {
            frameReady.set(false)
            hasFrame = false
            state = PcStream.State.CONNECTING
            detail = "Paused"
        }
    }

    override fun releaseTexture() {
        stop(join = true, reset = false)
        texture.setOnFrameAvailableListener(null)
        surface.release()
        texture.release()
        super.releaseTexture()
    }
}
