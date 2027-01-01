package com.loomis.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.min

class PcStreamProtocolTest {

    // ---------------------------------------------------------------- addresses

    @Test
    fun addressNeedsNoPort() {
        assertEquals("192.168.1.20" to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("192.168.1.20"))
        assertEquals("192.168.1.20" to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("  192.168.1.20 \t"))
        assertEquals("my-pc.local" to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("my-pc.local"))
    }

    @Test
    fun addressWithPort() {
        assertEquals("192.168.1.20" to 5000, PcStreamProtocol.parseAddress("192.168.1.20:5000"))
        assertEquals("PC.lan" to 65535, PcStreamProtocol.parseAddress("PC.lan:65535"))
        assertEquals("pc_1" to 1, PcStreamProtocol.parseAddress("pc_1:1"))
    }

    @Test
    fun bracketedIpv6() {
        assertEquals("fe80::1" to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("[fe80::1]"))
        assertEquals("fe80::1" to 9000, PcStreamProtocol.parseAddress("[fe80::1]:9000"))
        assertEquals("::1" to 47777, PcStreamProtocol.parseAddress("[::1]"))
    }

    @Test
    fun usbSelectsTheAdbReverseTunnel() {
        // "usb" is a keyword, not a computer name: it always means the phone's own localhost, which the
        // PC script's `adb reverse` forwards over the cable. Case and spaces do not matter.
        assertEquals(PcStreamProtocol.USB_HOST to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("usb"))
        assertEquals(PcStreamProtocol.USB_HOST to PcStreamProtocol.DEFAULT_PORT, PcStreamProtocol.parseAddress("  USB "))
        assertEquals(PcStreamProtocol.USB_HOST to 5000, PcStreamProtocol.parseAddress("Usb", 5000))
        assertTrue(PcStreamProtocol.isUsb(PcStreamProtocol.parseAddress("usb")!!.first))
        // A real address is never mistaken for USB mode.
        assertTrue(!PcStreamProtocol.isUsb(PcStreamProtocol.parseAddress("192.168.1.20")!!.first))
        assertTrue(!PcStreamProtocol.isUsb(PcStreamProtocol.parseAddress("my-pc.local")!!.first))
    }

    @Test
    fun badAddressesAreRejected() {
        val bad = listOf(
            "", "   ", ":", ":47777", "192.168.1.20:", "192.168.1.20:abc", "192.168.1.20:0", "192.168.1.20:65536",
            "192.168.1.20:47777:5", "fe80::1", "[fe80::1", "[fe80::1]x", "[fe80::1]:", "my pc", "host/path",
            "192.168.1.20: 47777", "a".repeat(254), "a:b:c",
        )
        for (input in bad) assertNull("should reject \"$input\"", PcStreamProtocol.parseAddress(input))
    }

    // ---------------------------------------------------------------- window size

