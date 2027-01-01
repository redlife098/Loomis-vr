package com.loomis.stream

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A window placement as stored: position in the saved room's frame (metres), orientation and size. */
class PlacedWindow(
    /** 0 = app window, 1 = PC screen. */
    val kind: Int,
    /** App component ("package/activity"); empty for the PC screen. */
    val component: String,
    val x: Float, val y: Float, val z: Float,
    val yaw: Float, val pitch: Float, val scale: Float,
    val distance: Float, val size: Float,
    val pixelW: Int, val pixelH: Int,
) {
    companion object {
        const val APP = 0
        const val PC = 1
    }
}

/**
 * Persistent spatial memory in the app's private storage: the room map (room.txt: surfaces + 3D points) and
 * where each window was left (layout.txt, in the saved room's coordinate frame). A backup bundles both into one
 * text file that the user exports and restores from the start screen; nothing is sent anywhere.
 *
 *     loomis-layout 1
 *     A <component> <pxW> <pxH> x y z yaw pitch scale distance size
 *     P <pxW> <pxH> x y z yaw pitch scale distance size
 */
object SpatialStore {
    const val MAP_FILE = Room.MAP_FILE
    const val LAYOUT_FILE = "layout.txt"
    /** Copy of the map before the last overwrite, so a rescan can be undone. */
    const val PREVIOUS_FILE = "room-previous.txt"
    const val LAYOUT_VERSION = 1
    const val BACKUP_VERSION = 1
    /** Safety limits for imported files (far above any real room). */
    private const val MAX_CHARS = 64 * 1024 * 1024
    private const val BACKUP_ROOM = "#room"
    private const val BACKUP_LAYOUT = "#layout"
    private const val BACKUP_END = "#end"

    private fun file(context: Context, name: String) = File(context.applicationContext.filesDir, name)

    fun readMap(context: Context): String? = runCatching { file(context, MAP_FILE).takeIf { it.isFile }?.readText() }.getOrNull()
    fun readLayout(context: Context): String? = runCatching { file(context, LAYOUT_FILE).takeIf { it.isFile }?.readText() }.getOrNull()
    fun hasPrevious(context: Context): Boolean = runCatching {
        val f = file(context, PREVIOUS_FILE)
        f.isFile && RoomMap.parse(f.readText()) != null
    }.getOrDefault(false)

    /** Saves a newly scanned map. The map that was there before is kept as [PREVIOUS_FILE] so it can be recovered. */
    fun writeMap(context: Context, text: String) {
        runCatching {
            val f = file(context, MAP_FILE)
            val old = f.takeIf { it.isFile }?.readText()
            if (old != null && old != text && RoomMap.parse(old) != null) file(context, PREVIOUS_FILE).writeText(old)
            f.writeText(text)
        }
    }

    /** Saves the window layout; null removes it (nothing placed / room frame changed). */
    fun writeLayout(context: Context, text: String?) {
        runCatching {
            val f = file(context, LAYOUT_FILE)
            if (text == null || text.isEmpty()) f.delete() else f.writeText(text)
        }
    }

    /** Puts the map from before the last rescan back and forgets the window layout that belonged to the newer map. */
    fun restorePrevious(context: Context): Boolean = runCatching {
        val prev = file(context, PREVIOUS_FILE).takeIf { it.isFile }?.readText() ?: return false
        if (RoomMap.parse(prev) == null) return false
        file(context, MAP_FILE).writeText(prev)
        file(context, PREVIOUS_FILE).delete()
        file(context, LAYOUT_FILE).delete()
        true
    }.getOrDefault(false)

    // ---------------------------------------------------------------- window layout

    fun formatLayout(list: List<PlacedWindow>): String {
        val sb = StringBuilder("loomis-layout $LAYOUT_VERSION\n")
        for (w in list) {
            if (w.kind == PlacedWindow.PC) sb.append("P")
            else sb.append("A ").append(w.component.replace(' ', '_'))
            sb.append(' ').append(w.pixelW).append(' ').append(w.pixelH)
            for (v in floatArrayOf(w.x, w.y, w.z, w.yaw, w.pitch, w.scale, w.distance, w.size)) sb.append(' ').append(v)
            sb.append('\n')
        }
        return sb.toString()
    }

