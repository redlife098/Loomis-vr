package com.loomis.stream

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import rikka.shizuku.Shizuku

/** Regular app screen: setup status, selection method and entry into VR. */
class StartActivity : ComponentActivity() {
    private lateinit var prefs: Prefs
    private lateinit var list: LinearLayout
    /** Stores the PC address field when leaving the start screen (the field may still have focus). */
    private var savePc: (() -> Unit)? = null

    private var pendingStereo = true
    private val roomPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            prefs.room = false
            Toast.makeText(this, "The room can't be scanned without camera permission", Toast.LENGTH_SHORT).show()
        }
        launch(pendingStereo)
    }

    private val binderReady = Shizuku.OnBinderReceivedListener { runOnUiThread(::render) }
    private val binderDead = Shizuku.OnBinderDeadListener { runOnUiThread(::render) }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> runOnUiThread(::render) }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        prefs.hands = granted
        if (!granted) Toast.makeText(this, "Hand tracking doesn't work without camera permission", Toast.LENGTH_SHORT).show()
        render()
    }
    /** Result line under the backup buttons on the start screen. */
    private var statusMessage: String? = null
    /** Custom 360° photo/video picker via Android's document picker (no storage permission needed). */
    private val pickCustomEnv = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val mime = contentResolver.getType(uri).orEmpty()
            val isVideo = mime.startsWith("video/")
            val name = runCatching {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.substringBeforeLast('.')?.take(24) ?: if (isVideo) "Custom 360° video" else "Custom 360° photo"
            prefs.customEnvUri = uri.toString()
            prefs.customEnvName = name
            prefs.customEnvIsVideo = isVideo
            prefs.environment = if (isVideo) Environment.CUSTOM_VIDEO else Environment.CUSTOM_PHOTO
            Toast.makeText(this, "Selected $name", Toast.LENGTH_SHORT).show()
            render()
        }
    }
    /** Backup: the user picks where the one backup file is written (no storage permission needed). */
    private val exportRoom = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            val text = SpatialStore.backupText(this)
            val ok = text != null && runCatching {
                contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } ?: error("no stream")
            }.isSuccess
            statusMessage = if (ok) "Backup saved. Keep the file somewhere safe." else "Couldn't write the backup file"
            Toast.makeText(this, statusMessage, Toast.LENGTH_SHORT).show()
            render()
        }
    }
    /** Restore: the user picks a backup file; room and windows are checked first and only then replaced. */
    private val importRoom = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val message = runCatching {
                val text = contentResolver.openInputStream(uri)?.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > 64 * 1024 * 1024) throw IllegalArgumentException("That file is too big to be a Loomis backup")
                        buf.write(chunk, 0, n)
                    }
                    buf.toString("UTF-8")
                } ?: throw IllegalArgumentException("Couldn't read that file")
                SpatialStore.restoreBackup(this, text)
            }.getOrElse { it.message ?: "Couldn't restore that file" }
            statusMessage = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        prefs = Prefs(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(list, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                list.setPadding(dp(20), bars.top + dp(22), dp(20), bars.bottom + dp(24))
                insets
            }
        })
        Shizuku.addBinderReceivedListenerSticky(binderReady)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permission)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        super.onPause()
        // Keep a typed PC address even if the screen is left without the field losing focus first.
        savePc?.invoke()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReady)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permission)
        super.onDestroy()
    }

    private fun render() {
        list.removeAllViews()
        list.addView(label("Loomis", 34f, 700, TEXT).apply { letterSpacing = -0.01f })
        list.addView(label("Put your phone in a headset and your apps open all around you.", 15f, 400, TEXT_2).apply { setPadding(0, dp(6), 0, dp(22)) })

        card {
            addView(label("App windows", 17f, 700, TEXT))
            val state = ShellClient.state(this@StartActivity)
            val (message, action) = when (state) {
                ShellClient.State.NOT_INSTALLED -> "Opening apps inside VR requires the free Shizuku app. No root needed." to "Install Shizuku"
                ShellClient.State.NOT_RUNNING -> "Shizuku is installed but not running. Open it and complete “Start via Wireless debugging”. You need to repeat this after every reboot." to "Open Shizuku"
                ShellClient.State.NO_PERMISSION -> "Shizuku is running. Last step: grant this app permission." to "Grant permission"
                ShellClient.State.READY -> "Ready. Your apps will open as windows inside VR." to null
            }
            addView(body(message, bottom = if (action != null) 14 else 0))
            if (action != null) addView(pill(action, Pill.Tinted) { resolve(state) })
        }

        card {
            addView(label("How do you want to select?", 17f, 700, TEXT))
            addView(body("The volume-up key, a Bluetooth controller, a mouse and the headset button always work."))
            addView(divider())
            addView(toggleRow("Gaze to select", prefs.dwell) { prefs.dwell = it })
            addView(divider())
            addView(toggleRow("Hand tracking (keep the rear camera uncovered)", prefs.hands) { checked ->
                if (checked && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    cameraPermission.launch(Manifest.permission.CAMERA)
                else prefs.hands = checked
            })
            addView(divider())
            addView(toggleRow("Keyboard click sounds", prefs.keySound) { prefs.keySound = it })
            addView(divider())
            addView(toggleRow("Inertia scrolling", prefs.inertiaScroll) { prefs.inertiaScroll = it })
            addView(divider())
            addView(toggleRow("Two-hand resize & rotate", prefs.twoHandResize) { prefs.twoHandResize = it })
        }

        card {
            addView(label("Headset optics & custom 360° media", 17f, 700, TEXT))
            addView(body("Dial your cardboard viewer optics live or pick a local equirectangular 360° photo or video (read-only, no storage permission)."))
            addView(sliderRow("Eye distance (IPD)", prefs.ipdMm, 50, 78, { "$it mm" }) { prefs.ipdMm = it })
            addView(sliderRow("Lens distance (FOV)", prefs.lensMm, 30, 65, { "${100 * 42 / it}%" }) { prefs.lensMm = it })
            addView(sliderRow("Distortion correction", prefs.distortion, 0, 180, { "$it%" }) { prefs.distortion = it })
            addView(sliderRow("Render quality", prefs.renderScale, 80, 160, { "$it%" }) { prefs.renderScale = it })
            addView(sliderRow("Chromatic fix", prefs.chroma + 20, 0, 40, { "${it - 20}" }) { prefs.chroma = it - 20 })
            addView(divider())
            addView(toggleRow("Show Perf & Thermal HUD in VR", prefs.perfHud) { prefs.perfHud = it })
            addView(divider())
            val envActions = LinearLayout(this@StartActivity).apply { orientation = LinearLayout.HORIZONTAL }
            envActions.addView(pill("Pick 360° photo/video…", Pill.Tinted) {
                pickCustomEnv.launch(arrayOf("image/*", "video/*"))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            if (prefs.customEnvUri.isNotEmpty()) {
                envActions.addView(pill("Clear", Pill.Tinted) {
                    prefs.customEnvUri = ""
                    prefs.customEnvName = "Custom 360°"
                    prefs.customEnvIsVideo = false
                    if (prefs.environment == Environment.CUSTOM_PHOTO || prefs.environment == Environment.CUSTOM_VIDEO) {
                        prefs.environment = Environment.PHOTO_BASE
                    }
                    render()
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { minimumWidth = dp(86) })
            }
            addView(envActions, params(top = 8))
            if (prefs.customEnvUri.isNotEmpty()) {
                addView(label("Custom: ${prefs.customEnvName} (${if (prefs.customEnvIsVideo) "video" else "photo"})", 13f, 500, TEXT_2).apply {
                    setPadding(dp(2), dp(8), 0, 0)
                })
            }
        }

        card {
            addView(label("Floating keyboard & workspace", 17f, 700, TEXT))
            addView(body("Customize keyboard theme, layout, quick snippets, and default window curvature/opacity/DPI."))
            addView(sliderRow("Default window curve", prefs.defaultCurvePct, 0, 100, { "$it%" }) { prefs.defaultCurvePct = it })
            addView(sliderRow("Default window opacity", prefs.defaultOpacityPct, 35, 100, { "$it%" }) { prefs.defaultOpacityPct = it })
            addView(sliderRow("Default app DPI", prefs.defaultDpi, AppWindowProfile.MIN_DPI, AppWindowProfile.MAX_DPI, { "$it dpi" }) { prefs.defaultDpi = it })
            addView(sliderRow("Keyboard scale", prefs.kbScalePct, 70, 125, { "$it%" }) { prefs.kbScalePct = it })
            addView(divider())
            val kbRow = LinearLayout(this@StartActivity).apply { orientation = LinearLayout.HORIZONTAL }
            val themes = KeyboardTheme.entries
            kbRow.addView(pill("Theme: ${themes[prefs.kbTheme.coerceIn(0, themes.lastIndex)].label}", Pill.Tinted) {
                prefs.kbTheme = (prefs.kbTheme + 1) % themes.size
                render()
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            val layouts = KeyboardLayoutMode.entries
            kbRow.addView(pill("Layout: ${layouts[prefs.kbLayout.coerceIn(0, layouts.lastIndex)].label}", Pill.Tinted) {
                prefs.kbLayout = (prefs.kbLayout + 1) % layouts.size
                render()
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(kbRow, params(top = 6))
            addView(label("Quick snippets (one per line)", 13f, 500, TEXT_3).apply { setPadding(0, dp(12), 0, dp(6)) })
            val snipInput = EditText(this@StartActivity).apply {
                setText(KeyboardSnippets.format(KeyboardSnippets.parse(prefs.kbSnippetsRaw)))
                setTextColor(TEXT)
                textSize = 14f
                typeface = resources.getFont(R.font.inter)
                minLines = 3
                maxLines = 6
                gravity = Gravity.TOP or Gravity.START
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(FIELD) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            addView(snipInput, MATCH_PARENT, WRAP_CONTENT)
            addView(pill("Save snippets", Pill.Tinted) {
                prefs.kbSnippetsRaw = KeyboardSnippets.format(snipInput.text.toString().lines())
                Toast.makeText(this@StartActivity, "Snippets saved", Toast.LENGTH_SHORT).show()
            }, params(top = 8))
        }

        card {
            addView(label("Room", 17f, 700, TEXT))
            addView(body(
                "The first time you enter VR, Loomis guides you through a scan of your room: walls, floor, ceiling and furniture " +
                    "tops are saved as surfaces, together with a 3D point cloud of everything the camera saw. On later visits it finds " +
                    "the room again and puts your windows back where you left them. Everything stays on this phone: camera images are " +
                    "never sent anywhere.",
            ))
            addView(label(SpatialStore.summary(this@StartActivity), 14f, 500, TEXT_3).apply { setPadding(0, dp(2), 0, dp(10)) })
            addView(divider())
            addView(toggleRow("Scan the room on entry", prefs.room) { prefs.room = it })
            addView(divider())
            val cat = SpatialStore.loadCatalog(this@StartActivity)
            val vizModes = RoomVisualizerMode.entries
            addView(pill("Visualizer: ${vizModes[prefs.roomVisualizer.coerceIn(0, vizModes.lastIndex)].label}", Pill.Tinted) {
                prefs.roomVisualizer = (prefs.roomVisualizer + 1) % vizModes.size
                render()
            }, params(top = 6, bottom = 6))
            if (cat.rooms.isNotEmpty()) {
                addView(label("Saved rooms (${cat.rooms.size})", 13f, 500, TEXT_3).apply { setPadding(0, dp(6), 0, dp(4)) })
                for (rp in cat.rooms) {
                    val active = rp.id == cat.activeId
                    val row = LinearLayout(this@StartActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, dp(4))
                    }
                    row.addView(pill("${if (active) "● " else ""}${rp.name} (${rp.wallCount}p)", if (active) Pill.Primary else Pill.Tinted) {
                        SpatialStore.switchRoom(this@StartActivity, rp.id)
                        Toast.makeText(this@StartActivity, "Active room: ${rp.name}", Toast.LENGTH_SHORT).show()
                        render()
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
                    row.addView(pill("Del", Pill.Tinted) {
                        SpatialStore.deleteRoom(this@StartActivity, rp.id)
                        render()
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { minimumWidth = dp(58) })
                    addView(row)
                }
            }
            val newRoomRow = LinearLayout(this@StartActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val newRoomName = EditText(this@StartActivity).apply {
                hint = "New room name (e.g. Desk)"
                setHintTextColor(TEXT_3)
                setTextColor(TEXT)
                textSize = 14f
                isSingleLine = true
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(FIELD) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            newRoomRow.addView(newRoomName, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            newRoomRow.addView(pill("+ Add", Pill.Tinted) {
                val nm = newRoomName.text.toString().trim().ifEmpty { "Room ${cat.rooms.size + 1}" }
                SpatialStore.createRoom(this@StartActivity, nm)
                Toast.makeText(this@StartActivity, "Created $nm — start VR to scan", Toast.LENGTH_SHORT).show()
                render()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { minimumWidth = dp(76) })
            addView(newRoomRow, params(top = 8, bottom = 6))
            addView(divider())
            val actions = LinearLayout(this@StartActivity).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(pill("Back up room…", Pill.Tinted) {
                if (SpatialStore.backupText(this@StartActivity) == null) {
                    Toast.makeText(this@StartActivity, "No room saved yet", Toast.LENGTH_SHORT).show()
                } else exportRoom.launch(SpatialStore.backupName())
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            actions.addView(pill("Restore backup…", Pill.Tinted) {
                importRoom.launch(arrayOf("text/plain", "application/octet-stream", "*/*"))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(actions, params(top = 4))
            statusMessage?.let { addView(label(it, 14f, 500, TEXT_2).apply { setPadding(0, dp(10), 0, 0) }) }
            if (SpatialStore.hasPrevious(this@StartActivity)) {
                addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
                addView(label("The room from before the last rescan is kept as a backup.", 14f, 400, TEXT_3).apply { setPadding(0, dp(10), 0, dp(8)) })
                addView(pill("Bring back previous room", Pill.Tinted) {
                    val ok = SpatialStore.restorePrevious(this@StartActivity)
                    statusMessage = if (ok) "Previous room restored. Start VR to use it" else "Couldn't restore the previous room"
                    Toast.makeText(this@StartActivity, statusMessage, Toast.LENGTH_SHORT).show()
                    render()
                })
            }
        }

        card {
            addView(label("PC screen (Wi-Fi or USB cable)", 17f, 700, TEXT))
            addView(body(
                "Type the address shown in the Loomis Stream window on your PC. For a USB cable, type usb instead. Leave it empty to turn this off.",
            ))
            val input = EditText(this@StartActivity).apply {
                hint = "192.168.1.20  or  usb"
                setHintTextColor(TEXT_3)
                setTextColor(TEXT)
                textSize = 17f
                typeface = resources.getFont(R.font.inter)
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE
                setText(prefs.pcAddress)
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(FIELD)
                }
                setPadding(dp(16), dp(13), dp(16), dp(13))
            }
            addView(input, MATCH_PARENT, WRAP_CONTENT)
            val status = label("", 13f, 500, TEXT_2).apply {
                setPadding(dp(2), dp(8), 0, 0)
                visibility = View.GONE
            }
            fun showStatus(text: String) {
                status.text = text
                status.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }
            fun save() {
                val raw = input.text.toString().trim()
                val usb = raw.equals(PcStreamProtocol.USB_ALIAS, ignoreCase = true)
                val parsed = PcStreamProtocol.parseAddress(raw)
                when {
                    raw.isEmpty() -> {
                        prefs.pcAddress = ""
                        showStatus("Off: no PC screen")
                    }
                    parsed == null -> showStatus("Use an address like 192.168.1.20, or usb for a USB cable")
                    usb -> {
                        prefs.pcAddress = PcStreamProtocol.USB_ALIAS
                        if (input.text.toString() != PcStreamProtocol.USB_ALIAS) {
                            input.setText(PcStreamProtocol.USB_ALIAS)
                            input.setSelection(PcStreamProtocol.USB_ALIAS.length)
                        }
                        showStatus("Saved: USB cable. Run start-pc-stream-usb.bat on the PC")
                    }
                    else -> {
                        val value = "${parsed.first}:${parsed.second}"
                        prefs.pcAddress = value
                        if (input.text.toString() != value) {
                            input.setText(value)
                            input.setSelection(value.length)
                        }
                        showStatus("Saved. The PC stream window should show $value")
                    }
                }
            }
            savePc = { save() }
            input.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) save() }
            input.setOnEditorActionListener { _, _, _ -> save(); input.clearFocus(); true }
            if (prefs.pcAddress.isNotEmpty()) {
                showStatus(
                    if (prefs.pcAddress == PcStreamProtocol.USB_ALIAS) "Saved: USB cable (usb). Run start-pc-stream-usb.bat on the PC"
                    else "Saved: ${prefs.pcAddress}",
                )
            }
            addView(status)
            addView(divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12) })
            addView(toggleRow("Control PC from VR (mouse & keys)", prefs.pcInteractive) { prefs.pcInteractive = it })
            addView(divider())
            addView(toggleRow("Open PC screen when VR starts", prefs.pcAuto) { prefs.pcAuto = it })
        }

        card {
            addView(label("Demo video", 17f, 700, TEXT))
            addView(body(
                "When on, the headset view is recorded as a flat, sharp 1080p video for the whole VR session (no audio). " +
                    "It is saved to Movies/Loomis in your gallery when you leave VR. The phone runs a little warmer while recording.",
            ))
            addView(divider())
            addView(toggleRow("Record demo video", prefs.demo) { prefs.demo = it })
        }

        list.addView(pill("Start VR", Pill.Primary) { enter(true) }, params(top = 8))
        list.addView(pill("Try without a headset", Pill.Secondary) { enter(false) }, params(top = 12))
        list.addView(label("To exit, select the exit icon on the left or use the back gesture on the home view.", 13f, 400, TEXT_3).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
            setPadding(dp(8), dp(16), dp(8), 0)
        })
    }

    private fun enter(stereo: Boolean) {
        savePc?.invoke()
        if (prefs.room && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingStereo = stereo
            roomPermission.launch(Manifest.permission.CAMERA)
        } else launch(stereo)
    }

    private fun launch(stereo: Boolean) {
        prefs.stereo = stereo
        startActivity(Intent(this, VrActivity::class.java))
    }

    private fun resolve(state: ShellClient.State) {
        val opened = runCatching {
            when (state) {
                ShellClient.State.NOT_INSTALLED ->
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${ShellClient.SHIZUKU}")))
                ShellClient.State.NOT_RUNNING ->
                    startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                ShellClient.State.NO_PERMISSION ->
                    if (Shizuku.shouldShowRequestPermissionRationale()) startActivity(packageManager.getLaunchIntentForPackage(ShellClient.SHIZUKU)!!)
                    else Shizuku.requestPermission(1)
                ShellClient.State.READY -> Unit
            }
        }
        if (opened.isFailure) Toast.makeText(this, "Couldn't open Shizuku", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- look: iOS-style dark grouped layout

    private enum class Pill { Primary, Secondary, Tinted }

    private fun card(build: LinearLayout.() -> Unit) {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(CARD)
            }
            build()
        }
        list.addView(view, params(bottom = 14))
    }

    /** Gray description text under a card title; the bottom padding leaves room before a divider or field. */
    private fun body(value: String, bottom: Int = 12) = label(value, 15f, 400, TEXT_2).apply {
        setPadding(0, dp(4), 0, dp(bottom))
        setLineSpacing(0f, 1.14f)
    }

    /** Hairline rule that runs across the card content, like the separators between grouped rows. */
    private fun divider() = View(this).apply {
        setBackgroundColor(SEPARATOR)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, maxOf(1, (resources.displayMetrics.density * 0.6f).toInt()))
    }

    /** One slider row: title + live formatted value above a crisp seek bar. */
    private fun sliderRow(
        title: String,
        value: Int,
        min: Int,
        max: Int,
        fmt: (Int) -> String,
        onChange: (Int) -> Unit,
    ): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val valueLabel = label(fmt(value), 14f, 600, TEXT_2)
        top.addView(label(title, 15f, 500, TEXT), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(valueLabel)
        val bar = SeekBar(this).apply {
            this.max = (max - min).coerceAtLeast(1)
            progress = (value - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = min + p
                    valueLabel.text = fmt(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        wrap.addView(top)
        wrap.addView(bar, params(top = 4))
        return wrap
    }

    /** One settings row: white title on the left, switch on the right. */
    private fun toggleRow(title: String, value: Boolean, change: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(11), 0, dp(11))
        }
        row.addView(
            label(title, 16f, 400, TEXT).apply { setLineSpacing(0f, 1.12f) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        row.addView(
            IosSwitch(this).apply {
                contentDescription = title
                setChecked(value)
                onCheckedChange = change
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        return row
    }

    private fun pill(value: String, style: Pill, action: () -> Unit): View {
        val height = if (style == Pill.Tinted) 44 else 52
        return label(value, if (style == Pill.Tinted) 15f else 17f, 600, if (style == Pill.Primary) Color.BLACK else TEXT).apply {
            gravity = Gravity.CENTER
            minHeight = dp(height)
            val shape = GradientDrawable().apply {
                cornerRadius = dp(height / 2).toFloat()
                setColor(
                    when (style) {
                        Pill.Primary -> Color.WHITE
                        Pill.Secondary -> CARD
                        Pill.Tinted -> FIELD
                    },
                )
            }
            val ripple = if (style == Pill.Primary) 0x29000000 else 0x24FFFFFF
            background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
    }

    private fun label(value: String, size: Float, weight: Int, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        typeface = resources.getFont(R.font.inter)
        fontVariationSettings = "'wght' $weight"
        setTextColor(color)
        setLineSpacing(0f, 1.12f)
    }

    private fun params(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, dp(top), 0, dp(bottom)) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        // Colors of the design: pure black background, grouped cards, gray text, iOS green switches.
        val TEXT = 0xFFFFFFFF.toInt()
        val TEXT_2 = 0xFF98989F.toInt() // secondary text
        val TEXT_3 = 0xFF8E8E93.toInt() // placeholder and footnote text
        val CARD = 0xFF1C1C1E.toInt()
        val FIELD = 0xFF2C2C2E.toInt()
        val SEPARATOR = 0xFF38383A.toInt()
    }
}
