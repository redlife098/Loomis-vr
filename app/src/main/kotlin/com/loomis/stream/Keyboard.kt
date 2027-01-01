package com.loomis.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

/**
 * visionOS-style floating keyboard for the focused app window.
 *
 * Looks: a visionOS-style keyboard whose layout and colours come from the reference picture (platter 472 x 279 px
 * taken as W 0.80 m by H 0.4729 m, origin at the platter centre, 1 px = 0.001695 m): a frosted, translucent
 * slate glass platter with the room behind it blurred through and light catching the rim; a dark slate-blue top
 * bar with rounded top corners holding the round mic button on the left and the live text preview in the centre
 * (no close button on the bar); three wide grey-blue suggestion pills under the bar; round grey keycaps with
 * white SF Pro Display lettering, softly domed with a lit top lip, a shaded bottom and a live glow when pressed
 * (three rows of 10, 9 and 7 letters, dark shift and delete keys on the third row); a bottom row of a dark "123"
 * key, a dark round-ended emoji key, a wide light space bar and a dark return key; and a detached grab handle
 * below the platter. The small dot at the left of the handle is the close button: look at it (or point at it)
 * and it swells smoothly into a round button with a cross, and clicking it closes the keyboard. The wrist menu
 * ("Hide keys"), the Back key and the home view still dismiss the keyboard too.
 * Everything is drawn in a single pass: the platter, top bar and keys are three extra modes (KEYGLASS, KEYBAR,
 * KEYCAP) of the same quad program every other element uses, so the keyboard adds no render pass, no frame
 * buffer and no blur texture.
 *
 * Motion: opening rises and fades the elements in with a soft stagger (top bar first, keys row by row, pills
 * and handle last); closing fades the platter out; suggestion pills and the preview fade between states. Key
 * presses ease in quickly and glow out softly; the close dot grows into the cross button with the hover ease.
 *
 * Keys go to the focused app window as real key presses (the same Shizuku shell key path the Bluetooth
 * keyboard uses). Without an app window they only fill the preview strip. The mic button explains that voice
 * typing needs a permission the app does not ask for, and the emoji key explains that emoji are not typed.
 */
