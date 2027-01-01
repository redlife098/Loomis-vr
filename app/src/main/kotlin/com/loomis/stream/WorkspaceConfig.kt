package com.loomis.stream

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Pure-Kotlin customization models for VR workspace layouts, curved windows, per-app DPI/size/opacity profiles,
 * and snap formations. No Android dependencies so all logic is unit-testable.
 */
enum class SnapFormation(val label: String) {
    ARC("Arc"),
    SIDE_BY_SIDE("Side by side"),
    FOCUS_SIDE("Focus + side"),
    STACKED("Stacked"),
}

/** Per-app window override persisted across sessions (keyed by package name or component). */
data class AppWindowProfile(
    val key: String,
    val size: Float = 1f,
    val dpi: Int = DEFAULT_DPI,
    val opacity: Float = 1f,
    val curve: Float = 0f,
) {
    fun clamped(): AppWindowProfile = copy(
        size = size.coerceIn(MIN_SIZE, MAX_SIZE),
        dpi = dpi.coerceIn(MIN_DPI, MAX_DPI),
        opacity = opacity.coerceIn(MIN_OPACITY, MAX_OPACITY),
        curve = curve.coerceIn(0f, 1f),
    )

    companion object {
        const val MIN_SIZE = 0.5f
        const val MAX_SIZE = 2.5f
        const val MIN_DPI = 160
        const val MAX_DPI = 420
        const val DEFAULT_DPI = 270
        const val MIN_OPACITY = 0.35f
        const val MAX_OPACITY = 1f
    }
}

/** One saved window inside a [WorkspacePreset]. Angles in degrees relative to the preset's center heading. */
data class PresetWindow(
    val kind: Int, // PlacedWindow.APP (0) or PlacedWindow.PC (1)
    val component: String,
    val yawOffset: Float,
    val pitch: Float,
    val distance: Float,
    val size: Float,
    val pixelW: Int,
    val pixelH: Int,
    val dpi: Int = AppWindowProfile.DEFAULT_DPI,
    val opacity: Float = 1f,
    val curve: Float = 0f,
)

/** Named multi-window workspace preset (e.g., "Focus", "Dual monitor", "Coding"). */
data class WorkspacePreset(
    val id: String,
    val name: String,
    val windows: List<PresetWindow>,
)

/** Placement output for a snap formation slot. */
data class FormationSlot(val yawOffset: Float, val pitch: Float, val distance: Float, val sizeScale: Float = 1f)

object WindowCurveMath {
    /** Maximum arc angle (radians) at curve = 1.0 (~60 degrees of wrap across the window width). */
    const val MAX_ARC_RAD = (PI / 3.0).toFloat()

    /**
     * Local Z offset (+Z toward the viewer) for a point at horizontal normalized coordinate [nx] in -0.5..0.5
     * on a window of width [width] and curvature [curve] (0 = flat, 1 = curved wrap).
     * Edges curve gently toward the viewer while the center stays at z = 0, matching curved monitors.
     */
    fun zOffset(nx: Float, width: Float, curve: Float): Float {
        val c = curve.coerceIn(0f, 1f)
        if (c < 0.005f || width <= 0.001f) return 0f
        val theta = c * MAX_ARC_RAD
        val radius = width / theta
        val a = nx * theta
        return radius * (1f - cos(a))
    }

    /**
     * Intersects a ray in panel-local space ([ox], [oy], [oz]) + t * ([dx], [dy], [dz]) with a curved window
     * centered at z = 0, spanning [-width/2, width/2] x [-height/2, height/2], curving toward +Z at its edges.
     * Writes (x, y, t) into [out], where x is the arc-length position along the screen surface.
     * Falls back to flat plane z = 0 when [curve] is near zero.
     */
    fun intersect(
        ox: Float, oy: Float, oz: Float,
        dx: Float, dy: Float, dz: Float,
        width: Float, height: Float, curve: Float,
        out: FloatArray,
    ): Boolean {
        val c = curve.coerceIn(0f, 1f)
        if (c < 0.005f || width <= 0.001f) {
            if (dz >= -0.05f) return false
            val t = -oz / dz
            if (t <= 0f) return false
            out[0] = ox + dx * t
            out[1] = oy + dy * t
            out[2] = t
            return true
        }
        val theta = c * MAX_ARC_RAD
        val radius = width / theta
        // Cylinder axis runs along local Y through (0, y, +radius); viewer sits on the +Z side looking toward -Z.
        val cx = ox
        val cz = oz - radius
        val a = dx * dx + dz * dz
        if (a < 1e-6f) return false
        val b = 2f * (cx * dx + cz * dz)
        val q = cx * cx + cz * cz - radius * radius
        val disc = b * b - 4f * a * q
        if (disc < 0f) return false
        val root = sqrt(disc)
        // Prefer the far concave intersection first (ray entering the cylinder from the viewer side).
        val tFar = (-b + root) / (2f * a)
        val tNear = (-b - root) / (2f * a)
        for (i in 0..1) {
            val t = if (i == 0) tFar else tNear
            if (t <= 0f) continue
            val hx = ox + dx * t
            val hy = oy + dy * t
            val hz = oz + dz * t
            if (hz > radius) continue
            val ang = kotlin.math.atan2(hx, radius - hz)
            if (abs(ang) > theta * 0.55f) continue
            if (abs(hy) > height * 0.65f) continue
            out[0] = ang * radius
            out[1] = hy
            out[2] = t
            return true
        }
        return false
    }

