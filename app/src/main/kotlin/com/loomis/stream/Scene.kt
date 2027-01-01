package com.loomis.stream

import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/** The whole UI: home view, app windows, pointer. Runs only on the GL thread. */
class Scene(
    context: Context,
    private val prefs: Prefs,
    private val shell: ShellClient,
    private val thermal: ThermalGuard,
    private val room: Room,
    private val host: Host,
) {
    interface Host {
        /** Creates the virtual display and launches the app in the background. */
        fun openWindow(window: AppWindow)
        fun closeWindow(window: AppWindow)
        fun launchOnPhone(component: String)
        fun settingsChanged()
        fun recenter()
        fun rescan()
        /** Stores the room map text (private app storage) so later sessions can find the room again. */
        fun saveRoom(text: String)
        /** Window layout saved by an earlier session (text), or null. */
        fun loadLayout(): String?
        /** Stores the window layout text in private app storage; null removes it. */
        fun saveLayout(text: String?)
        /** Retries if the shell service hasn't started. */
        fun reconnect()
        fun volume(step: Int): String
        /** Plays a short generated key click: 0 letter, 1 space, 2 delete, 3 other. */
        fun keySound(kind: Int)
        fun exit()
        /** Runs [block] on the GL thread; safe to call from worker threads. */
        fun onGl(block: () -> Unit)
        /** Live VR frame stats string for the optional Perf HUD. */
        fun perfStats(): String = ""
        /** Reads plain text from Android clipboard for the keyboard Snippets drawer. */
        fun readClipboard(): String? = null
        /** Notifies the host that gesture params changed (updates CameraFeed thresholds / numHands). */
        fun gestureParamsChanged() {}
        /** Lists saved named rooms from SpatialStore. */
        fun listRooms(): RoomCatalog = RoomCatalog()
        /** Switches active saved room by id and returns the new room map text (null if unscanned). */
        fun switchRoom(id: String): String? = null
        /** Creates a new empty named room slot and makes it active. */
        fun createRoom(name: String): RoomProfile = RoomProfile(id = "room", name = name)
    }

    private enum class Tab { APPS, ENVIRONMENTS, SETTINGS, PC }
    private enum class SettingsPage(val label: String) { GENERAL("General"), OPTICS("Optics"), HANDS("Hands"), WORKSPACE("Space"), ROOM("Room") }

    private val quad = Program(Shaders.QUAD_V, Shaders.quadF(false))
    private val quadExternal = Program(Shaders.QUAD_V, Shaders.quadF(true))
    private val pointProgram = runCatching { Program(Shaders.POINT_V, Shaders.POINT_F) }.getOrNull()
    private val unit = Gl.buffer(floatArrayOf(-.5f, -.5f, .5f, -.5f, -.5f, .5f, .5f, .5f))
    private val curvedQuad = Gl.buffer(WindowCurveMath.segmentedQuad(CURVE_COLS, 1))
    val environment = Environment(::drawUnit, context.applicationContext.assets).also {
        it.setCustomMedia(context, prefs.customEnvUri, prefs.customEnvIsVideo)
        it.brightness = prefs.envBrightness / 100f
        it.yawOffsetRad = rad(prefs.envYawOffset.toFloat())
    }
    private val text = TextPainter(context)
    /** Floating keyboard (visionOS style) that types into the focused app window or interactive PC screen. */
    private val kb = Keyboard(
        text,
        ::sendKeyToApp,
        ::keyClick,
        ::toast,
        readClipboard = { host.readClipboard() },
        onTrackpadMove = ::handleTrackpadMove,
        onTrackpadClick = ::handleTrackpadClick,
        onTrackpadScroll = ::handleTrackpadScroll,
    )

    private val home = Panel(dist = 2f).apply { pop = true }
    private val tabs = Panel(yaw = 29f, dist = 2f).apply { pop = true }
    private val status = Panel(pitch = STATUS_PITCH, dist = 2f).apply { pop = true }
    private val hud = Panel(yaw = -24f, pitch = 24f, dist = 1.9f).apply { pop = true }
    private val toast = Panel(pitch = -21f, dist = 1.5f).apply { pop = true }
    private val scan = Panel(pitch = -11f, dist = 1.6f).apply { pop = true }
    /** Small menu that opens above the hand when the palm faces the user. */
    private val wrist = Panel(dist = 1.2f).apply { pop = true }
    /** Distance of the home view (app library) from the eyes, in meters. */
    private val HOME_DIST = 1.8f
    /** Reused per-frame arrays and lists: the frame loop should not allocate. */
    private val framePanels = arrayOf(home, tabs, status, hud, toast, scan, wrist)
    private val homeUi = arrayOf(home, tabs, status)
    private val drawPrograms = arrayOf(quad, quadExternal)
    private val panelList = ArrayList<Panel>()
    private val homeDir = FloatArray(3)
    private var wristUntil = 0L
    private var palmSince = 0L
    /** Window in cinema mode and its previous placement (position, yaw, pitch, scale, distance, moved by user). */
    private var cinema: Window3D? = null
    private var cinemaBack = FloatArray(8)
    /** Scratch for where the pointer ray meets the keyboard plane. */
    private val kbTmp = FloatArray(3)
    private val tipDir = FloatArray(3)
    private var scanning = false
    /** Looking for the room saved on an earlier scan, silently in the background (no panel, the home view stays usable). */
    private var locating = false
    /** The user stopped the search on purpose (Back): a camera resume does not start it again by itself. */
    private var locateStopped = false
    /** Plane finding state last requested from Room: heat or leaving the room view turns it off after the room is known. */
    private var planesWanted = false
    /** When the learned room model was last written to storage (uptime ms). */
    private var learnSavedAt = 0L
    /** What the scan panel was last built for; rebuilt when the progress, hint or found list changes. */
    private var scanKey = ""
    /** The user pressed "Save anyway" on a thin room scan. */
    private var scanConfirm = false
    /** True on the previous frame when the room tracker was active (detects the room becoming ready). */
    private var roomWasActive = false
    /** Window placements of the last session (room frame), applied once the room is locked. */
    private var savedLayout: List<PlacedWindow> = emptyList()
    private var layoutApplied = false
    /** Saved placements copied from [savedLayout] and still waiting (Shizuku connection, app list, free slots). */
    private val restorePending = ArrayList<PlacedWindow>()
    /** True once [restorePending] has been filled from [savedLayout]. */
    private var restoreStarted = false
    /** The "saved windows need Shizuku" toast was shown already. */
    private var restoreNag = false
    /** Scratch direction for [place]. */
    private val placeDir = FloatArray(3)
    /** When the window layout last changed (uptime ms); 0 = saved. */
    private var layoutDirtyAt = 0L
    /** System-keyboard watcher state for the auto-popup floating keyboard. */
    private var imeWatching = false
    private var nextImeCheck = 0L
    private var imeBackAt = 0L
    private var toastText = ""
    private val wallProgram = Program(Shaders.WALL_V, Shaders.WALL_F)
    private var wallAlpha = 0f
    private var toastUntil = 0L
    private var apps: List<AppEntry> = emptyList()
    private var tab = Tab.APPS
    private var settingsPage = SettingsPage.GENERAL
    private var customizeWin: Window3D? = null
    private var hudAt = 0L
    private var customThumbTex = 0
    private var customThumbUri = ""
    private val appProfiles = WorkspaceStore.parseProfiles(prefs.appProfilesRaw)
    private val workspacePresets = WorkspaceStore.parsePresets(prefs.workspacePresetsRaw)
    private var gestureParams = prefs.gestureParams()
    private val inertia = InertiaScroller()
    private var inertiaWin: Window3D? = null
    private var inertiaU = 0.5f
    private var inertiaV = 0.5f
    private val inertiaStep = FloatArray(2)
    private val twoHand = TwoHandTransform()
    private var hand2Seen = false
    private var hand2Pressed = false
    private val hand2Tips = FloatArray(10)
    private val hand2Now = FloatArray(2)
    private var dragSampleAt = 0L
    private var page = 0
    private var pageAnim = 0f
    private var pageV = 0f
    private var pageCount = 1
    private var statusKey = -1L
    private var statusClock = ""
    private var statusShownClock = ""
    private var statusClockAt = 0L
    private val clockFormat = DateFormat.getTimeInstance(DateFormat.SHORT)
    private var scanShownAt = 0L
    /** Preview textures by environment kind (the camera slot stays unused). */
    private val thumbnails = IntArray(Environment.MAX_KIND + 1)

    private val windows = ArrayList<Window3D>()
    /** Closed windows that are still playing their zoom-out/fade animation (texture released when it ends). */
    private val closing = ArrayList<Window3D>()
    private var focused: Window3D? = null
    private var homeVisible = true
    private var waiting: AppEntry? = null
    /** Optional PC screen window and where its stream comes from (parsed from prefs.pcAddress). */
    private var pcWindow: PcWindow? = null
    private var pcHost = ""
    private var pcPort = PcStreamProtocol.DEFAULT_PORT
    /** Failures already announced in a toast. */
    private var pcFailuresSeen = 0
    /** When the PC window became hidden; 0 while it is on screen. Used to stop decoding while it isn't needed. */
    private var pcHiddenSince = 0L

    // Pointer
    private class Hit(var panel: Panel, var element: Element?, var x: Float, var y: Float, var t: Float)

    private val ray = floatArrayOf(0f, 0f, -1f)
    private var pointerActive = true
    /** Filled in place by [pick] every frame; [pressed] gets its own copy, so no hit object is allocated per frame. */
    private val hitBuf = Hit(home, null, 0f, 0f, 0f)
    private var hit: Hit? = null
    private var pressed: Hit? = null
    /** Element that keeps the highlight while the pointer stays on (or just beside) it; stops edge flicker. */
    private var lockPanel: Panel? = null
    private var lockElement: Element? = null
    private var isDown = false
    private var downAt = 0L
    private var longFired = false
    private var swiped = false
    private var grabYaw = 0f
    private var grabPitch = 0f
    private var grabDistance = 2f
    private var pressYaw = 0f
    private var pressPitch = 0f
    /** Head position in the room. */
    private val eye = FloatArray(3)
    /** World-to-head rotation (transpose of the head matrix), for the blurred glass backdrop. */
    private val headInv = FloatArray(16)
    // Hand: the target arrives from the camera at ~30/s; the pointer eases toward it every frame.
    private var handSeen = false
    private var handFresh = false
    private var handPressed = false
    private var closeness = 0f
    private val tipTarget = FloatArray(10)
    private val tips = FloatArray(10)
    private val handNow = FloatArray(2)
    private val handPressAt = FloatArray(2)
    /** Where the user aimed before the fingers started closing; the click goes there. */
    private val aimAt = FloatArray(2)
    private var aimTime = 0L
    private val handShift = FloatArray(2)
    private var handDepth = 0f
    private var depthAtPress = 0f
    /** Direct fingertip typing on the floating keyboard (index fingertip reaching the glass). */
    private val fingerTap = FingerTap()
    private var fingerOn = false
    private var fingerLogAt = 0L
    private val anchorTmp = FloatArray(3)
    private val headNow = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var headGaze = false
    /** Look-to-type: the gaze is on the floating keyboard, so the pointer follows the gaze and the hand is ignored. */
    private var gazeTyping = false
    /** The head's own ray of this frame (where the user looks), kept apart from the pointer ray. */
    private val headRay = FloatArray(3)
    private val gazeTmp = FloatArray(3)
    private var gazeStart: FloatArray? = null
    private var dwell = 0f
    private var dwellElement: Element? = null
    private val dwellRay = FloatArray(3)
    private var dwellSpent = false

    private val tmp = FloatArray(3)
    private val model = FloatArray(16)
    // Draw state cache: avoids switching programs or rebinding texture unit 1 when it would not change.
    private var curProgram = 0
    private var curTex1 = -1
    private var curTex1Ext = false
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    init {
        for (i in thumbnails.indices) if (Environment.isValid(i) && i != Environment.CAMERA) thumbnails[i] = environment.thumbnail(i)
        applyKeyboardPrefs()
        fingerTap.configure(gestureParams.tapFire, gestureParams.tapRelease, gestureParams.tapArm)
        environment.select(prefs.environment)
        PcStreamProtocol.parseAddress(prefs.pcAddress)?.let { (h, p) -> pcHost = h; pcPort = p }
        buildTabs()
        buildHome()
        savedLayout = SpatialStore.parseLayout(host.loadLayout()) ?: emptyList()
        if (prefs.pcAuto) openPc()
    }

    private fun applyKeyboardPrefs() {
        kb.theme = KeyboardTheme.fromIndex(prefs.kbTheme)
        kb.layoutMode = KeyboardLayoutMode.fromIndex(prefs.kbLayout)
        kb.userScale = prefs.kbScalePct / 100f
        kb.snippets = KeyboardSnippets.parse(prefs.kbSnippetsRaw)
    }

    private fun syncGesturePrefs() {
        gestureParams = prefs.gestureParams()
        fingerTap.configure(gestureParams.tapFire, gestureParams.tapRelease, gestureParams.tapArm)
        host.gestureParamsChanged()
    }

    private fun handleTrackpadMove(dx: Float, dy: Float) {
        val pc = focused as? PcWindow
        if (pc != null && pc.interactive && !homeVisible) {
            pc.sendRelativeMove(dx, dy)
            return
        }
        val app = focused as? AppWindow ?: return
        if (homeVisible) return
        if (abs(dx) >= abs(dy) && abs(dx) > 0.03f) {
            val code = if (dx > 0f) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            sendKeyToApp(code, 0)
        } else if (abs(dy) > 0.03f) {
            val code = if (dy > 0f) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
            sendKeyToApp(code, 0)
        }
    }

    private fun handleTrackpadClick(right: Boolean) {
        val pc = focused as? PcWindow
        if (pc != null && pc.interactive && !homeVisible) {
            val btn = if (right) PcStreamProtocol.BUTTON_RIGHT else PcStreamProtocol.BUTTON_LEFT
            pc.sendMouseButton(btn, true)
            pc.sendMouseButton(btn, false)
            return
        }
        if (!right) sendKeyToApp(KeyEvent.KEYCODE_ENTER, 0)
    }

    private fun handleTrackpadScroll(dx: Float, dy: Float) {
        val pc = focused as? PcWindow
        if (pc != null && pc.interactive && !homeVisible) {
            pc.scroll(0.5f, 0.5f, dx, dy)
            return
        }
        val app = focused as? AppWindow ?: return
        if (!homeVisible) app.scroll(0.5f, 0.5f, dx, dy)
    }

    fun refreshCustomEnv(context: android.content.Context) {
        environment.setCustomMedia(context, prefs.customEnvUri, prefs.customEnvIsVideo)
        customThumbUri = ""
        if (customThumbTex != 0) {
            Gl.delete(customThumbTex)
            customThumbTex = 0
        }
        if (tab == Tab.ENVIRONMENTS && homeVisible) buildHome()
    }

    private fun saveProfiles() {
        prefs.appProfilesRaw = WorkspaceStore.formatProfiles(appProfiles)
    }

    private fun savePresets() {
        prefs.workspacePresetsRaw = WorkspaceStore.formatPresets(workspacePresets)
    }

    // ---------------------------------------------------------------- UI construction

    fun setApps(list: List<AppEntry>) {
        apps = list
        buildHome()
        // App windows from the last session can only be reopened once the app list is here.
        if (room.worldLocked) restoreWindows()
    }

    private fun label(panel: Panel, value: String, x: Float, y: Float, em: Float, weight: Int = 500, maxEm: Float = 40f, align: Float = 0f, alpha: Float = 1f): Element {
        val t = text.text(value, weight, maxEm)
        val h = em * t.height / TextPainter.PX
        val w = h * t.width / t.height
        return panel.add(Element(x - align * w / 2f, y, w, h, Shaders.IMAGE).apply {
            tex = t.id
            color = floatArrayOf(1f, 1f, 1f, alpha)
        })
    }

    private fun button(panel: Panel, glyph: Glyph, x: Float, y: Float, size: Float, selected: Boolean = false, glass: Boolean = false, action: () -> Unit) {
        val base = if (glass) Element(x, y, size, size, Shaders.GLASS).apply { color = floatArrayOf(0f, 0f, 0f, 0f) }
        else Element(x, y, size, size, Shaders.SOLID).apply {
            // Selected tab: a soft white capsule. The highlight eases over from the old tab to the new one.
            color = floatArrayOf(1f, 1f, 1f, if (selected) 0.28f else 0f)
            colorTo = floatArrayOf(1f, 1f, 1f, if (selected) 0.28f else 0f)
        }
        base.radius = size / 2
        base.onClick = action
        panel.add(base)
        panel.add(Element(x, y, size * 0.5f, size * 0.5f, Shaders.IMAGE).apply { tex = text.glyph(glyph).id; z = 0.008f })
    }

    private fun buildTabs(): Unit = tabs.rebuild {
        tabs.add(Element(0f, 0f, 0.19f, 0.92f, Shaders.GLASS).apply { radius = 0.095f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        // Five buttons: no keyboard icon. The keyboard opens by itself when a window wants typing.
        button(tabs, Glyph.APPS, 0f, 0.29f, 0.138f, tab == Tab.APPS) { show(Tab.APPS) }
        button(tabs, Glyph.SCREEN, 0f, 0.145f, 0.138f, tab == Tab.PC) { show(Tab.PC) }
        button(tabs, Glyph.ENVIRONMENT, 0f, 0f, 0.138f, tab == Tab.ENVIRONMENTS) { show(Tab.ENVIRONMENTS) }
        button(tabs, Glyph.SETTINGS, 0f, -0.145f, 0.138f, tab == Tab.SETTINGS) { show(Tab.SETTINGS) }
        button(tabs, Glyph.EXIT, 0f, -0.29f, 0.138f) { host.exit() }
    }

    /** Shows or hides the floating keyboard. */
    fun toggleKeyboard() {
        if (kb.visible) kb.close()
        else {
            val target = (focused as? AppWindow)?.takeIf { !it.closed && !homeVisible }
            kb.open(headYaw())
            if (target == null) toast("No app window focused: keys fill the preview until an app is in front")
        }
        buildTabs()
    }

    private fun headYaw() = deg(atan2(headNow[8], headNow[10]))

    private fun show(next: Tab) {
        tab = next
        buildTabs()
        home.elements.clear()
        home.alpha = 0f
        buildHome()
    }

    private fun buildHome(): Unit = home.rebuild {
        when (tab) {
            Tab.APPS -> buildApps()
            Tab.ENVIRONMENTS -> buildEnvironments()
            Tab.SETTINGS -> buildSettings()
            Tab.PC -> buildPc()
        }
    }

    private fun buildApps() {
        if (apps.isEmpty()) {
            label(home, "Loading apps…", 0f, 0f, 0.05f)
            return
        }
        val pages = apps.chunked(PER_PAGE)
        pageCount = pages.size
        page = page.coerceIn(0, pageCount - 1)
        pages.forEachIndexed { p, list ->
            list.forEachIndexed { i, app ->
                val (gx, gy) = slot(i)
                if (app.backTex == 0) {
                    app.backTex = Gl.texture(app.back)
                    app.frontTex = Gl.texture(app.front)
                }
                home.add(Element(gx, gy + 0.03f, 0.205f, 0.205f, Shaders.IMAGE).apply {
                    radius = 0.1025f
                    tex = app.backTex
                    front = app.frontTex
                    lift = 0.07f
                    grow = 0.055f
                    hitPad = 0.03f
                    page = p
                    onClick = { open(app) }
                    onLong = { host.launchOnPhone(app.component) }
                })
                label(home, app.label, gx, gy - 0.115f, 0.037f, 550, 7.6f).page = p
            }
        }
        if (pageCount > 1) {
            // Initials instead of page dots: jump straight to a page in a long list.
            val step = minOf(0.105f, 1.5f / pageCount)
            home.add(Element(0f, -0.60f, step * pageCount + 0.05f, 0.105f, Shaders.GLASS).apply { radius = 0.0525f; color = floatArrayOf(0f, 0f, 0f, 0f) })
            pages.forEachIndexed { p, list ->
                val x = (p - (pageCount - 1) / 2f) * step
                home.add(Element(x, -0.60f, step * 0.92f, 0.085f, Shaders.SOLID).apply {
                    radius = 0.0425f
                    color = floatArrayOf(1f, 1f, 1f, if (p == page) 0.3f else 0f)
                    onClick = { goTo(p) }
                })
                label(home, list.first().label.take(1).uppercase(Locale.getDefault()), x, -0.60f, 0.042f, 600).z = 0.005f
            }
        }
    }

    /** Pages wrap around: going back from the first page lands on the last, and forward from the last lands on the first. */
    private fun goTo(target: Int) {
        if (pageCount <= 1) return
        val next = ((target % pageCount) + pageCount) % pageCount
        if (next == page) return
        // When wrapping, don't slide past every page: the new page enters from one side.
        if (target < 0) pageAnim = next + 1f
        else if (target >= pageCount) pageAnim = next - 1f
        pageV = 0f
        page = next
        buildHome()
    }

    private fun buildEnvironments() {
        // 3 columns: photo panoramas, 360° videos, optional custom 360° media, then real world camera.
        val hasCustom = prefs.customEnvUri.isNotEmpty()
        val customKind = if (prefs.customEnvIsVideo) Environment.CUSTOM_VIDEO else Environment.CUSTOM_PHOTO
        if (hasCustom && customThumbUri != prefs.customEnvUri) {
            if (customThumbTex != 0) Gl.delete(customThumbTex)
            customThumbTex = environment.thumbnail(customKind)
            customThumbUri = prefs.customEnvUri
        }
        val entries = Environment.PHOTO_NAMES.mapIndexed { i, name -> (Environment.PHOTO_BASE + i) to name } +
            Environment.VIDEO_NAMES.mapIndexed { i, name -> (Environment.VIDEO_BASE + i) to name } +
            (if (hasCustom) listOf(customKind to prefs.customEnvName.take(16)) else emptyList()) +
            (Environment.CAMERA to "Real world")
        val rows = (entries.size + 2) / 3
        val top = -0.33f + (rows - 1) * 0.285f / 2f
        entries.forEachIndexed { i, (kind, name) ->
            val x = ((i % 3) - 1) * 0.46f
            val y = top - (i / 3) * 0.285f
            val thumb = when {
                kind == Environment.CAMERA -> 0
                kind == Environment.CUSTOM_PHOTO || kind == Environment.CUSTOM_VIDEO -> customThumbTex
                else -> thumbnails.getOrElse(kind) { 0 }
            }
            val card = if (kind != Environment.CAMERA && thumb != 0) Element(x, y, 0.42f, 0.2625f, Shaders.IMAGE).apply { tex = thumb }
            else Element(x, y, 0.42f, 0.2625f, Shaders.GLASS).apply { color = floatArrayOf(0f, 0f, 0f, 0f) }
            card.radius = 0.045f
            card.lift = 0.05f
            card.onClick = {
                prefs.environment = kind
                environment.select(kind)
                host.settingsChanged()
                buildHome()
            }
            home.add(card)
            val selected = prefs.environment == kind
            label(home, if (selected) "● $name" else name, x, y - 0.088f, 0.036f, 650).apply { z = 0.01f; lift = 0.05f }
        }
    }

    private fun buildSettings() {
        val w = 1.44f
        val barY = 0.56f
        val pages = SettingsPage.entries
        val chipW = (w - 0.12f) / pages.size
        // Segmented sub-tab bar at the top of Settings keeps every section clean and readable.
        home.add(Element(0f, barY, w, 0.11f, Shaders.GLASS).apply { radius = 0.055f; color = floatArrayOf(0f, 0f, 0f, 0.1f) })
        pages.forEachIndexed { idx, sp ->
            val cx = (idx - (pages.size - 1) / 2f) * chipW
            val sel = sp == settingsPage
            home.add(Element(cx, barY, chipW - 0.016f, 0.084f, Shaders.SOLID).apply {
                radius = 0.042f
                color = floatArrayOf(1f, 1f, 1f, if (sel) 0.28f else 0f)
                onClick = { settingsPage = sp; buildHome() }
            })
            label(home, sp.label, cx, barY, 0.036f, if (sel) 700 else 550, 12f).z = 0.006f
        }

        val rows = 9
        val rowH = 0.110f
        val cardH = rows * rowH + 0.08f
        val cardY = -0.05f
        home.add(Element(0f, cardY, w, cardH, Shaders.GLASS).apply { radius = 0.09f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        var index = 0
        fun rowY() = cardY + ((rows - 1) / 2f - index++) * rowH
        fun changed() {
            host.settingsChanged()
            buildHome()
        }
        fun toggle(title: String, value: Boolean, set: (Boolean) -> Unit) {
            val y = rowY()
            label(home, title, -w / 2 + 0.085f, y, 0.042f, align = -1f, maxEm = 24f).z = 0.005f
            val onColor = floatArrayOf(0.2f, 0.78f, 0.35f, 1f)
            val offColor = floatArrayOf(1f, 1f, 1f, 0.18f)
            home.add(Element(w / 2 - 0.145f, y, 0.145f, 0.078f, Shaders.SOLID).apply {
                radius = 0.039f
                color = (if (value) onColor else offColor).copyOf()
                colorTo = if (value) onColor else offColor
                hitPad = 0.02f
                onClick = { set(!value); changed() }
            })
            val knobX = w / 2 - 0.145f + if (value) 0.030f else -0.030f
            home.add(Element(knobX, y, 0.064f, 0.064f, Shaders.SOLID).apply {
                radius = 0.032f; z = 0.01f
                xTarget = knobX; xNow = knobX
            })
        }
        fun stepper(title: String, value: String, change: (Int) -> Unit) {
            val y = rowY()
            label(home, title, -w / 2 + 0.085f, y, 0.042f, align = -1f, maxEm = 20f).z = 0.005f
            for ((glyph, x, d) in listOf(Triple(Glyph.MINUS, w / 2 - 0.43f, -1), Triple(Glyph.PLUS, w / 2 - 0.11f, 1))) {
                home.add(Element(x, y, 0.092f, 0.092f, Shaders.SOLID).apply {
                    radius = 0.046f
                    color = floatArrayOf(1f, 1f, 1f, 0.14f)
                    hitPad = 0.012f
                    onClick = { change(d); changed() }
                })
                home.add(Element(x, y, 0.046f, 0.046f, Shaders.IMAGE).apply { tex = text.glyph(glyph).id; z = 0.008f })
            }
            label(home, value, w / 2 - 0.27f, y, 0.038f, 600, 12f).z = 0.005f
        }
        fun actionRow(items: List<Pair<String, () -> Unit>>) {
            val y = rowY()
            val gap = 0.03f
            val bw = (w - 0.16f - gap * (items.size - 1)) / items.size
            items.forEachIndexed { i, (caption, act) ->
                val bx = -w / 2 + 0.08f + bw / 2 + i * (bw + gap)
                home.add(Element(bx, y, bw, 0.086f, Shaders.SOLID).apply {
                    radius = 0.043f
                    color = floatArrayOf(1f, 1f, 1f, 0.16f)
                    hitPad = 0.01f
                    onClick = act
                })
                label(home, caption, bx, y, 0.036f, 600, 20f).z = 0.008f
            }
        }

        when (settingsPage) {
            SettingsPage.GENERAL -> {
                toggle("Gaze to select", prefs.dwell) { prefs.dwell = it }
                toggle("Hand tracking (pinch)", prefs.hands) { prefs.hands = it }
                toggle("Pointer follows my hand", prefs.handPointer) { prefs.handPointer = it }
                toggle("VR headset view (stereo)", prefs.stereo) { prefs.stereo = it }
                toggle("Wrist menu (palm up)", prefs.wristMenu) { prefs.wristMenu = it }
                toggle("Record demo video (1080p)", prefs.demo) { prefs.demo = it }
                toggle("Keyboard click sounds", prefs.keySound) { prefs.keySound = it }
                stepper("Volume", host.volume(0)) { host.volume(it) }
                actionRow(listOf("Recenter" to { host.recenter() }, "Gather windows" to { gather() }))
            }
            SettingsPage.OPTICS -> {
                stepper("Eye distance (IPD)", "${prefs.ipdMm} mm") { prefs.ipdMm += it }
                stepper("Field of view", "${100 * 42 / prefs.lensMm}%") { prefs.lensMm -= it * 2 }
                stepper("Lens correction", "${prefs.distortion}%") { prefs.distortion += it * 10 }
                stepper("Render quality", "${prefs.renderScale}%") { prefs.renderScale += it * 10 }
                stepper("Chromatic fix", "${prefs.chroma}") { prefs.chroma += it * 2 }
                stepper("Env brightness", "${prefs.envBrightness}%") {
                    prefs.envBrightness += it * 10
                    environment.brightness = prefs.envBrightness / 100f
                }
                stepper("Env horizon yaw", "${prefs.envYawOffset}°") {
                    prefs.envYawOffset = ((prefs.envYawOffset + it * 15 + 540) % 360) - 180
                    environment.yawOffsetRad = rad(prefs.envYawOffset.toFloat())
                }
                toggle("Perf & thermal HUD", prefs.perfHud) { prefs.perfHud = it }
                actionRow(listOf(
                    (if (prefs.lensGrid) "Hide test grid" else "Show test grid") to { prefs.lensGrid = !prefs.lensGrid; changed() },
                    "Reset optics" to { prefs.resetOptics(); environment.brightness = 1f; environment.yawOffsetRad = 0f; changed() },
                ))
            }
            SettingsPage.HANDS -> {
                stepper("Pinch close", "${prefs.pinchClosePct}%") { prefs.pinchClosePct += it * 2; syncGesturePrefs() }
                stepper("Pinch open", "${prefs.pinchOpenPct}%") { prefs.pinchOpenPct += it * 2; syncGesturePrefs() }
                stepper("Tap depth", "${prefs.tapFireMm} mm") { prefs.tapFireMm += it * 3; syncGesturePrefs() }
                stepper("Gaze dwell", String.format(Locale.US, "%.1fs", prefs.dwellMs / 1000f)) { prefs.dwellMs += it * 100; syncGesturePrefs() }
                stepper("Hand speed", "${prefs.handSensitivityPct}%") { prefs.handSensitivityPct += it * 10; syncGesturePrefs() }
                toggle("Inertia scrolling", prefs.inertiaScroll) { prefs.inertiaScroll = it; syncGesturePrefs() }
                toggle("Two-hand resize & rotate", prefs.twoHandResize) { prefs.twoHandResize = it; syncGesturePrefs() }
                toggle("Air-drag anywhere", prefs.airDrag) { prefs.airDrag = it; syncGesturePrefs() }
                actionRow(listOf("Reset hand tuning" to { prefs.resetGestures(); syncGesturePrefs(); changed() }))
            }
            SettingsPage.WORKSPACE -> {
                stepper("Default curve", "${prefs.defaultCurvePct}%") { prefs.defaultCurvePct += it * 15 }
                stepper("Default opacity", "${prefs.defaultOpacityPct}%") { prefs.defaultOpacityPct += it * 10 }
                stepper("Default app DPI", "${prefs.defaultDpi}") { prefs.defaultDpi += it * 20 }
                val themes = KeyboardTheme.entries
                stepper("Keyboard theme", themes[prefs.kbTheme.coerceIn(0, themes.lastIndex)].label) {
                    prefs.kbTheme = (prefs.kbTheme + it + themes.size) % themes.size
                    applyKeyboardPrefs()
                }
                val layouts = KeyboardLayoutMode.entries
                stepper("Keyboard layout", layouts[prefs.kbLayout.coerceIn(0, layouts.lastIndex)].label) {
                    prefs.kbLayout = (prefs.kbLayout + it + layouts.size) % layouts.size
                    applyKeyboardPrefs()
                }
                stepper("Keyboard scale", "${prefs.kbScalePct}%") {
                    prefs.kbScalePct += it * 5
                    applyKeyboardPrefs()
                }
                actionRow(SnapFormation.entries.map { f -> f.label to { applyFormation(f) } })
                actionRow(listOf(
                    "Save preset" to { saveCurrentPreset() },
                    "Apply curve all" to {
                        val c = prefs.defaultCurvePct / 100f
                        val op = prefs.defaultOpacityPct / 100f
                        windows.forEach { it.curve = c; it.opacity = op; buildWindow(it) }
                        toast("Applied curve & opacity to open windows")
                    },
                ))
                val presetActions = workspacePresets.take(3).map { p ->
                    p.name to { loadPreset(p) }
                }.ifEmpty { listOf("No saved presets yet" to { toast("Open windows and tap Save preset") }) }
                actionRow(presetActions)
            }
            SettingsPage.ROOM -> {
                val modes = RoomVisualizerMode.entries
                val curMode = RoomVisualizerMode.fromIndex(prefs.roomVisualizer)
                stepper("Visualizer", curMode.label) {
                    prefs.roomVisualizer = (prefs.roomVisualizer + it + modes.size) % modes.size
                }
                val cat = host.listRooms()
                val activeName = cat.active()?.name ?: RoomCatalog.DEFAULT_NAME
                val yInfo = rowY()
                label(home, "Active room: $activeName (${cat.rooms.size} saved)", 0f, yInfo, 0.039f, 600, 34f).z = 0.005f
                val listed = cat.rooms.take(4)
                if (listed.isNotEmpty()) {
                    listed.forEach { rp ->
                        val active = rp.id == cat.activeId
                        actionRow(listOf(
                            "${if (active) "● " else ""}${rp.name} (${rp.wallCount}p)" to { switchToRoom(rp) },
                        ))
                    }
                } else {
                    val yNone = rowY()
                    label(home, "Scan a room first to save named spaces", 0f, yNone, 0.035f, 500, 34f, alpha = 0.78f).z = 0.005f
                }
                val find = room.active && room.hasSavedMap && !room.worldLocked
                actionRow(buildList {
                    if (room.active) add((if (find) "Find room" else "Rescan room") to { if (find) startLocate() else host.rescan() })
                    add("+ New room" to { createAndScanRoom() })
                })
            }
        }
    }

    private fun applyFormation(formation: SnapFormation) {
        exitCinema(false)
        if (windows.isEmpty()) {
            toast("Open at least one window first")
            return
        }
        val yaw = headYaw()
        val slots = WorkspaceLayoutMath.slots(formation, windows.size, 2.0f)
        windows.forEachIndexed { idx, w ->
            val slot = slots.getOrElse(idx) { return@forEachIndexed }
            w.pinned = true
            place(w, yaw + slot.yawOffset, slot.pitch, slot.distance, snap = false)
            w.size = (w.size * slot.sizeScale).coerceIn(AppWindowProfile.MIN_SIZE, AppWindowProfile.MAX_SIZE)
            buildWindow(w)
        }
        markLayout()
        setHome(false)
        toast("Arranged: ${formation.label}")
    }

    private fun saveCurrentPreset() {
        if (windows.isEmpty()) {
            toast("Open windows first to save a preset")
            return
        }
        val centerYaw = headYaw()
        val items = windows.filter { !it.closed }.map { w ->
            PresetWindow(
                kind = if (w is PcWindow) PlacedWindow.PC else PlacedWindow.APP,
                component = (w as? AppWindow)?.app?.component ?: "",
                yawOffset = angle(w.panel.targetYaw - centerYaw),
                pitch = w.panel.targetPitch,
                distance = w.distance,
                size = w.size,
                pixelW = w.pixelW,
                pixelH = w.pixelH,
                dpi = (w as? AppWindow)?.dpi ?: AppWindowProfile.DEFAULT_DPI,
                opacity = w.opacity,
                curve = w.curve,
            )
        }
        val idx = (workspacePresets.size % WorkspaceStore.MAX_PRESETS) + 1
        val id = "preset_$idx"
        val name = "Preset $idx (${items.size})"
        workspacePresets.removeAll { it.id == id }
        workspacePresets.add(WorkspacePreset(id, name, items))
        while (workspacePresets.size > WorkspaceStore.MAX_PRESETS) workspacePresets.removeAt(0)
        savePresets()
        toast("Saved $name")
        buildHome()
    }

    private fun loadPreset(preset: WorkspacePreset) {
        if (preset.windows.isEmpty()) return
        closeAll()
        val centerYaw = headYaw()
        var opened = 0
        for (pw in preset.windows) {
            if (windows.size >= MAX_WINDOWS) break
            if (pw.kind == PlacedWindow.PC) {
                val w = createPcWindow() ?: continue
                w.size = pw.size; w.opacity = pw.opacity; w.curve = pw.curve
                windows.add(w)
                w.setActive(true)
                place(w, centerYaw + pw.yawOffset, pw.pitch, pw.distance, snap = false)
                w.pinned = true
                buildWindow(w)
                opened++
            } else {
                val app = apps.firstOrNull { it.component == pw.component } ?: continue
                if (shell.service == null) continue
                val w = AppWindow(app, pw.pixelW >= pw.pixelH, shell, pw.dpi)
                w.restorePixels(pw.pixelW, pw.pixelH)
                w.size = pw.size; w.opacity = pw.opacity; w.curve = pw.curve
                windows.add(w)
                place(w, centerYaw + pw.yawOffset, pw.pitch, pw.distance, snap = false)
                w.pinned = true
                buildWindow(w)
                host.openWindow(w)
                opened++
            }
        }
        if (opened > 0) {
            focused = windows.lastOrNull()
            setHome(false)
            toast("Loaded ${preset.name}")
        } else toast("Couldn't open preset apps (check Shizuku / PC address)")
    }

    private fun switchToRoom(profile: RoomProfile) {
        val mapText = host.switchRoom(profile.id)
        room.switchToSavedMap(mapText)
        savedLayout = SpatialStore.parseLayout(host.loadLayout()) ?: emptyList()
        layoutApplied = false
        restoreStarted = false
        restorePending.clear()
        if (mapText != null && room.active) startLocate()
        else if (room.active) startScan()
        toast("Switched to ${profile.name}")
        buildHome()
    }

    private fun createAndScanRoom() {
        val count = host.listRooms().rooms.size + 1
        val rp = host.createRoom("Room $count")
        room.switchToSavedMap(null)
        forgetSavedLayout()
        if (room.active) startScan()
        toast("Created ${rp.name}")
        buildHome()
    }

    // ---------------------------------------------------------------- PC screen

    private fun buildPc() {
        val w = 1.44f
        home.add(Element(0f, 0f, w, 1.18f, Shaders.GLASS).apply { radius = 0.09f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        label(home, "PC screen", 0f, 0.46f, 0.056f, 700).z = 0.005f
        val pcPlace = when {
            pcHost.isEmpty() -> "No PC address set yet"
            PcStreamProtocol.isUsb(pcHost) -> "PC over USB cable"
            else -> "PC at $pcHost:$pcPort"
        }
        label(home, pcPlace, 0f, 0.365f, 0.036f, 550, 32f, alpha = 0.9f).z = 0.005f
        val pc = pcWindow?.takeIf { !it.closed }
        if (pc == null) {
            label(home, if (pcHost.isEmpty()) "Set your PC's address on the start screen" else "Not open", 0f, 0.27f, 0.034f, 500, 35f, alpha = 0.85f).z = 0.005f
            home.add(Element(0f, 0.145f, 0.56f, 0.108f, Shaders.SOLID).apply {
                radius = 0.054f
                color = floatArrayOf(1f, 1f, 1f, 0.2f)
                hitPad = 0.015f
                onClick = { openPc() }
            })
            label(home, "Open PC screen", 0f, 0.145f, 0.042f, 650, 24f).z = 0.008f
        } else {
            val stats = if (pc.streaming && pc.statsFps > 0) "  ·  ${pc.statsFps} fps  ·  ${pc.statsDecodeMs} ms" else ""
            val state = if (pc.streaming && pc.videoWidth > 0) "${pc.status} · ${pc.videoWidth}×${pc.videoHeight}$stats" else pc.status
            label(home, state, 0f, 0.27f, 0.032f, 500, 42f, alpha = 0.9f).z = 0.005f
            val actions = listOf(
                Triple(-0.34f, "Reconnect") { pc.reconnect() },
                Triple(0f, "Keyframe") { pc.requestKeyframe(); toast("Keyframe requested") },
                Triple(0.34f, "Close") { close(pc) },
            )
            for ((x, caption, action) in actions) {
                home.add(Element(x, 0.145f, 0.30f, 0.102f, Shaders.SOLID).apply {
                    radius = 0.051f
                    color = floatArrayOf(1f, 1f, 1f, 0.18f)
                    hitPad = 0.012f
                    onClick = action
                })
                label(home, caption, x, 0.145f, 0.036f, 600, 18f).z = 0.008f
            }
        }
        // Monitor switcher row
        val monY = 0.0f
        label(home, "Monitor", -w / 2 + 0.09f, monY, 0.038f, align = -1f).z = 0.005f
        val monButtons = listOf(0 to "M1", 1 to "M2", 2 to "M3", PcStreamProtocol.MONITOR_NEXT to "Next")
        monButtons.forEachIndexed { idx, (mIdx, mLabel) ->
            val mx = -0.10f + idx * 0.22f
            val sel = prefs.pcMonitor == mIdx
            home.add(Element(mx, monY, 0.19f, 0.082f, Shaders.SOLID).apply {
                radius = 0.041f
                color = floatArrayOf(1f, 1f, 1f, if (sel) 0.28f else 0.14f)
                onClick = {
                    if (mIdx != PcStreamProtocol.MONITOR_NEXT) prefs.pcMonitor = mIdx
                    pc?.switchMonitor(mIdx)
                    toast(if (mIdx == PcStreamProtocol.MONITOR_NEXT) "Switching to next monitor" else "Switching to monitor ${mIdx + 1}")
                    buildHome()
                }
            })
            label(home, mLabel, mx, monY, 0.034f, 600).z = 0.008f
        }
        // Stream quality presets row
        val qY = -0.135f
        label(home, "Quality", -w / 2 + 0.09f, qY, 0.038f, align = -1f).z = 0.005f
        PcStreamProtocol.QUALITY_PRESETS.forEachIndexed { idx, preset ->
            val qx = -0.13f + idx * 0.255f
            val sel = prefs.pcQuality == idx
            home.add(Element(qx, qY, 0.23f, 0.082f, Shaders.SOLID).apply {
                radius = 0.041f
                color = floatArrayOf(1f, 1f, 1f, if (sel) 0.28f else 0.14f)
                onClick = {
                    prefs.pcQuality = idx
                    pc?.applyQuality(preset)
                    toast("PC quality: ${preset.label}")
                    buildHome()
                }
            })
            label(home, preset.label, qx, qY, 0.031f, 600, 12f).z = 0.008f
        }
        // Control PC from VR toggle
        val ctrlY = -0.275f
        val ctrl = prefs.pcInteractive
        label(home, "Control PC from VR (mouse & keys)", -w / 2 + 0.09f, ctrlY, 0.038f, align = -1f).z = 0.005f
        val swOn = floatArrayOf(0.2f, 0.78f, 0.35f, 1f)
        val swOff = floatArrayOf(1f, 1f, 1f, 0.18f)
        home.add(Element(w / 2 - 0.15f, ctrlY, 0.145f, 0.078f, Shaders.SOLID).apply {
            radius = 0.039f
            color = (if (ctrl) swOn else swOff).copyOf()
            colorTo = if (ctrl) swOn else swOff
            hitPad = 0.02f
            onClick = {
                prefs.pcInteractive = !ctrl
                pcWindow?.takeIf { !it.closed }?.let { it.interactive = prefs.pcInteractive; it.reconnect() }
                host.settingsChanged()
                buildHome()
            }
        })
        val ctrlKnob = w / 2 - 0.15f + if (ctrl) 0.030f else -0.030f
        home.add(Element(ctrlKnob, ctrlY, 0.064f, 0.064f, Shaders.SOLID).apply {
            radius = 0.032f; z = 0.01f; xTarget = ctrlKnob; xNow = ctrlKnob
        })
        // Auto-open toggle
        val y = -0.415f
        val auto = prefs.pcAuto
        label(home, "Open PC screen when VR starts", -w / 2 + 0.09f, y, 0.038f, align = -1f).z = 0.005f
        home.add(Element(w / 2 - 0.15f, y, 0.145f, 0.078f, Shaders.SOLID).apply {
            radius = 0.039f
            color = (if (auto) swOn else swOff).copyOf()
            colorTo = if (auto) swOn else swOff
            hitPad = 0.02f
            onClick = { prefs.pcAuto = !auto; host.settingsChanged(); buildHome() }
        })
        val autoKnob = w / 2 - 0.15f + if (auto) 0.030f else -0.030f
        home.add(Element(autoKnob, y, 0.064f, 0.064f, Shaders.SOLID).apply {
            radius = 0.032f; z = 0.01f; xTarget = autoKnob; xNow = autoKnob
        })
    }

    /** Opens the PC screen window, or brings it back to the front if it is already open. */
    private fun openPc() {
        pcWindow?.takeIf { !it.closed }?.let { win ->
            // Already placed in the room: bring it to the front, but never move it.
            windows.remove(win)
            windows.add(win)
            focused = win
            setHome(false)
            return
        }
        if (pcHost.isEmpty()) {
            toast("Set your PC's address on the start screen first")
            return
        }
        // No window is ever closed automatically, so unsaved work isn't lost.
        if (windows.size >= MAX_WINDOWS) {
            toast("Up to $MAX_WINDOWS windows can be open. Close one first")
            return
        }
        val win = createPcWindow() ?: return
        pcFailuresSeen = 0
        windows.add(win)
        buildWindow(win)
        win.setActive(true)
        arrange()
        win.panel.settle()
        setHome(false)
    }

    /** Makes a PC screen window (not yet added to [windows]). */
    private fun createPcWindow(): PcWindow? {
        if (pcHost.isEmpty()) return null
        val win = PcWindow(pcHost, pcPort, host::onGl, interactive = prefs.pcInteractive)
        win.opacity = prefs.defaultOpacityPct / 100f
        win.curve = prefs.defaultCurvePct / 100f
        win.onChanged = {
            if (!closedPc(win)) {
                // The state is written on the window itself (so a black window never leaves the reason hidden).
                buildWindow(win)
                if (tab == Tab.PC && homeVisible) buildHome()
                if (win.failures > pcFailuresSeen) {
                    pcFailuresSeen = win.failures
                    toast(win.status)
                }
            }
        }
        pcWindow = win
        return win
    }

    private fun closedPc(win: PcWindow) = win.closed || pcWindow !== win

    /** VR is going to the background: stop receiving so nothing runs while nothing is shown. */
    fun onPcPause() {
        pcWindow?.takeIf { !it.closed }?.setActive(false)
    }

    fun onPcResume() {
        pcWindow?.takeIf { !it.closed }?.setActive(true)
    }

    /** VR is going to the background: freeze a video environment and store where the windows were left. */
    fun onVrPause() {
        environment.pauseVideo()
        // Keep what was learned about the room so far (still on this thread: Room may only be read from GL thread).
        saveLearnedNow()
        // Leaving the app: remember every window's place in the room. It is reopened there when the room locks again.
        if (layoutDirtyAt != 0L) saveLayoutNow()
    }

    fun onVrResume() {
        environment.resumeVideo()
    }

    private fun refreshStatus() {
        // The clock text is formatted at most once a second (not once a frame), and everything the pill shows is
        // packed into one key so the caption is only built and the pill only rebuilt when something changed.
        val now = SystemClock.uptimeMillis()
        if (now >= statusClockAt) {
            statusClock = clockFormat.format(Date(now))
            statusClockAt = now + 1000L
        }
        val hand = if (room.active && !room.tracked) 1 else if (!prefs.hands) 0 else if (handSeen) 2 else 3
        // A silent room search runs in the background: the pill just says "Finding room", nothing pops up.
        val finding = locating && room.active && !room.mapLocked
        val key = hand.toLong() or (windows.size.toLong() shl 3) or (thermal.batteryPercent.toLong() shl 9) or
            (thermal.batteryTemp.toInt().toLong() shl 23) or (if (prefs.hands || room.active) 1L shl 40 else 0L) or
            (if (finding) 1L shl 41 else 0L)
        if (key == statusKey && statusClock == statusShownClock) return
        statusKey = key
        statusShownClock = statusClock
        val handText = when {
            finding -> "   ·   Finding room"
            hand == 1 -> "   ·   Finding position"
            hand == 2 -> "   ·   Hand visible"
            hand == 3 -> "   ·   Looking for hand"
            else -> ""
        }
        val value = statusClock + "   ·   " + thermal.batteryPercent + "%   ·   " + thermal.batteryTemp.toInt() + "°C" + handText
        val hasWindows = windows.isNotEmpty()
        status.rebuild {
            status.add(Element(0f, if (hasWindows) 0.06f else 0f, if (prefs.hands || room.active) 1.15f else 0.74f, 0.09f, Shaders.GLASS).apply { radius = 0.045f; color = floatArrayOf(0f, 0f, 0f, 0f); blocks = false })
            label(status, value, 0f, if (hasWindows) 0.06f else 0f, 0.042f, 600).z = 0.005f
            if (hasWindows) {
                status.add(Element(-0.15f, -0.055f, 0.52f, 0.095f, Shaders.GLASS).apply {
                    radius = 0.0475f
                    color = floatArrayOf(0f, 0f, 0f, 0f)
                    onClick = { setHome(false) }
                })
                label(status, "Open windows (${windows.size})", -0.15f, -0.055f, 0.038f, 600).z = 0.006f
                status.add(Element(0.27f, -0.055f, 0.28f, 0.095f, Shaders.GLASS).apply {
                    radius = 0.0475f
                    color = floatArrayOf(0f, 0f, 0f, 0f)
                    onClick = { gather() }
                })
                label(status, "Gather", 0.27f, -0.055f, 0.038f, 600).z = 0.006f
            }
        }
    }

    fun toast(message: String) {
        toastText = message
        toast.rebuild {
            val t = text.text(message, 600, 34f)
            val h = 0.04f * t.height / TextPainter.PX
            val w = h * t.width / t.height
            toast.add(Element(0f, 0f, w + 0.12f, 0.11f, Shaders.GLASS).apply { radius = 0.055f; color = floatArrayOf(0f, 0f, 0f, 0.2f); blocks = false })
            label(toast, message, 0f, 0f, 0.04f, 600, 34f).z = 0.006f
        }
        toast.targetYaw = rayYaw()
        toast.yaw = toast.targetYaw
        toast.visible = true
        toastUntil = SystemClock.uptimeMillis() + 4500
    }

    // ---------------------------------------------------------------- windows

    private fun open(app: AppEntry) {
        windows.filterIsInstance<AppWindow>().firstOrNull { it.app === app }?.let {
            // Already open (and placed): bring it to the front, but leave it exactly where it is.
            windows.remove(it)
            windows.add(it)
            focused = it
            setHome(false)
            return
        }
        if (shell.service == null) {
            if (ShellClient.isReady()) {
                waiting = app
                host.reconnect()
                toast("Connecting for ${app.label}; it will open when ready")
            } else toast("Shizuku is off. Complete the steps on the start screen")
            return
        }
        // No window is ever closed automatically, so unsaved work isn't lost.
        if (windows.size >= MAX_WINDOWS) {
            toast("Up to $MAX_WINDOWS windows can be open. Close one first")
            return
        }
        val profile = appProfiles[app.component]
        val window = AppWindow(app, app.landscape, shell, profile?.dpi ?: prefs.defaultDpi).apply {
            size = profile?.size ?: 1f
            opacity = profile?.opacity ?: (prefs.defaultOpacityPct / 100f)
            curve = profile?.curve ?: (prefs.defaultCurvePct / 100f)
        }
        windows.add(window)
        buildWindow(window)
        arrange()
        window.panel.settle()
        setHome(false)
        host.openWindow(window)
    }

    /** Opens what was waiting for the connection: saved windows first, then the app the user picked. */
    fun onShellReady() {
        val app = waiting
        val openNow = app != null && homeVisible
        waiting = null
        // Saved windows that were only waiting for Shizuku reopen by themselves.
        restoreWindows()
        if (app != null && openNow) open(app)
    }

    /**
     * Places only windows that have never been placed yet (a new window goes in the middle, or the nearest
     * free direction when other windows are in the way). A window that is already in the room is pinned and
     * is never moved by this, so looking around, moving around, recentering or closing another window cannot
     * shift it. Only Gather (and NEAR/FAR, cinema) move placed windows.
     */
    private fun arrange() {
        // With room tracking a new window opens in front of where the user is looking now (the app library may be
        // floating off to the side); without tracking it opens centred on the home view.
        val center = if (room.active) deg(atan2(headNow[8], headNow[10])) else home.yaw
        fun yawOf(w: Window3D) = deg(atan2(-(w.panel.targetPos[0] - eye[0]), -(w.panel.targetPos[2] - eye[2])))
        val taken = windows.filter { it.pinned }.map(::yawOf).toMutableList()
        for (w in windows.asReversed()) {
            if (w.pinned) continue
            // Don't open on top of an already placed window; use the nearest free direction.
            val yaw = center + (floatArrayOf(0f, 45f, -45f, 90f, -90f).firstOrNull { o -> taken.none { abs(angle(it - center - o)) < 38f } } ?: 0f)
            taken += yaw
            place(w, yaw, 0f, 2f)
            w.pinned = true
        }
        focused = windows.lastOrNull()
    }

    private fun buildWindow(win: Window3D): Unit = win.panel.rebuild {
        val p = win.panel
        val w = win.width
        val h = win.height
        val app = win as? AppWindow
        p.add(Element(0f, -0.02f, w, h, Shaders.SHADOW).apply { radius = 0.06f; z = -0.02f; color = floatArrayOf(0f, 0f, 0f, 0.45f) })
        p.add(Element(0f, 0f, w, h, Shaders.GLASS).apply { radius = 0.055f; color = floatArrayOf(0f, 0f, 0f, 0f) })
        p.add(Element(0f, 0.04f, 0.22f, 0.22f, Shaders.IMAGE).apply {
            radius = 0.11f
            if (app != null) { tex = app.app.backTex; front = app.app.frontTex } else tex = text.glyph(Glyph.SCREEN).id
        })
        label(p, win.title, 0f, -0.14f, 0.045f, 600, 12f)
        // Connection state under the title, visible until the picture covers it.
        if (win is PcWindow) label(p, win.status, 0f, -0.25f, 0.036f, 500, 34f, alpha = 0.85f).z = 0.0008f
        p.add(Element(0f, 0f, w, h, Shaders.IMAGE).apply { radius = 0.055f; tex = win.tex; window = win; alpha = 0f; z = 0.001f })

        val y = -h / 2 - 0.15f
        button(p, Glyph.NEAR, 0.475f, y, 0.115f, glass = true) { push(win, 1 / 1.4f) }
        button(p, Glyph.FAR, 0.61f, y, 0.115f, glass = true) { push(win, 1.4f) }
        button(p, Glyph.CLOSE, -0.745f, y, 0.115f, glass = true) { close(win) }
        if (app != null) button(p, Glyph.BACK, -0.61f, y, 0.115f, glass = true) { back(app) }
        button(p, Glyph.APPS, -0.475f, y, 0.115f, glass = true) { setHome(true) }
        button(p, Glyph.CINEMA, -0.34f, y, 0.115f, selected = cinema === win, glass = cinema !== win) { toggleCinema(win) }
        p.add(Element(0f, y, 0.23f, 0.026f, Shaders.SOLID).apply { radius = 0.013f; color = floatArrayOf(1f, 1f, 1f, 0.75f); grab = true; hitPad = 0.04f })
        if (app != null) button(p, Glyph.ROTATE, -0.205f, y, 0.115f, glass = true) { if (app.flip(true)) buildWindow(app) }
        else button(p, Glyph.ROTATE, -0.205f, y, 0.115f, glass = true) { (win as PcWindow).reconnect() }
        button(p, Glyph.MINUS, 0.205f, y, 0.115f, glass = true) { resize(win, -0.12f) }
        button(p, Glyph.MINUS, 0.205f, y, 0.115f, glass = true) { resize(win, -0.12f) }
        button(p, Glyph.PLUS, 0.34f, y, 0.115f, glass = true) { resize(win, 0.12f) }
        button(p, Glyph.TUNE, 0.745f, y, 0.115f, selected = customizeWin === win, glass = customizeWin !== win) {
            customizeWin = if (customizeWin === win) null else win
            buildWindow(win)
        }
        if (customizeWin === win) {
            val ty = y - 0.155f
            val bw = if (app != null) 1.38f else 1.24f
            p.add(Element(0f, ty, bw, 0.125f, Shaders.GLASS).apply { radius = 0.0625f; color = floatArrayOf(0f, 0f, 0f, 0.15f); z = 0.002f })
            fun miniPill(cx: Float, pw: Float, caption: String, active: Boolean = false, action: () -> Unit) {
                p.add(Element(cx, ty, pw, 0.082f, Shaders.SOLID).apply {
                    radius = 0.041f; z = 0.005f
                    color = floatArrayOf(1f, 1f, 1f, if (active) 0.34f else 0.16f)
                    hitPad = 0.01f
                    onClick = action
                })
                label(p, caption, cx, ty, 0.032f, 600, 14f).z = 0.008f
            }
            miniPill(-0.49f, 0.24f, "Op ${Math.round(win.opacity * 100)}%") {
                val next = win.opacity - 0.15f
                win.opacity = if (next < AppWindowProfile.MIN_OPACITY - 0.01f) 1f else next.coerceAtLeast(AppWindowProfile.MIN_OPACITY)
                buildWindow(win)
            }
            miniPill(-0.22f, 0.24f, "Curve ${Math.round(win.curve * 100)}%") {
                win.curve = when {
                    win.curve < 0.15f -> 0.35f
                    win.curve < 0.50f -> 0.70f
                    win.curve < 0.90f -> 1.0f
                    else -> 0f
                }
                buildWindow(win)
            }
            if (app != null) {
                miniPill(0.06f, 0.24f, "DPI ${app.dpi}") {
                    val steps = intArrayOf(180, 220, 270, 320, 380)
                    val next = steps.firstOrNull { it > app.dpi } ?: steps.first()
                    app.applyDpi(next)
                    buildWindow(win)
                }
                miniPill(0.38f, 0.30f, "Save default") {
                    appProfiles[app.app.component] = AppWindowProfile(app.app.component, app.size, app.dpi, app.opacity, app.curve).clamped()
                    saveProfiles()
                    toast("Saved window profile for ${app.app.label}")
                }
            } else if (win is PcWindow) {
                miniPill(0.08f, 0.28f, if (win.rightClickMode) "Click: Right" else "Click: Left", win.rightClickMode) {
                    win.rightClickMode = !win.rightClickMode
                    buildWindow(win)
                }
                miniPill(0.38f, 0.26f, "Next mon") {
                    win.switchMonitor(PcStreamProtocol.MONITOR_NEXT)
                    toast("Switching monitor")
                }
            }
        }
        // Bottom-right corner: grab and drag to change width and height independently.
        p.add(Element(w / 2 + 0.026f, -h / 2 - 0.027f, 0.1f, 0.1f, Shaders.IMAGE).apply {
            tex = text.glyph(Glyph.CORNER).id
            color = floatArrayOf(1f, 1f, 1f, 0.85f)
            corner = true
            hitPad = 0.015f
            z = 0.01f
        })
    }

    /**
     * Places the window at the given distance along the gaze, snapping it to a scanned surface when there is
     * one at that spot (the way visionOS 26 does): against a wall the window stands upright with its back a
     * few centimetres in front of the wall and parallel to it; on a floor, table or desk top it stands upright
     * with its bottom edge resting on the surface, facing the viewer. Ceilings are never used. With [snap]
     * false (cinema mode) the window simply floats at the requested place. The anchored surface is remembered
     * on the window, so dragging slides it along that surface and pushing scales it there.
     */
    private fun place(win: Window3D, yaw: Float, pitch: Float, distance: Float, snap: Boolean = true) {
        val p = win.panel
        val dir = placeDir
        Panel.direction(yaw, pitch, dir)
        val d = distance.coerceIn(0.6f, Room.MAX_DISTANCE)
        var tx = eye[0] + dir[0] * d
        var ty = eye[1] + dir[1] * d
        var tz = eye[2] + dir[2] * d
        p.targetYaw = yaw
        p.targetPitch = pitch
        win.anchor = Window3D.ANCHOR_NONE
        val hit = if (snap && room.active) room.hit(eye, dir) else null
        // Snap when the requested place is at or behind the surface, with half a meter of slack, so aiming
        // at a table or a wall puts the window there instead of leaving it hanging in front of it.
        if (hit != null && d > hit.distance - SNAP_REACH) {
            val n = hit.normal
            val hx = eye[0] + dir[0] * hit.distance
            val hy = eye[1] + dir[1] * hit.distance
            val hz = eye[2] + dir[2] * hit.distance
            if (hit.vertical) {
                // Back against the wall: upright, parallel to it, a few centimetres in front.
                p.targetYaw = deg(atan2(n[0], n[2]))
                p.targetPitch = 0f
                tx = hx + n[0] * WALL_GAP
                ty = hy
                tz = hz + n[2] * WALL_GAP
                win.anchor = Window3D.ANCHOR_WALL
                win.anchorPoint[0] = hx; win.anchorPoint[1] = hy; win.anchorPoint[2] = hz
                win.anchorNormal[0] = n[0]; win.anchorNormal[1] = n[1]; win.anchorNormal[2] = n[2]
            } else if (n[1] > 0.7f) {
                // Floor, table or desk top: standing on it, facing the viewer, bottom edge on the surface.
                p.targetYaw = deg(atan2(eye[0] - hx, eye[2] - hz))
                p.targetPitch = 0f
                tx = hx
                tz = hz
                win.anchor = Window3D.ANCHOR_TOP
                win.anchorPoint[0] = hx; win.anchorPoint[1] = hy; win.anchorPoint[2] = hz
            }
        }
        if (win.anchor == Window3D.ANCHOR_TOP) {
            // The scale depends on how far the standing window's center is; a few passes settle it.
            var scale = 1f
            var cy = ty
            for (i in 0 until 3) {
                cy = win.anchorY + win.height * 0.5f * scale + SNAP_GAP
                val dist = hypot(hypot(tx - eye[0], cy - eye[1]), tz - eye[2]).coerceAtLeast(0.5f)
                scale = (dist / 2f).pow(0.85f)
            }
            ty = cy
            p.targetScale = scale
        } else {
            // A distant window grows like a giant screen, so text stays readable.
            val dist = hypot(hypot(tx - eye[0], ty - eye[1]), tz - eye[2]).coerceAtLeast(0.5f)
            p.targetScale = (dist / 2f).pow(0.85f)
        }
        p.targetPos[0] = tx
        p.targetPos[1] = ty
        p.targetPos[2] = tz
        win.anchorScale = p.targetScale
        win.distance = hypot(hypot(tx - eye[0], ty - eye[1]), tz - eye[2]).coerceAtLeast(0.5f)
        markLayout()
    }

    /**
     * Re-detects which surface a window stands on (after it was restored from the saved layout or came back
     * from cinema mode), so it keeps standing there fixed when it is dragged or pushed.
     */
    private fun reanchor(win: Window3D) {
        win.anchor = Window3D.ANCHOR_NONE
        if (!room.active) return
        val p = win.panel
        val x = p.targetPos[0]; val y = p.targetPos[1]; val z = p.targetPos[2]
        val scale = p.targetScale
        if (abs(p.targetPitch) >= 8f) return
        val faceX = sin(rad(p.targetYaw)); val faceZ = cos(rad(p.targetYaw))
        // 1. Back against a wall.
        if (room.wallBehind(x, y, z, faceX, faceZ, WALL_GAP + 0.07f, anchorTmp)) {
            win.anchor = Window3D.ANCHOR_WALL
            anchorTmp.copyInto(win.anchorPoint)
            win.anchorNormal[0] = faceX; win.anchorNormal[1] = 0f; win.anchorNormal[2] = faceZ
            win.anchorScale = scale
            return
        }
        // 2. Standing on a floor, table or desk top: the bottom edge is just above an up-facing surface.
        val bottom = y - win.height * 0.5f * scale
        val top = room.topUnder(x, z, bottom + 0.06f)
        if (!top.isNaN() && abs(bottom - (top + SNAP_GAP)) < 0.05f) {
            win.anchor = Window3D.ANCHOR_TOP
            win.anchorPoint[0] = x; win.anchorPoint[1] = top; win.anchorPoint[2] = z
            win.anchorScale = scale
        }
    }

    /**
     * Slides a window that stands on a surface along that surface while it is dragged: on a table it moves
     * across the top, against a wall it moves along the wall. Returns false when the pointer leaves the
     * surface, so the caller falls back to normal placement (the window then floats or snaps elsewhere).
     */
    private fun slideAnchored(w: Window3D, factor: Float): Boolean {
        val ap = w.anchorPoint
        if (w.anchor == Window3D.ANCHOR_TOP) {
            // The pointer ray meets the table top plane y = anchorY.
            if (ray[1] > -0.07f) return true // pointing at the horizon or up: keep the window where it is
            val t = (ap[1] - eye[1]) / ray[1]
            if (t <= 0.2f) return true
            val x = eye[0] + ray[0] * t
            val z = eye[2] + ray[2] * t
            if (hypot(x - eye[0], z - eye[2]) > 4.5f) return true
            // Only while that spot is still on a surface at the same height (not past the table edge).
            val top = room.topUnder(x, z, ap[1] + 0.25f)
            if (top.isNaN() || abs(top - ap[1]) > 0.07f) return false
            moveOnTop(w, x, z, ap[1], factor)
            return true
        }
        // Wall: the pointer ray meets the wall plane (normal = the face normal of the window).
        val n = w.anchorNormal
        val denom = ray[0] * n[0] + ray[1] * n[1] + ray[2] * n[2]
        if (denom > -1e-3f) return true
        val t = ((ap[0] - eye[0]) * n[0] + (ap[1] - eye[1]) * n[1] + (ap[2] - eye[2]) * n[2]) / denom
        if (t <= 0.2f) return true
        val x = eye[0] + ray[0] * t
        val y = eye[1] + ray[1] * t
        val z = eye[2] + ray[2] * t
        // The spot has to stay on the same wall.
        if (!room.wallBehind(x, y, z, n[0], n[2], 0.06f, anchorTmp)) return false
        val p = w.panel
        p.targetYaw = deg(atan2(n[0], n[2]))
        p.targetPitch = 0f
        p.targetPos[0] = x + n[0] * WALL_GAP
        p.targetPos[1] = y
        p.targetPos[2] = z + n[2] * WALL_GAP
        anchorTmp.copyInto(ap)
        val s = (w.anchorScale * factor).coerceIn(0.45f, 2.6f)
        p.targetScale = s
        w.distance = hypot(hypot(p.targetPos[0] - eye[0], p.targetPos[1] - eye[1]), p.targetPos[2] - eye[2]).coerceAtLeast(0.5f)
        markLayout()
        return true
    }

    /** Puts a standing window on the surface point (x, anchorY, z), facing the viewer and sized for its distance. */
    private fun moveOnTop(w: Window3D, x: Float, z: Float, surfaceY: Float, factor: Float) {
        val p = w.panel
        p.targetYaw = deg(atan2(eye[0] - x, eye[2] - z))
        p.targetPitch = 0f
        // Pushing or pulling while dragging makes it bigger or smaller; otherwise it keeps its scale at the anchor.
        val s = (w.anchorScale * factor).coerceIn(0.45f, 2.6f)
        p.targetScale = s
        p.targetPos[0] = x
        p.targetPos[2] = z
        p.targetPos[1] = surfaceY + w.height * 0.5f * s + SNAP_GAP
        w.anchorPoint[0] = x; w.anchorPoint[1] = surfaceY; w.anchorPoint[2] = z
        w.distance = hypot(hypot(p.targetPos[0] - eye[0], p.targetPos[1] - eye[1]), p.targetPos[2] - eye[2]).coerceAtLeast(0.5f)
        markLayout()
    }

    // ---------------------------------------------------------------- persistent window layout

    /** Drops the saved placements of the previous room (a new scan replaces its frame). */
    private fun forgetSavedLayout() {
        savedLayout = emptyList()
        restorePending.clear()
        restoreStarted = false
        layoutApplied = true
    }

    /** Remembers that window placements changed; saved a moment after the user stops moving things. */
    private fun markLayout() {
        layoutDirtyAt = SystemClock.uptimeMillis()
    }

    private fun saveLayoutNow() {
        layoutDirtyAt = 0L
        val text = layoutText() ?: return
        host.saveLayout(text)
    }

    /** Where every open window stands, in the saved room's frame; null while that frame isn't known. */
    private fun layoutText(): String? {
        if (!room.worldLocked) return null
        val list = ArrayList<PlacedWindow>(windows.size)
        val pos = FloatArray(3)
        for (w in windows) {
            if (w.closed) continue
            val p = w.panel
            var x = p.targetPos[0]; var y = p.targetPos[1]; var z = p.targetPos[2]
            var yaw = p.targetYaw; var pitch = p.targetPitch
            var scale = p.targetScale; var dist = w.distance
            if (cinema === w) {
                // A cinema window is stored at the place it returns to.
                x = cinemaBack[0]; y = cinemaBack[1]; z = cinemaBack[2]; yaw = cinemaBack[3]; pitch = cinemaBack[4]
                scale = cinemaBack[5]; dist = cinemaBack[6]
            }
            room.sceneToRoom(x, y, z, pos)
            val kind = if (w is PcWindow) PlacedWindow.PC else PlacedWindow.APP
            list += PlacedWindow(kind, (w as? AppWindow)?.app?.component ?: "", pos[0], pos[1], pos[2], room.sceneYawToRoom(yaw), pitch, scale, dist, w.size, w.pixelW, w.pixelH)
        }
        return SpatialStore.formatLayout(list)
    }

    /** Puts a window where an earlier session left it: room frame -> scene of this session, then settles it there. */
    private fun applyPlacement(win: Window3D, e: PlacedWindow) {
        val p = win.panel
        room.roomToScene(e.x, e.y, e.z, p.targetPos)
        p.targetYaw = room.roomYawToScene(e.yaw)
        p.targetPitch = e.pitch
        p.targetScale = e.scale
        win.distance = e.distance
        win.size = e.size
        // A restored window stays exactly where it was: the automatic row never moves it again.
        win.pinned = true
        p.settle()
        // Remember the table or wall it stands on, so it does not drift when it is dragged or pushed.
        reanchor(win)
    }

    /**
     * Reopens the windows of the last session at their saved place in the room. Only runs after the saved room
     * has been locked into the live ARCore world (real 6DoF tracking, nothing simulated). Called again when the
     * app list or the Shizuku connection arrives: placements that could not be restored yet stay in
     * [restorePending] instead of being dropped, so a slow Shizuku start no longer loses the saved app windows.
     */
    private fun restoreWindows() {
        if (layoutApplied || savedLayout.isEmpty() || !room.worldLocked) return
        // App windows need the app list (loaded in the background); wait for it rather than dropping them.
        if (savedLayout.any { it.kind == PlacedWindow.APP } && apps.isEmpty()) return
        if (!restoreStarted) {
            restoreStarted = true
            restorePending.clear()
            restorePending.addAll(savedLayout)
        }
        var restored = 0
        var waitingShell = 0
        var i = 0
        while (i < restorePending.size && windows.size < MAX_WINDOWS) {
            val e = restorePending[i]
            if (e.kind == PlacedWindow.PC) {
                if (pcHost.isEmpty()) { restorePending.removeAt(i); continue }
                val existing = pcWindow?.takeIf { !it.closed }
                val win = existing ?: createPcWindow() ?: run { i++; continue }
                if (existing != null) {
                    windows.remove(win)
                    windows.add(win)
                } else {
                    windows.add(win)
                    win.setActive(true)
                    pcFailuresSeen = 0
                }
                applyPlacement(win, e)
                buildWindow(win)
                restorePending.removeAt(i)
                restored++
            } else {
                val app = apps.firstOrNull { it.component == e.component }
                if (app == null || windows.any { it is AppWindow && it.app === app && !it.closed }) {
                    // The app was uninstalled or is open already: nothing left to restore for this entry.
                    restorePending.removeAt(i)
                    continue
                }
                if (shell.service == null) {
                    waitingShell++
                    i++
                    continue
                }
                val win = AppWindow(app, e.pixelW >= e.pixelH, shell)
                win.restorePixels(e.pixelW, e.pixelH)
                windows.add(win)
                applyPlacement(win, e)
                buildWindow(win)
                host.openWindow(win)
                restorePending.removeAt(i)
                restored++
            }
        }
        if (restored > 0) {
            focused = windows.lastOrNull()
            setHome(false)
        }
        if (restorePending.isEmpty()) {
            layoutApplied = true
            if (restored > 0 && waitingShell > 0) toast("Windows restored. $waitingShell more need Shizuku to reopen")
            else if (restored > 0) toast("Your windows are back where you left them")
        } else if (waitingShell > 0) {
            // They reopen by themselves as soon as Shizuku connects (onShellReady).
            if (restored > 0) toast("Windows restored. $waitingShell more will reopen when Shizuku connects")
            else if (!restoreNag) {
                restoreNag = true
                toast("$waitingShell saved window(s) need Shizuku. They reopen when it connects")
            }
        }
    }

    /** Cinema: the window becomes a giant screen ahead, the surroundings dim, other windows hide. */
    private fun toggleCinema(win: Window3D) {
        if (cinema === win) {
            exitCinema(true)
            buildWindow(win)
            return
        }
        exitCinema(true)
        val p = win.panel
        cinemaBack = floatArrayOf(
            p.targetPos[0], p.targetPos[1], p.targetPos[2], p.targetYaw, p.targetPitch, p.targetScale, win.distance,
            if (win.pinned) 1f else 0f,
        )
        cinema = win
        focused = win
        // Cinema is a floating screen: never snapped to a wall or table.
        place(win, deg(atan2(headNow[8], headNow[10])), 3f, 4.5f, snap = false)
        // Make it span ~70 degrees (relative to the wall distance if snapped).
        p.targetScale = (1.4f * win.distance / win.width).coerceIn(1f, 9f)
        environment.dim = 1f
        buildWindow(win)
        toast("Cinema mode. Press the screen button to exit")
        // Not marked as a layout change: the window is stored at the place it returns to (cinemaBack).
    }

    private fun exitCinema(restore: Boolean) {
        val win = cinema ?: return
        cinema = null
        environment.dim = 0f
        if (!restore || win.closed) return
        val p = win.panel
        val s = cinemaBack
        for (i in 0..2) p.targetPos[i] = s[i]
        p.targetYaw = s[3]
        p.targetPitch = s[4]
        p.targetScale = s[5]
        win.distance = s[6]
        win.pinned = s[7] > 0f
        // Back on its wall or table if it stood on one before cinema mode.
        reanchor(win)
        buildWindow(win)
    }

    /** Lines up all windows on an arc in front of the gaze direction. */
    private fun gather() {
        exitCinema(false)
        if (windows.isEmpty()) return
        val yaw = deg(atan2(headNow[8], headNow[10]))
        placeHomeUi(yaw, !home.visible)
        kb.face(yaw)
        windows.forEach { it.pinned = false }
        arrange()
        markLayout()
        setHome(false)
        toast("Windows gathered in front of you")
    }

    private fun openWrist() {
        // Slightly above the fingertips, in the direction of the hand.
        var x = 0f
        var top = -9f
        for (i in 0 until 10 step 2) { x += tipTarget[i] / 5; top = maxOf(top, tipTarget[i + 1]) }
        val dir = FloatArray(3)
        toWorld(x, top + 0.12f, dir)
        wrist.yaw = deg(atan2(-dir[0], -dir[2])); wrist.targetYaw = wrist.yaw
        wrist.pitch = deg(asin(dir[1].coerceIn(-1f, 1f))).coerceIn(-50f, 50f); wrist.targetPitch = wrist.pitch
        wrist.alpha = 0f
        wrist.visible = true
        wristUntil = SystemClock.uptimeMillis() + 6000
        buildWrist()
    }

    private fun buildWrist(): Unit = wrist.rebuild {
        val items = buildList {
            add(Triple(Glyph.APPS, "Home") { if (windows.isNotEmpty()) setHome(!homeVisible) })
            add(Triple(Glyph.KEYBOARD, if (kb.visible) "Hide keys" else "Keyboard") { toggleKeyboard() })
            add(Triple(Glyph.ARRANGE, "Gather") { gather() })
            add(Triple(Glyph.RECENTER, "Recenter") { host.recenter() })
        }
        val step = 0.2f
        val w = items.size * step + 0.06f
        wrist.add(Element(0f, -0.02f, w, 0.27f, Shaders.GLASS).apply { radius = 0.08f; color = floatArrayOf(0f, 0f, 0f, 0.15f) })
        for ((i, item) in items.withIndex()) {
            val x = (i - (items.size - 1) / 2f) * step
            button(wrist, item.first, x, 0.025f, 0.13f, glass = true) {
                wrist.visible = false
                item.third()
            }
            label(wrist, item.second, x, -0.1f, 0.032f, 600, 6f).z = 0.006f
        }
    }

    private fun push(win: Window3D, factor: Float) {
        val p = win.panel
        win.pinned = true
        if (win.anchor != Window3D.ANCHOR_NONE) {
            // Nearer and farther make a window that stands on a table or against a wall bigger or smaller
            // right there; it never leaves the surface it is fixed to.
            val s = (win.anchorScale * factor).coerceIn(0.45f, 2.6f)
            p.targetScale = s
            if (win.anchor == Window3D.ANCHOR_TOP) {
                // Keep the bottom edge resting on the surface while the window grows or shrinks around it.
                p.targetPos[1] = win.anchorY + win.height * 0.5f * s + SNAP_GAP
            }
            win.distance = hypot(hypot(p.targetPos[0] - eye[0], p.targetPos[1] - eye[1]), p.targetPos[2] - eye[2]).coerceAtLeast(0.5f)
            markLayout()
            showDistance(win)
            return
        }
        val to = FloatArray(3) { p.targetPos[it] - eye[it] }
        val d = hypot(hypot(to[0], to[1]), to[2]).coerceAtLeast(0.1f)
        place(win, p.targetYaw, p.targetPitch, d * factor)
        showDistance(win)
    }

    private fun showDistance(win: Window3D) {
        val text = String.format(Locale.getDefault(), "%.1f m", win.distance)
        if (text != toastText || !toast.visible) toast(text)
        toastUntil = SystemClock.uptimeMillis() + 1200
    }

    // ---------------------------------------------------------------- room scanning

    fun startScan() {
        // A rescan replaces the room frame the old window layout was stored in.
        val rescanning = room.worldLocked
        scanning = true
        locating = false
        locateStopped = false
        room.beginScan()
        if (rescanning) {
            forgetSavedLayout()
            layoutDirtyAt = 0L
            host.saveLayout(null)
        }
        scanKey = ""
        scanConfirm = false
        environment.select(Environment.CAMERA)
        scan.yaw = rayYaw()
        scan.targetYaw = scan.yaw
        scan.targetPitch = (rayPitch() - 5f).coerceIn(-45f, 40f)
    }

    /**
     * Looks for the room saved last time silently, in the background: no panel, no timeout, no gate. The app
     * library stays in front of the user and the status pill shows "Finding room" until it locks. The search
     * keeps going while the user looks around; if the saved room has no wall that could be found again, the room
     * learned here replaces it as soon as it is solid (see [updateLocate]). A fresh install goes to [startScan].
     */
    fun startLocate() {
        if (!room.hasSavedMap) {
            startScan()
            return
        }
        if (scanning || locating) return
        locating = true
        locateStopped = false
        room.beginLocate()
    }

    /** The camera stopped (heat or error): don't get stuck on the scan screen and keep what was learned. */
    fun cancelScan(message: String) {
        when {
            scanning -> finishScan(message)
            locating -> stopLocate(message)
            else -> toast(message)
        }
        // The camera is going away: write the learned room model now while it can still be read here.
        if (room.worldLocked) saveLearnedNow()
    }

    /** Stops the silent search without starting a scan. The saved room is kept as it is. */
    private fun stopLocate(message: String) {
        locating = false
        room.stopLocate()
        // Plane finding follows syncPlaneFinding() in update() from now on.
        toast(message)
    }

    /**
     * The camera came back after a heat pause: if the saved room is still not locked and the user didn't stop the
     * search on purpose, keep looking silently in the background.
     */
    fun resumeFind() {
        if (!room.hasSavedMap || room.worldLocked || scanning || locating || locateStopped) return
        startLocate()
    }

    private fun finishScan(message: String) {
        scanning = false
        locating = false
        // Scan-Once & Save: surfaces, their types and the 3D points found in this scan are kept for next sessions.
        val text = room.saveMap()
        if (text != null) {
            host.saveRoom(text)
            // A new room frame makes the old window layout meaningless; the windows open now are stored again
            // in the new frame as soon as they move or VR is left.
            forgetSavedLayout()
            host.saveLayout(null)
            layoutDirtyAt = SystemClock.uptimeMillis()
        }
        environment.select(prefs.environment)
        recentered()
        toast(message)
    }

    /** One line about what the scan has found so far. */
    private fun scanFound(): String {
        val walls = room.wallAreas
        val parts = ArrayList<String>()
        parts += "$walls " + (if (walls == 1) "wall area" else "wall areas")
        if (room.hasFloor) parts += "floor"
        if (room.hasRaised) parts += "table tops"
        if (room.hasCeiling) parts += "ceiling"
        parts += String.format(Locale.US, "%,d", room.pointCount) + " points"
        return "Found: " + parts.joinToString(" · ")
    }

    /**
     * The scan and locate panels follow the gaze with a slight lag: heading and tilt move only when the head turns
     * well away, so the text holds still while its button is aimed at, and the panel stays in view in a headset.
     */
    private fun followScanGaze() {
        val headYaw = deg(atan2(headNow[8], headNow[10]))
        if (abs(angle(headYaw - scan.targetYaw)) > 22f) scan.targetYaw = headYaw
        val headPitch = deg(asin((-headNow[9]).coerceIn(-1f, 1f)))
        // The panel sits a little below the line of sight.
        val want = (headPitch - 5f).coerceIn(-45f, 40f)
        if (abs(want - scan.targetPitch) > 14f) scan.targetPitch = want
    }

    /**
     * Called every frame while the silent search runs. There is no timer and no panel, nothing to dismiss. Three
     * things can end the search: the saved room locks (windows reopen where they were), the learned room replaces
     * an unusable saved map (no wall to match), or the user stops it (Back, heat pause, or a new scan).
     */
    private fun updateLocate() {
        if (room.adopted) {
            // The saved room had no wall that could ever be found again; the room learned here is solid now, so it
            // becomes the room. It takes this session's frame: windows open right now stay where they are and the
            // old window layout (which belongs to the unusable room) is dropped.
            room.clearAdopted()
            locating = false
            saveLearnedNow()
            forgetSavedLayout()
            layoutDirtyAt = 0L
            host.saveLayout(null)
            recentered()
            toast("Room learned and saved. Look around to make it even better")
        } else if (room.mapLocked) {
            locating = false
            // World-locked windows: reopen what was left open, at the saved place in this room.
            restoreWindows()
            if (windows.isEmpty()) toast("Room found. Grab a window by its bar to push it away")
        }
        // Otherwise the search simply continues quietly in the background; Room logs why it is not locked yet.
    }

    /**
     * Writes the learned room model (surfaces and points grown in this session) to storage when it changed. The
     * text is a few kilobytes and the host writes it on its I/O thread. The map keeps the same room frame, so
     * window placements stored for it stay valid.
     */
    private fun saveLearnedNow() {
        if (!room.worldLocked || !room.learnedDirty) return
        val text = room.learnMapText() ?: return
        learnSavedAt = SystemClock.uptimeMillis()
        host.saveRoom(text)
        room.learnedSaved()
    }

    /**
     * Plane finding is ARCore's most CPU-hungry task, so it runs only when needed: while a scan runs, while the
     * saved room is looked for (or a room is learned for the first time), and once the room is known only while
     * the phone is still cool, so the room map keeps growing quietly. 3D points are collected regardless.
     */
    private fun syncPlaneFinding() {
        val want = scanning || locating || (room.worldLocked && thermal.level == ThermalGuard.Level.COOL)
        if (want != planesWanted) {
            planesWanted = want
            room.findPlanes(want)
        }
    }

    private val scanDoneMessage get() = if (room.walls.isEmpty()) "No surfaces found. You can rescan from Settings" else "Room saved. Grab a window by its bar to push it away"

    private fun updateScan() {
        followScanGaze()
        val value = (room.progress * 100).toInt()
        if (value >= 100) { finishScan(scanDoneMessage); return }
        // The caption is recomputed at most about eight times a second: building it needs several strings, and
        // it does not need to change on every frame.
        val now = SystemClock.uptimeMillis()
        if (now - scanShownAt < 120L) return
        scanShownAt = now
        val hint = room.hint()
        val missing = room.missing()
        val found = scanFound()
        // A thin room (no floor or fewer than two wall areas) cannot be found again reliably, so it may be
        // saved only on purpose: the button turns into "Save anyway" and asks for one more tap.
        val solid = room.scanSolid
        val enough = value >= 70 || (solid && value >= 50)
        val warn = enough && !solid
        val key = "$value|$hint|$missing|$found|$enough|$warn|$scanConfirm"
        if (key != scanKey) {
            scanKey = key
            scan.rebuild {
                scan.add(Element(0f, 0f, 1.26f, 0.62f, Shaders.GLASS).apply { radius = 0.08f; color = floatArrayOf(0f, 0f, 0f, 0.15f) })
                label(scan, if (room.tracked) "Scan your room  ·  $value%" else "Scan your room", 0f, 0.225f, 0.05f, 700).z = 0.005f
                label(scan, hint, 0f, 0.145f, 0.036f, 500, 33f).z = 0.005f
                scan.add(Element(0f, 0.085f, 1.08f, 0.024f, Shaders.SOLID).apply { radius = 0.012f; color = floatArrayOf(1f, 1f, 1f, 0.2f); z = 0.004f })
                val w = 1.08f * (value / 100f).coerceAtLeast(0.03f)
                scan.add(Element(-0.54f + w / 2, 0.085f, w, 0.024f, Shaders.SOLID).apply { radius = 0.012f; z = 0.006f })
                label(scan, found, 0f, 0.03f, 0.026f, 500, 46f, alpha = 0.85f).z = 0.005f
                val note = when {
                    warn && !scanConfirm -> "Still thin: scan the floor and walls so windows stay put"
                    warn -> "Room is still thin. Tap Save anyway again to keep it"
                    missing.isEmpty() -> "All main areas found"
                    else -> "Still missing: $missing"
                }
                label(scan, note, 0f, -0.02f, 0.026f, 500, 46f, alpha = 0.85f).z = 0.005f
                scan.add(Element(0f, -0.14f, 0.42f, 0.10f, Shaders.SOLID).apply {
                    radius = 0.05f
                    color = floatArrayOf(1f, 1f, 1f, if (enough) 0.9f else 0.22f)
                    onClick = {
                        if (warn && !scanConfirm) {
                            scanConfirm = true
                            scanKey = ""
                        } else finishScan(scanDoneMessage)
                    }
                })
                label(scan, if (!enough) "Skip for now" else if (warn) "Save anyway" else "Finish scan", 0f, -0.14f, 0.04f, 600, 22f).z = 0.008f
            }
        }
    }

    private fun resize(win: Window3D, delta: Float) {
        win.size = (win.size + delta).coerceIn(0.5f, 2.5f)
        buildWindow(win)
        markLayout()
    }

    fun close(win: Window3D) {
        if (!windows.remove(win)) return
        if (cinema === win) exitCinema(false)
        if (pressed?.element?.window === win) pressed = null
        hit = null
        win.closed = true
        if (win is AppWindow) host.closeWindow(win)
        // The window texture stays alive for the short zoom-out/fade (see [closing]); [update] releases it when
        // the animation has finished.
        win.panel.visible = false
        closing.add(win)
        if (win is PcWindow) pcWindow = null
        markLayout()
        arrange()
        if (windows.isEmpty()) setHome(true)
        else if (homeVisible && tab == Tab.PC) buildHome()
    }

    fun closeAll() {
        windows.toList().forEach(::close)
    }
    fun openWindows(): List<AppWindow> = windows.filterIsInstance<AppWindow>()

    fun onDisplayRotated(displayId: Int) {
        val win = windows.filterIsInstance<AppWindow>().firstOrNull { it.displayId == displayId } ?: return
        if (win.flip(false)) buildWindow(win)
    }

    private fun back(win: AppWindow) {
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            shell.call { it.key(win.displayId, action, KeyEvent.KEYCODE_BACK, 0) }
    }

    private fun setHome(visible: Boolean) {
        homeVisible = visible || windows.isEmpty()
        if (homeVisible) {
            exitCinema(true)
            // The keyboard types into an app window; it closes together with the home view.
            if (kb.visible) { kb.close(); buildTabs() }
            // Without room tracking the home view follows the head and turns to the gaze when it is opened from
            // the side. With room tracking it floats in the room instead: update() places it when it appears.
            if (!room.active) {
                val yaw = rayYaw()
                if (abs(angle(yaw - home.yaw)) > 25f) {
                    home.yaw = yaw; home.targetYaw = yaw
                    tabs.yaw = yaw + 29f; tabs.targetYaw = tabs.yaw
                    status.yaw = yaw; status.targetYaw = yaw
                }
            }
            if (tab != Tab.APPS) show(Tab.APPS)
        }
    }

    /**
     * Places the app library (home view), the tab bar and the status pill together. With room tracking they are
     * world-floating panels [HOME_DIST] away in the direction [yaw] from the eyes: [snap] puts them there at once
     * (when they open), otherwise they glide to the new place (Recenter, Gather). Without room tracking there is no
     * room position to float in, so they simply turn to face [yaw] and follow the head as before.
     */
    private fun placeHomeUi(yaw: Float, snap: Boolean) {
        home.targetYaw = yaw; home.targetPitch = 0f; home.targetScale = 1f
        tabs.targetYaw = yaw + 29f; tabs.targetPitch = 0f; tabs.targetScale = 1f
        status.targetYaw = yaw; status.targetPitch = STATUS_PITCH; status.targetScale = 1f
        if (room.active) {
            Panel.direction(yaw, 0f, homeDir)
            for (i in 0..2) home.targetPos[i] = eye[i] + homeDir[i] * HOME_DIST
            Panel.direction(yaw + 29f, 0f, homeDir)
            for (i in 0..2) tabs.targetPos[i] = eye[i] + homeDir[i] * HOME_DIST
            Panel.direction(yaw, STATUS_PITCH, homeDir)
            for (i in 0..2) status.targetPos[i] = eye[i] + homeDir[i] * HOME_DIST
            if (snap) for (p in homeUi) p.settle()
        } else {
            home.yaw = yaw; home.targetYaw = yaw
            tabs.yaw = yaw + 29f; tabs.targetYaw = tabs.yaw
            status.yaw = yaw; status.targetYaw = yaw
        }
    }

    /** Physical back key: hides the keyboard first, then back inside an app, exit on the home view. */
    fun onBack() {
        if (scanning) return finishScan("Scan skipped")
        // The keyboard has no close button (like the reference): Back hides it first, before the app sees it.
        if (kb.visible) {
            kb.close()
            buildTabs()
            return
        }
        if (locating) {
            // Stopped on purpose: a later camera resume does not start the silent search again by itself.
            locateStopped = true
            return stopLocate("Room search stopped. Find room in Settings starts it again")
        }
        val win = focused as? AppWindow
        if (!homeVisible && win != null) back(win) else host.exit()
    }

    fun onHome() {
        if (scanning) return
        if (windows.isNotEmpty()) setHome(!homeVisible)
    }

    /** Bluetooth keyboard keys go to the focused app window or interactive PC screen. */
    fun onKey(action: Int, code: Int, meta: Int): Boolean {
        if (homeVisible) return false
        val pc = focused as? PcWindow
        if (pc != null && pc.interactive && !pc.closed) {
            return pc.sendKey(action == KeyEvent.ACTION_DOWN, code, meta)
        }
        val win = focused as? AppWindow ?: return false
        shell.call { it.key(win.displayId, action, code, meta) }
        return true
    }

    /** Sends one key press (down and up) to the focused app window or interactive PC screen. */
    private fun sendKeyToApp(code: Int, meta: Int): Boolean {
        if (homeVisible) return false
        val pc = focused as? PcWindow
        if (pc != null && pc.interactive && !pc.closed) {
            pc.sendKey(true, code, meta)
            return pc.sendKey(false, code, meta)
        }
        val win = focused as? AppWindow ?: return false
        if (win.closed || win.displayId < 0) return false
        return shell.call {
            it.key(win.displayId, KeyEvent.ACTION_DOWN, code, meta)
            it.key(win.displayId, KeyEvent.ACTION_UP, code, meta)
            true
        } == true
    }

    private fun keyClick(kind: Int) {
        if (prefs.keySound) host.keySound(kind)
    }

    fun onScroll(h: Float, v: Float) {
        val target = hit ?: return
        val win = target.element?.window
        if (win != null) win.scroll(target.x / win.width + 0.5f, 0.5f - target.y / win.height, h, v)
        else if (homeVisible && tab == Tab.APPS && v != 0f) goTo(page + if (v < 0) 1 else -1)
    }

    fun recentered() {
        // While the room is tracked the world is fixed; only the UI moves to the gaze direction. The app library
        // floats in the room, so bringing it back means placing it in front of the gaze again: it glides there,
        // or appears there at once when it was hidden.
        val yaw = if (room.active) deg(atan2(headNow[8], headNow[10])) else 0f
        placeHomeUi(yaw, !home.visible)
        kb.face(headYaw())
        // With room tracking the world is fixed: placed windows stay exactly where they are, so nothing here
        // touches them. In single-screen mode there is no world frame, so recentering brings them in front.
        if (!room.active) {
            windows.forEach { it.pinned = false }
            arrange()
        }
    }

    // ---------------------------------------------------------------- pointer

    private fun rayYaw() = deg(atan2(-ray[0], -ray[2]))
    private fun rayPitch() = deg(asin(ray[1].coerceIn(-1f, 1f)))

    /** If [active] is false (single-screen mode, not touching), no highlight is shown. */
    fun setRay(x: Float, y: Float, z: Float, active: Boolean) {
        pointerActive = active
        ray[0] = x; ray[1] = y; ray[2] = z
    }

    fun setHead(position: FloatArray) = position.copyInto(eye)

    /** Every frame after [setRay]: if a hand is visible, moves the pointer between the fingertips. */
    fun pointWithHand(head: FloatArray, dt: Float, stereo: Boolean, touching: Boolean) {
        head.copyInto(headNow)
        if (stereo) {
            headRay[0] = -head[8]; headRay[1] = -head[9]; headRay[2] = -head[10]
        }
        updateGazeTyping(stereo)
        if (!handSeen || touching) return
        pointerActive = true
        if (gazeTyping) {
            // Look-to-type: the pointer is the gaze ray (set from the head), the hand is ignored on the keyboard.
            // Snapping the fingertips to the latest pose keeps the hand pointer ready for when the gaze leaves.
            handFresh = true
            return
        }
        if (handFresh) {
            tipTarget.copyInto(tips)
            handFresh = false
        }
        // With the keyboard shown the pointer follows the index fingertip, so keys can be touched directly;
        // otherwise it sits between the thumb and index fingertips, which is where a pinch happens.
        val finger = kb.wantsTouch && !handPressed && !headGaze && !gazeTyping
        for (i in 0 until 10 step 2) {
            val dx = tipTarget[i] - tips[i]
            val dy = tipTarget[i + 1] - tips[i + 1]
            // Damp jitter when slow, don't lag when fast. Typing gets a quicker follow so keys do not lag behind.
            val k = 1f - exp(-dt * ((if (finger) 16f else 9f) + 130f * hypot(dx, dy)))
            tips[i] += dx * k
            tips[i + 1] += dy * k
        }
        if (finger) {
            handNow[0] = tips[2]
            handNow[1] = tips[3]
        } else {
            handNow[0] = (tips[0] + tips[2]) / 2
            handNow[1] = (tips[1] + tips[3]) / 2
        }
        val now = SystemClock.uptimeMillis()
        if (!handPressed) {
            if (closeness < 0.55f) {
                handNow.copyInto(aimAt)
                aimTime = now
            }
            val fade = exp(-dt * 8f)
            handShift[0] *= fade
            handShift[1] *= fade
        }
        headGaze = stereo && !prefs.handPointer
        aimHand()
    }

    /**
     * Look-to-type, headset mode only: while the gaze ray falls on the floating keyboard (or just around it,
     * once inside), the keyboard is being typed on. The pointer is then the gaze itself and the hand is ignored
     * on the keyboard, so a key is hit exactly where the user looks; clicking stays on the usual select
     * buttons (headset button, volume up, controller, or gaze-to-select when it is turned on). Leaving the
     * keyboard (or closing it) gives the hand pointer back at once.
     */
    private fun updateGazeTyping(stereo: Boolean) {
        val shown = stereo && kb.visible && kb.panel.alpha > 0.4f
        var on = false
        if (shown && kb.panel.intersect(eye, headRay, gazeTmp)) {
            val m = if (gazeTyping) Keyboard.LOOK_OUT else Keyboard.LOOK_IN
            val px = gazeTmp[0]
            val py = gazeTmp[1]
            val extra = if (kb.layoutMode == KeyboardLayoutMode.PRO) Keyboard.PRO_ROW_EXTRA else 0f
            val halfH = Keyboard.H * 0.5f
            // The detached grab handle under the platter counts as part of the keyboard, so it can be reached
            // (and dragged) with the gaze too.
            val onGrab = py < -halfH && py >= Keyboard.GRAB_Y - Keyboard.GRAB_H * 0.5f - Keyboard.GRAB_HIT - m &&
                abs(px - Keyboard.GRAB_X) <= Keyboard.GRAB_W * 0.5f + Keyboard.GRAB_HIT + m
            on = (abs(px) <= Keyboard.W * 0.5f + m && py >= -halfH - m && py <= halfH + extra + m) || onGrab
        }
        if (on != gazeTyping) {
            gazeTyping = on
            if (on) {
                // Hand tracking pauses while typing by gaze: let go of a pinch in progress (like a release at the
                // pointer) and forget the hand, so nothing stays held or lit when the hand pointer comes back.
                if (handPressed) release()
                handPressed = false
                gazeStart = null
                handSeen = false
                closeness = 0f
            }
            Log.i("Loomis", if (on) "keyboard: look-to-type on (pointer follows the gaze, hand ignored)" else "keyboard: look-to-type off (hand pointer back)")
        }
    }

    private fun aimHand() {
        if (gazeTyping) return
        if (headGaze) {
            // Gaze selection: while pressed, the hand's motion moves the pointer, not the head.
            val start = gazeStart ?: return
            val yaw = rad(start[0] - (handNow[0] - handPressAt[0]) * 65f)
            val pitch = rad((start[1] + (handNow[1] - handPressAt[1]) * 65f).coerceIn(-85f, 85f))
            ray[0] = -sin(yaw) * cos(pitch); ray[1] = sin(pitch); ray[2] = -cos(yaw) * cos(pitch)
        } else if (kb.wantsTouch && !handPressed) {
            // Direct touch: the ray goes straight through the index fingertip, with no pinch drift offset.
            toWorld(handNow[0], handNow[1], ray)
        } else toWorld(handNow[0] + handShift[0], handNow[1] + handShift[1], ray)
    }

    /** World direction from view-angle tangents. */
    private fun toWorld(x: Float, y: Float, out: FloatArray) {
        val n = hypot(hypot(x, y), 1f)
        for (i in 0..2) out[i] = (headNow[i] * x + headNow[4 + i] * y - headNow[8 + i]) / n
    }

    fun handAt(points: FloatArray, close: Float, depth: Float, palm: Float = 0f) {
        points.copyInto(tipTarget)
        closeness = close
        // If an open palm faces the user for a moment, the wrist menu opens.
        val now = SystemClock.uptimeMillis()
        if (prefs.wristMenu && !scanning && !isDown && palm > 0.5f && close < 0.35f) {
            if (palmSince == 0L) palmSince = now
            else if (now - palmSince > 450 && !wrist.visible) openWrist()
            if (wrist.visible) wristUntil = maxOf(wristUntil, now + 2500)
        } else palmSince = 0L
        if (!handSeen) {
            handSeen = true
            handFresh = true
            handDepth = depth
            handShift.fill(0f)
        }
        handDepth += (depth - handDepth) * 0.25f
    }

    fun handGone() {
        handSeen = false
        closeness = 0f
        twoHand.reset()
    }

    // Secondary hand callbacks for two-hand pinch resize & rotate.
    fun hand2At(points: FloatArray, close: Float, depth: Float, palm: Float = 0f) {
        points.copyInto(hand2Tips)
        hand2Now[0] = (points[0] + points[2]) * 0.5f
        hand2Now[1] = (points[1] + points[3]) * 0.5f
        hand2Seen = true
    }

    fun hand2Gone() {
        hand2Seen = false
        hand2Pressed = false
        twoHand.reset()
    }

    fun hand2Press() {
        hand2Pressed = true
        val win = focused
        if (gestureParams.twoHandEnabled && handPressed && win != null && !win.closed && !homeVisible) {
            twoHand.start(handNow[0], handNow[1], hand2Now[0], hand2Now[1], win.size, win.panel.targetYaw)
        }
    }

    fun hand2Release() {
        hand2Pressed = false
        if (twoHand.active) {
            twoHand.reset()
            focused?.let { buildWindow(it); markLayout() }
        }
    }

    fun handPress() {
        if (isDown) return
        handPressed = true
        handNow.copyInto(handPressAt)
        gazeStart = floatArrayOf(rayYaw(), rayPitch())
        // The cursor drifts while the fingers close; click where the user aimed just before.
        val sx = aimAt[0] - handNow[0]
        val sy = aimAt[1] - handNow[1]
        if (SystemClock.uptimeMillis() - aimTime < 600 && hypot(sx, sy) < 0.12f) {
            handShift[0] = sx
            handShift[1] = sy
        }
        aimHand()
        depthAtPress = handDepth
        press()
    }

    fun handRelease() {
        if (!handPressed) return
        release()
        handPressed = false
        gazeStart = null
    }

    /** True while look-to-type has the gaze on the floating keyboard (the hand is ignored and its tracking paused). */
    val lookTyping: Boolean get() = gazeTyping

    /** true if the press landed on something. */
    fun press(): Boolean {
        if (isDown) return true
        val h = pick()
        // Keys are typed by touching them with the index fingertip; a pinch that lands on a key right after
        // typing is almost always an accident, so it is ignored. Pills, mic, close and the grab bar still pinch.
        // With look-to-type the click is deliberate (a button press), so nothing is blocked there.
        if (!gazeTyping && h?.panel === kb.panel && kb.isKey(h.element) && kb.blocksPinch(SystemClock.uptimeMillis())) {
            hit = null
            return false
        }
        hit = h
        // The hit buffer is reused every frame, so the press keeps its own copy of where it went down.
        pressed = h?.let { Hit(it.panel, it.element, it.x, it.y, it.t) }
        isDown = true
        downAt = SystemClock.uptimeMillis()
        longFired = false
        swiped = false
        // Pressing outside the wrist menu closes it.
        if (wrist.visible && h?.panel !== wrist) wrist.visible = false
        val e = h?.element
        if (h?.panel === kb.panel) {
            if (e === kb.trackpadElement) kb.trackpadDown(h.x, h.y) else kb.onDown(e)
        }
        if (e?.window != null) {
            inertia.stop()
            val w = e.window!!
            focus(w)
            val u = h.x / e.w + 0.5f
            val v = 0.5f - h.y / e.h
            inertiaWin = w
            inertiaU = u; inertiaV = v
            inertia.begin(u, v)
            dragSampleAt = SystemClock.uptimeMillis()
            w.touchDown(u, v, handPressed)
        }
        if (gestureParams.twoHandEnabled && handPressed && hand2Pressed && focused != null && !homeVisible && !twoHand.active) {
            val win = focused!!
            twoHand.start(handNow[0], handNow[1], hand2Now[0], hand2Now[1], win.size, win.panel.targetYaw)
        }
        pressYaw = rayYaw()
        pressPitch = rayPitch()
        grabYaw = rayYaw()
        grabPitch = rayPitch()
        if (e?.grab == true) {
            windows.firstOrNull { it.panel === h.panel }?.let(::focus)
            // Direction and distance of the window center as seen from the head.
            val to = FloatArray(3) { h.panel.pos[it] - eye[it] }
            grabDistance = hypot(hypot(to[0], to[1]), to[2]).coerceAtLeast(0.3f)
            grabYaw = angle(deg(atan2(-to[0], -to[2])) - grabYaw)
            grabPitch = deg(asin((to[1] / grabDistance).coerceIn(-1f, 1f))) - grabPitch
        }
        return e != null
    }

    private fun focus(win: Window3D) {
        focused = win
    }

    private fun drag() {
        val p = pressed ?: return
        val e = p.element
        val win = e?.window
        if (twoHand.active && gestureParams.twoHandEnabled && handPressed && hand2Pressed) {
            val target = focused
            if (target != null && !target.closed) {
                twoHand.update(handNow[0], handNow[1], hand2Now[0], hand2Now[1])?.let { out ->
                    target.size = twoHand.targetSize(out.scaleFactor)
                    target.panel.targetYaw = twoHand.targetYaw(out.deltaYawDeg)
                    buildWindow(target)
                    markLayout()
                }
                return
            }
        }
        when {
            p.panel === kb.panel -> when {
                e != null && e === kb.trackpadElement -> {
                    if (p.panel.intersect(eye, ray, tmp)) kb.trackpadMove(tmp[0] - e.x, tmp[1] - e.y)
                }
                e?.grab == true -> {
                    val reach = if (handPressed && depthAtPress > 0.05f) handDepth / depthAtPress else 1f
                    val factor = if (abs(reach - 1f) < 0.06f) 1f else (reach - if (reach > 1f) 0.06f else -0.06f).coerceIn(0.4f, 2.5f).pow(3f)
                    val sens = gestureParams.handSensitivity
                    kb.panel.targetYaw = rayYaw() + grabYaw * sens
                    kb.panel.targetPitch = (rayPitch() + grabPitch).coerceIn(-62f, -4f)
                    kb.panel.dist = (grabDistance * factor).coerceIn(0.6f, 1.7f)
                }
            }
            win != null -> if (p.panel.intersectSurface(eye, ray, win.width, win.height, win.curve, tmp)) {
                val u = tmp[0] / e.w + 0.5f
                val v = 0.5f - tmp[1] / e.h
                val now = SystemClock.uptimeMillis()
                val dt = ((now - dragSampleAt).coerceAtLeast(4L)) / 1000f
                dragSampleAt = now
                inertiaU = u; inertiaV = v
                if (gestureParams.inertiaEnabled && win is AppWindow) inertia.sample(u, v, dt)
                win.touchMove(u, v)
            }
            e?.corner == true -> {
                val w = windows.firstOrNull { it.panel === p.panel } ?: return
                if (!p.panel.intersect(eye, ray, tmp)) return
                // Doubled around the center: the window grows equally on both sides and stays in place.
                val nw = w.clampMeters((tmp[0] - 0.026f) * 2)
                val nh = w.clampMeters((-tmp[1] - 0.027f) * 2)
                val old = w.preview
                if (old == null || abs(old[0] - nw) > 0.004f || abs(old[1] - nh) > 0.004f) {
                    w.preview = floatArrayOf(nw, nh)
                    buildWindow(w)
                }
            }
            e?.grab == true -> {
                val w = windows.firstOrNull { it.panel === p.panel } ?: return
                w.pinned = true
                // Reaching forward pushes the window away, pulling back brings it closer (or resizes it while
                // it stays on its table or wall).
                val reach = if (handPressed && depthAtPress > 0.05f) handDepth / depthAtPress else 1f
                val factor = if (abs(reach - 1f) < 0.06f) 1f else (reach - if (reach > 1f) 0.06f else -0.06f).coerceIn(0.4f, 2.5f).pow(3f)
                // A window standing on a table or against a wall slides along that surface; once the pointer
                // leaves the surface it floats freely or snaps to whatever surface it is moved onto.
                if (w.anchor == Window3D.ANCHOR_NONE || !slideAnchored(w, factor)) {
                    place(w, rayYaw() + grabYaw, (rayPitch() + grabPitch).coerceIn(-60f, 60f), grabDistance * factor)
                }
                if (room.active || factor != 1f) showDistance(w)
            }
            p.panel === home && tab == Tab.APPS -> {
                val moved = angle(rayYaw() - grabYaw)
                if (!swiped && !longFired && abs(moved) > if (handPressed) 10f else 6f) {
                    swiped = true
                    goTo(page + if (moved > 0) 1 else -1)
                }
            }
        }
        if (e?.onLong != null && !longFired && !swiped && !handPressed && SystemClock.uptimeMillis() - downAt > 800 && hit?.element === e) {
            longFired = true
            e.onLong?.invoke()
        }
    }

    fun release() {
        if (!isDown) return
        isDown = false
        val p = pressed
        pressed = null
        val e = p?.element ?: return
        if (twoHand.active) {
            twoHand.reset()
            focused?.let { buildWindow(it); markLayout() }
        }
        if (p.panel === kb.panel && e === kb.trackpadElement) kb.trackpadUp()
        else if (e.window != null) {
            e.window!!.touchUp()
            if (gestureParams.inertiaEnabled && e.window is AppWindow) inertia.release() else inertia.stop()
        }
        else if (e.corner) windows.firstOrNull { it.panel === p.panel }?.let { w ->
            w.preview?.let { (pw, ph) -> w.preview = null; w.resizeTo(pw, ph) }
            buildWindow(w)
            markLayout()
        }
        else if (!longFired && !swiped) {
            // Small slips during a hand press must not cancel the click.
            val steady = handPressed && hypot(angle(rayYaw() - pressYaw), rayPitch() - pressPitch) < 6f
            if (steady || hit?.element === e) e.onClick?.invoke()
        }
    }

    private fun panels(): List<Panel> {
        // Refilled in place every call (never kept across calls): no list is allocated per frame.
        val list = panelList
        list.clear()
        if (wrist.alpha > 0.01f) list.add(wrist)
        if (toast.alpha > 0.01f) list.add(toast)
        if (hud.alpha > 0.01f) list.add(hud)
        if (status.alpha > 0.01f) list.add(status)
        if (tabs.alpha > 0.01f) list.add(tabs)
        // The keyboard floats in front of the home view and the windows (drawn on top, picked first).
        if (kb.panel.alpha > 0.01f) list.add(kb.panel)
        if (home.alpha > 0.01f) list.add(home)
        if (scan.alpha > 0.01f) list.add(scan)
        // Nearer windows cover farther ones: insertion sort in place (only a few windows exist), nearest first.
        // Windows still playing their zoom-out (see [closing]) take part in the same depth order; they are not
        // visible to the pointer (pick skips panels that are not visible), so they cannot be clicked.
        val start = list.size
        for (wi in 0 until windows.size) list.add(windows[wi].panel)
        for (ci in 0 until closing.size) list.add(closing[ci].panel)
        for (i in start + 1 until list.size) {
            val panel = list[i]
            val d = windowDepth(panel)
            var j = i
            while (j > start && windowDepth(list[j - 1]) > d) {
                list[j] = list[j - 1]
                j--
            }
            list[j] = panel
        }
        return list
    }

    /** Distance of a window panel from the eyes; the focused window is pulled slightly forward. */
    private fun windowDepth(panel: Panel): Float {
        val p = panel.pos
        return hypot(hypot(p[0] - eye[0], p[1] - eye[1]), p[2] - eye[2]) - if (focused?.panel === panel) 0.3f else 0f
    }

    private fun pick(): Hit? {
        if (!pointerActive) return null
        val order = panels()
        for (pi in 0 until order.size) {
            val panel = order[pi]
            if (!panel.visible || panel.alpha < 0.4f) continue
            val ownerWin = windows.firstOrNull { it.panel === panel }
            val hitOk = if (ownerWin != null && ownerWin.curve > 0.005f)
                panel.intersectSurface(eye, ray, ownerWin.width, ownerWin.height, ownerWin.curve, tmp)
            else panel.intersect(eye, ray, tmp)
            if (!hitOk) continue
            val x = tmp[0]; val y = tmp[1]; val t = tmp[2]
            var blocked = false
            for (i in panel.elements.indices.reversed()) {
                val e = panel.elements[i]
                if (e.alpha * e.appear < 0.4f || !(e.interactive || e.blocks)) continue
                if (abs(x - e.x) <= e.w / 2 + e.hitPad && abs(y - e.y) <= e.h / 2 + e.hitPad) {
                    if (e.interactive) {
                        // Hysteresis: the element that is already highlighted keeps the pointer while the ray stays
                        // on it or just beside it, even when it has crossed into a neighbour by a hair. Without this
                        // the highlight flickered between adjacent icons and tabs whenever the pointing hand or the
                        // head wobbled by a fraction of a degree.
                        val locked = lockElement
                        if (locked != null && lockPanel === panel && locked !== e && holds(panel, locked, x, y)) return fill(panel, locked, x, y, t)
                        return fill(panel, e, x, y, t)
                    }
                    blocked = true
                }
            }
            if (blocked) {
                // Ray on the panel's glass: keep the highlighted element while the ray is still inside its margin.
                val locked = lockElement
                if (locked != null && lockPanel === panel && holds(panel, locked, x, y)) return fill(panel, locked, x, y, t)
                return fill(panel, null, x, y, t)
            }
        }
        // Allow page swipes from empty space too.
        if (homeVisible && !scanning && home.intersect(eye, ray, tmp) && abs(tmp[0]) < 0.95f && abs(tmp[1]) < 0.75f) {
            val locked = lockElement
            if (locked != null && lockPanel === home && holds(home, locked, tmp[0], tmp[1])) return fill(home, locked, tmp[0], tmp[1], tmp[2])
            return fill(home, null, tmp[0], tmp[1], tmp[2])
        }
        lockPanel = null
        lockElement = null
        return null
    }

    /** True if [e] is still part of [panel] (not rebuilt away) and the ray point (x, y) is inside its sticky margin. */
    private fun holds(panel: Panel, e: Element, x: Float, y: Float): Boolean {
        if (!e.interactive || e.alpha * e.appear < 0.4f) return false
        val els = panel.elements
        var present = false
        for (i in 0 until els.size) if (els[i] === e) { present = true; break }
        if (!present) return false
        return abs(x - e.x) <= e.w / 2 + e.hitPad + STICKY && abs(y - e.y) <= e.h / 2 + e.hitPad + STICKY
    }

    /** Fills [hitBuf] with a hit at panel-local (x, y); interactive elements become the sticky one. */
    private fun fill(panel: Panel, e: Element?, x: Float, y: Float, t: Float): Hit {
        if (e != null && e.interactive) {
            lockPanel = panel
            lockElement = e
        } else if (lockPanel === panel) {
            lockPanel = null
            lockElement = null
        }
        val h = hitBuf
        h.panel = panel
        h.element = e
        h.x = if (e != null) x - e.x else x
        h.y = if (e != null) y - e.y else y
        h.t = t
        return h
    }

    private fun updateDwell(dt: Float) {
        val e = hit?.element
        // With look-to-type the hand is ignored, so gaze-to-select dwells on keyboard keys like on any button.
        if (!prefs.dwell || (handSeen && !gazeTyping) || isDown || e == null || e.grab) {
            dwell = 0f
            dwellElement = e
            return
        }
        val still = ray[0] * dwellRay[0] + ray[1] * dwellRay[1] + ray[2] * dwellRay[2] > DWELL_COS
        if (e !== dwellElement || (e.window != null && !still)) {
            dwellElement = e
            ray.copyInto(dwellRay)
            dwell = 0f
            dwellSpent = false
        }
        if (dwellSpent) return
        val baseDur = gestureParams.dwellSeconds.coerceIn(0.5f, 2.5f)
        dwell += dt / if (e.window != null) baseDur * 1.35f else baseDur
        if (dwell >= 1f) {
            dwell = 0f
            dwellSpent = true
            press()
            release()
            // If the button rebuilt the panel, the new element must not count as a "new gaze".
            hit = pick()
            dwellElement = hit?.element
        }
    }

    // ---------------------------------------------------------------- frame

    fun update(dt: Float) {
        val now = SystemClock.uptimeMillis()
        val ease = 1f - exp(-dt * 9f)
        environment.update(dt)
        refreshStatus()
        if (toast.visible && now > toastUntil) toast.visible = false
        // The silent room search runs in the background: it has no panel, so the home view and open windows stay
        // usable and only the status pill mentions it ("Finding room").
        syncPlaneFinding()
        if (room.worldLocked && room.learnedDirty && now - learnSavedAt > LEARN_SAVE_MS) saveLearnedNow()
        if (scanning) updateScan() else if (locating) updateLocate()
        scan.visible = scanning
        val wasHome = home.visible
        home.visible = homeVisible && !scanning
        tabs.visible = home.visible
        status.visible = home.visible
        // Room tracking: the app library (home view, tabs and status pill) floats in the room instead of being
        // tied to the eyes. Every time it opens it is placed in front of the gaze and then stays where it is
        // while looking and walking around, so walking up to it brings it closer (bigger), it does not shrink.
        // Without room tracking there is no room position to float in, so it follows the head as before.
        home.free = room.active
        tabs.free = room.active
        status.free = room.active
        // The library appears in front of the gaze when it opens, and it is placed again when the room
        // becomes ready while it is already showing (otherwise it would fly to an old, stale room position).
        val roomReady = room.active && !roomWasActive
        roomWasActive = room.active
        if (home.visible && room.active && (!wasHome || roomReady)) placeHomeUi(deg(atan2(headNow[8], headNow[10])), true)
        val grabbing = isDown && pressed?.element?.grab == true
        val vizMode = RoomVisualizerMode.fromIndex(prefs.roomVisualizer)
        val targetWallAlpha = when {
            scanning -> 1f
            vizMode == RoomVisualizerMode.OFF -> 0f
            vizMode == RoomVisualizerMode.PLANES -> 0.85f
            vizMode == RoomVisualizerMode.WIREFRAME -> 0.95f
            grabbing -> 0.8f
            else -> 0f
        }
        wallAlpha += (targetWallAlpha - wallAlpha) * ease
        // Optional Perf & Thermal HUD pill pinned near upper-left edge of view.
        hud.visible = prefs.perfHud && !scanning
        if (hud.visible && now >= hudAt) {
            hudAt = now + 500L
            val yaw = headYaw()
            hud.targetYaw = yaw + 22f
            hud.targetPitch = 23f
            if (hud.alpha < 0.05f) hud.settle()
            val pc = pcWindow?.takeIf { !it.closed && it.streaming }
            val pcLine = if (pc != null) "  ·  PC ${pc.statsFps}fps/${pc.statsDecodeMs}ms" else ""
            val roomTag = if (room.worldLocked) "LOCKED" else if (locating) "FIND" else if (room.active) "AR" else "3DOF"
            val hudText = "${host.perfStats()}  ·  ${thermal.batteryTemp.toInt()}°C ${thermal.level.name}  ·  $roomTag$pcLine"
            hud.rebuild {
                val t = text.text(hudText, 600, 44f)
                val h = 0.028f * t.height / TextPainter.PX
                val w = h * t.width / t.height
                hud.add(Element(0f, 0f, w + 0.08f, 0.07f, Shaders.GLASS).apply { radius = 0.035f; color = floatArrayOf(0f, 0f, 0f, 0.35f); blocks = false })
                label(hud, hudText, 0f, 0f, 0.028f, 600, 44f).z = 0.005f
            }
        }
        // Step momentum inertia scrolling after pinch-drag release.
        if (gestureParams.inertiaEnabled && inertia.step(dt, inertiaStep)) {
            val iw = inertiaWin?.takeIf { !it.closed && it is AppWindow }
            if (iw != null) iw.scroll(inertiaU, inertiaV, -inertiaStep[0] * 1.4f, inertiaStep[1] * 1.8f)
            else inertia.stop()
        }
        // Page swipes glide over on a light spring and settle instead of stopping dead.
        pageV += ((page - pageAnim) * PAGE_K - pageV * PAGE_C) * dt
        pageAnim += pageV * dt
        if (abs(page - pageAnim) < 0.0008f && abs(pageV) < 0.004f) { pageAnim = page.toFloat(); pageV = 0f }
        if (wrist.visible) {
            if (hit?.panel === wrist) wristUntil = maxOf(wristUntil, now + 2000)
            if (now > wristUntil || scanning) wrist.visible = false
        }
        for (p in framePanels) p.update(ease, eye)
        val kbGrabbed = isDown && pressed?.panel === kb.panel && pressed?.element?.grab == true
        kb.update(dt, ease, eye, if (isDown) pressed?.element else null, kbGrabbed, headYaw(), thermal.level)
        updateIme(now)
        for (wi in 0 until windows.size) {
            val w = windows[wi]
            w.panel.visible = !homeVisible && !scanning && (cinema == null || cinema === w)
            w.panel.update(if (isDown && pressed?.panel === w.panel) 1f - exp(-dt * 16f) else ease, eye, dt)
            w.updateTexture()
            if (w.consumeResize()) buildWindow(w)
            // Fade the connection title out under the picture: plain index loop, nothing allocated per frame.
            val els = w.panel.elements
            for (k in 0 until els.size) {
                val te = els[k]
                if (te.window != null) {
                    te.alpha += ((if (w.hasFrame && w.hadContent) 1f else 0f) - te.alpha) * ease
                    break
                }
            }
        }
        // Closed windows zoom out and fade (a quarter of a second); then their texture is released.
        for (i in closing.size - 1 downTo 0) {
            val g = closing[i]
            g.panel.visible = false
            g.panel.update(ease, eye, dt)
            if (g.panel.alpha < 0.02f) {
                g.releaseTexture()
                closing.removeAt(i)
            }
        }
        // Decoding costs battery and frame time, so the PC stream runs only while its window is actually shown.
        // A hidden window keeps its connection for a short while, so a quick look at the home screen doesn't reconnect.
        pcWindow?.takeIf { !it.closed }?.let { pc ->
            if (pc.panel.visible) {
                pcHiddenSince = 0L
                pc.setActive(true)
            } else if (pcHiddenSince == 0L) {
                pcHiddenSince = now
            } else if (now - pcHiddenSince > PC_IDLE_PAUSE_MS) {
                pc.setActive(false)
            }
        }
        if (tab == Tab.APPS) layoutPages()
        // Store the window layout a moment after the user stopped moving things (and immediately on leaving VR).
        if (layoutDirtyAt != 0L && !isDown && now - layoutDirtyAt > LAYOUT_SAVE_DELAY_MS) saveLayoutNow()

        hit = pick()
        if (isDown) drag()
        updateDwell(dt)
        val over = hit?.element
        // A quicker ease for the highlight and the press flash, so pointing feels responsive, not floaty.
        val easeFast = 1f - exp(-dt * 16f)
        val order = panels()
        for (pi in 0 until order.size) {
            val p = order[pi]
            // Keycaps, pills and the grab bar of the keyboard ease in Keyboard.updateHover (proximity glow).
            if (p === kb.panel) continue
            val els = p.elements
            for (ei in 0 until els.size) {
                val e = els[ei]
                val target = if (e === over && (e.onClick != null || e.grab)) 1f else 0f
                e.hover += (target - e.hover) * easeFast
                e.press += ((if (isDown && pressed?.element === e) 1f else 0f) - e.press) * easeFast
            }
        }
        // Direct fingertip typing: while the keyboard is shown and a hand is in view (no pinch in progress),
        // the pointer ray already goes through the index fingertip. The fingertip types a key when it comes
        // down to the keyboard plane; the gap is how far the fingertip still is from that plane along the ray.
        val kbShown = kb.visible && kb.panel.alpha > 0.4f
        // Look-to-type (gaze on the keyboard) turns fingertip typing off: the gaze pointer does the typing.
        val fingerMode = kbShown && handSeen && !isDown && !headGaze && pointerActive && !gazeTyping
        val hitKb = kbShown && kb.panel.intersect(eye, ray, kbTmp)
        val gap = if (hitKb) kbTmp[2] - (handDepth - FingerTap.AHEAD) else 10f
        var approach = 1f
        if (fingerMode) {
            val inPanel = hitKb && abs(kbTmp[0]) < Keyboard.W * 0.5f && abs(kbTmp[1]) < Keyboard.H * 0.5f
            val fired = fingerTap.update(dt, inPanel, gap)
            fingerOn = fingerTap.down && inPanel
            if (fired) {
                val key = kb.keyAt(kbTmp[0], kbTmp[1])
                if (key != null) kb.directTap(key)
                kb.touchNow(now)
                if (now - fingerLogAt > 400L) {
                    fingerLogAt = now
                    Log.i("Loomis", String.format(Locale.US, "finger tap: px=%.2f py=%.2f gap=%.3f palm=%.2f", kbTmp[0], kbTmp[1], gap, handDepth))
                }
            } else if (fingerTap.down) {
                kb.touchNow(now)
            }
            approach = ((FingerTap.ARM - gap) / (FingerTap.ARM - FingerTap.FIRE)).coerceIn(0.35f, 1f)
        } else {
            fingerTap.reset()
            fingerOn = false
        }
        val fingerKey = if (fingerMode && fingerOn) over?.takeIf { kb.isKey(it) } else null
        // Proximity hover: the pointer ray near the keyboard (or on its platter) lights up nearby keys. With a
        // fingertip the key under it brightens as the fingertip approaches the glass, like visionOS keycaps.
        val near = hitKb && !fingerMode && (hit?.panel === kb.panel || (hit == null && abs(kbTmp[0]) < 0.50f && abs(kbTmp[1]) < 0.33f))
        // Runs whenever the keyboard is shown, even with the pointer gone (finger lifted, looking away), so
        // highlights always ease back; otherwise the last key stayed lit (over is null then, so targets are 0).
        if (kb.panel.visible) kb.updateHover(dt, near, kbTmp[0], kbTmp[1], over, if (isDown) pressed?.element else null, thermal.level, approach, fingerKey)
    }

    /**
     * Auto-popup for the floating keyboard. When the user taps a text field in the focused app window, the
     * phone's own keyboard would slide up inside the window on the virtual display. The shell service watches
     * for it; as soon as it is really showing, BACK hides it (the field stays focused and the app does not go
     * back) and the floating keyboard opens instead. The watcher runs only while an app window is in front,
     * and the keyboard stays open until it is dismissed (X, wrist menu or the home view).
     */
    private fun updateIme(now: Long) {
        val app = (focused as? AppWindow)?.takeIf {
            !it.closed && !homeVisible && !scanning && it.displayId >= 0
        }
        val want = app != null && shell.service != null
        if (want != imeWatching) {
            imeWatching = want
            shell.call { it.watchIme(want) }
        }
        if (app == null || now < nextImeCheck) return
        nextImeCheck = now + 90L
        // Cached display id of the showing system keyboard (consumed on read); 0 when none is showing.
        val shownOn = shell.call { it.takeImeShownDisplay() } ?: 0
        if (shownOn <= 0 || shownOn != app.displayId) return
        // The watcher can report the same keyboard once more before the system has finished hiding it: never
        // send BACK twice in quick succession, or the second one would leave the app instead of the keyboard.
        if (now - imeBackAt < IME_BACK_GUARD_MS) return
        imeBackAt = now
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            shell.call { it.key(shownOn, action, KeyEvent.KEYCODE_BACK, 0) }
        }
        // kb.open keeps the typed text if the keyboard is already open (e.g. the user tapped another field).
        if (!kb.visible) kb.open(headYaw())
    }

    private fun layoutPages() {
        var index = 0
        // On opening, icons glide in from outside.
        val spread = 1f + (1f - home.alpha) * 0.35f
        var previous: Element? = null
        for (e in home.elements) {
            if (e.page < 0) continue
            val (gx, gy) = slot(index / 2 % PER_PAGE)
            val offset = e.page - pageAnim
            e.x = gx * spread + offset * 1.7f
            e.y = gy * spread + if (index % 2 == 0) 0.03f else -0.115f
            e.alpha = (1f - abs(offset) * 1.4f).coerceIn(0f, 1f)
            if (index % 2 == 1) previous?.let { e.z = it.hover * 0.02f }
            previous = e
            index++
        }
    }

    fun draw(head: FloatArray, viewProj: FloatArray, tan: FloatArray) {
        environment.draw(head, tan, viewProj, eye)
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        // Glass panels (tab dock, status pill, cards, scan panel) show a blurred copy of the room, environment or
        // camera behind them: the backdrop is read from the small mip levels of the environment texture that the
        // sky pass just bound to unit 0, so the glass costs one texture lookup and no extra pass or blur texture.
        // The keyboard platter (KEYGLASS) and its title bar (KEYBAR) use the same blurred backdrop lookup.
        Matrix.transposeM(headInv, 0, head, 0)
        Gl.bind(0, environment.texture)
        for (program in drawPrograms) {
            program.use()
            glUniformMatrix4fv(program["uViewProj"], 1, false, viewProj, 0)
            glUniformMatrix4fv(program["uHeadInv"], 1, false, headInv, 0)
            glUniform3fv(program["uEye"], 1, eye, 0)
            glUniform1i(program["uTex"], 1)
            glUniform1i(program["uEnv"], 0)
            glUniform1i(program["uCamera"], if (environment.isCamera) 1 else 0)
            glUniform2f(program["uCamTan"], Environment.CAM_TAN_X, Environment.CAM_TAN_Y)
            glUniform1f(program["uFade"], environment.fade)
        }
        if (wallAlpha > 0.02f) drawWalls(viewProj)
        curProgram = 0
        curTex1 = -1
        // Farthest panel first, nearest last; index loops so drawing allocates nothing.
        val order = panels()
        for (i in order.size - 1 downTo 0) {
            val panel = order[i]
            val els = panel.elements
            for (k in 0 until els.size) drawElement(panel, els[k])
        }
        drawPointer()
    }

    private fun drawWalls(viewProj: FloatArray) {
        val wire = RoomVisualizerMode.fromIndex(prefs.roomVisualizer) == RoomVisualizerMode.WIREFRAME
        wallProgram.use()
        glUniformMatrix4fv(wallProgram["uViewProj"], 1, false, viewProj, 0)
        glUniform1f(wallProgram["uAlpha"], wallAlpha)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glEnableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
        for (w in room.walls) {
            glUniformMatrix4fv(wallProgram["uModel"], 1, false, w.matrix, 0)
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, w.buffer)
            val (r, g, b) = when (w.kind) {
                RoomPlane.KIND_FLOOR -> Triple(0.30f, 0.88f, 0.58f)
                RoomPlane.KIND_SURFACE -> Triple(1.0f, 0.74f, 0.28f)
                RoomPlane.KIND_CEILING -> Triple(0.72f, 0.56f, 1.0f)
                else -> Triple(0.55f, 0.80f, 1.0f)
            }
            glUniform1i(wallProgram["uWire"], 0)
            glUniform4f(wallProgram["uColor"], r, g, b, if (wire) 0.22f else 0.75f)
            glDrawArrays(GL_TRIANGLE_FAN, 0, w.polygon.size / 2)
            if (wire) {
                glUniform1i(wallProgram["uWire"], 1)
                glUniform4f(wallProgram["uColor"], r, g, b, 0.95f)
                glLineWidth(2.5f)
                glDrawArrays(GL_LINE_LOOP, 0, w.polygon.size / 2)
            }
        }
        if (wire) {
            val prog = pointProgram ?: return
            val cloud = room.pointCloudBuffer() ?: return
            prog.use()
            glUniformMatrix4fv(prog["uViewProj"], 1, false, viewProj, 0)
            glUniform1f(prog["uPointSize"], 5.5f)
            glUniform4f(prog["uColor"], 0.65f, 0.92f, 1.0f, 0.75f)
            glUniform1f(prog["uAlpha"], wallAlpha)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            glEnableVertexAttribArray(0)
            glDisableVertexAttribArray(1)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, cloud.first)
            glDrawArrays(GL_POINTS, 0, cloud.second)
        }
    }

    private fun drawElement(panel: Panel, e: Element) {
        val ownerWin = if (e.window != null) e.window else if (e.mode == Shaders.GLASS || e.mode == Shaders.SHADOW) windows.firstOrNull { it.panel === panel && it.width == e.w && it.height == e.h } else null
        val winOpacity = if (ownerWin != null) ownerWin.opacity else 1f
        val curve = if (ownerWin != null) ownerWin.curve else 0f
        val alpha = e.alpha * e.appear * e.fade * panel.alpha * winOpacity
        if (alpha < 0.01f) return
        val program = if (e.window != null) quadExternal else quad
        if (program.id != curProgram) {
            program.use()
            curProgram = program.id
        }
        val scale = (1f - e.press * 0.05f) * (1f + e.grow * e.hover)
        val y = e.y + e.rise
        // Sliding elements (switch knobs) are drawn at their animated x.
        val x = if (e.xTarget.isNaN()) e.x else e.xNow
        place(panel.matrix, x, y, e.z + e.lift * e.hover * 0.6f, scale)
        glUniformMatrix4fv(program["uModel"], 1, false, model, 0)
        glUniform1i(program["uMode"], e.mode)
        glUniform2f(program["uSize"], e.w, e.h)
        glUniform1f(program["uCurve"], curve)
        glUniform1f(program["uCurveW"], e.w)
        glUniform1f(program["uParam"], if (e.mode == Shaders.KEYCAP) e.press else e.fx)
        glUniform1f(program["uPad"], if (e.mode == Shaders.SHADOW) 0.14f else 0.006f)
        glUniform1f(program["uRadius"], e.radius)
        glUniform1f(program["uAlpha"], alpha)
        glUniform1f(program["uHover"], e.hover)
        glUniform4fv(program["uColor"], 1, e.color, 0)
        val h = hit
        if (h != null && h.element === e) glUniform2f(program["uHit"], h.x, h.y)
        if (e.window != null) {
            glUniformMatrix4fv(program["uTexM"], 1, false, e.window!!.texMatrix, 0)
            if (!curTex1Ext || curTex1 != e.tex) {
                Gl.bind(1, e.tex, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
                curTex1 = e.tex
                curTex1Ext = true
            }
        } else if (e.tex != 0) {
            if (curTex1Ext || curTex1 != e.tex) {
                Gl.bind(1, e.tex)
                curTex1 = e.tex
                curTex1Ext = false
            }
        }
        if (curve > 0.005f) drawCurvedUnit() else drawUnit()
        if (e.front != 0) {
            place(panel.matrix, x, y, e.z + 0.004f + e.lift * e.hover, scale * (1f + 0.05f * e.hover))
            glUniformMatrix4fv(program["uModel"], 1, false, model, 0)
            glUniform1f(program["uHover"], 0f)
            glUniform1f(program["uCurve"], 0f)
            if (curTex1Ext || curTex1 != e.front) {
                Gl.bind(1, e.front)
                curTex1 = e.front
                curTex1Ext = false
            }
            drawUnit()
        }
    }

    private fun drawPointer() {
        if (!pointerActive) return
        val t = (hit?.t ?: 2f) * 0.97f
        billboard(ray, t)
        if (curProgram != quad.id) {
            quad.use()
            curProgram = quad.id
        }
        glUniformMatrix4fv(quad["uModel"], 1, false, model, 0)
        glUniform1f(quad["uPad"], 0.004f)
        glUniform1f(quad["uHover"], 0f)
        glUniform1f(quad["uCurve"], 0f)
        glUniform1f(quad["uCurveW"], 1f)
        glUniform1f(quad["uAlpha"], 1f)
        glUniform4f(quad["uColor"], 1f, 1f, 1f, 0.85f)
        val size = t * if (isDown) 0.009f else 0.013f
        glUniform1i(quad["uMode"], Shaders.SOLID)
        glUniform2f(quad["uSize"], size, size)
        glUniform1f(quad["uRadius"], size / 2)
        drawUnit()
        // While typing by gaze the hand is ignored: no fingertip marks, no pinch ring, only the gaze dot (and the
        // dwell ring when gaze-to-select is on).
        val handRing = handSeen && !gazeTyping
        val ring = if (handRing) closeness.coerceAtLeast(0.01f) else if (dwell > 0.12f) dwell else 0f
        if (ring > 0f) {
            glUniform1i(quad["uMode"], Shaders.RING)
            glUniform2f(quad["uSize"], t * 0.042f, t * 0.042f)
            glUniform1f(quad["uParam"], ring)
            drawUnit()
        }
        if (handRing) drawFingertips(t)
    }

    private fun billboard(dir: FloatArray, t: Float) {
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, eye[0] + dir[0] * t, eye[1] + dir[1] * t, eye[2] + dir[2] * t)
        Matrix.rotateM(model, 0, deg(atan2(-dir[0], -dir[2])), 0f, 1f, 0f)
        Matrix.rotateM(model, 0, deg(asin(dir[1].coerceIn(-1f, 1f))), 1f, 0f, 0f)
    }

    /** A marker on each fingertip; the selecting thumb and index finger stand out. */
    private fun drawFingertips(depth: Float) {
        // The camera image sits at infinity; markers must too, so they line up with the finger in both eyes.
        val t = if (environment.realWorld) 20f else depth
        val dir = tipDir
        for (i in 0 until 10 step 2) {
            val main = i < 4
            toWorld(tips[i], tips[i + 1], dir)
            billboard(dir, t)
            glUniformMatrix4fv(quad["uModel"], 1, false, model, 0)
            for (glow in 0..1) {
                val size = t * (if (main) 0.022f else 0.012f) * if (glow == 0) 1.9f else 1f
                glUniform1i(quad["uMode"], Shaders.SOLID)
                if (main && closeness > 0.97f) glUniform4f(quad["uColor"], 0.35f, 0.9f, 0.5f, if (glow == 0) 0.25f else 0.95f)
                else glUniform4f(quad["uColor"], 0.45f, 0.75f, 1f, (if (glow == 0) 0.22f else 0.95f) * if (main) 1f else 0.6f)
                glUniform2f(quad["uSize"], size, size)
                glUniform1f(quad["uRadius"], size / 2)
                drawUnit()
            }
        }
    }

    private fun place(panel: FloatArray, x: Float, y: Float, z: Float, scale: Float) {
        Matrix.translateM(model, 0, panel, 0, x, y, z)
        if (scale != 1f) Matrix.scaleM(model, 0, scale, scale, 1f)
    }

    private fun drawUnit() {
        glBindBuffer(GL_ARRAY_BUFFER, unit)
        glEnableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawCurvedUnit() {
        glBindBuffer(GL_ARRAY_BUFFER, curvedQuad)
        glEnableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0)
        glDrawArrays(GL_TRIANGLES, 0, CURVE_COLS * 6)
    }

    companion object {
        const val CURVE_COLS = 16
        const val PER_PAGE = 13
        const val MAX_WINDOWS = 3
        /** A hidden PC window stops receiving after this long (ms). */
        const val PC_IDLE_PAUSE_MS = 10_000L
        /** Window moves are stored this long (ms) after the last change; leaving VR stores them at once. */
        const val LAYOUT_SAVE_DELAY_MS = 1200L
        /** While the room map grows silently, it is written back this often (ms) when new surfaces or points came in. */
        const val LEARN_SAVE_MS = 20_000L
        /** Extra reach (m, panel units) around a highlighted element that keeps it highlighted against pointer wobble. */
        const val STICKY = 0.010f
        /** Gap between the back of a window and a scanned wall it stands against (m). */
        const val WALL_GAP = 0.04f
        /** Gap between the bottom edge of a standing window and the floor, table or desk top it rests on (m). */
        const val SNAP_GAP = 0.014f
        /** A surface is used for snapping when the requested place is at most this far (m) in front of it. */
        const val SNAP_REACH = 0.5f
        /** After hiding the system keyboard with BACK, wait this long (ms) before ever sending another BACK. */
        const val IME_BACK_GUARD_MS = 650L
        /** Height of the status pill: above the tallest app-library panel (Settings), so the two never overlap. */
        private const val STATUS_PITCH = 24f
        /** Page-swipe spring: stiffness and damping (lightly under-damped, so a page glides in and settles). */
        private const val PAGE_K = 260f
        private const val PAGE_C = 26f
        private val DWELL_COS = cos(rad(1.3f))

        /** 4-5-4 honeycomb layout. */
        fun slot(i: Int): Pair<Float, Float> = when {
            i < 4 -> (i - 1.5f) * 0.32f to 0.345f
            i < 9 -> (i - 6f) * 0.32f to 0f
            else -> (i - 10.5f) * 0.32f to -0.345f
        }

        private fun deg(r: Float) = (r * 180.0 / PI).toFloat()
        private fun rad(d: Float) = (d * PI / 180.0).toFloat()
        private fun angle(d: Float) = ((d + 540f) % 360f + 360f) % 360f - 180f
    }
}