class Keyboard(
    private val text: TextPainter,
    /** Sends one key press (down and up) to the focused app window; false if no app window can take it. */
    private val keyToApp: (code: Int, meta: Int) -> Boolean,
    /** Plays the short generated click for a key: 0 letter, 1 space, 2 delete, 3 other. */
    private val click: (Int) -> Unit,
    /** Short honest message for the mic and emoji keys. */
    private val notice: (String) -> Unit = {},
    /** Reads current clipboard text when the user taps Paste inside Snippets. */
    private val readClipboard: () -> String? = { null },
    /** Optional mouse-move/click/scroll callbacks for the Pro trackpad drawer. */
    private val onTrackpadMove: (dx: Float, dy: Float) -> Unit = { _, _ -> },
    private val onTrackpadClick: (right: Boolean) -> Unit = {},
    private val onTrackpadScroll: (dx: Float, dy: Float) -> Unit = { _, _ -> },
) {
    /** The panel: anchored in front of the eyes, close enough to touch, moved with the grab bar. */
    val panel = Panel(pitch = PITCH, dist = DIST)

    var visible = false
        private set
    /** True while the keyboard is shown: the pointer follows the index fingertip so keys can be touched directly. */
    val wantsTouch get() = visible && !trackpadActive
    /** Active theme, layout mode, scale, and quick snippets (wired from Prefs). */
    var theme: KeyboardTheme = KeyboardTheme.VISION_SLATE
        set(value) {
            if (field == value) return
            field = value
            if (visible) buildAll()
        }
    var layoutMode: KeyboardLayoutMode = KeyboardLayoutMode.STANDARD
        set(value) {
            if (field == value) return
            field = value
            applyScale()
            if (visible) buildAll()
        }
    var userScale: Float = SCALE
        set(value) {
            val c = value.coerceIn(0.70f, 1.25f)
            if (field == c) return
            field = c
            applyScale()
        }
    var snippets: List<String> = KeyboardSnippets.DEFAULTS
        set(value) {
            field = value
            if (visible && layer == Layer.SNIPPETS) buildAll()
        }
    private val palette get() = KeyboardThemes.palette(theme)
    private fun applyScale() {
        val factor = if (layoutMode == KeyboardLayoutMode.COMPACT) 0.86f else 1f
        val s = (userScale * factor).coerceIn(0.62f, 1.28f)
        panel.targetScale = s
        if (!visible) panel.scale = s
    }

    /** Sticky modifiers for Pro layout (Ctrl, Alt). */
    private val ctrlMod = StickyModifier()
    private val altMod = StickyModifier()
    /** Trackpad surface element & drag tracking. */
    var trackpadElement: Element? = null
        private set
    val trackpadActive get() = layer == Layer.TRACKPAD
    private var tpLastX = 0f
    private var tpLastY = 0f
    private var tpStartX = 0f
    private var tpStartY = 0f
    private var tpMoved = false
    private var tpActive = false
    /** Uptime of the last fingertip contact on the keyboard (ms); 0 if none yet. */
    private var lastTouchAt = 0L
    /** The fingertip is resting on the delete key right now (it repeats while it stays there). */
    private var fingerHeldDelete = false

    private enum class Layer { LETTERS, NUMBERS, SNIPPETS, TRACKPAD }

    private var layer = Layer.LETTERS
    /** Shift: 0 off, 1 next letter only, 2 caps lock. */
    private var shift = 0
    private var lastShiftTap = 0L
    /** What was typed with this keyboard (the preview strip shows its tail). */
    private val buffer = StringBuilder()
    /** Keycaps and their labels: labels follow the hover/press of their cap. */
    private class KeyEl(val cap: Element, val label: Element?)
    /** One suggestion pill: [next] is true for a word that follows what was typed (not a completion). */
    private class Sug(val text: String, val next: Boolean)
    private val keys = ArrayList<KeyEl>()
    private var deleteKey: Element? = null
    private var repeatAt = 0L
    private var caret: Element? = null
    private var caretAt = 0L
    /** The dot at the left of the grab handle: grows into the close button while hovered (looked at or pointed at). */
    private var closeDot: Element? = null
    /** The cross drawn on the close button; its fade follows the dot's hover, so it appears as the dot swells. */
    private var closeGlyph: Element? = null
    /** Elements that belong to the strip (everything after the first [baseCount] panel elements). */
    private var baseCount = 0
    private var stripKey = ""
    private var suggestions: List<Sug> = emptyList()
    /** Current thermal level (set every frame in [update]); hot phones rebuild the strip less often. */
    private var level = ThermalGuard.Level.COOL
    /** The word the shown suggestions were made for (hot phones freeze them until the word is finished). */
    private var frozenFor = ""
    /** Characters sent to the app, cached: key code + meta state pairs. */
    private val charMap = HashMap<Char, IntArray>()
    /** Open animation progress 0..1: elements rise and fade in one after another on open, and sink on close. */
    private var openT = 0f

    init {
        panel.scale = SCALE
        panel.targetScale = SCALE
        panel.alpha = 0f
    }

    // ---------------------------------------------------------------- open, close, move

    /** Opens it in front of the user, a little below eye level, with an empty preview and a soft rise-in. */
    fun open(headYaw: Float) {
        if (!visible) {
            visible = true
            buffer.setLength(0)
            layer = Layer.LETTERS
            shift = 0
            ctrlMod.reset()
            altMod.reset()
            tpActive = false
            stripKey = ""
            frozenFor = ""
            suggestions = emptyList()
            openT = 0f
            panel.alpha = 0f
            panel.yaw = headYaw; panel.targetYaw = headYaw
            panel.pitch = PITCH; panel.targetPitch = PITCH
            panel.dist = DIST
            applyScale()
            buildAll()
        }
        panel.visible = true
    }

    /** Fades the platter out; [update] keeps running until the fade has finished. */
    fun close() {
        if (!visible) return
        visible = false
        panel.visible = false
    }

    /** Recenter: slide it back in front of the given heading, keeping its height and distance. */
    fun face(headYaw: Float) {
        if (visible) panel.targetYaw = headYaw
    }

    /**
     * Every frame. [held] is the element being pressed right now (hold-to-repeat on delete), [grabbed] is
     * true while the grab bar is dragged, [headYaw] the heading of the head.
     */
    fun update(dt: Float, ease: Float, eye: FloatArray, held: Element?, grabbed: Boolean, headYaw: Float, level: ThermalGuard.Level) {
        this.level = level
        if (!visible && panel.alpha < 0.002f && openT < 0.002f) return
        // The keyboard comes along when the user turns well away, so it never gets lost behind them.
        if (visible && !grabbed && abs(angle(headYaw - panel.targetYaw)) > 40f) panel.targetYaw = headYaw
        // Open: soft ease (a little under half a second); the fade out is quicker so dismissing feels snappy.
        val target = if (visible) 1f else 0f
        openT += (target - openT) * (1f - exp(-dt * if (visible) 12f else 18f))
        if (visible && openT > 0.992f) openT = 1f
        if (!visible && openT < 0.004f) openT = 0f
        applyReveal()
        panel.update(if (grabbed) 1f - exp(-dt * 16f) else ease, eye)
        if (!visible) return
        val now = SystemClock.uptimeMillis()
        // Delete repeats while it is held down (after a short delay, like a held key on a hardware keyboard):
        // by a pinch, or by a fingertip resting on the key.
        val heldDown = (held != null && held === deleteKey) || fingerHeldDelete
        if (heldDown) {
            if (repeatAt == 0L) repeatAt = now + REPEAT_DELAY_MS
            else if (now >= repeatAt) {
                repeatAt = now + REPEAT_RATE_MS
                deleteChar()
            }
        } else repeatAt = 0L
        // Caret: solid just after typing or while a key is held, otherwise it blinks.
        caret?.let { c ->
            val on = held != null || fingerHeldDelete || ((now - caretAt) / BLINK_MS) % 2L == 0L
            c.alpha = if (on) 0.95f else 0.12f
        }
    }

    // ---------------------------------------------------------------- proximity hover

    /**
     * Proximity hover: the key under the pointer lights up and rises; as the pointer comes near, the keys
     * around it start to glow too, so the aim can be corrected before the press. [near] is true when the
     * pointer ray falls anywhere around the keyboard, (px, py) is then its panel-local position.
     *
     * Thermal optimization: on a warm phone only the key under the pointer lights up (no neighbour glow);
     * on a hot phone the highlight and the press flash switch without animating.
     */
    fun updateHover(
        dt: Float, near: Boolean, px: Float, py: Float, over: Element?, held: Element?, level: ThermalGuard.Level,
        approach: Float = 1f, fingerDown: Element? = null,
    ) {
        val k = 1f - exp(-dt * 16f)
        val hot = level >= ThermalGuard.Level.HOT
        val range = if (level >= ThermalGuard.Level.WARM) 0f else PROX
        // With a fingertip the ray is the fingertip itself, so neighbour glow would light keys the finger is
        // not over; the key under the fingertip simply brightens as the finger approaches ([approach] < 1).
        val direct = approach < 0.999f
        for (key in keys) {
            val e = key.cap
            val target = when {
                e === over -> if (direct) approach else 1f
                !near || direct || range <= 0f || held != null -> 0f
                else -> {
                    val gap = hypot(px - e.x, py - e.y) - minOf(e.w, e.h) * 0.5f
                    val t = (1f - gap / range).coerceIn(0f, 1f)
                    t * t * PROX_SPILL
                }
            }
            val press = if (e === held || e === fingerDown) 1f else 0f
            e.hover = if (hot) target else e.hover + (target - e.hover) * k
            e.press = if (hot) press else livePress(e.press, press, dt)
            key.label?.let { it.hover = e.hover; it.press = e.press }
        }
        fingerHeldDelete = fingerDown != null && fingerDown === deleteKey
        // Pills, the mic button, the grab bar and the close dot ease like the other panels' buttons.
        for (e in panel.elements) {
            if (e.driven || (e.onClick == null && !e.grab)) continue
            val target = if (e === over) 1f else 0f
            val press = if (e === held) 1f else 0f
            e.hover = if (hot) target else e.hover + (target - e.hover) * k
            e.press = if (hot) press else livePress(e.press, press, dt)
        }
        // The cross on the close button fades in as its dot swells (and out again as the dot shrinks).
        closeDot?.let { d -> closeGlyph?.let { g -> g.fade = d.hover; g.hover = d.hover } }
    }

    /**
     * Press glow ([p] 0..1 toward [target]): lights up fast while the key is held, then glows out gently after the
     * release, so a quick tap still shows a short soft afterglow instead of a hard on/off flash.
     */
    private fun livePress(p: Float, target: Float, dt: Float): Float {
        val rate = if (target > p) PRESS_IN_RATE else PRESS_OUT_RATE
        return p + (target - p) * (1f - exp(-dt * rate))
    }

    /** The pointer went down on [e] (an element of this panel). Delete fires at once and repeats while held. */
    fun onDown(e: Element?) {
        if (e != null && e === deleteKey) {
            repeatAt = 0L
            deleteChar()
        }
    }

    // ---------------------------------------------------------------- direct fingertip touch

    /** True if [e] is one of the keycaps (letters, digits, space, return, shift, delete, layer or emoji key). */
    fun isKey(e: Element?): Boolean {
        if (e == null) return false
        for (i in 0 until keys.size) if (keys[i].cap === e) return true
        return false
    }

    /** The keycap under the panel-local point (px, py), or null when the point is not on a key. */
    fun keyAt(px: Float, py: Float): Element? {
        var best: Element? = null
        var bestD = Float.MAX_VALUE
        for (i in 0 until keys.size) {
            val e = keys[i].cap
            val dx = px - e.x
            val dy = py - e.y
            val d: Float
            if (abs(e.w - e.h) < e.h * 0.2f) {
                // Round key: a circle around its centre, nearest centre wins.
                d = hypot(dx, dy)
                if (d > e.w * 0.5f + TAP_SLOP) continue
            } else {
                // Wide key (space, return, shift, 123, emoji): a rounded rectangle.
                if (abs(dx) > e.w * 0.5f + TAP_SLOP || abs(dy) > e.h * 0.5f + TAP_SLOP) continue
                d = hypot(dx / e.w, dy / e.h) * e.h
            }
            if (d < bestD) {
                bestD = d
                best = e
            }
        }
        return best
    }

    /** A fingertip tap on [e]: delete fires at once and repeats while the fingertip stays; other keys act. */
    fun directTap(e: Element) {
        lastTouchAt = SystemClock.uptimeMillis()
        if (e === deleteKey) {
            repeatAt = 0L
            deleteChar()
        } else e.onClick?.invoke()
    }

    /** Records a fingertip contact (a tap, or a fingertip resting on the glass) at [now]. */
    fun touchNow(now: Long) {
        lastTouchAt = now
    }

    /** True right after fingertip typing: a pinch that lands on a key then is almost always an accident. */
    fun blocksPinch(now: Long): Boolean {
        val since = now - lastTouchAt
        return since in 0 until PINCH_BLOCK_MS
    }

    // ---------------------------------------------------------------- typing

    private fun typeChar(c: Char, kind: Int) {
        emit(c)
        append(c.toString())
        click(kind)
    }

    private fun append(s: String) {
        buffer.append(s)
        if (buffer.length > MAX_TEXT) buffer.delete(0, buffer.length - MAX_TEXT)
        caretAt = SystemClock.uptimeMillis()
        refreshStrip()
    }

    /** Active modifier meta bits (Ctrl / Alt) combined with an event's own meta flags. */
    private fun modMeta(base: Int = 0): Int {
        var m = base
        if (ctrlMod.active) m = m or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (altMod.active) m = m or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return m
    }

    private fun consumeMods() {
        val hadOneShot = ctrlMod.state == 1 || altMod.state == 1
        ctrlMod.consume()
        altMod.consume()
        if (hadOneShot && visible) buildAll()
    }

    /** Sends a special keycode (Esc, Tab, Arrows, Home, End, PgUp, PgDn) with active modifiers. */
    fun sendSpecial(keyCode: Int) {
        keyToApp(keyCode, modMeta(0))
        click(3)
        consumeMods()
    }

    /** Types a multi-character snippet or clipboard string into the focused target. */
    fun typeString(value: String) {
        val clean = value.take(200)
        for (c in clean) {
            if (c == '\n') keyToApp(KeyEvent.KEYCODE_ENTER, 0) else emit(c)
        }
        append(clean)
        click(1)
    }

    /** Trackpad pointer handlers invoked from Scene while dragging on [trackpadElement]. */
    fun trackpadDown(lx: Float, ly: Float) {
        tpActive = true
        tpMoved = false
        tpStartX = lx; tpStartY = ly
        tpLastX = lx; tpLastY = ly
    }

    fun trackpadMove(lx: Float, ly: Float) {
        if (!tpActive) return
        val dx = lx - tpLastX
        val dy = ly - tpLastY
        tpLastX = lx; tpLastY = ly
        if (!tpMoved && hypot(lx - tpStartX, ly - tpStartY) > 0.014f) tpMoved = true
        if (tpMoved) {
            // Convert panel-local meters into normalized cursor/scroll deltas.
            if (abs(dx) > 0.0005f || abs(dy) > 0.0005f) onTrackpadMove(dx * 2.2f, -dy * 2.8f)
        }
    }

    fun trackpadUp() {
        if (!tpActive) return
        tpActive = false
        if (!tpMoved) {
            click(0)
            onTrackpadClick(false)
        }
    }

    /** Sends one character to the focused app window through the virtual key map (letters, digits, symbols). */
    private fun emit(c: Char): Boolean {
        val ev = charEvents(c) ?: return false
        val extra = modMeta(0)
        var ok = false
        var i = 0
        while (i + 1 < ev.size) {
            ok = keyToApp(ev[i], ev[i + 1] or extra) || ok
            i += 2
        }
        if (extra != 0) consumeMods()
        return ok
    }

    /**
     * Key code and meta state pairs that type [c]; cached. The key map returns a DOWN and an UP event for
     * the same press, so only the DOWN events are kept: [keyToApp] already sends both down and up, and sending
     * every event would type each character twice.
     */
    private fun charEvents(c: Char): IntArray? = charMap.getOrPut(c) {
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(c))
        val downs = events?.filter { it.action == KeyEvent.ACTION_DOWN } ?: emptyList()
        IntArray(downs.size * 2) { i -> if (i % 2 == 0) downs[i / 2].keyCode else downs[i / 2].metaState }
    }.takeIf { it.isNotEmpty() }

    private fun deleteChar() {
        keyToApp(KeyEvent.KEYCODE_DEL, 0)
        if (buffer.isNotEmpty()) buffer.setLength(buffer.length - 1)
        caretAt = SystemClock.uptimeMillis()
        click(2)
        refreshStrip()
    }

    private fun enter() {
        keyToApp(KeyEvent.KEYCODE_ENTER, 0)
        append("\n")
        click(3)
    }

    private fun shiftTap() {
        val now = SystemClock.uptimeMillis()
        shift = when {
            shift == 0 -> 1
            shift == 1 -> if (now - lastShiftTap < DOUBLE_TAP_MS) 2 else 0
            else -> 0
        }
        lastShiftTap = now
        click(3)
        buildAll()
    }

    private fun setLayer(next: Layer) {
        layer = next
        shift = 0
        click(3)
        buildAll()
    }

    private fun applySuggestion(s: Sug) {
        val w = currentWord()
        if (s.next) {
            // A next word: finish the word being typed with a space first.
            if (w.isNotEmpty()) {
                emit(' ')
                append(" ")
            }
        } else if (w.isNotEmpty() && s.text.startsWith(w)) {
            // Complete the word being typed.
            val suffix = s.text.substring(w.length) + " "
            for (ch in suffix) emit(ch)
            append(suffix)
            click(1)
            return
        } else {
            // Different word (or different capitalisation): replace what was typed of it first.
            for (i in 0 until w.length) keyToApp(KeyEvent.KEYCODE_DEL, 0)
            if (w.isNotEmpty()) buffer.setLength(buffer.length - w.length)
        }
        val add = s.text + " "
        for (ch in add) emit(ch)
        append(add)
        click(1)
    }

    // ---------------------------------------------------------------- suggestions and preview

    /** The word being typed: letters and apostrophes after the last space or line break. */
    private fun currentWord(): String {
        var i = buffer.length
        while (i > 0 && isWordChar(buffer[i - 1])) i--
        return buffer.substring(i)
    }

    private fun isWordChar(c: Char) = c.isLetter() || c == '\''

    private fun sentenceStart(): Boolean {
        // Skip spaces only: trimEnd() would also drop the line break of the return key.
        var i = buffer.length
        while (i > 0 && buffer[i - 1] == ' ') i--
        if (i == 0) return true
        val last = buffer[i - 1]
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    private fun computeSuggestions(word: String): List<Sug> {
        if (word.isEmpty()) {
            return if (sentenceStart()) listOf(Sug("I", true), Sug("The", true), Sug("I'm", true))
            else listOf(Sug("and", true), Sug("the", true), Sug("to", true))
        }
        val lower = word.lowercase(Locale.getDefault())
        val caps = shift == 2
        val out = ArrayList<Sug>(3)
        // "im" -> "I'm", "dont" -> "don't": words with an apostrophe the keyboard has no key for.
        ALIASES[lower]?.let { out += Sug(matchCase(word, it, caps), false) }
        for (w in WORDS) {
            if (out.size >= 3) break
            if (w.length <= lower.length || !w.startsWith(lower)) continue
            val shown = matchCase(word, w, caps)
            if (out.none { it.text.equals(shown, ignoreCase = true) }) out += Sug(shown, false)
        }
        // The word as typed (accepts it and adds a space) if there is room, then common next words.
        val own = matchCase(word, word, caps)
        if (out.size < 3 && out.none { it.text.equals(own, ignoreCase = true) } && own.length > lower.length) out += Sug(own, false)
        for (extra in listOf(if (sentenceStart()) "I" else "and", if (sentenceStart()) "The" else "the", "to")) {
            if (out.size >= 3) break
            if (out.none { it.text.equals(extra, ignoreCase = true) }) out += Sug(extra, true)
        }
        return out.take(3)
    }

    private fun matchCase(word: String, suggestion: String, caps: Boolean): String {
        // The pronoun I is always written in capitals.
        if (suggestion == "i" || suggestion.startsWith("i'")) return suggestion.replaceFirstChar { it.uppercaseChar() }
        if (caps) return suggestion.uppercase(Locale.getDefault())
        val first = word.firstOrNull() ?: return suggestion
        return if (first.isUpperCase() || sentenceStart()) suggestion.replaceFirstChar { it.uppercaseChar() } else suggestion
    }

    /**
     * The preview shows the tail of what was typed (what you just typed stays in view). Line breaks from
     * the return key show as a gap. Empty: a placeholder like the reference.
     */
    private fun previewText(): String {
        if (buffer.isEmpty()) return "Text Preview"
        val flat = StringBuilder(buffer.length)
        for (c in buffer) flat.append(if (c == '\n') ' ' else c)
        return if (flat.length > PREVIEW_CHARS) "\u2026" + flat.substring(flat.length - PREVIEW_CHARS) else flat.toString()
    }

    /**
     * Rebuilds the strip only when its visible content changes. On a hot phone the suggestions are kept
     * while a word is being extended and only follow the word once it is finished (fewer text textures).
     */
    private fun refreshStrip() {
        val word = currentWord()
        val next: List<Sug> = if (level >= ThermalGuard.Level.HOT && word.isNotEmpty() && frozenFor.isNotEmpty() &&
            word.length > frozenFor.length && word.startsWith(frozenFor, ignoreCase = true)
        ) suggestions else computeSuggestions(word).also { frozenFor = word }
        val preview = previewText()
        val sb = StringBuilder(preview).append('\u0001').append(if (buffer.isEmpty()) '0' else '1')
        for (s in next) sb.append('\u0002').append(s.text).append(if (s.next) '+' else '-')
        val key = sb.toString()
        if (key == stripKey) return
        suggestions = next
        buildStrip(key)
    }

    // ---------------------------------------------------------------- building

    /**
     * Applies the open animation: every element is delayed by how far down the panel it sits, so the top bar
     * and the buttons in it come in first, the key rows follow, and the pills and grab handle arrive last.
     * Each element fades in (appear) while rising a little (rise). At [openT] = 1 everything is fully shown.
     */
    private fun applyReveal() {
        for (e in panel.elements) {
            val d = if (e.mode == Shaders.SHADOW) 0f else ((H / 2f - e.y) / H + 0.15f).coerceIn(0f, 1f)
            val t = ((openT * 1.55f) - d * 0.55f).coerceIn(0f, 1f)
            val s = t * t * (3f - 2f * t)
            e.appear = s
            e.rise = -(1f - s) * 0.026f
        }
    }

    /** Rebuilds platter, top bar, keys, grab handle and strip (on open, layer and shift changes). */
    private fun buildAll() {
        val list = panel.elements
        list.clear()
        keys.clear()
        deleteKey = null
        trackpadElement = null
        caret = null
        closeDot = null
        closeGlyph = null
        val pal = palette
        val platterH = if (layoutMode == KeyboardLayoutMode.PRO) H + PRO_ROW_EXTRA else H
        val platterY = if (layoutMode == KeyboardLayoutMode.PRO) PRO_ROW_EXTRA * 0.5f else 0f
        // Soft drop shadow behind the platter, so it floats above the windows.
        list.add(Element(0f, platterY - 0.006f, W, platterH, Shaders.SHADOW).apply {
            radius = CORNER
            z = -0.02f
            color = floatArrayOf(0f, 0f, 0f, 0.50f)
        })
        // Platter: themed frosted glass over the blurred room, environment or camera behind it.
        list.add(Element(0f, platterY, W, platterH, Shaders.KEYGLASS).apply {
            radius = CORNER
            color = pal.glass.copyOf()
            blocks = true
            z = -0.004f
        })
        // Dark slate-blue top bar fused to the top edge of the platter (top corners rounded like the platter).
        list.add(Element(0f, BAR_Y + (if (layoutMode == KeyboardLayoutMode.PRO) PRO_ROW_EXTRA else 0f), W, BAR_H, Shaders.KEYBAR).apply {
            radius = CORNER
            color = pal.bar.copyOf()
            blocks = true
            z = -0.002f
        })
        buildKeys()
        // Grab handle detached below the platter: a short rounded bar with the close dot beside it, like the
        // reference. The bar moves the keyboard; the dot is a button that swells into a cross close button while
        // it is hovered (looked at or pointed at) and closes the keyboard when clicked.
        list.add(Element(GRAB_X, GRAB_Y, GRAB_W, GRAB_H, Shaders.SOLID).apply {
            radius = GRAB_H / 2f
            color = pal.handle.copyOf()
            grab = true
            hitPad = GRAB_HIT
        })
        val dot = Element(GRAB_DOT_X, GRAB_Y, GRAB_DOT, GRAB_DOT, Shaders.KEYCAP).apply {
            radius = GRAB_DOT / 2f
            color = pal.handle.copyOf()
            z = 0.001f
            grow = CLOSE_GROW
            hitPad = CLOSE_HIT
            blocks = false
            onClick = {
                click(3)
                close()
            }
        }
        list.add(dot)
        closeDot = dot
        // The cross sits on the same spot and only fades in with the dot's hover, so a glance at the dot makes it
        // expand smoothly into a round x button.
        list.add(Element(GRAB_DOT_X, GRAB_Y, CLOSE_GLYPH, CLOSE_GLYPH, Shaders.IMAGE).apply {
            tex = text.glyph(Glyph.CLOSE).id
            z = 0.006f
            fade = 0f
            grow = 0.18f
            blocks = false
            driven = true
        }.also { closeGlyph = it })
        baseCount = list.size
        stripKey = ""
        refreshStrip()
        applyReveal()
    }

    private fun buildKeys() {
        val pal = palette
        if (layoutMode == KeyboardLayoutMode.PRO) buildProRow()
        when (layer) {
            Layer.LETTERS -> {
                val upper = shift != 0
                addRow(ROW1, "qwertyuiop", -4.5f, upper)
                addRow(ROW2, "asdfghjkl", -4f, upper)
                addShift(-SIDE_X, ROW3, shift != 0)
                addRow(ROW3, "zxcvbnm", -3f, upper)
                addDelete(SIDE_X, ROW3)
                addKey(-SIDE_X, ROW4, label = "123", w = SIDE_W, h = SPECIAL_H, em = LAYER_EM, color = pal.special, radius = SIDE_R) { setLayer(Layer.NUMBERS) }
                addEmojiKey(EMOJI_X, ROW4)
                addKey(SPACE_X, ROW4, label = "space", w = SPACE_W, h = SPECIAL_H, em = SPACE_EM, color = pal.space, radius = SPECIAL_H / 2f, dy = 0.0014f) { typeChar(' ', 1) }
                addKey(RET_X, ROW4, label = "return", w = RET_W, h = SPECIAL_H, em = WORD_EM, color = pal.special, radius = SIDE_R, dy = 0.0018f) { enter() }
            }
            Layer.NUMBERS -> {
                addRow(ROW1, "1234567890", -4.5f, false)
                addRow(ROW2, "-/:;()\$&@", -4f, false)
                val sym = ".,?!'\""
                for ((i, ch) in sym.withIndex()) addChar((i - (sym.length - 1) / 2f) * PITCH_X, ROW3, ch, false)
                addDelete(SIDE_X, ROW3)
                addKey(-SIDE_X, ROW4, label = "ABC", w = SIDE_W, h = SPECIAL_H, em = LAYER_EM, color = pal.special, radius = SIDE_R) { setLayer(Layer.LETTERS) }
                addEmojiKey(EMOJI_X, ROW4)
                addKey(SPACE_X, ROW4, label = "space", w = SPACE_W, h = SPECIAL_H, em = SPACE_EM, color = pal.space, radius = SPECIAL_H / 2f, dy = 0.0014f) { typeChar(' ', 1) }
                addKey(RET_X, ROW4, label = "return", w = RET_W, h = SPECIAL_H, em = WORD_EM, color = pal.special, radius = SIDE_R, dy = 0.0018f) { enter() }
            }
            Layer.SNIPPETS -> {
                val items = snippets.take(6)
                for ((i, s) in items.withIndex()) {
                    val col = i % 2
                    val row = i / 2
                    val x = if (col == 0) -0.19f else 0.19f
                    val y = ROW1 - row * 0.075f
                    val label = if (s.length > 20) s.take(19) + "…" else s
                    addKey(x, y, label = label, w = 0.355f, h = 0.058f, em = 0.0155f, color = pal.key, radius = 0.029f) {
                        typeString(s)
                    }
                }
                addKey(-0.275f, ROW4, label = "ABC", w = 0.16f, h = SPECIAL_H, em = LAYER_EM, color = pal.special, radius = SIDE_R) { setLayer(Layer.LETTERS) }
                addKey(0f, ROW4, label = "Paste clipboard", w = 0.32f, h = SPECIAL_H, em = 0.016f, color = pal.accent, radius = SPECIAL_H / 2f) {
                    val clip = readClipboard()?.takeIf { it.isNotEmpty() }
                    if (clip == null) notice("Clipboard is empty")
                    else typeString(clip)
                }
                addKey(0.275f, ROW4, label = "Trackpad", w = 0.16f, h = SPECIAL_H, em = 0.0155f, color = pal.special, radius = SIDE_R) { setLayer(Layer.TRACKPAD) }
            }
            Layer.TRACKPAD -> {
                val pad = Element(0f, ROW2 + 0.012f, 0.72f, 0.21f, Shaders.KEYCAP).apply {
                    radius = 0.028f
                    color = pal.special.copyOf()
                    z = 0.002f
                    blocks = true
                    onClick = {}
                }
                panel.add(pad)
                trackpadElement = pad
                val hint = text.text("Drag to move cursor · Tap to click", 500, 32f, true)
                val hh = 0.015f * hint.height / TextPainter.PX
                val hw = hh * hint.width / hint.height
                panel.add(Element(0f, ROW2 + 0.012f, hw, hh, Shaders.IMAGE).apply {
                    tex = hint.id; z = 0.005f; alpha = 0.65f; blocks = false
                })
                addKey(-0.295f, ROW4, label = "ABC", w = 0.13f, h = SPECIAL_H, em = LAYER_EM, color = pal.special, radius = SIDE_R) { setLayer(Layer.LETTERS) }
                addKey(-0.145f, ROW4, label = "L Click", w = 0.14f, h = SPECIAL_H, em = 0.0155f, color = pal.key, radius = SIDE_R) { click(0); onTrackpadClick(false) }
                addKey(0.015f, ROW4, label = "R Click", w = 0.14f, h = SPECIAL_H, em = 0.0155f, color = pal.key, radius = SIDE_R) { click(0); onTrackpadClick(true) }
                addKey(0.165f, ROW4, label = "Scr ▲", w = 0.13f, h = SPECIAL_H, em = 0.0155f, color = pal.special, radius = SIDE_R) { click(3); onTrackpadScroll(0f, 1.5f) }
                addKey(0.305f, ROW4, label = "Scr ▼", w = 0.13f, h = SPECIAL_H, em = 0.0155f, color = pal.special, radius = SIDE_R) { click(3); onTrackpadScroll(0f, -1.5f) }
            }
        }
    }

    /** Pro function/modifier/navigation row (shown above QWERTY when [layoutMode] is [KeyboardLayoutMode.PRO]). */
    private fun buildProRow() {
        val pal = palette
        val y = ROW1 + PRO_ROW_DY
        val defs = listOf(
            Triple("Esc", 0.066f) { sendSpecial(KeyEvent.KEYCODE_ESCAPE) },
            Triple("Tab", 0.066f) { sendSpecial(KeyEvent.KEYCODE_TAB) },
            Triple("Ctrl", 0.072f) { ctrlMod.tap(SystemClock.uptimeMillis()); click(3); buildAll() },
            Triple("Alt", 0.066f) { altMod.tap(SystemClock.uptimeMillis()); click(3); buildAll() },
            Triple("←", 0.056f) { sendSpecial(KeyEvent.KEYCODE_DPAD_LEFT) },
            Triple("↓", 0.056f) { sendSpecial(KeyEvent.KEYCODE_DPAD_DOWN) },
            Triple("↑", 0.056f) { sendSpecial(KeyEvent.KEYCODE_DPAD_UP) },
            Triple("→", 0.056f) { sendSpecial(KeyEvent.KEYCODE_DPAD_RIGHT) },
            Triple("Snip", 0.074f) { setLayer(if (layer == Layer.SNIPPETS) Layer.LETTERS else Layer.SNIPPETS) },
            Triple("Pad", 0.070f) { setLayer(if (layer == Layer.TRACKPAD) Layer.LETTERS else Layer.TRACKPAD) },
        )
        val gap = 0.011f
        val total = defs.sumOf { it.second.toDouble() }.toFloat() + gap * (defs.size - 1)
        var x = -total * 0.5f
        for ((lbl, w, act) in defs) {
            val active = (lbl == "Ctrl" && ctrlMod.active) || (lbl == "Alt" && altMod.active) ||
                (lbl == "Snip" && layer == Layer.SNIPPETS) || (lbl == "Pad" && layer == Layer.TRACKPAD)
            val cx = x + w * 0.5f
            addKey(cx, y, label = lbl, w = w, h = 0.044f, em = 0.0145f, color = if (active) pal.accent else pal.special, radius = 0.022f, action = act)
            x += w + gap
        }
    }

    private fun addRow(y: Float, chars: String, first: Float, upper: Boolean) {
        for ((i, ch) in chars.withIndex()) addChar((first + i) * PITCH_X, y, ch, upper)
    }

    private fun addChar(x: Float, y: Float, ch: Char, upper: Boolean) {
        val shown = if (upper) ch.uppercaseChar() else ch
        addKey(x, y, label = shown.toString(), em = KEY_EM, color = palette.key, dy = letterDy(shown)) {
            typeChar(if (shift != 0) ch.uppercaseChar() else ch, 0)
            // One-shot shift: back to lowercase after one letter.
            if (shift == 1) {
                shift = 0
                buildAll()
            }
        }
    }

    /**
     * Vertical nudge (m) that puts the ink of [c] in the middle of its keycap, as in the reference: the text
     * box holds the whole ascender-to-descender line, so letters without descenders have to move up a little
     * and descenders (g j p q y) more.
     */
    private fun letterDy(c: Char): Float = when (c) {
        in "gjpqy" -> -0.19f * KEY_EM + 0.0034f
        in "bdfhklti" -> 0.0034f
        in '0'..'9' -> 0.0034f
        else -> -0.09f * KEY_EM + 0.0034f
    }

    private fun addShift(x: Float, y: Float, active: Boolean) {
        val pal = palette
        addKey(x, y, glyph = Glyph.SHIFT, w = SIDE_W, h = SPECIAL_H, color = if (active) pal.accent else pal.special, glyphSize = SHIFT_GLYPH, radius = SIDE_R) { shiftTap() }
        if (active) keys.last().label?.color = floatArrayOf(0.72f, 0.88f, 1f, 1f)
    }

    private fun addDelete(x: Float, y: Float) {
        // Fires on press (see onDown) and repeats while held; the click itself does nothing.
        deleteKey = addKey(x, y, glyph = Glyph.DELETE, w = SIDE_W, h = SPECIAL_H, color = palette.special, glyphSize = DELETE_GLYPH, radius = SIDE_R) {}
    }

    /** Opens the quick Snippets & clipboard drawer (replaces the old dead emoji notice). */
    private fun addEmojiKey(x: Float, y: Float) {
        addKey(x, y, glyph = Glyph.SNIPPET, w = EMOJI_W, h = SPECIAL_H, color = palette.special, glyphSize = 0.028f, radius = SPECIAL_H / 2f) {
            setLayer(if (layer == Layer.SNIPPETS) Layer.LETTERS else Layer.SNIPPETS)
        }
    }

    /**
     * Adds a keycap (round unless w/h/radius say otherwise) with its label or icon, and records it for hover.
     * [dy] moves the label vertically so its ink sits in the middle of the cap as in the reference picture.
     */
    private fun addKey(
        x: Float, y: Float, label: String = "", w: Float = KEY, h: Float = KEY, em: Float = KEY_EM,
        color: FloatArray = KEY_COLOR, glyph: Glyph? = null, glyphSize: Float = GLYPH_BOX, radius: Float = w / 2f,
        dy: Float = 0f, action: () -> Unit,
    ): Element {
        val cap = Element(x, y, w, h, Shaders.KEYCAP).apply {
            this.color = color.copyOf()
            this.radius = radius
            lift = LIFT
            grow = GROW
            hitPad = 0.002f
            onClick = action
            driven = true
        }
        panel.add(cap)
        var lab: Element? = null
        if (glyph != null) {
            lab = Element(x, y, glyphSize, glyphSize, Shaders.IMAGE).apply {
                tex = text.glyph(glyph).id
                z = 0.004f
                alpha = 0.96f
                lift = LIFT
                grow = GROW
            }
        } else if (label.isNotEmpty()) {
            val t = text.text(label, 600, maxEmFor(label.length), true)
            val lh = em * t.height / TextPainter.PX
            val lw = lh * t.width / t.height
            lab = Element(x, y + dy, lw, lh, Shaders.IMAGE).apply {
                tex = t.id
                z = 0.004f
                alpha = 1f
                lift = LIFT
                grow = GROW
            }
        }
        if (lab != null) panel.add(lab)
        keys += KeyEl(cap, lab)
        return cap
    }

    /**
     * Rebuilds the strip after the base elements: the live preview in the top bar with its caret, the round
     * mic button and the three suggestion pills. Only runs when the visible content actually changed. All
     * keyboard lettering is set in SF Pro Display. Like the reference there is no close button on the bar: the
     * close button is the dot beside the grab handle, and the wrist menu ("Hide keys"), the Back key and the
     * home view dismiss the keyboard too.
     */
    private fun buildStrip(key: String) {
        val list = panel.elements
        while (list.size > baseCount) list.removeAt(list.size - 1)
        caret = null
        val pal = palette
        val yShift = if (layoutMode == KeyboardLayoutMode.PRO) PRO_ROW_EXTRA else 0f
        val empty = buffer.isEmpty()
        val t = text.text(previewText(), if (empty) 560 else 620, maxEmFor(PREVIEW_CHARS + 2), true)
        val h = PREVIEW_EM * t.height / TextPainter.PX
        val w = h * t.width / t.height
        val caretW = 0.003f
        val total = if (empty) w else w + 0.006f + caretW
        val x0 = -total / 2f
        // Preview, centred in the top bar: soft grey placeholder, bright once something is typed.
        list.add(Element(x0 + w / 2f, STRIP_PREVIEW + yShift, w, h, Shaders.IMAGE).apply {
            tex = t.id
            z = 0.004f
            color = if (empty) floatArrayOf(0.86f, 0.90f, 0.95f, 0.74f) else floatArrayOf(1f, 1f, 1f, 1f)
            blocks = false
        })
        if (!empty) {
            caret = Element(x0 + w + 0.006f + caretW / 2f, STRIP_PREVIEW + yShift, caretW, h * 0.56f, Shaders.SOLID).apply {
                radius = caretW / 2f
                color = floatArrayOf(0.72f, 0.86f, 1f, 0.95f)
                z = 0.006f
                blocks = false
            }
            caret?.let { list.add(it) }
        }
        // Round mic button at the left end of the bar (voice needs a permission the app does not ask for).
        list.add(Element(MIC_X, BAR_Y + yShift, MIC_D, MIC_D, Shaders.KEYCAP).apply {
            radius = MIC_D / 2f
            color = pal.mic.copyOf()
            z = 0.003f
            lift = 0.02f
            grow = 0.05f
            blocks = false
            hitPad = 0.006f
            onClick = {
                click(3)
                notice("Voice typing is off: Loomis does not use the microphone")
            }
        })
        list.add(Element(MIC_X, BAR_Y + yShift, MIC_GLYPH, MIC_GLYPH, Shaders.IMAGE).apply {
            tex = text.glyph(Glyph.MIC).id
            z = 0.007f
            alpha = 0.97f
            blocks = false
        })
        // Right end of the bar: compact trackpad toggle button so cursor control is one tap away.
        list.add(Element(-MIC_X, BAR_Y + yShift, MIC_D, MIC_D, Shaders.KEYCAP).apply {
            radius = MIC_D / 2f
            color = (if (layer == Layer.TRACKPAD) pal.accent else pal.mic).copyOf()
            z = 0.003f
            lift = 0.02f
            grow = 0.05f
            blocks = false
            hitPad = 0.006f
            onClick = { setLayer(if (layer == Layer.TRACKPAD) Layer.LETTERS else Layer.TRACKPAD) }
        })
        list.add(Element(-MIC_X, BAR_Y + yShift, MIC_GLYPH, MIC_GLYPH, Shaders.IMAGE).apply {
            tex = text.glyph(Glyph.TRACKPAD).id
            z = 0.007f
            alpha = 0.97f
            blocks = false
        })
        // Three wide suggestion pills under the bar.
        for (i in 0 until 3) {
            val s = suggestions.getOrNull(i) ?: continue
            val x = PILL_X0 + i * PILL_DX
            list.add(Element(x, STRIP_PILLS + yShift, PILL_W, PILL_H, Shaders.KEYCAP).apply {
                radius = PILL_R
                color = pal.pill.copyOf()
                z = 0.002f
                lift = 0.03f
                grow = 0.04f
                blocks = false
                hitPad = 0.008f
                onClick = { applySuggestion(s) }
            })
            val st = text.text(s.text, 560, maxEmFor(13), true)
            val sh = PILL_EM * st.height / TextPainter.PX
            val sw = sh * st.width / st.height
            list.add(Element(x, STRIP_PILLS + yShift + PILL_TEXT_DY, sw, sh, Shaders.IMAGE).apply {
                tex = st.id
                z = 0.006f
                alpha = 0.97f
                blocks = false
            })
        }
        stripKey = key
        applyReveal()
    }

    companion object {
        // Layout in panel-local meters, measured from the reference picture: its platter is 472 x 279 px,
        // taken as W = 0.80 m by H = 0.4729 m with the origin at the platter centre (1 px = 0.001695 m).
        // The panel itself is drawn SCALE times smaller (see init).
        const val W = 0.80f
        const val H = 0.4729f
        const val PRO_ROW_DY = 0.062f
        const val PRO_ROW_EXTRA = 0.064f
        const val SCALE = 0.90f
        /** Distance of the keyboard from the eyes (m): close enough to type on with the index fingertip. */
        const val DIST = 0.70f
        const val PITCH = -18f
        /** Platter corner radius (reference: about 28.5 px). */
        const val CORNER = 0.048f
        /** Round letter keys: 38 px across, column pitch 45.2 px. */
        const val KEY = 0.0644f
        const val PITCH_X = 0.0766f
        /** Row centre heights (reference rows at 166 / 210 / 254.5 / 299.5 px), pitch 44.5 px. */
        const val ROW1 = 0.0475f
        const val ROW2 = -0.0271f
        const val ROW3 = -0.1025f
        const val ROW4 = -0.1788f
        /** Dark special keys left/right of row 3: 50 px wide, 40 px tall, centred 37 px left/right of centre. */
        const val SIDE_X = 0.3356f
        const val SIDE_W = 0.0847f
        const val SPECIAL_H = 0.0678f
        /** Corner radius of shift, delete, 123 / ABC and return (reference: about 18.5 px, near round-ended). */
        const val SIDE_R = 0.031f
        /** Emoji key: 50 px wide with fully round ends, 14 px left of centre. */
        const val EMOJI_X = -0.2407f
        const val EMOJI_W = 0.0847f
        /** Space bar: 227 px wide (258.5 .. 485.5), centred 2.5 px right of the platter centre, round ends. */
        const val SPACE_X = 0.0042f
        const val SPACE_W = 0.3848f
        /** Return: 100 px wide, centred 162 px right of centre. */
        const val RET_X = 0.2949f
        const val RET_W = 0.1695f
        /** Top bar: 41 px tall, fused to the top of the platter; the 1 px lighter platter rim stays visible above it. */
        const val BAR_H = 0.0695f
        const val BAR_TOP = 0.0017f
        const val BAR_Y = H / 2f - BAR_TOP - BAR_H / 2f
        /** Vertical centre of the preview text in the bar (ink of "Text Preview" sits at y = 74 px). */
        const val STRIP_PREVIEW = 0.2034f
        /** Suggestion pills: tops at 108 px, 27 px tall, 139 px wide, centres 150.25 px apart. */
        const val STRIP_PILLS = 0.1237f
        const val PILL_W = 0.236f
        const val PILL_H = 0.0458f
        const val PILL_R = PILL_H / 2f
        const val PILL_X0 = -0.2559f
        const val PILL_DX = 0.2547f
        /** Pill words with ascenders and descenders ("apple") need to rise a little to look centred. */
        const val PILL_TEXT_DY = 0.0007f
        /** Mic button: 27 px circle, centre 206.5 px left of the platter centre. */
        const val MIC_X = -0.3500f
        const val MIC_D = 0.046f
        /** Grab handle: dot 11 px at x = 289 px, bar 108 x 9 px centred at x = 367.5 px, both at y = 356 px. */
        const val GRAB_Y = -H / 2f - 0.038f
        const val GRAB_X = -0.0034f
        const val GRAB_W = 0.183f
        const val GRAB_H = 0.015f
        const val GRAB_DOT_X = -0.1365f
        /** Close button at rest: the small handle dot from the reference. */
        const val GRAB_DOT = 0.0186f
        const val GRAB_HIT = 0.036f
        /** While hovered the dot swells to 1 + CLOSE_GROW times its size (about 4 cm across, like the mic button). */
        const val CLOSE_GROW = 1.15f
        /** Cross drawn on the swelled button (it fades and grows in with the hover). */
        const val CLOSE_GLYPH = 0.025f
        /** Extra reach around the close dot so it is easy to look at or touch. */
        const val CLOSE_HIT = 0.022f
        /** Press glow easing: lights up quickly, glows out softly after release. */
        const val PRESS_IN_RATE = 30f
        const val PRESS_OUT_RATE = 11f
        const val LIFT = 0.05f
        const val GROW = 0.07f
        /** Icon sizes (element boxes; the drawn icon fills about three quarters of the box). */
        const val GLYPH_BOX = 0.030f
        const val MIC_GLYPH = 0.026f
        const val SHIFT_GLYPH = 0.028f
        const val DELETE_GLYPH = 0.030f
        const val EMOJI_GLYPH = 0.0335f
        // Text sizes as font sizes in meters (em), measured from the reference letter heights and widths.
        const val PREVIEW_EM = 0.0168f
        const val PILL_EM = 0.0180f
        const val KEY_EM = 0.0215f
        const val SPACE_EM = 0.0186f
        const val WORD_EM = 0.0188f
        const val LAYER_EM = 0.0190f
        const val MAX_TEXT = 200
        const val PREVIEW_CHARS = 24
        /** How far before its edge a key starts to glow as the pointer approaches (meters). */
        const val PROX = 0.055f
        /** How strongly neighbouring keys glow compared with the key under the pointer. */
        const val PROX_SPILL = 0.5f
        const val BLINK_MS = 530L
        /** Extra reach around a keycap for a fingertip tap (panel-local meters). */
        const val TAP_SLOP = 0.006f
        /** After fingertip typing, pinches on keys are ignored for this long (ms). */
        const val PINCH_BLOCK_MS = 2500L
        /** Look-to-type: how far around the keyboard (panel meters) the gaze may be to enter the typing zone. */
        const val LOOK_IN = 0.0f
        /** Extra margin around the keyboard that keeps look-to-type on once it started, so the edges do not flicker. */
        const val LOOK_OUT = 0.030f
        const val DOUBLE_TAP_MS = 400L
        const val REPEAT_DELAY_MS = 420L
        const val REPEAT_RATE_MS = 80L
        // Colours from the reference picture (sRGB, 0..1), softened for the 3D glass look. The shader gives every
        // KEYCAP a gentle top-to-bottom dome (about 0.87 at the bottom to 1.10 at the top of the base colour), a
        // lit top lip and a shaded bottom lip; the alphas make the keyboard translucent over the blurred room like
        // visionOS while keeping the white lettering readable. All of it is still drawn in the single quad pass.
        // Platter: frosted slate glass, reference grey #4c5660; alpha 0.78 lets the blurred room show through.
        val GLASS_COLOR = floatArrayOf(0.302f, 0.341f, 0.388f, 0.78f)
        // Top bar: dark slate blue, reference #253544, slightly translucent gel.
        val BAR_COLOR = floatArrayOf(0.137f, 0.197f, 0.254f, 0.94f)
        // Letter keys: light grey, reference #666e77; a little translucent so they read as soft gel keys.
        val KEY_COLOR = floatArrayOf(0.404f, 0.439f, 0.478f, 0.88f)
        // Space bar: the same grey family, a touch warmer than the keys, reference #666f78.
        val SPACE_COLOR = floatArrayOf(0.404f, 0.439f, 0.475f, 0.88f)
        // Shift, delete, 123, emoji and return: dark charcoal, reference #2c3037.
        val SPECIAL_COLOR = floatArrayOf(0.170f, 0.186f, 0.213f, 0.90f)
        // Suggestion pills: grey blue, reference #677381..#687482.
        val PILL_COLOR = floatArrayOf(0.416f, 0.463f, 0.518f, 0.86f)
        // Mic button: grey blue, reference about #556371.
        val MIC_COLOR = floatArrayOf(0.330f, 0.390f, 0.447f, 0.88f)
        // Grab handle (close dot and bar): light grey, reference #a5b1bd over the room.
        val HANDLE_COLOR = floatArrayOf(0.652f, 0.695f, 0.747f, 0.92f)
        /** Shift locked: blue accent. */
        val SHIFT_ON_COLOR = floatArrayOf(0.30f, 0.56f, 0.96f, 0.92f)

        /** Common English words in rough frequency order (prefix completions come from this list). */
        private val WORDS = (
            "the be to of and a in that have i you it for not on with he as do at this but his by from they we say her she or an will my one all would there their what so up out if about who get which go me when make can like time no just him know take people into year your good some could them see other than then now look only come its over think also back after use two how our work first well way even new want because any these give day most us is was are been has had were said did got made find long down should while own still last many much where before between under never again every another same place right old great little world worldwide house both three feel high keep end put thing home read hand large add city play small number off always move night live point believe hold bring happen write provide sit stand lose pay meet include continue set learn change lead understand watch follow stop create speak allow appear love real open walk win offer remember order water body music money story fact month lot study book eye job word business issue side kind head far black white true half hour game line law car power help talk turn start might show hear ask need mean try tell call become leave let begin seem four five six seven eight nine ten hundred thousand million today tomorrow yesterday morning evening week weekend minute second please thanks thank sorry hello hi hey yes yeah okay sure maybe really very too quite pretty nice happy sad tired hungry busy ready free easy hard difficult important different possible available interesting beautiful amazing awesome perfect wonderful welcome goodbye friend family mother father mom dad brother sister child children baby man woman person everyone someone anyone nothing something anything everything name email phone address message picture photo video screen computer laptop internet website app file folder document open send receive reply read write check update download upload click link button search google youtube music video camera window door room table chair floor wall window light dark red blue green yellow orange purple pink brown gray silver gold big small fast slow hot cold warm cool new old young early late next last week month year money price cost buy sell shop store market pay card bank account number password user login logout sign account settings options menu page title text line letter email inbox sent draft attach subject dear regards best wishes love thanks cheers"

                ).split(" ")

        /**
         * Words with an apostrophe, typed without it ("im" -> "I'm"). The pronoun "I" is here too so a lone
         * lowercase "i" is offered as "I".
         */
        private val ALIASES = mapOf(
            "i" to "I", "im" to "I'm", "ive" to "I've", "dont" to "don't", "cant" to "can't", "wont" to "won't",
            "didnt" to "didn't", "doesnt" to "doesn't", "isnt" to "isn't", "arent" to "aren't", "wasnt" to "wasn't",
            "werent" to "weren't", "hasnt" to "hasn't", "havent" to "haven't", "hadnt" to "hadn't",
            "wouldnt" to "wouldn't", "couldnt" to "couldn't", "shouldnt" to "shouldn't", "youre" to "you're",
            "youve" to "you've", "youll" to "you'll", "theyre" to "they're", "theyve" to "they've", "theyll" to "they'll",
            "weve" to "we've", "hes" to "he's", "shes" to "she's", "thats" to "that's", "theres" to "there's",
            "whats" to "what's", "lets" to "let's", "whos" to "who's", "heres" to "here's",
        )

        /** Ellipsize width (in em) that fits about [chars] characters, so labels never get cut short. */
        private fun maxEmFor(chars: Int) = (chars + 1) * 0.62f

        private fun angle(d: Float) = ((d + 540f) % 360f + 360f) % 360f - 180f
    }
}

