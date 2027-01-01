package com.loomis.stream

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** The app's own preferences; system settings are never touched. */
class Prefs(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("loomis", Context.MODE_PRIVATE)

    var stereo by bool("stereo", true)
    var dwell by bool("dwell", false)
    var hands by bool("hands", false)
    /** Scan the room on entry so windows stay fixed in the room. */
    var room by bool("room", true)
    /** On: the pointer follows the hand. Off: the gazed point is selected and the hand only clicks. */
    var handPointer by bool("handPointer", true)
    /**
     * 3 real world camera, 4+ photo environments (Environment.PHOTO_FILES), then the 360-degree videos
     * (Environment.VIDEO_FILES). Older saved values that no longer exist (the removed generated landscapes and
     * videos) read back as [Environment.DEFAULT].
     */
    var environment: Int
        get() = store.getInt("environment", Environment.DEFAULT).let { if (Environment.isValid(it)) it else Environment.DEFAULT }
        set(value) = store.edit().putInt("environment", if (Environment.isValid(value)) value else Environment.DEFAULT).apply()
    /** Small menu that opens when the palm faces the user. */
    var wristMenu by bool("wristMenu", true)
    /** When on, a flat (undistorted) demo video is recorded during the VR session. */
    var demo by bool("demo", false)
    /** Short generated click when a key of the floating keyboard is pressed. */
    var keySound by bool("keySound", true)
    var ipdMm by int("ipd", 63, 50..78)
    /** Screen-to-lens distance; smaller value = wider view. */
    var lensMm by int("lens", 42, 30..65)
    var distortion by int("distortion", 100, 0..180)
    /** Stereo render scale percent (80..160; default 140). */
    var renderScale by int("renderScale", 140, 80..160)
    /** Chromatic aberration compensation (-20..20; 0 disables extra texture taps). */
    var chroma by int("chroma", 0, -20..20)
    /** Show live FPS / frame time / battery / thermal / PC bitrate HUD overlay in VR. */
    var perfHud by bool("perfHud", false)
    /** Show alignment calibration grid inside the headset for dialing IPD/distortion. */
    var lensGrid by bool("lensGrid", false)
    /** Environment brightness multiplier percent (25..140). */
    var envBrightness by int("envBrightness", 100, 25..140)
    /** Panorama yaw rotation offset in degrees (-180..180). */
    var envYawOffset by int("envYawOffset", 0, -180..180)
    /** User-picked custom 360° photo or video URI (via SAF document picker; no storage permission). */
    var customEnvUri by string("customEnvUri", "")
    var customEnvName by string("customEnvName", "Custom 360°")
    var customEnvIsVideo by bool("customEnvIsVideo", false)

    /** PC screen sharing: "host" or "host:port" of the PC on the same network; empty until set on the start screen. */
    var pcAddress by string("pcAddress", "")
    /** Open the PC screen window automatically when VR starts. */
    var pcAuto by bool("pcAuto", false)
    /** Interactive PC control (mouse, scroll, keyboard back to PC over VSC2). */
    var pcInteractive by bool("pcInteractive", true)
    /** Preferred PC monitor index (0 = primary). */
    var pcMonitor by int("pcMonitor", 0, 0..7)
    /** Preferred PC stream quality preset index (0=low, 1=bal, 2=high, 3=ultra). */
    var pcQuality by int("pcQuality", 1, 0..3)

    /** Advanced hand & gesture parameters. */
    var pinchClosePct by int("pinchClosePct", 34, 20..48)
    var pinchOpenPct by int("pinchOpenPct", 48, 28..68)
    var tapFireMm by int("tapFireMm", 32, 15..65)
    var dwellMs by int("dwellMs", 1100, 500..2500)
    var handSensitivityPct by int("handSensitivityPct", 100, 60..180)
    var inertiaScroll by bool("inertiaScroll", true)
    var twoHandResize by bool("twoHandResize", true)
    var airDrag by bool("airDrag", false)

    /** Workspace & floating keyboard customization. */
    var defaultCurvePct by int("defaultCurvePct", 0, 0..100)
    var defaultOpacityPct by int("defaultOpacityPct", 100, 35..100)
    var defaultDpi by int("defaultDpi", AppWindowProfile.DEFAULT_DPI, AppWindowProfile.MIN_DPI..AppWindowProfile.MAX_DPI)
    var appProfilesRaw by string("appProfilesRaw", "")
    var workspacePresetsRaw by string("workspacePresetsRaw", "")
    var kbTheme by int("kbTheme", 0, 0..KeyboardTheme.entries.lastIndex)
    var kbLayout by int("kbLayout", 0, 0..KeyboardLayoutMode.entries.lastIndex)
    var kbScalePct by int("kbScalePct", 90, 70..125)
    var kbSnippetsRaw by string("kbSnippetsRaw", "")

    /** Spatial room visualizer mode: 0=Auto, 1=Off, 2=Planes, 3=Wireframe. */
    var roomVisualizer by int("roomVisualizer", 0, 0..RoomVisualizerMode.entries.lastIndex)

    fun gestureParams(): GestureParams = GestureParams(
        pinchClose = pinchClosePct / 100f,
        pinchOpen = pinchOpenPct / 100f,
        tapFire = tapFireMm / 1000f,
        tapRelease = (tapFireMm + 23).coerceAtMost(95) / 1000f,
        tapArm = (tapFireMm + 46).coerceAtMost(140) / 1000f,
        dwellSeconds = dwellMs / 1000f,
        handSensitivity = handSensitivityPct / 100f,
        inertiaEnabled = inertiaScroll,
        twoHandEnabled = twoHandResize,
        airDragEnabled = airDrag,
    ).clamped()

    fun resetGestures() {
        pinchClosePct = 34
        pinchOpenPct = 48
        tapFireMm = 32
        dwellMs = 1100
        handSensitivityPct = 100
        inertiaScroll = true
        twoHandResize = true
        airDrag = false
    }

    fun resetOptics() {
        ipdMm = 63
        lensMm = 42
        distortion = 100
        renderScale = 140
        chroma = 0
    }

    private fun string(key: String, default: String) = object : ReadWriteProperty<Prefs, String> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getString(key, default) ?: default
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: String) =
            store.edit().putString(key, value).apply()
    }

    private fun bool(key: String, default: Boolean) = object : ReadWriteProperty<Prefs, Boolean> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getBoolean(key, default)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Boolean) =
            store.edit().putBoolean(key, value).apply()
    }

    private fun int(key: String, default: Int, range: IntRange) = object : ReadWriteProperty<Prefs, Int> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getInt(key, default).coerceIn(range)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Int) =
            store.edit().putInt(key, value.coerceIn(range)).apply()
    }
}