    /** Generates a segmented quad mesh (x, y in -0.5..0.5) as a triangle list for cylindrical curving. */
    fun segmentedQuad(cols: Int = 16, rows: Int = 1): FloatArray {
        val c = cols.coerceAtLeast(1)
        val r = rows.coerceAtLeast(1)
        val data = FloatArray(c * r * 6 * 2)
        var n = 0
        for (j in 0 until r) {
            val y0 = j.toFloat() / r - 0.5f
            val y1 = (j + 1).toFloat() / r - 0.5f
            for (i in 0 until c) {
                val x0 = i.toFloat() / c - 0.5f
                val x1 = (i + 1).toFloat() / c - 0.5f
                data[n++] = x0; data[n++] = y0
                data[n++] = x1; data[n++] = y0
                data[n++] = x0; data[n++] = y1
                data[n++] = x0; data[n++] = y1
                data[n++] = x1; data[n++] = y0
                data[n++] = x1; data[n++] = y1
            }
        }
        return data
    }
}

object WorkspaceLayoutMath {
    /** Computes clean, non-overlapping formation slots for [count] (1..3) windows. */
    fun slots(formation: SnapFormation, count: Int, baseDistance: Float = 2f): List<FormationSlot> {
        val n = count.coerceIn(0, 3)
        if (n == 0) return emptyList()
        val d = baseDistance.coerceIn(1.0f, 6.0f)
        return when (formation) {
            SnapFormation.ARC -> when (n) {
                1 -> listOf(FormationSlot(0f, 0f, d, 1f))
                2 -> listOf(FormationSlot(-24f, 0f, d, 0.96f), FormationSlot(24f, 0f, d, 0.96f))
                else -> listOf(FormationSlot(0f, 0f, d, 1f), FormationSlot(-40f, 0f, d * 1.05f, 0.92f), FormationSlot(40f, 0f, d * 1.05f, 0.92f))
            }
            SnapFormation.SIDE_BY_SIDE -> when (n) {
                1 -> listOf(FormationSlot(0f, 0f, d, 1f))
                2 -> listOf(FormationSlot(-20f, 0f, d, 0.95f), FormationSlot(20f, 0f, d, 0.95f))
                else -> listOf(FormationSlot(-36f, 0f, d * 1.02f, 0.85f), FormationSlot(0f, 0f, d, 0.88f), FormationSlot(36f, 0f, d * 1.02f, 0.85f))
            }
            SnapFormation.FOCUS_SIDE -> when (n) {
                1 -> listOf(FormationSlot(0f, 0f, d, 1.08f))
                2 -> listOf(FormationSlot(-6f, 0f, d, 1.08f), FormationSlot(35f, -2f, d * 1.08f, 0.82f))
                else -> listOf(FormationSlot(0f, 2f, d, 1.08f), FormationSlot(-37f, -4f, d * 1.08f, 0.78f), FormationSlot(37f, -4f, d * 1.08f, 0.78f))
            }
            SnapFormation.STACKED -> when (n) {
                1 -> listOf(FormationSlot(0f, 0f, d, 1f))
                2 -> listOf(FormationSlot(0f, 14f, d, 0.92f), FormationSlot(0f, -15f, d * 0.96f, 0.92f))
                else -> listOf(FormationSlot(0f, 17f, d * 1.02f, 0.88f), FormationSlot(-23f, -14f, d * 0.98f, 0.84f), FormationSlot(23f, -14f, d * 0.98f, 0.84f))
            }
        }
    }
}

