package com.loomis.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WorkspaceConfigTest {
    @Test fun profileClampsBounds() {
        val p = AppWindowProfile("com.example/.Main", size = 9f, dpi = 50, opacity = 0.05f, curve = 2f).clamped()
        assertEquals(AppWindowProfile.MAX_SIZE, p.size, 1e-5f)
        assertEquals(AppWindowProfile.MIN_DPI, p.dpi)
        assertEquals(AppWindowProfile.MIN_OPACITY, p.opacity, 1e-5f)
        assertEquals(1f, p.curve, 1e-5f)
    }

    @Test fun curveCenterIsZeroAndEdgesBendForward() {
        assertEquals(0f, WindowCurveMath.zOffset(0f, 1.6f, 0f), 1e-6f)
        assertEquals(0f, WindowCurveMath.zOffset(0.5f, 1.6f, 0f), 1e-6f)
        assertEquals(0f, WindowCurveMath.zOffset(0f, 1.6f, 1f), 1e-6f)
        val left = WindowCurveMath.zOffset(-0.5f, 1.6f, 0.8f)
        val right = WindowCurveMath.zOffset(0.5f, 1.6f, 0.8f)
        assertTrue(left > 0.02f)
        assertEquals(left, right, 1e-5f)
    }

    @Test fun curvedIntersectMatchesFlatAtZeroAndHitsArcWhenCurved() {
        val out = FloatArray(3)
        assertTrue(WindowCurveMath.intersect(0f, 0f, 2f, 0f, 0f, -1f, 1.6f, 0.9f, 0f, out))
        assertEquals(0f, out[0], 1e-4f)
        assertEquals(0f, out[1], 1e-4f)
        assertEquals(2f, out[2], 1e-4f)

        assertTrue(WindowCurveMath.intersect(0f, 0f, 2f, 0f, 0f, -1f, 1.6f, 0.9f, 1f, out))
        assertEquals(0f, out[0], 1e-3f)
        assertEquals(2f, out[2], 1e-3f)

        // Off-center ray hits curved edge closer than center plane z=0.
        assertTrue(WindowCurveMath.intersect(0.6f, 0.1f, 2f, 0f, 0f, -1f, 1.6f, 0.9f, 1f, out))
        assertTrue(out[2] < 2f)
        assertTrue(abs(out[0]) > 0.55f)
        assertEquals(0.1f, out[1], 1e-3f)

        // Ray pointing away misses.
        assertFalse(WindowCurveMath.intersect(0f, 0f, 2f, 0f, 0f, 1f, 1.6f, 0.9f, 0f, out))
    }

    @Test fun segmentedQuadVertexCountMatchesColumns() {
        val verts = WindowCurveMath.segmentedQuad(cols = 16, rows = 1)
        assertEquals(16 * 6 * 2, verts.size)
    }

    @Test fun snapFormationsProduceExpectedSlots() {
        assertEquals(0, WorkspaceLayoutMath.slots(SnapFormation.ARC, 0).size)
        for (f in SnapFormation.entries) {
            for (count in 1..3) {
                val slots = WorkspaceLayoutMath.slots(f, count, 2.2f)
                assertEquals(count, slots.size)
            }
        }
        val side = WorkspaceLayoutMath.slots(SnapFormation.SIDE_BY_SIDE, 2)
        assertTrue(side[0].yawOffset < 0f && side[1].yawOffset > 0f)
        val stack = WorkspaceLayoutMath.slots(SnapFormation.STACKED, 2)
        assertTrue(stack[0].pitch > stack[1].pitch)
    }

    @Test fun profilesRoundTripWithEscaping() {
        val input = linkedMapOf(
            "com.example/a|b" to AppWindowProfile("com.example/a|b", 1.35f, 320, 0.8f, 0.45f),
            "org.test/.Main" to AppWindowProfile("org.test/.Main", 0.9f, 220, 1f, 0f),
        )
        val parsed = WorkspaceStore.parseProfiles(WorkspaceStore.formatProfiles(input))
        assertEquals(2, parsed.size)
        val p = parsed["com.example/a|b"]!!
        assertEquals(1.35f, p.size, 1e-5f)
        assertEquals(320, p.dpi)
        assertEquals(0.8f, p.opacity, 1e-5f)
        assertEquals(0.45f, p.curve, 1e-5f)
    }

    @Test fun presetsRoundTripAndIgnoreCorruptLines() {
        val presets = listOf(
            WorkspacePreset(
                "p1", "Coding | Dual",
                listOf(
                    PresetWindow(PlacedWindow.APP, "com.editor/.Main", -15f, 0f, 2.0f, 1.1f, 1200, 720, 260, 0.9f, 0.35f),
                    PresetWindow(PlacedWindow.PC, "", 20f, 2f, 2.2f, 1.25f, 1440, 810, 270, 1f, 0.7f),
                ),
            ),
        )
        val back = WorkspaceStore.parsePresets(WorkspaceStore.formatPresets(presets))
        assertEquals(1, back.size)
        assertEquals("Coding | Dual", back[0].name)
        assertEquals(2, back[0].windows.size)
        assertEquals(0.7f, back[0].windows[1].curve, 1e-5f)
        assertEquals(0, WorkspaceStore.parsePresets("bad header").size)
    }
}
