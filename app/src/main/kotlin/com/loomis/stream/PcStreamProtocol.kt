package com.loomis.stream

import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Wire format between the PC sender and the phone: the phone connects over TCP and sends [HELLO];
 * the PC then writes a raw H.264 Annex B stream (no container). Pure Kotlin, no Android dependencies.
 */
object PcStreamProtocol {
    const val DEFAULT_PORT = 47777
    /**
     * Typing this in the PC address field selects the USB cable mode: the phone connects to its own
     * localhost, which `adb reverse` on the PC forwards over the cable to the PC stream script.
     */
    const val USB_ALIAS = "usb"
    /** The phone's own address that [USB_ALIAS] resolves to (only useful with `adb reverse`). */
    const val USB_HOST = "127.0.0.1"
    /** True for a host that came from [USB_ALIAS]. */
    fun isUsb(host: String) = host == USB_HOST

    /** "VSC1": lets the PC sender check that the client is the Loomis screen viewer (view-only legacy). */
    val HELLO = byteArrayOf('V'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte())
    /**
     * "VSC2": bidirectional control mode. The server still writes pure raw H.264 Annex B on the same socket,
     * while the phone may send compact framed input/monitor/quality messages ([PcControlCodec]).
     * Legacy scripts ignore client bytes and keep streaming H.264 normally.
     */
    val HELLO_V2 = byteArrayOf('V'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), '2'.code.toByte())

    /** Frame magic byte ('L') for phone -> PC control packets. */
    const val CTRL_MAGIC: Byte = 0x4C
    const val CTRL_MOUSE_MOVE: Byte = 0x01
    const val CTRL_MOUSE_BUTTON: Byte = 0x02
    const val CTRL_MOUSE_SCROLL: Byte = 0x03
    const val CTRL_KEY: Byte = 0x04
    const val CTRL_COMMAND: Byte = 0x05

    const val CMD_SWITCH_MONITOR: Byte = 0x01
    const val CMD_SET_QUALITY: Byte = 0x02
    const val CMD_REQUEST_KEYFRAME: Byte = 0x03
    const val MONITOR_NEXT: Int = 255

    const val BUTTON_LEFT: Int = 0
    const val BUTTON_RIGHT: Int = 1
    const val BUTTON_MIDDLE: Int = 2

    data class QualityPreset(
        val id: String,
        val label: String,
        val fps: Int,
        val maxWidth: Int,
        val maxHeight: Int,
        val avgMbpsX10: Int,
        val maxMbpsX10: Int,
    )

    val QUALITY_PRESETS = listOf(
        QualityPreset("low", "Low 720p30", 30, 1280, 720, 40, 40),
        QualityPreset("bal", "720p60", 60, 1280, 720, 80, 80),
        QualityPreset("high", "1080p60", 60, 1920, 1080, 100, 160),
        QualityPreset("ultra", "1440p60", 60, 2560, 1440, 140, 220),
    )

    /** Parses "ip", "ip:port", "[ipv6]:port" or "usb"; a missing port becomes [DEFAULT_PORT]. Returns null if invalid. */
    fun parseAddress(input: String, defaultPort: Int = DEFAULT_PORT): Pair<String, Int>? {
        var s = input.trim()
        if (s.isEmpty()) return null
        if (s.equals(USB_ALIAS, ignoreCase = true)) return USB_HOST to defaultPort
        var port = defaultPort
        var bracketed = false
        if (s.startsWith("[")) {
            val close = s.indexOf(']')
            if (close < 0) return null
            val rest = s.substring(close + 1)
            if (rest.startsWith(":")) port = rest.substring(1).toIntOrNull() ?: return null
            else if (rest.isNotEmpty()) return null
            s = s.substring(1, close)
            bracketed = true
        } else if (s.count { it == ':' } == 1) {
            val host = s.substringBefore(':')
            port = s.substringAfter(':').toIntOrNull() ?: return null
            s = host
        }
        if (port !in 1..65535) return null
        // Colons only belong in a bracketed IPv6 literal; anything else is a plain host name or IPv4.
        val valid = s.isNotEmpty() && s.length <= 253 &&
            s.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' || (bracketed && it == ':') }
        return if (valid) s to port else null
    }

    /** Long edge of the PC window's panel in logical pixels; any stream resolution gets the same physical size. */
    const val LOGICAL_LONG = 1440

    /** Logical panel size for a stream of [width] x [height]: same long edge always, aspect ratio from the stream. */
    fun logicalSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return Window3D.LONG to Window3D.SHORT
        fun even(v: Float) = ((kotlin.math.round(v).toInt() / 2) * 2).coerceAtLeast(2)
        return if (width >= height) LOGICAL_LONG to even(LOGICAL_LONG * height.toFloat() / width)
        else even(LOGICAL_LONG * width.toFloat() / height) to LOGICAL_LONG
    }

    /** NAL unit type of the first byte of a NAL unit (header byte). */
    fun nalType(header: Int) = header and 0x1f

    /** A single NAL unit: [offset] points at the header byte, [length] includes the header. */
    class Nal(val bytes: ByteArray, val offset: Int, val length: Int)

    /** First NAL unit of the given type in an Annex B buffer, or null. */
    fun findNal(data: ByteArray, type: Int, from: Int = 0, to: Int = data.size): Nal? {
        var i = from
        while (i + 3 <= to) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                val third = data[i + 2].toInt() and 0xff
                val code = when {
                    third == 1 -> 3
                    third == 0 && i + 4 <= to && (data[i + 3].toInt() and 0xff) == 1 -> 4
                    else -> 0
                }
                if (code != 0) {
                    val start = i + code
                    var end = start
                    while (end < to) {
                        if (end + 3 <= to && data[end].toInt() == 0 && data[end + 1].toInt() == 0 &&
                            ((data[end + 2].toInt() and 0xff) == 1 || ((data[end + 2].toInt() and 0xff) == 0 && end + 4 <= to && (data[end + 3].toInt() and 0xff) == 1))
                        ) break
                        end++
                    }
                    if (start < end && nalType(data[start].toInt() and 0xff) == type) return Nal(data, start, end - start)
                    i = if (end > i) end else i + 1
                    continue
                }
            }
            i++
        }
        return null
    }

    /**
     * Width and height from an H.264 SPS NAL unit (header byte included) as width*8192+height, or null.
     * Follows ITU-T H.264 7.3.2.1.1 up to the frame cropping fields.
     */
    fun spsSize(nal: ByteArray, offset: Int = 0, length: Int = nal.size - offset): Int? {
        if (length < 4 || nalType(nal[offset].toInt() and 0xff) != 7) return null
        // Drop emulation prevention bytes (00 00 03 -> 00 00).
        val rbsp = ByteArray(length - 1)
        var n = 0
        var zeros = 0
        for (i in offset + 1 until offset + length) {
            val b = nal[i].toInt() and 0xff
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            rbsp[n++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
        }
        return try {
            val r = BitReader(rbsp, n)
            r.bits(8) // profile_idc
            r.bits(8) // constraint flags + reserved
            r.bits(8) // level_idc
            r.ue() // seq_parameter_set_id
            var chroma = 1
            var separate = false
            val profile = rbsp[0].toInt() and 0xff
            if (profile in HIGH_PROFILES) {
                chroma = r.ue()
                if (chroma == 3) separate = r.bit() == 1
                r.ue() // bit_depth_luma_minus8
                r.ue() // bit_depth_chroma_minus8
                r.bit() // qpprime_y_zero_transform_bypass_flag
                if (r.bit() == 1) {
                    val lists = if (chroma == 3) 12 else 8
                    for (i in 0 until lists) {
                        if (r.bit() == 1) {
                            val size = if (i < 6) 16 else 64
                            var last = 8
                            var next = 8
                            for (j in 0 until size) {
                                if (next != 0) {
                                    val delta = r.se()
                                    next = (last + delta + 256) % 256
                                }
                                last = if (next == 0) last else next
                            }
                        }
                    }
                }
            }
            r.ue() // log2_max_frame_num_minus4
            when (r.ue()) { // pic_order_cnt_type
                0 -> r.ue()
                1 -> {
                    r.bit()
                    r.se()
                    r.se()
                    val cycle = r.ue()
                    for (i in 0 until cycle) r.se()
                }
            }
            r.ue() // max_num_ref_frames
            r.bit() // gaps_in_frame_num_value_allowed_flag
            val mbW = r.ue() + 1
            val mapH = r.ue() + 1
            val frameMbsOnly = r.bit()
            if (frameMbsOnly == 0) r.bit() // mb_adaptive_frame_field_flag
            r.bit() // direct_8x8_inference_flag
            var cropL = 0
            var cropR = 0
            var cropT = 0
            var cropB = 0
            if (r.bit() == 1) {
                cropL = r.ue(); cropR = r.ue(); cropT = r.ue(); cropB = r.ue()
            }
            if (r.failed) return null
            val subW = when { chroma == 0 || separate -> 1; chroma == 3 -> 1; chroma == 2 -> 2; else -> 2 }
            val subH = when { chroma == 0 || separate -> 1; chroma == 3 -> 1; chroma == 2 -> 1; else -> 2 }
            val cropUnitX = if (chroma == 0 || separate) 1 else subW
            val cropUnitY = (if (chroma == 0 || separate) 1 else subH) * (2 - frameMbsOnly)
            val width = mbW * 16 - cropUnitX * (cropL + cropR)
            val height = (2 - frameMbsOnly) * mapH * 16 - cropUnitY * (cropT + cropB)
            if (width in 16..8192 && height in 16..8192) width * 8192 + height else null
        } catch (e: IndexOutOfBoundsException) {
            null
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    private class BitReader(private val data: ByteArray, private val size: Int) {
        private var pos = 0
        var failed = false
            private set

        fun bit(): Int {
            if (pos >= size * 8) { failed = true; return 0 }
            val v = (data[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1
            pos++
            return v
        }

        fun bits(count: Int): Int {
            var v = 0
            repeat(count) { v = (v shl 1) or bit() }
            return v
        }

        /** Unsigned Exp-Golomb code. */
        fun ue(): Int {
            var zeros = 0
            while (true) {
                if (pos >= size * 8 || zeros > 31) { failed = true; return 0 }
                if (bit() == 1) break
                zeros++
            }
            if (zeros == 0) return 0
            return ((1 shl zeros) - 1) + bits(zeros)
        }

        /** Signed Exp-Golomb code. */
        fun se(): Int {
            val v = ue()
            return if (v and 1 == 1) (v + 1) / 2 else -(v / 2)
        }
    }
}

/**
 * Splits a raw H.264 byte stream into access units (one coded picture each, with any SPS/PPS/SEI/AUD
 * that precede it). Without B-frames an access unit is one frame. A frame is emitted as soon as the
 * first NAL unit of the next frame arrives, which costs at most one frame time.
 */
class AnnexBSplitter(private val onAccessUnit: (ByteArray) -> Unit) {
    private var buf = ByteArray(1 shl 16)
    private var len = 0
    private var scan = 0
    /** Offset of the start code of the NAL currently being collected; -1 before the first one. */
    private var nalStart = -1
    private var nalCode = 3
    /** Offset of the start code where the pending access unit begins; -1 before the first NAL is complete. */
    private var auStart = -1
    private var firstVcl = false

    fun feed(data: ByteArray, off: Int = 0, count: Int = data.size) {
        append(data, off, count)
        parse(false)
    }

    /** End of stream: submits the last complete NAL and the last access unit. */
    fun flush() {
        parse(true)
        if (nalStart >= 0) {
            completeNal(len)
            nalStart = -1
        }
        if (auStart >= 0) {
            emit(len)
            auStart = -1
        }
        len = 0; scan = 0; nalStart = -1; auStart = -1; firstVcl = false
    }

    private fun append(data: ByteArray, off: Int, count: Int) {
        if (len + count > buf.size) buf = buf.copyOf(max(buf.size * 2, len + count))
        System.arraycopy(data, off, buf, len, count)
        len += count
    }

    private fun parse(eof: Boolean) {
        while (true) {
            val sc = findStartCode(scan)
            if (sc < 0) {
                if (eof) return
                scan = max(scan, len - 3)
                peekNextNal()
                break
            }
            val code = if ((buf[sc + 2].toInt() and 0xff) == 1) 3 else 4
            if (nalStart >= 0) completeNal(sc)
            nalStart = sc
            nalCode = code
            scan = sc + code
            // Don't wait for the whole next NAL: its first byte or two already tell whether it starts
            // a new picture, so the finished picture can go to the decoder right away.
            peekNextNal()
        }
        compact()
    }

    /**
     * Emits the pending picture as soon as the header of the following NAL shows it is finished:
     * a non-VCL NAL always begins the next access unit, and so does a slice with first_mb_in_slice == 0.
     * Does nothing while too few bytes of the new NAL have arrived; the next feed or flush retries.
     */
    private fun peekNextNal() {
        if (auStart < 0 || !firstVcl || nalStart < 0) return
        val payload = nalStart + nalCode
        if (payload >= len) return
        val type = PcStreamProtocol.nalType(buf[payload].toInt() and 0xff)
        val startsNext = when (type) {
            in 1..5 -> payload + 1 < len && startsNewPicture(payload, len)
            else -> true
        }
        if (startsNext) emit(nalStart)
    }

    /** Index of the next 00 00 01 / 00 00 00 01 start code at or after [from], or -1. */
    private fun findStartCode(from: Int): Int {
        var i = max(from, 0)
        val limit = len - 3
        while (i <= limit) {
            if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) {
                val third = buf[i + 2].toInt() and 0xff
                if (third == 1) return i
                if (third == 0 && i + 4 <= len && (buf[i + 3].toInt() and 0xff) == 1) return i
            }
            i++
        }
        return -1
    }

    /** The NAL unit ending at [end] (exclusive) is complete. */
    private fun completeNal(end: Int) {
        val payload = nalStart + nalCode
        // A NAL unit needs its header byte and at least one byte after it.
        if (payload + 1 >= end) return
        val type = PcStreamProtocol.nalType(buf[payload].toInt() and 0xff)
        val vcl = type in 1..5
        if (auStart < 0) {
            auStart = nalStart
            firstVcl = false
        }
        if (vcl) {
            // A picture with several slices: only the slice with first_mb_in_slice == 0 starts a new picture.
            val newPicture = !firstVcl || startsNewPicture(payload, end)
            if (newPicture) {
                if (firstVcl) emit(nalStart)
                firstVcl = true
            }
        } else if (firstVcl) {
            // SPS, PPS, SEI, AUD... after a picture: the next access unit begins here.
            emit(nalStart)
        }
    }

    /** first_mb_in_slice is the first ue(v) of the slice header; leading bit 1 means its value is 0. */
    private fun startsNewPicture(payload: Int, end: Int): Boolean {
        if (payload + 1 >= end) return true
        return (buf[payload + 1].toInt() and 0x80) != 0
    }

    /** Emits [auStart, end); the NAL at [nalStart] (if any) begins the next access unit. */
    private fun emit(end: Int) {
        if (auStart in 0 until end) onAccessUnit(buf.copyOfRange(auStart, end))
        // Normally the next access unit starts at the NAL that triggered the emit (nalStart == end).
        // On flush the last NAL start (nalStart < end) begins the final access unit.
        auStart = if (nalStart in 0..end) nalStart else -1
        firstVcl = false
    }

    /** Drops bytes that have already been emitted (or that precede the first start code). */
    private fun compact() {
        val keep = when {
            auStart >= 0 -> auStart
            nalStart >= 0 -> nalStart
            else -> max(0, len - 3)
        }
        if (keep <= 0) return
        System.arraycopy(buf, keep, buf, 0, len - keep)
        len -= keep
        if (nalStart >= 0) nalStart -= keep
        if (auStart >= 0) auStart -= keep
        scan = max(0, scan - keep)
    }
}

/**
 * Wire codec for optional phone -> PC control frames carried on the same TCP socket after [PcStreamProtocol.HELLO_V2].
 * Frame layout: [CTRL_MAGIC (0x4C)] [type (u8)] [length (u16 BE)] [payload (length bytes)].
 * All coordinates are normalized 0..1 mapped to 0..65535 on the wire, independent of monitor resolution.
 */
object PcControlCodec {
    private const val HEADER_SIZE = 4

    fun normToU16(v: Float): Int = (v.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().coerceIn(0, 65535)
    fun u16ToNorm(v: Int): Float = (v and 0xffff) / 65535f

    private fun frame(type: Byte, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = PcStreamProtocol.CTRL_MAGIC
        out[1] = type
        out[2] = ((payload.size ushr 8) and 0xff).toByte()
        out[3] = (payload.size and 0xff).toByte()
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        return out
    }

    private fun putU16(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 8) and 0xff).toByte()
        dst[off + 1] = (v and 0xff).toByte()
    }

    private fun putI16(dst: ByteArray, off: Int, v: Int) {
        val c = v.coerceIn(-32768, 32767)
        putU16(dst, off, c and 0xffff)
    }

    fun mouseMove(u: Float, v: Float): ByteArray {
        val p = ByteArray(4)
        putU16(p, 0, normToU16(u))
        putU16(p, 2, normToU16(v))
        return frame(PcStreamProtocol.CTRL_MOUSE_MOVE, p)
    }

    fun mouseButton(button: Int, down: Boolean, u: Float, v: Float): ByteArray {
        val p = ByteArray(6)
        p[0] = (button and 0xff).toByte()
        p[1] = if (down) 1 else 0
        putU16(p, 2, normToU16(u))
        putU16(p, 4, normToU16(v))
        return frame(PcStreamProtocol.CTRL_MOUSE_BUTTON, p)
    }

    fun mouseScroll(dx: Float, dy: Float, u: Float, v: Float): ByteArray {
        val p = ByteArray(8)
        putI16(p, 0, (dx * 120f).toInt())
        putI16(p, 2, (dy * 120f).toInt())
        putU16(p, 4, normToU16(u))
        putU16(p, 6, normToU16(v))
        return frame(PcStreamProtocol.CTRL_MOUSE_SCROLL, p)
    }

    fun key(down: Boolean, keyCode: Int, metaState: Int): ByteArray {
        val p = ByteArray(5)
        p[0] = if (down) 1 else 0
        putU16(p, 1, keyCode and 0xffff)
        putU16(p, 3, metaState and 0xffff)
        return frame(PcStreamProtocol.CTRL_KEY, p)
    }

    fun switchMonitor(monitorIndex: Int): ByteArray =
        frame(PcStreamProtocol.CTRL_COMMAND, byteArrayOf(PcStreamProtocol.CMD_SWITCH_MONITOR, (monitorIndex and 0xff).toByte()))

    fun setQuality(fps: Int, maxWidth: Int, maxHeight: Int, avgMbpsX10: Int, maxMbpsX10: Int): ByteArray {
        val p = ByteArray(10)
        p[0] = PcStreamProtocol.CMD_SET_QUALITY
        p[1] = fps.coerceIn(15, 60).toByte()
        putU16(p, 2, maxWidth.coerceIn(640, 3840))
        putU16(p, 4, maxHeight.coerceIn(360, 2160))
        putU16(p, 6, avgMbpsX10.coerceIn(10, 400))
        putU16(p, 8, maxMbpsX10.coerceIn(10, 500))
        return frame(PcStreamProtocol.CTRL_COMMAND, p)
    }

    fun requestKeyframe(): ByteArray =
        frame(PcStreamProtocol.CTRL_COMMAND, byteArrayOf(PcStreamProtocol.CMD_REQUEST_KEYFRAME))

    /** Decoded frame returned by [decode] (used in tests and protocol tooling). */
    class Frame(val type: Byte, val payload: ByteArray)

    fun decode(bytes: ByteArray, offset: Int = 0, available: Int = bytes.size - offset): Frame? {
        if (available < HEADER_SIZE) return null
        if (bytes[offset] != PcStreamProtocol.CTRL_MAGIC) return null
        val type = bytes[offset + 1]
        val len = ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)
        if (available < HEADER_SIZE + len) return null
        return Frame(type, bytes.copyOfRange(offset + HEADER_SIZE, offset + HEADER_SIZE + len))
    }
}