/**
 * Short generated key clicks: no sound files and no extra permission. Each kind is rendered once into a
 * tiny PCM buffer and played on a static AudioTrack that is released a moment after the clip ends.
 */
class KeySound {
    private val handler = Handler(Looper.getMainLooper())
    private var track: AudioTrack? = null
    private var token = 0

    /** kind: 0 letter, 1 space, 2 delete, 3 other (shift, layer, return, suggestion, close). */
    fun play(kind: Int) {
        val k = kind.coerceIn(0, 3)
        handler.post {
            val pcm = CLIPS.getOrPut(k) { synth(k) }
            val old = track
            track = runCatching { start(pcm) }.getOrNull()
            old?.let { t -> runCatching { t.stop() }; runCatching { t.release() } }
            val mine = ++token
            handler.postDelayed({ if (mine == token) stop() }, pcm.size * 1000L / RATE + 60L)
        }
    }

    /** Stops and releases the current clip (leaving VR). */
    fun stop() {
        handler.post {
            token++
            track?.let { t -> runCatching { t.stop() }; runCatching { t.release() } }
            track = null
        }
    }

    private fun start(pcm: ShortArray): AudioTrack {
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(pcm, 0, pcm.size)
        t.play()
        return t
    }

    private companion object {
        const val RATE = 44100
        val CLIPS = HashMap<Int, ShortArray>()

        /** A very short "tick": a sine that drops in pitch, with a tiny noise burst at the start. */
        fun synth(kind: Int): ShortArray {
            val ms = when (kind) { 1 -> 44; 2 -> 26; 3 -> 32; else -> 28 }
            val f0 = when (kind) { 1 -> 520.0; 2 -> 820.0; 3 -> 1160.0; else -> 1380.0 }
            val f1 = when (kind) { 1 -> 300.0; 2 -> 620.0; 3 -> 940.0; else -> 1030.0 }
            val amp = if (kind == 1) 0.36 else 0.30
            val n = RATE * ms / 1000
            val out = ShortArray(n)
            var phase = 0.0
            var seed = 7919 + kind * 131
            for (i in 0 until n) {
                val u = i.toDouble() / n
                val f = f0 + (f1 - f0) * u
                phase += 2.0 * PI * f / RATE
                // Fast attack, exponential decay.
                val env = (i + 1).toDouble().div(RATE * 0.0015).coerceAtMost(1.0) * exp(-u * 6.5)
                seed = seed * 1103515245 + 12345
                val noise = ((seed ushr 16) and 0x7fff) / 32767.0 - 0.5
                val burst = noise * (1.0 - u).coerceAtLeast(0.0).let { if (u < 0.12) it / 0.12 else 0.0 }
                val v = (0.72 * sin(phase) + 0.22 * sin(phase * 2.0) + 0.35 * burst) * env * amp
                out[i] = (v * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            }
            return out
        }
    }
}
