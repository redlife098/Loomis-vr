package com.loomis.stream

/**
 * Pure-Kotlin catalog for multi-room spatial memory (named rooms, switcher, visualizer mode).
 * No Android dependencies so all serialization and mutation rules are unit-tested.
 */
enum class RoomVisualizerMode(val label: String) {
    AUTO("Auto"),
    OFF("Off"),
    PLANES("Planes"),
    WIREFRAME("Wireframe");

    companion object {
        fun fromIndex(i: Int): RoomVisualizerMode = entries.getOrElse(i) { AUTO }
    }
}

data class RoomProfile(
    val id: String,
    val name: String,
    val createdAtMs: Long = 0L,
    val wallCount: Int = 0,
    val pointCount: Int = 0,
    val windowCount: Int = 0,
)

class RoomCatalog(
    var activeId: String = DEFAULT_ID,
    val rooms: MutableList<RoomProfile> = ArrayList(),
) {
    fun active(): RoomProfile? = rooms.firstOrNull { it.id == activeId } ?: rooms.firstOrNull()

    fun addOrUpdate(profile: RoomProfile): RoomProfile {
        val clean = profile.copy(
            id = sanitizeId(profile.id),
            name = cleanName(profile.name),
        )
        val idx = rooms.indexOfFirst { it.id == clean.id }
        if (idx >= 0) rooms[idx] = clean else rooms.add(clean)
        return clean
    }

    fun rename(id: String, newName: String): Boolean {
        val idx = rooms.indexOfFirst { it.id == id }
        if (idx < 0) return false
        rooms[idx] = rooms[idx].copy(name = cleanName(newName))
        return true
    }

    fun remove(id: String): RoomProfile? {
        val idx = rooms.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val removed = rooms.removeAt(idx)
        if (activeId == id) activeId = rooms.firstOrNull()?.id ?: DEFAULT_ID
        return removed
    }

    fun nextId(baseName: String): String {
        val stem = sanitizeId(baseName.lowercase()).ifEmpty { "room" }
        if (rooms.none { it.id == stem }) return stem
        var n = 2
        while (rooms.any { it.id == "${stem}_$n" }) n++
        return "${stem}_$n"
    }

    fun format(): String {
        val sb = StringBuilder("loomis-rooms $VERSION\n")
        sb.append("ACTIVE|").append(sanitizeId(activeId)).append('\n')
        for (r in rooms) {
            sb.append("R|").append(sanitizeId(r.id)).append('|')
                .append(cleanName(r.name)).append('|')
                .append(r.createdAtMs).append('|')
                .append(r.wallCount).append('|')
                .append(r.pointCount).append('|')
                .append(r.windowCount).append('\n')
        }
        return sb.toString()
    }

    companion object {
        const val VERSION = 1
        const val DEFAULT_ID = "default"
        const val DEFAULT_NAME = "Default room"
        const val MAX_NAME = 36

        fun sanitizeId(raw: String): String {
            val s = raw.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_', '-')
            return s.take(32).ifEmpty { DEFAULT_ID }
        }

        fun cleanName(raw: String): String =
            raw.replace("|", " ").replace("\r", " ").replace("\n", " ").trim().take(MAX_NAME).ifEmpty { "Room" }

        fun parse(text: String?): RoomCatalog? {
            if (text.isNullOrBlank()) return null
            val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (lines.firstOrNull() != "loomis-rooms $VERSION") return null
            val cat = RoomCatalog()
            for (line in lines.drop(1)) {
                val p = line.split('|')
                when (p.firstOrNull()) {
                    "ACTIVE" -> if (p.size == 2) cat.activeId = sanitizeId(p[1])
                    "R" -> if (p.size == 7) {
                        val id = sanitizeId(p[1])
                        val name = cleanName(p[2])
                        val created = p[3].toLongOrNull() ?: 0L
                        val walls = p[4].toIntOrNull()?.coerceAtLeast(0) ?: 0
                        val pts = p[5].toIntOrNull()?.coerceAtLeast(0) ?: 0
                        val wins = p[6].toIntOrNull()?.coerceAtLeast(0) ?: 0
                        if (cat.rooms.none { it.id == id }) cat.rooms += RoomProfile(id, name, created, walls, pts, wins)
                    }
                }
            }
            if (cat.rooms.isNotEmpty() && cat.rooms.none { it.id == cat.activeId }) {
                cat.activeId = cat.rooms.first().id
            }
            return cat
        }
    }
}
