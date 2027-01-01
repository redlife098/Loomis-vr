package com.loomis.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardProTest {
    @Test fun allThemesHaveValidRgbaColors() {
        for (theme in KeyboardTheme.entries) {
            val p = KeyboardThemes.palette(theme)
            for (c in listOf(p.glass, p.bar, p.key, p.space, p.special, p.pill, p.mic, p.handle, p.accent)) {
                assertEquals(4, c.size)
                for (ch in c) assertTrue(ch in 0f..1f)
            }
        }
    }

    @Test fun snippetsRoundTripAndEnforceLimits() {
        assertEquals(KeyboardSnippets.DEFAULTS, KeyboardSnippets.parse(null))
        assertEquals(KeyboardSnippets.DEFAULTS, KeyboardSnippets.parse("   "))
        val many = (1..12).map { "Snippet $it" }
        val parsed = KeyboardSnippets.parse(KeyboardSnippets.format(many))
        assertEquals(KeyboardSnippets.MAX_SNIPPETS, parsed.size)
        assertEquals("Snippet 1", parsed.first())
    }

    @Test fun stickyModifierSupportsOneShotAndDoubleTapLock() {
        val m = StickyModifier()
        assertFalse(m.active)
        m.tap(1000L)
        assertEquals(1, m.state)
        assertTrue(m.active)
        m.consume()
        assertEquals(0, m.state)

        // Double tap locks it across consumes.
        m.tap(2000L)
        m.tap(2200L)
        assertEquals(2, m.state)
        assertTrue(m.locked)
        m.consume()
        assertTrue(m.active)
        m.tap(3000L)
        assertFalse(m.active)
    }
}
