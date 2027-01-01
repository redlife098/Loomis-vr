package com.loomis.stream

/**
 * Pure-Kotlin themes, layout modes, sticky modifiers, and snippet storage for the floating keyboard.
 * No Android dependencies so everything is unit-tested.
 */
enum class KeyboardTheme(val label: String) {
    VISION_SLATE("Vision Slate"),
    MIDNIGHT_OLED("Midnight OLED"),
    FROST_LIGHT("Frost Light"),
    AMBER_WARM("Amber Warm");

    companion object {
        fun fromIndex(i: Int): KeyboardTheme = entries.getOrElse(i) { VISION_SLATE }
    }
}

enum class KeyboardLayoutMode(val label: String) {
    STANDARD("Standard"),
    COMPACT("Compact"),
    PRO("Pro");

    companion object {
        fun fromIndex(i: Int): KeyboardLayoutMode = entries.getOrElse(i) { STANDARD }
    }
}

class KeyboardPalette(
    val glass: FloatArray,
    val bar: FloatArray,
    val key: FloatArray,
    val space: FloatArray,
    val special: FloatArray,
    val pill: FloatArray,
    val mic: FloatArray,
    val handle: FloatArray,
    val accent: FloatArray,
)

object KeyboardThemes {
    fun palette(theme: KeyboardTheme): KeyboardPalette = when (theme) {
        KeyboardTheme.VISION_SLATE -> KeyboardPalette(
            glass = floatArrayOf(0.302f, 0.341f, 0.388f, 0.78f),
            bar = floatArrayOf(0.137f, 0.197f, 0.254f, 0.94f),
            key = floatArrayOf(0.404f, 0.439f, 0.478f, 0.88f),
            space = floatArrayOf(0.404f, 0.439f, 0.475f, 0.88f),
            special = floatArrayOf(0.170f, 0.186f, 0.213f, 0.90f),
            pill = floatArrayOf(0.416f, 0.463f, 0.518f, 0.86f),
            mic = floatArrayOf(0.330f, 0.390f, 0.447f, 0.88f),
            handle = floatArrayOf(0.652f, 0.695f, 0.747f, 0.92f),
            accent = floatArrayOf(0.30f, 0.56f, 0.96f, 0.92f),
        )
        KeyboardTheme.MIDNIGHT_OLED -> KeyboardPalette(
            glass = floatArrayOf(0.055f, 0.062f, 0.078f, 0.88f),
            bar = floatArrayOf(0.028f, 0.035f, 0.048f, 0.96f),
            key = floatArrayOf(0.145f, 0.160f, 0.188f, 0.94f),
            space = floatArrayOf(0.155f, 0.170f, 0.200f, 0.94f),
            special = floatArrayOf(0.085f, 0.095f, 0.115f, 0.95f),
            pill = floatArrayOf(0.170f, 0.195f, 0.235f, 0.90f),
            mic = floatArrayOf(0.140f, 0.175f, 0.220f, 0.92f),
            handle = floatArrayOf(0.55f, 0.60f, 0.68f, 0.92f),
            accent = floatArrayOf(0.24f, 0.72f, 1.0f, 0.95f),
        )
        KeyboardTheme.FROST_LIGHT -> KeyboardPalette(
            glass = floatArrayOf(0.620f, 0.655f, 0.700f, 0.64f),
            bar = floatArrayOf(0.340f, 0.390f, 0.460f, 0.82f),
            key = floatArrayOf(0.510f, 0.545f, 0.590f, 0.78f),
            space = floatArrayOf(0.520f, 0.555f, 0.600f, 0.78f),
            special = floatArrayOf(0.280f, 0.315f, 0.365f, 0.86f),
            pill = floatArrayOf(0.495f, 0.540f, 0.600f, 0.80f),
            mic = floatArrayOf(0.395f, 0.455f, 0.525f, 0.84f),
            handle = floatArrayOf(0.84f, 0.87f, 0.92f, 0.94f),
            accent = floatArrayOf(0.15f, 0.52f, 0.98f, 0.94f),
        )
        KeyboardTheme.AMBER_WARM -> KeyboardPalette(
            glass = floatArrayOf(0.240f, 0.185f, 0.145f, 0.84f),
            bar = floatArrayOf(0.145f, 0.105f, 0.080f, 0.95f),
            key = floatArrayOf(0.380f, 0.295f, 0.225f, 0.90f),
            space = floatArrayOf(0.390f, 0.305f, 0.235f, 0.90f),
            special = floatArrayOf(0.175f, 0.130f, 0.100f, 0.92f),
            pill = floatArrayOf(0.405f, 0.315f, 0.240f, 0.88f),
            mic = floatArrayOf(0.340f, 0.250f, 0.185f, 0.90f),
            handle = floatArrayOf(0.76f, 0.65f, 0.54f, 0.92f),
            accent = floatArrayOf(0.95f, 0.60f, 0.20f, 0.95f),
        )
    }
}

/** Pure persistence helper for quick text snippets shown in the keyboard's Snippets drawer. */
object KeyboardSnippets {
    const val MAX_SNIPPETS = 8
    const val MAX_LENGTH = 80
    private const val SEP = "\n"

    val DEFAULTS = listOf(
        "https://",
        "git status",
        "@gmail.com",
        "Thanks!",
        "On my way",
        "127.0.0.1:47777",
    )

    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return DEFAULTS
        val list = raw.split(SEP).map { it.trim().take(MAX_LENGTH) }.filter { it.isNotEmpty() }.take(MAX_SNIPPETS)
        return if (list.isEmpty()) DEFAULTS else list
    }

    fun format(list: List<String>): String =
        list.map { it.replace("\r", " ").replace("\n", " ").trim().take(MAX_LENGTH) }
            .filter { it.isNotEmpty() }
            .take(MAX_SNIPPETS)
            .joinToString(SEP)
}

/** Sticky modifier state for Pro keyboard keys (Ctrl, Alt) — 0 off, 1 one-shot, 2 locked. */
class StickyModifier {
    var state = 0
        private set
    val active get() = state != 0
    val locked get() = state == 2
    private var lastTapAt = 0L

    fun tap(nowMs: Long, doubleTapMs: Long = 400L) {
        state = when {
            state == 0 -> 1
            state == 1 -> if (nowMs - lastTapAt < doubleTapMs) 2 else 0
            else -> 0
        }
        lastTapAt = nowMs
    }

    /** Consumes a one-shot modifier after a key press; leaves locked modifiers active. */
    fun consume() {
        if (state == 1) state = 0
    }

    fun reset() {
        state = 0
        lastTapAt = 0L
    }
}