    @Test
    fun logicalSizeKeepsTheLongEdge() {
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(1920, 1080))
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(1280, 720))
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(2560, 1440))
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(3840, 2160))
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(1366, 768))
        assertEquals(1440 to 1080, PcStreamProtocol.logicalSize(800, 600))
        assertEquals(1440 to 900, PcStreamProtocol.logicalSize(1600, 1000))
        assertEquals(1440 to 602, PcStreamProtocol.logicalSize(3440, 1440))
    }

    @Test
    fun logicalSizeFollowsPortraitAndOddResolutions() {
        assertEquals(810 to 1440, PcStreamProtocol.logicalSize(1080, 1920))
        assertEquals(720 to 1440, PcStreamProtocol.logicalSize(500, 1000))
        assertEquals(1440 to 2, PcStreamProtocol.logicalSize(10000, 1))
        assertEquals(1440 to 810, PcStreamProtocol.logicalSize(1919, 1080))
    }

    @Test
    fun logicalSizeFallsBackWhenUnknown() {
        assertEquals(Window3D.LONG to Window3D.SHORT, PcStreamProtocol.logicalSize(0, 0))
        assertEquals(Window3D.LONG to Window3D.SHORT, PcStreamProtocol.logicalSize(-1920, 1080))
        assertEquals(Window3D.LONG to Window3D.SHORT, PcStreamProtocol.logicalSize(1920, 0))
    }

    // ---------------------------------------------------------------- SPS parsing

    // Real SPS units produced by ffmpeg/x264 for common desktop resolutions.
    private val spsBase = "6742c01fda014016ec0440000003004000000f23c60ca8" // 1280x720, Constrained Baseline
    private val spsBig = "6742c032da00a002d6c044000003000400000300f23c60ca80" // 2560x1440
    private val spsHigh = "67640028acb403c0113f2e0220000003002000000791e30654" // 1920x1080, High
    private val spsHighCqm = "6764001facb402802dd80880000003008000001e478c1950" // 1280x720, High with scaling lists
    private val spsHigh444 = "67f4001f919680d83de2fc0440000003004000000f23c60ca8" // 854x480, High 4:4:4
    private val spsSlices = "6742c020da01581879bc0440000003004000000f23c60ca8" // 1366x768, needs cropping
    private val spsBaseline1080 = "6742c028da01e0089f970110000003001000000303c8f1832a" // 1920x1080, Constrained Baseline

    private fun size(sps: ByteArray): Pair<Int, Int>? {
        val v = PcStreamProtocol.spsSize(sps) ?: return null
        return (v / 8192) to (v % 8192)
    }

    @Test
    fun spsSizesMatchTheEncodedResolution() {
        assertEquals(1280 to 720, size(hex(spsBase)))
        assertEquals(2560 to 1440, size(hex(spsBig)))
        assertEquals(1920 to 1080, size(hex(spsHigh)))
        assertEquals(1280 to 720, size(hex(spsHighCqm)))
        assertEquals(854 to 480, size(hex(spsHigh444)))
        assertEquals(1366 to 768, size(hex(spsSlices)))
        assertEquals(1920 to 1080, size(hex(spsBaseline1080)))
    }

    @Test
    fun spsInsideAnAccessUnitWithOffset() {
        val sps = hex(spsBase)
        val pps = hex("68ce0fc8")
        val au = sc(4) + sps + sc(4) + pps + sc(3) + hex("6588843a")
        val found = PcStreamProtocol.findNal(au, 7)
        assertNotNull(found)
        found!!
        assertEquals("SPS starts after the 4-byte start code", 4, found.offset)
        assertEquals(sps.size, found.length)
        assertEquals(1280 to 720, size(au.copyOfRange(found.offset, found.offset + found.length)))
    }

    @Test
    fun rejectsThingsThatAreNotCompleteSps() {
        assertNull(PcStreamProtocol.spsSize(hex("68ce0fc8"))) // PPS, not SPS
        assertNull(PcStreamProtocol.spsSize(ByteArray(0)))
        assertNull(PcStreamProtocol.spsSize(hex("67")))
        assertNull(PcStreamProtocol.spsSize(hex("6742c0")))
        assertNull(PcStreamProtocol.spsSize(hex(spsHigh).copyOf(6)))
        // Header says SPS but the SPS id is an absurd Exp-Golomb code: must fail cleanly, never throw.
        assertNull(PcStreamProtocol.spsSize(ByteArray(32) { if (it == 0) 0x67.toByte() else 0 }))
    }

    // ---------------------------------------------------------------- findNal

    @Test
    fun findNalHandlesThreeAndFourByteStartCodes() {
        val sps = hex(spsBase)
        val pps = hex("68ce0fc8")
        val idr = hex("6588843a2628000902")
        val buffer = sc(3) + pps + sc(4) + sps + sc(4) + idr + sc(3) + idr

        val p = PcStreamProtocol.findNal(buffer, 8)!!
        assertEquals(3, p.offset)
        assertEquals(pps.size, p.length)
        val s = PcStreamProtocol.findNal(buffer, 7)!!
        assertEquals(3 + pps.size + 4, s.offset)
        assertEquals(sps.size, s.length)
        val i = PcStreamProtocol.findNal(buffer, 5)!!
        assertEquals(s.offset + sps.size + 4, i.offset)
        assertEquals(idr.size, i.length)
        assertNull(PcStreamProtocol.findNal(buffer, 6))
        assertNull(PcStreamProtocol.findNal(ByteArray(0), 7))
        assertNull(PcStreamProtocol.findNal(byteArrayOf(0, 0, 1), 7))
    }

    @Test
    fun findNalStopsAtTheRequestedEnd() {
        val buffer = sc(4) + hex(spsBase) + sc(4) + hex("68ce0fc8")
        val spsStart = 4
        val spsEnd = spsStart + hex(spsBase).size
        val full = PcStreamProtocol.findNal(buffer, 7, 0, spsEnd)!!
        assertEquals(hex(spsBase).size, full.length)
        // A shorter end cuts the returned range short rather than wrapping into the next NAL.
        val cut = PcStreamProtocol.findNal(buffer, 7, 0, spsEnd - 1)!!
        assertEquals(hex(spsBase).size - 1, cut.length)
        assertNull(PcStreamProtocol.findNal(buffer, 7, spsStart + 1))
        assertNull(PcStreamProtocol.findNal(buffer, 8, 0, spsEnd))
    }

    // ---------------------------------------------------------------- Annex B splitter

    private fun sc(code: Int) = if (code == 4) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 1)

    /**
     * Synthetic NAL unit. [first] sets the top bit of the byte after the header, which is
     * first_mb_in_slice == 0 for VCL units. Payload bytes are never zero, so no start code can
     * appear inside one.
     */
    private fun nal(type: Int, first: Boolean, size: Int, seed: Int): ByteArray {
        require(size >= 2)
        val refIdc = if (type == 5 || type == 7 || type == 8) 3 else 2
        val out = ByteArray(size)
        out[0] = ((refIdc shl 5) or type).toByte()
        out[1] = ((if (first) 0x80 else 0) or ((seed * 5 + 3) and 0x3f) or 1).toByte()
        for (i in 2 until size) out[i] = (((seed * 31 + i * 7) % 0x7f) + 1).toByte()
        return out
    }

    private fun unit(type: Int, first: Boolean, size: Int, seed: Int, code: Int = 3) = sc(code) + nal(type, first, size, seed)

    private fun split(stream: ByteArray, chunk: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val splitter = AnnexBSplitter { out += it }
        var off = 0
        while (off < stream.size) {
            val n = min(chunk, stream.size - off)
            splitter.feed(stream, off, n)
            off += n
        }
        splitter.flush()
        return out
    }

    private val chunkSizes = intArrayOf(1, 2, 3, 4, 5, 7, 13, 64, 511, 4096, 1 shl 20)

    private fun assertSplits(expected: List<ByteArray>, stream: ByteArray, what: String = "") {
        for (chunk in chunkSizes) {
            val got = split(stream, chunk)
            assertEquals("$what: access unit count with chunk $chunk", expected.size, got.size)
            for (i in expected.indices) assertArrayEquals("$what: access unit $i with chunk $chunk", expected[i], got[i])
        }
    }

    @Test
    fun singleSliceFramesWithParameterSetsAndSei() {
        val au0 = unit(7, true, 23, 1, 4) + unit(8, true, 4, 2) + unit(6, true, 30, 3, 4) + unit(5, true, 500, 4)
        val au1 = unit(1, true, 120, 5, 4)
        val au2 = unit(1, true, 90, 6)
        val au3 = unit(1, true, 250, 7, 4)
        assertSplits(listOf(au0, au1, au2, au3), au0 + au1 + au2 + au3)
    }

    @Test
    fun multiSlicePicturesStayTogether() {
        // Key frame with a parameter set prefix and three slices, then two four-slice P frames.
        val au0 = unit(7, true, 23, 11, 4) + unit(8, true, 4, 12) + unit(6, true, 20, 13, 4) +
            unit(5, true, 300, 14) + unit(5, false, 200, 15) + unit(5, false, 100, 16)
        val au1 = unit(1, true, 80, 21) + unit(1, false, 60, 22, 4) + unit(1, false, 40, 23)
        val au2 = unit(1, true, 50, 31, 4) + unit(1, false, 70, 32) + unit(1, false, 30, 33, 4) + unit(1, false, 90, 34)
        val au3 = unit(1, true, 45, 41) + unit(1, false, 65, 42) + unit(1, false, 35, 43) + unit(1, false, 95, 44)
        assertSplits(listOf(au0, au1, au2, au3), au0 + au1 + au2 + au3)
    }

    @Test
    fun nonVclPrefixOfNextPictureGoesWithThatPicture() {
        // x264 with repeat-headers writes SPS, PPS, then pictures; each picture's parameter sets (or
        // an AUD/SEI) belong to the access unit they precede, not to the picture before them.
        val p0 = unit(1, true, 100, 1) + unit(1, false, 50, 2)
        val prefix = unit(6, true, 17, 3, 4) + unit(8, true, 4, 4)
        val p1 = unit(1, true, 110, 5, 4) + unit(1, false, 60, 6)
        val prefix2 = unit(9, true, 3, 7) + unit(7, true, 23, 8, 4) + unit(8, true, 4, 9)
        val p2 = unit(1, true, 120, 10) + unit(1, false, 70, 11)
        assertSplits(listOf(p0, prefix + p1, prefix2 + p2), p0 + prefix + p1 + prefix2 + p2)
    }

    @Test
    fun onePictureWithAPrefixIsOneAccessUnit() {
        val au = unit(6, true, 10, 1) + unit(1, true, 75, 2) + unit(1, false, 35, 3)
        assertSplits(listOf(au), au)
    }

    @Test
    fun streamStartingMidPictureKeepsPartialPictureSeparate() {
        // The first thing received is a continuation slice (first_mb_in_slice != 0) of a picture
        // whose beginning was missed; it must not be merged with the next complete picture.
        val tail = unit(1, false, 60, 1) + unit(1, false, 40, 2, 4)
        val p1 = unit(1, true, 80, 3) + unit(1, false, 50, 4)
        val p2 = unit(1, true, 90, 5, 4) + unit(1, false, 55, 6)
        assertSplits(listOf(tail, p1, p2), tail + p1 + p2)
    }

    @Test
    fun bytesBeforeTheFirstStartCodeAreDropped() {
        val junk = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val au0 = unit(7, true, 23, 1, 4) + unit(8, true, 4, 2) + unit(5, true, 400, 3)
        val au1 = unit(1, true, 100, 4) + unit(1, false, 60, 5)
        assertSplits(listOf(au0, au1), junk + au0 + au1)
    }

    @Test
    fun zeroBytesBeforeTheFirstStartCodeAreFine() {
        // Leading zeroes merge into the start code (00 00 00 00 01...), which still yields valid units.
        val au0 = unit(5, true, 100, 1)
        val au1 = unit(1, true, 80, 2)
        val stream = byteArrayOf(0, 0, 0) + au0 + au1
        for (chunk in chunkSizes) {
            val got = split(stream, chunk)
            assertEquals("chunk $chunk", 2, got.size)
            // Same NAL units, possibly with one extra leading zero in a start code.
            assertArrayEquals(nal(5, true, 100, 1), nalOf(got[0], 5))
            assertArrayEquals(nal(1, true, 80, 2), nalOf(got[1], 1))
        }
    }

    private fun nalOf(au: ByteArray, type: Int): ByteArray {
        val n = PcStreamProtocol.findNal(au, type)
        assertNotNull("NAL type $type missing", n)
        return au.copyOfRange(n!!.offset, n.offset + n.length)
    }

    @Test
    fun largePictureUnitsAreNotTruncated() {
        val au0 = unit(7, true, 23, 1, 4) + unit(8, true, 4, 2) + unit(5, true, 300_000, 3, 4)
        val au1 = unit(1, true, 120_000, 4) + unit(1, false, 80_000, 5)
        val au2 = unit(1, true, 20, 6)
        assertSplits(listOf(au0, au1, au2), au0 + au1 + au2)
    }

    @Test
    fun emptyAndTruncatedInputProduceNoUnits() {
        assertEquals(0, split(ByteArray(0), 16).size)
        assertEquals(0, split(byteArrayOf(0, 0, 1), 16).size)
        assertEquals(0, split(byteArrayOf(0, 0, 0, 1), 16).size)
        assertEquals(0, split(byteArrayOf(0, 0, 1, 0x65), 16).size) // start code + header, no payload
        assertEquals(0, split(byteArrayOf(0x12, 0x34, 0, 0, 0), 16).size)
    }

    @Test
    fun lastPictureIsSubmittedOnlyOnFlush() {
        val out = ArrayList<ByteArray>()
        val splitter = AnnexBSplitter { out += it }
        val au0 = unit(5, true, 100, 1) + unit(5, false, 60, 2)
        val au1 = unit(1, true, 80, 3)
        splitter.feed(au0 + au1)
        // The first picture is complete as soon as the next one starts; the last one waits for flush.
        assertEquals(1, out.size)
        assertArrayEquals(au0, out[0])
        splitter.flush()
        assertEquals(2, out.size)
        assertArrayEquals(au1, out[1])
        splitter.flush() // a second flush has nothing left to submit
        assertEquals(2, out.size)
    }

    @Test
    fun trailingZeroBytesOfTheLastNalDoNotConfuseFlush() {
        val out = ArrayList<ByteArray>()
        val splitter = AnnexBSplitter { out += it }
        val au0 = unit(5, true, 100, 1)
        val au1 = unit(1, true, 80, 2, 4)
        splitter.feed(au0 + au1 + byteArrayOf(0, 0))
        assertEquals(1, out.size)
        assertArrayEquals(au0, out[0])
        splitter.flush()
        assertEquals(2, out.size)
        // The final unit keeps the trailing zeroes; its NAL unit payload is intact.
        assertArrayEquals(nal(1, true, 80, 2), out[1].copyOfRange(4, 4 + 80))
        assertArrayEquals(byteArrayOf(0, 0), out[1].copyOfRange(out[1].size - 2, out[1].size))
    }

    // ---------------------------------------------------------------- real encoder output

    @Test
    fun realX264OutputSplitsIntoTwoPictures() {
        // Two frames (17 995 bytes) cut from ffmpeg/libx264: 1280x720, ultrafast, tune zerolatency,
        // repeat-headers, sliced threads on (4 slices per picture). The first picture is 16 847 bytes.
        val data = javaClass.classLoader!!.getResourceAsStream("pcstream/base-2frames.h264")!!.use { it.readBytes() }
        assertEquals(17_995, data.size)
        val expected = listOf(data.copyOfRange(0, 16_847), data.copyOfRange(16_847, 17_995))

        for (chunk in intArrayOf(1, 2, 3, 7, 188, 999, 1400, 4096, 17_995)) {
            val got = split(data, chunk)
            assertEquals("chunk $chunk", 2, got.size)
            assertArrayEquals("first picture, chunk $chunk", expected[0], got[0])
            assertArrayEquals("second picture, chunk $chunk", expected[1], got[1])
        }

        // The first access unit carries everything the decoder needs to start.
        val first = expected[0]
        val sps = PcStreamProtocol.findNal(first, 7)
        val pps = PcStreamProtocol.findNal(first, 8)
        val idr = PcStreamProtocol.findNal(first, 5)
        assertNotNull(sps)
        assertNotNull(pps)
        assertNotNull(idr)
        assertEquals(1280 to 720, size(first.copyOfRange(sps!!.offset, sps.offset + sps.length)))
        assertTrue("key frame comes before the first non-VCL tail", idr!!.offset < first.size)

        // The second access unit is one complete P picture: four slices, the first one starting at macroblock 0.
        val second = expected[1]
        var slices = 0
        var starts = 0
        var pos = 0
        while (pos < second.size) {
            val n = PcStreamProtocol.findNal(second, 1, pos) ?: break
            slices++
            if (second[n.offset + 1].toInt() and 0x80 != 0) starts++
            pos = n.offset + n.length
        }
        assertEquals(4, slices)
        assertEquals(1, starts)
        assertNull(PcStreamProtocol.findNal(second, 5))
        assertNull(PcStreamProtocol.findNal(second, 7))
    }

    // ---------------------------------------------------------------- VSC2 control codec

    @Test
    fun helloV2MatchesFourBytes() {
        assertEquals("VSC2", String(PcStreamProtocol.HELLO_V2, Charsets.US_ASCII))
        assertEquals("VSC1", String(PcStreamProtocol.HELLO, Charsets.US_ASCII))
    }

    @Test
    fun controlFramesRoundTripAndValidate() {
        val mv = PcControlCodec.mouseMove(0.25f, 0.75f)
        val decMv = PcControlCodec.decode(mv)!!
        assertEquals(PcStreamProtocol.CTRL_MOUSE_MOVE, decMv.type)
        assertEquals(4, decMv.payload.size)
        val u = ((decMv.payload[0].toInt() and 0xff) shl 8) or (decMv.payload[1].toInt() and 0xff)
        val v = ((decMv.payload[2].toInt() and 0xff) shl 8) or (decMv.payload[3].toInt() and 0xff)
        assertEquals(0.25f, PcControlCodec.u16ToNorm(u), 1e-3f)
        assertEquals(0.75f, PcControlCodec.u16ToNorm(v), 1e-3f)

        val btn = PcControlCodec.mouseButton(PcStreamProtocol.BUTTON_RIGHT, true, 1.5f, -0.5f)
        val decBtn = PcControlCodec.decode(btn)!!
        assertEquals(PcStreamProtocol.CTRL_MOUSE_BUTTON, decBtn.type)
        assertEquals(PcStreamProtocol.BUTTON_RIGHT, decBtn.payload[0].toInt())
        assertEquals(1, decBtn.payload[1].toInt())
        // Clamped endpoints: 1.5 -> 65535, -0.5 -> 0
        assertEquals(0xff, decBtn.payload[2].toInt() and 0xff)
        assertEquals(0, decBtn.payload[4].toInt() and 0xff)

        val scr = PcControlCodec.mouseScroll(-1f, 2f, 0.5f, 0.5f)
        assertEquals(8, PcControlCodec.decode(scr)!!.payload.size)

        val key = PcControlCodec.key(true, 29, 0x1000)
        val decKey = PcControlCodec.decode(key)!!
        assertEquals(PcStreamProtocol.CTRL_KEY, decKey.type)
        assertEquals(29, ((decKey.payload[1].toInt() and 0xff) shl 8) or (decKey.payload[2].toInt() and 0xff))

        val mon = PcControlCodec.switchMonitor(PcStreamProtocol.MONITOR_NEXT)
        val decMon = PcControlCodec.decode(mon)!!
        assertEquals(PcStreamProtocol.CMD_SWITCH_MONITOR, decMon.payload[0])
        assertEquals(255, decMon.payload[1].toInt() and 0xff)

        val q = PcControlCodec.setQuality(60, 1920, 1080, 100, 160)
        assertEquals(10, PcControlCodec.decode(q)!!.payload.size)

        val kf = PcControlCodec.requestKeyframe()
        assertEquals(PcStreamProtocol.CMD_REQUEST_KEYFRAME, PcControlCodec.decode(kf)!!.payload[0])

        // Truncated or bad magic must return null.
        assertNull(PcControlCodec.decode(mv, 0, mv.size - 1))
        assertNull(PcControlCodec.decode(byteArrayOf(0x00, 0x01, 0x00, 0x00)))
    }

    // ---------------------------------------------------------------- helpers

    private fun hex(s: String): ByteArray {
        val clean = s.filterNot { it.isWhitespace() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
