package com.loomis.stream

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * Receives the PC's H.264 stream over the local network and decodes it straight into [surface]
 * (the window's SurfaceTexture) with the phone's hardware decoder. One worker thread handles the
 * socket and the decoder; nothing is queued in between, so a slow frame never piles up behind older ones.
 * When a connection that was already showing the picture drops (Wi-Fi hiccup, the PC re-opening its end,
 * the USB cable unplugged) it is retried for a while, so the stream comes back without tapping reconnect.
 * A connection that goes silent while streaming is treated the same way instead of freezing forever.
 */
class PcStream(
    private val host: String,
    private val port: Int,
    private val surface: Surface,
    private val listener: Listener,
    private val interactive: Boolean = true,
) {
    /** Address "usb": the connection runs through the phone's localhost and `adb reverse` on the PC. */
    private val usb = PcStreamProtocol.isUsb(host)

    interface Listener {
        /** Worker thread. */
        fun onState(state: State, detail: String)
        /** Worker thread. Logical stream size in pixels, once known. */
        fun onVideoSize(width: Int, height: Int)
        /** Worker thread. Periodic stream stats (every ~2s). */
        fun onStats(fps: Int, dropped: Int, decodeAvgMs: Int, decodeMaxMs: Int) {}
    }

    enum class State { CONNECTING, STREAMING, FAILED }

    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null
    @Volatile private var codec: MediaCodec? = null
    private val outQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(128)
    @Volatile private var writerThread: Thread? = null
    private val thread = Thread(::run, "pc-stream").apply { isDaemon = true }
    private val info = MediaCodec.BufferInfo()
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var badSps = false
    // Stats for the 2-second log line (same "Loomis" tag as the VR frame rate), to tell a network problem
    // from a phone problem when the picture is not smooth.
    private var frames = 0
    private var dropped = 0
    private var latencySumUs = 0L
    private var latencyMaxUs = 0L
    private var statSince = System.nanoTime()

    fun start() {
        thread.start()
    }

    /** Any thread. Queues a VSC2 control frame to send to the PC without blocking the GL thread. */
    fun sendControl(frame: ByteArray) {
        if (!interactive || stopped) return
        if (frame.isEmpty()) return
        if (!outQueue.offer(frame)) {
            // Drop oldest move/scroll frame under heavy load so clicks/keys stay responsive.
            outQueue.poll()
            outQueue.offer(frame)
        }
    }

    /** Any thread. Closes the socket and stops decoding; the worker then exits. */
    fun stop() {
        stopped = true
        outQueue.clear()
        runCatching { writerThread?.interrupt() }
        runCatching { socket?.close() }
        runCatching { codec?.stop() }
        // Wakes the worker from the pause between connection attempts so it exits right away.
        runCatching { thread.interrupt() }
    }

    /** Stops and waits briefly for the worker to let go of [surface]. */
    fun stopAndWait(millis: Long = 400) {
        stop()
        runCatching { thread.join(millis) }
    }

    private fun run() {
        // Slightly above normal app threads so socket reads and decoder calls are not held up by other work.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        var reconnecting = false
        try {
            while (!stopped) {
                // Why the current connection ended; stays null when the stream was stopped from outside.
                var failure: String? = null
                try {
                    listener.onState(
                        State.CONNECTING,
                        when {
                            usb && reconnecting -> USB_UNPLUGGED
                            usb -> "Connecting over USB cable"
                            reconnecting -> "Reconnecting to $host:$port"
                            else -> "Connecting to $host:$port"
                        },
                    )
                    val attempts = when {
                        reconnecting -> RECONNECT_ATTEMPTS
                        usb -> USB_CONNECT_ATTEMPTS
                        else -> CONNECT_ATTEMPTS
                    }
                    val s = connect(attempts, retryUnreachable = reconnecting)
                    if (stopped) return
                    val hello = if (interactive) PcStreamProtocol.HELLO_V2 else PcStreamProtocol.HELLO
                    s.getOutputStream().apply { write(hello); flush() }
                    outQueue.clear()
                    val wt = if (interactive) startWriter(s) else null
                    // The PC sends a picture 60 times a second for as long as it shares, so silence means the
                    // link (or the PC) went away. Without a read timeout the window would sit on a frozen
                    // picture forever. Starting up may take a little longer (the PC tries capture methods and
                    // encoders in turn), so the first bytes get more time than a gap during playback.
                    s.soTimeout = START_TIMEOUT_MS
                    val input = DataInputStream(BufferedInputStream(s.getInputStream(), READ_SIZE))
                    val splitter = AnnexBSplitter(::onAccessUnit)
                    val buf = ByteArray(READ_SIZE)
                    var started = false
                    while (!stopped) {
                        val n = try {
                            input.read(buf)
                        } catch (e: SocketTimeoutException) {
                            if (stopped) return
                            failure = "No video from $host:$port; reconnecting"
                            break
                        }
                        if (n < 0) break
                        if (!started) {
                            started = true
                            runCatching { s.soTimeout = SILENCE_TIMEOUT_MS }
                        }
                        splitter.feed(buf, 0, n)
                    }
                    runCatching { wt?.interrupt() }
                    writerThread = null
                    if (!stopped && failure == null) {
                        splitter.flush()
                        // With adb reverse the socket can connect and close at once when nothing is listening on the PC.
                        failure = if (usb && codec == null) "No PC stream over USB; run start-pc-stream-usb.bat" else "PC stopped sharing"
                    }
                } catch (e: Exception) {
                    if (stopped) return
                    Log.w("Loomis", "pc stream", e)
                    failure = friendly(e)
                } finally {
                    runCatching { writerThread?.interrupt() }
                    writerThread = null
                    outQueue.clear()
                    runCatching { socket?.close() }
                    socket = null
                }

                if (failure == null) return // stopped
                // Once the stream has started, a dropped connection is almost always temporary: a Wi-Fi hiccup,
                // the PC going back to waiting for the phone (it accepts the next connection right away), or
                // the cable being unplugged. Don't give up yet: keep trying for a while, so the picture comes
                // back by itself (over USB the PC helper re-creates the tunnel as soon as the phone is back).
                // Only a connection that never produced any picture is reported as a failure straight away.
                if (codec != null || reconnecting) {
                    releaseDecoder()
                    reconnecting = true
                    continue
                }
                listener.onState(State.FAILED, failure)
                return
            }
        } finally {
            stopped = true
            runCatching { socket?.close() }
            socket = null
            releaseDecoder()
        }
    }

    /** Stops and drops the decoder and the parameter sets of the current connection; the next connection starts fresh. */
    private fun releaseDecoder() {
        val c = codec
        codec = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        sps = null
        pps = null
        badSps = false
    }

    /**
     * Opens the TCP connection. The PC script may be between two runs (it restarts its listener when the
     * phone disconnected), so a refused or unanswered attempt is retried a few times before giving up.
     * While [retryUnreachable] is set (reconnecting after the stream was on screen), an unreachable host
     * is retried too: the Wi-Fi link may simply be coming back.
     */
    private fun connect(attempts: Int, retryUnreachable: Boolean): Socket {
        var last: Exception? = null
        for (attempt in 1..attempts) {
            if (stopped) throw SocketException("stopped")
            val s = Socket()
            socket = s
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                return s
            } catch (e: NoRouteToHostException) {
                runCatching { s.close() }
                if (!retryUnreachable) throw e
                last = e
            } catch (e: SocketTimeoutException) {
                runCatching { s.close() }
                last = e
            } catch (e: ConnectException) {
                runCatching { s.close() }
                last = e
            }
            if (attempt < attempts) {
                listener.onState(
                    State.CONNECTING,
                    if (usb) "Waiting for the PC stream over USB; keep the cable connected" else "Waiting for the PC to listen on $host:$port",
                )
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }
        throw last ?: SocketException("stopped")
    }

    private fun friendly(e: Exception): String = if (usb) when (e) {
        is SocketTimeoutException -> "No answer over USB; re-plug the cable and run the USB script"
        is ConnectException -> "No PC stream over USB; run start-pc-stream-usb.bat"
        is NoRouteToHostException -> USB_LOST
        is MediaCodec.CodecException -> "Decoder error; tap reconnect"
        is java.io.IOException -> "Connection lost; tap reconnect"
        else -> "Can't play the PC stream (${e.javaClass.simpleName})"
    } else when (e) {
        is SocketTimeoutException -> "$host:$port is not answering (check the PC firewall)"
        is ConnectException -> "No PC sharing on $host:$port; start the PC stream"
        is NoRouteToHostException -> "$host is not reachable (check the address and Wi-Fi)"
        is MediaCodec.CodecException -> "Decoder error; tap reconnect"
        is java.io.IOException -> "Connection lost; tap reconnect"
        else -> "Can't play the PC stream (${e.javaClass.simpleName})"
    }

    /** Starts a lightweight daemon thread that flushes queued VSC2 control frames onto [s]. */
    private fun startWriter(s: Socket): Thread {
        val t = Thread({
            try {
                val out = s.getOutputStream()
                while (!stopped && socket === s && !s.isClosed) {
                    val msg = outQueue.take()
                    out.write(msg)
                    // Drain any immediately queued frames before flushing to minimize packet overhead.
                    var extra = outQueue.poll()
                    while (extra != null) {
                        out.write(extra)
                        extra = outQueue.poll()
                    }
                    out.flush()
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }, "pc-stream-ctrl").apply { isDaemon = true; start() }
        writerThread = t
        return t
    }

    /** One complete picture (plus its SPS/PPS/SEI) arrived from the socket. */
    private fun onAccessUnit(au: ByteArray) {
        if (stopped) return
        // Detect mid-stream SPS/PPS changes (monitor switch or live quality change) and reopen the decoder cleanly.
        val newSps = PcStreamProtocol.findNal(au, 7)?.let { it.bytes.copyOfRange(it.offset, it.offset + it.length) }
        val newPps = PcStreamProtocol.findNal(au, 8)?.let { it.bytes.copyOfRange(it.offset, it.offset + it.length) }
        if (codec != null && newSps != null && sps != null && !newSps.contentEquals(sps)) {
            Log.i("Loomis", "pc stream: SPS changed mid-stream, reconfiguring decoder")
            releaseDecoder()
            sps = newSps
            pps = newPps
        }
        var c = codec
        if (c == null) {
            // The stream starts with SPS and PPS; the decoder can only be opened once they are here.
            if (sps == null && newSps != null) sps = newSps
            if (pps == null && newPps != null) pps = newPps
            val s = sps ?: return
            val p = pps ?: return
            val size = PcStreamProtocol.spsSize(s) ?: run {
                if (!badSps) {
                    badSps = true
                    listener.onState(State.FAILED, "Unsupported video from the PC; tap reconnect")
                }
                return
            }
            val width = size / 8192
            val height = size % 8192
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", withStartCode(s))
                setByteBuffer("csd-1", withStartCode(p))
                // Keep the decoder's own queue shallow.
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20)
                // Hint for decoders that support it (Android 11+): decode and hand over frames as early
                // as possible instead of batching. Ignored by decoders that don't know the key.
                runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                decoder.configure(format, surface, null, 0)
                decoder.start()
            } catch (e: Exception) {
                runCatching { decoder.release() }
                throw e
            }
            codec = decoder
            c = decoder
            listener.onVideoSize(width, height)
            listener.onState(State.STREAMING, if (usb) "Live over USB cable" else "Live from $host")
        }
        try {
            // If the decoder's input queue is full for too long the picture is dropped; the next one
            // still decodes (after a key frame if this was one), so the display catches up instead of lagging.
            if (!queue(c, au)) {
                dropped++
                Log.w("Loomis", "pc frame dropped")
                return
            }
            drain(c)
        } catch (e: IllegalStateException) {
            if (!stopped) throw e
        }
    }

    /** Hands one access unit to the decoder; false if it was dropped. */
    private fun queue(c: MediaCodec, au: ByteArray): Boolean {
        var tries = 0
        while (!stopped) {
            val inIndex = c.dequeueInputBuffer(10_000)
            if (inIndex >= 0) {
                val input = c.getInputBuffer(inIndex)
                if (input == null) {
                    c.queueInputBuffer(inIndex, 0, 0, 0, 0)
                    return false
                }
                input.clear()
                if (au.size > input.capacity()) {
                    // A frame bigger than the decoder's input buffer can't be decoded; skip it.
                    c.queueInputBuffer(inIndex, 0, 0, 0, 0)
                    Log.w("Loomis", "pc frame too large: ${au.size} > ${input.capacity()}")
                    return false
                }
                input.put(au)
                // The presentation time is the moment the frame was handed over (nothing is scheduled or
                // delayed by it). The decoder hands it back with the decoded picture, which gives the
                // decoding delay for the log line.
                c.queueInputBuffer(inIndex, 0, au.size, System.nanoTime() / 1000, 0)
                return true
            }
            // Input queue is momentarily full: release finished pictures meanwhile so the decoder
            // can keep consuming, instead of stalling with output buffers held. Don't wait long:
            // a late frame is worse than a skipped one.
            drain(c)
            if (++tries > 40) return false
        }
        return false
    }

    private fun drain(c: MediaCodec) {
        while (!stopped) {
            val index = c.dequeueOutputBuffer(info, 0)
            when {
                index >= 0 -> {
                    // Render straight into the window's SurfaceTexture as soon as the frame is decoded.
                    // Never use info.size here: with a Surface many hardware decoders report size 0 for
                    // perfectly good pictures, and those frames would never be shown. Only codec-config
                    // or end-of-stream buffers are not pictures.
                    val picture = (info.flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM)) == 0
                    c.releaseOutputBuffer(index, picture)
                    if (picture) countFrame(info.presentationTimeUs)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    val w = f.getInteger(MediaFormat.KEY_WIDTH, 0)
                    val h = f.getInteger(MediaFormat.KEY_HEIGHT, 0)
                    // Coded size can include macroblock padding; report the visible area when the keys exist.
                    val cropL = f.getInteger("crop-left", 0)
                    val cropR = f.getInteger("crop-right", w - 1)
                    val cropT = f.getInteger("crop-top", 0)
                    val cropB = f.getInteger("crop-bottom", h - 1)
                    val vw = cropR - cropL + 1
                    val vh = cropB - cropT + 1
                    if (vw > 0 && vh > 0) listener.onVideoSize(vw, vh)
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                // INFO_OUTPUT_BUFFERS_CHANGED: nothing to do in buffer mode.
            }
        }
    }

    /**
     * Decode statistics every two seconds under the "Loomis" log tag, like the VR frame rate line:
     * "pc stream: 60 fps, dropped 0, decode 9 ms avg, 24 ms max". A low frame rate or high "dropped"
     * means the phone or the Wi-Fi can't keep up; a high "decode" value with 60 fps means extra delay.
     */
    private fun countFrame(queuedAtUs: Long) {
        val now = System.nanoTime()
        val latency = (now / 1000 - queuedAtUs).coerceIn(0, STAT_MAX_US)
        frames++
        latencySumUs += latency
        if (latency > latencyMaxUs) latencyMaxUs = latency
        val elapsed = now - statSince
        if (elapsed >= STAT_PERIOD_NS) {
            val fps = (frames * 1_000_000_000L / elapsed).toInt()
            val avgMs = (latencySumUs / frames / 1000).toInt()
            val maxMs = (latencyMaxUs / 1000).toInt()
            val dropCount = dropped
            Log.i("Loomis", "pc stream: $fps fps, dropped $dropCount, decode $avgMs ms avg, $maxMs ms max")
            listener.onStats(fps, dropCount, avgMs, maxMs)
            frames = 0
            dropped = 0
            latencySumUs = 0
            latencyMaxUs = 0
            statSince = now
        }
    }

    private fun withStartCode(nal: ByteArray): ByteBuffer {
        val out = ByteArray(nal.size + 4)
        out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return ByteBuffer.wrap(out)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 2000
        /** Attempts for a first connection over Wi-Fi before the error is shown. */
        const val CONNECT_ATTEMPTS = 3
        /** Attempts for a first connection over USB: the tunnel only exists once the phone is plugged in. */
        const val USB_CONNECT_ATTEMPTS = 25
        /** Attempts to get the picture back after a connection that was already streaming dropped. */
        const val RECONNECT_ATTEMPTS = 25
        /** Time without a single byte from the PC before a fresh connection is given up (capture/encoder start). */
        const val START_TIMEOUT_MS = 20_000
        /** Time without a single byte from the PC while streaming before the link is treated as lost. */
        const val SILENCE_TIMEOUT_MS = 10_000
        const val RETRY_DELAY_MS = 700L
        /** Shown while the cable is out and the stream keeps trying to reconnect. */
        const val USB_UNPLUGGED = "USB cable unplugged; plug it back in"
        /** Shown when the stream gave up after the USB connection was lost. */
        const val USB_LOST = "USB connection lost; re-plug the cable and tap reconnect"
        const val READ_SIZE = 64 * 1024
        const val STAT_PERIOD_NS = 2_000_000_000L
        const val STAT_MAX_US = 5_000_000L
    }
}