/** Pure-Kotlin serialization for per-app window profiles and named workspace presets. */
object WorkspaceStore {
    const val PROFILES_VERSION = 1
    const val PRESETS_VERSION = 1
    const val MAX_PRESETS = 6

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("|", "\\p").replace("\n", " ").replace("\r", " ")
    private fun unescape(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                sb.append(if (n == 'p') '|' else n)
                i += 2
            } else {
                sb.append(s[i])
                i++
            }
        }
        return sb.toString()
    }

    fun formatProfiles(map: Map<String, AppWindowProfile>): String {
        val sb = StringBuilder("loomis-profiles $PROFILES_VERSION\n")
        for (p in map.values.sortedBy { it.key }) {
            val c = p.clamped()
            sb.append(escape(c.key)).append('|')
                .append(c.size).append('|')
                .append(c.dpi).append('|')
                .append(c.opacity).append('|')
                .append(c.curve).append('\n')
        }
        return sb.toString()
    }

    fun parseProfiles(text: String?): MutableMap<String, AppWindowProfile> {
        val out = LinkedHashMap<String, AppWindowProfile>()
        if (text.isNullOrBlank()) return out
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "loomis-profiles $PROFILES_VERSION") return out
        for (line in lines.drop(1)) {
            val parts = splitEscaped(line)
            if (parts.size != 5) continue
            val key = unescape(parts[0]).takeIf { it.isNotEmpty() } ?: continue
            val size = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
            val dpi = parts[2].toIntOrNull() ?: continue
            val opacity = parts[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
            val curve = parts[4].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
            out[key] = AppWindowProfile(key, size, dpi, opacity, curve).clamped()
        }
        return out
    }

    fun formatPresets(list: List<WorkspacePreset>): String {
        val sb = StringBuilder("loomis-presets $PRESETS_VERSION\n")
        for (preset in list.take(MAX_PRESETS)) {
            sb.append("S|").append(escape(preset.id)).append('|').append(escape(preset.name)).append('\n')
            for (w in preset.windows) {
                sb.append("W|").append(w.kind).append('|')
                    .append(escape(w.component)).append('|')
                    .append(w.yawOffset).append('|')
                    .append(w.pitch).append('|')
                    .append(w.distance).append('|')
                    .append(w.size).append('|')
                    .append(w.pixelW).append('|')
                    .append(w.pixelH).append('|')
                    .append(w.dpi).append('|')
                    .append(w.opacity).append('|')
                    .append(w.curve).append('\n')
            }
        }
        return sb.toString()
    }

    fun parsePresets(text: String?): MutableList<WorkspacePreset> {
        val out = ArrayList<WorkspacePreset>()
        if (text.isNullOrBlank()) return out
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "loomis-presets $PRESETS_VERSION") return out
        var curId: String? = null
        var curName = ""
        var curWins = ArrayList<PresetWindow>()
        fun flush() {
            val id = curId ?: return
            if (out.size < MAX_PRESETS) out += WorkspacePreset(id, curName, ArrayList(curWins))
            curId = null
            curWins = ArrayList()
        }
        for (line in lines.drop(1)) {
            val parts = splitEscaped(line)
            when (parts.firstOrNull()) {
                "S" -> {
                    flush()
                    if (parts.size == 3) {
                        val id = unescape(parts[1]).takeIf { it.isNotEmpty() } ?: continue
                        val name = unescape(parts[2]).takeIf { it.isNotEmpty() } ?: id
                        curId = id
                        curName = name
                    }
                }
                "W" -> {
                    if (curId == null || parts.size != 12) continue
                    val kind = parts[1].toIntOrNull()?.takeIf { it == 0 || it == 1 } ?: continue
                    val comp = unescape(parts[2])
                    val yaw = parts[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val pitch = parts[4].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val dist = parts[5].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val size = parts[6].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                    val pxW = parts[7].toIntOrNull()?.takeIf { it in 200..4096 } ?: continue
                    val pxH = parts[8].toIntOrNull()?.takeIf { it in 200..4096 } ?: continue
                    val dpi = parts[9].toIntOrNull()?.coerceIn(AppWindowProfile.MIN_DPI, AppWindowProfile.MAX_DPI) ?: AppWindowProfile.DEFAULT_DPI
                    val opacity = parts[10].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(AppWindowProfile.MIN_OPACITY, AppWindowProfile.MAX_OPACITY) ?: 1f
                    val curve = parts[11].toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                    curWins += PresetWindow(kind, comp, yaw, pitch, dist.coerceIn(0.6f, 12f), size.coerceIn(0.5f, 2.5f), pxW, pxH, dpi, opacity, curve)
                }
            }
        }
        flush()
        return out
    }

    private fun splitEscaped(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '\\' && i + 1 < line.length) {
                cur.append(ch).append(line[i + 1])
                i += 2
            } else if (ch == '|') {
                out += cur.toString()
                cur.setLength(0)
                i++
            } else {
                cur.append(ch)
                i++
            }
        }
        out += cur.toString()
        return out
    }
}