    /** null if the text is not a layout this version understands (an empty layout is an empty list). */
    fun parseLayout(text: String?): List<PlacedWindow>? {
        if (text.isNullOrBlank()) return emptyList()
        if (text.length > MAX_CHARS) return null
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || lines[0] != "loomis-layout $LAYOUT_VERSION") return null
        val out = ArrayList<PlacedWindow>()
        for (line in lines.drop(1)) {
            val p = line.split(' ').filter { it.isNotEmpty() }
            val kind = when (p.getOrNull(0)) { "A" -> PlacedWindow.APP; "P" -> PlacedWindow.PC; else -> return null }
            val at = if (kind == PlacedWindow.APP) 2 else 1
            // Check the field count before reading the component, so a cut-off line ("A") is rejected instead of crashing.
            if (p.size != at + 10) return null
            val component = if (kind == PlacedWindow.APP) p[1] else ""
            val pxW = p[at].toIntOrNull() ?: return null
            val pxH = p[at + 1].toIntOrNull() ?: return null
            val f = FloatArray(8)
            for (i in f.indices) {
                val v = p[at + 2 + i].toFloatOrNull() ?: return null
                if (!v.isFinite()) return null
                f[i] = v
            }
            if (pxW !in 100..8000 || pxH !in 100..8000) return null
            out += PlacedWindow(kind, component, f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7], pxW, pxH)
        }
        return out
    }

    // ---------------------------------------------------------------- backup bundle

    /** null if there is no saved room to export. */
    fun backupText(context: Context): String? {
        val room = readMap(context)?.takeIf { RoomMap.parse(it) != null } ?: return null
        val layout = readLayout(context).orEmpty().let { if (parseLayout(it) != null) it else "" }
        val sb = StringBuilder("loomis-backup $BACKUP_VERSION\n")
        sb.append(BACKUP_ROOM).append('\n').append(room.trimEnd()).append('\n')
        sb.append(BACKUP_LAYOUT).append('\n')
        if (layout.isNotEmpty()) sb.append(layout.trimEnd()).append('\n')
        sb.append(BACKUP_END).append('\n')
        return sb.toString()
    }

    fun backupName(): String = "loomis-backup-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"

    /**
     * Restores room and window layout from a backup text. Returns a short status line; throws
     * IllegalArgumentException with a readable reason if the text isn't a usable Loomis backup (nothing is changed then).
     */
    fun restoreBackup(context: Context, text: String): String {
        if (text.length > MAX_CHARS) throw IllegalArgumentException("That file is too big to be a Loomis backup")
        val lines = text.replace("\r\n", "\n").split('\n')
        if (lines.firstOrNull()?.trim() != "loomis-backup $BACKUP_VERSION") throw IllegalArgumentException("That isn't a Loomis backup file")
        val roomStart = lines.indexOfFirst { it.trim() == BACKUP_ROOM }
        val layoutStart = lines.indexOfFirst { it.trim() == BACKUP_LAYOUT }
        val end = lines.indexOfFirst { it.trim() == BACKUP_END }
        if (roomStart < 0 || layoutStart < 0 || end < 0 || layoutStart < roomStart || end < layoutStart)
            throw IllegalArgumentException("The backup file is incomplete")
        val room = lines.subList(roomStart + 1, layoutStart).joinToString("\n").trim()
        val layout = lines.subList(layoutStart + 1, end).joinToString("\n").trim()
        val map = RoomMap.parse(room) ?: throw IllegalArgumentException("The room data in this backup can't be read")
        val places = parseLayout(layout) ?: throw IllegalArgumentException("The window data in this backup can't be read")
        writeMap(context, room)
        // The backup's layout belongs to the backup's room frame; never mix it with a different older layout.
        writeLayout(context, if (layout.isEmpty()) null else layout)
        val w = places.size
        return "Restored: ${map.walls.size} surfaces, ${map.points.size} points" + (if (w > 0) ", $w windows" else "")
    }

    /** One line for the start screen: what spatial memory is stored on the phone right now. */
    fun summary(context: Context): String {
        val cat = loadCatalog(context)
        val room = readMap(context)?.let { RoomMap.parse(it) } ?: return "No room saved yet. Start VR to scan your room."
        val places = parseLayout(readLayout(context)) ?: emptyList()
        val parts = ArrayList<String>()
        val activeName = cat.active()?.name
        parts += room.walls.size.toString() + " surfaces"
        parts += String.format(Locale.US, "%,d", room.points.size) + " 3D points"
        if (places.isNotEmpty()) parts += places.size.toString() + (if (places.size == 1) " window" else " windows")
        val roomNote = if (cat.rooms.size > 1) " (${cat.rooms.size} rooms saved; active: ${activeName ?: RoomCatalog.DEFAULT_NAME})"
        else if (activeName != null && activeName != RoomCatalog.DEFAULT_NAME) " ($activeName)" else ""
        return "Saved on this phone$roomNote: " + parts.joinToString(", ") + "."
    }

    // ---------------------------------------------------------------- multi-room catalog

    private const val ROOMS_DIR = "rooms"
    private const val INDEX_FILE = "index.txt"

    private fun roomsDir(context: Context) = File(context.applicationContext.filesDir, ROOMS_DIR).apply { mkdirs() }
    private fun roomMapFile(context: Context, id: String) = File(roomsDir(context), "${RoomCatalog.sanitizeId(id)}.room.txt")
    private fun roomLayoutFile(context: Context, id: String) = File(roomsDir(context), "${RoomCatalog.sanitizeId(id)}.layout.txt")

    /**
     * Loads the named-room catalog. If no catalog exists yet but legacy `room.txt` is present, migrates it
     * automatically as "Default room" so existing installs keep everything seamlessly.
     */
    fun loadCatalog(context: Context): RoomCatalog {
        val idxFile = File(roomsDir(context), INDEX_FILE)
        val parsed = runCatching { if (idxFile.isFile) RoomCatalog.parse(idxFile.readText()) else null }.getOrNull()
        val cat = parsed ?: RoomCatalog()
        if (cat.rooms.isEmpty()) {
            val legacy = readMap(context)?.let { RoomMap.parse(it) }
            if (legacy != null) {
                val layoutCount = parseLayout(readLayout(context))?.size ?: 0
                val profile = RoomProfile(
                    id = RoomCatalog.DEFAULT_ID,
                    name = RoomCatalog.DEFAULT_NAME,
                    createdAtMs = System.currentTimeMillis(),
                    wallCount = legacy.walls.size,
                    pointCount = legacy.points.size,
                    windowCount = layoutCount,
                )
                cat.activeId = profile.id
                cat.addOrUpdate(profile)
                copyToSlot(context, profile.id)
                saveCatalog(context, cat)
            }
        }
        return cat
    }

    fun saveCatalog(context: Context, catalog: RoomCatalog) {
        runCatching { File(roomsDir(context), INDEX_FILE).writeText(catalog.format()) }
    }

    /** Copies the currently active legacy `room.txt`/`layout.txt` into slot [id] and refreshes its counts. */
    private fun copyToSlot(context: Context, id: String) {
        val map = readMap(context)
        val layout = readLayout(context)
        val mf = roomMapFile(context, id)
        val lf = roomLayoutFile(context, id)
        runCatching {
            if (map != null) mf.writeText(map) else mf.delete()
            if (!layout.isNullOrEmpty()) lf.writeText(layout) else lf.delete()
        }
    }

    /** Persists the active room's latest `room.txt` / `layout.txt` into its named slot metadata. */
    fun syncActiveSlot(context: Context) {
        val cat = loadCatalog(context)
        val map = readMap(context)?.let { RoomMap.parse(it) } ?: return
        val layoutCount = parseLayout(readLayout(context))?.size ?: 0
        val id = cat.active()?.id ?: RoomCatalog.DEFAULT_ID
        val existing = cat.active()
        val profile = RoomProfile(
            id = id,
            name = existing?.name ?: RoomCatalog.DEFAULT_NAME,
            createdAtMs = existing?.createdAtMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
            wallCount = map.walls.size,
            pointCount = map.points.size,
            windowCount = layoutCount,
        )
        cat.activeId = id
        cat.addOrUpdate(profile)
        copyToSlot(context, id)
        saveCatalog(context, cat)
    }

    /** Reads the saved map text for room [id] (or null if empty/missing). */
    fun readRoomMap(context: Context, id: String): String? =
        runCatching { roomMapFile(context, id).takeIf { it.isFile }?.readText() }.getOrNull()

    /** Reads the saved layout text for room [id] (or null if empty/missing). */
    fun readRoomLayout(context: Context, id: String): String? =
        runCatching { roomLayoutFile(context, id).takeIf { it.isFile }?.readText() }.getOrNull()

    /**
     * Switches the active room to [id], saving the previous active slot first and copying the selected room's
     * files into `room.txt` / `layout.txt`. Returns the new room's map text (null if it's a fresh unscanned room).
     */
    fun switchRoom(context: Context, id: String): String? {
        val cat = loadCatalog(context)
        val target = cat.rooms.firstOrNull { it.id == id } ?: return readMap(context)
        // Persist whatever is currently in room.txt/layout.txt into the old active room slot.
        if (cat.activeId != target.id && cat.rooms.any { it.id == cat.activeId }) {
            syncActiveSlot(context)
        }
        cat.activeId = target.id
        saveCatalog(context, cat)
        val map = readRoomMap(context, target.id)
        val layout = readRoomLayout(context, target.id)
        runCatching {
            if (map != null) file(context, MAP_FILE).writeText(map) else file(context, MAP_FILE).delete()
            if (!layout.isNullOrEmpty()) file(context, LAYOUT_FILE).writeText(layout) else file(context, LAYOUT_FILE).delete()
        }
        return map
    }

    /** Creates a new empty named room slot and makes it active. Returns the new [RoomProfile]. */
    fun createRoom(context: Context, name: String): RoomProfile {
        val cat = loadCatalog(context)
        if (cat.rooms.any { it.id == cat.activeId } && readMap(context) != null) {
            syncActiveSlot(context)
        }
        val id = cat.nextId(name)
        val profile = RoomProfile(id = id, name = RoomCatalog.cleanName(name), createdAtMs = System.currentTimeMillis())
        cat.addOrUpdate(profile)
        cat.activeId = profile.id
        saveCatalog(context, cat)
        runCatching {
            file(context, MAP_FILE).delete()
            file(context, LAYOUT_FILE).delete()
            roomMapFile(context, id).delete()
            roomLayoutFile(context, id).delete()
        }
        return profile
    }

    fun renameRoom(context: Context, id: String, newName: String): Boolean {
        val cat = loadCatalog(context)
        val ok = cat.rename(id, newName)
        if (ok) saveCatalog(context, cat)
        return ok
    }

    fun deleteRoom(context: Context, id: String): Boolean {
        val cat = loadCatalog(context)
        val wasActive = cat.activeId == id
        val removed = cat.remove(id) ?: return false
        runCatching {
            roomMapFile(context, removed.id).delete()
            roomLayoutFile(context, removed.id).delete()
        }
        saveCatalog(context, cat)
        if (wasActive) {
            val next = cat.active()
            if (next != null) {
                val map = readRoomMap(context, next.id)
                val layout = readRoomLayout(context, next.id)
                runCatching {
                    if (map != null) file(context, MAP_FILE).writeText(map) else file(context, MAP_FILE).delete()
                    if (!layout.isNullOrEmpty()) file(context, LAYOUT_FILE).writeText(layout) else file(context, LAYOUT_FILE).delete()
                }
            } else {
                runCatching {
                    file(context, MAP_FILE).delete()
                    file(context, LAYOUT_FILE).delete()
                }
            }
        }
        return true
    }
}
