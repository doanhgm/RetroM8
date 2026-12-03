package com.retrom8.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.Variable
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class PlayActivity : AppCompatActivity() {

    private lateinit var rootView: FrameLayout
    private lateinit var retroView: GLRetroView
    private lateinit var gameContainer: FrameLayout
    private lateinit var leftPanel: LinearLayout
    private lateinit var rightPanel: LinearLayout
    private lateinit var dpadView: DPadView
    private lateinit var actionPadView: ActionPadView
    private lateinit var btnSizeChip: TextView
    private lateinit var btnPauseChip: TextView
    private lateinit var btnCoopChip: TextView
    private lateinit var btnQualityChip: TextView
    private lateinit var centerBottomBar: LinearLayout
    private lateinit var pauseOverlay: FrameLayout
    private lateinit var coopOverlay: FrameLayout
    private lateinit var coopUrlText: TextView
    private lateinit var coopStatusText: TextView
    private lateinit var coopQualityBtn: TextView

    private val shoulderRows = mutableListOf<LinearLayout>()
    private val metaRows = mutableListOf<LinearLayout>()
    private val bottomChipRows = mutableListOf<LinearLayout>()
    private val shoulderButtons = mutableListOf<TextView>()
    private val metaButtons = mutableListOf<TextView>()
    private val bottomChips = mutableListOf<TextView>()

    private val prefs by lazy { getSharedPreferences("retrom8_prefs", MODE_PRIVATE) }

    private var system = "NES"
    private var gameName = "game"
    private var accentColor = Color.parseColor("#FFE53935")
    private var accentHex = "#E53935"

    private var padSizeIndex = 0
    private var zoomMode = 0
    // 0 = Mượt (480p JPEG), 1 = Nét (720p JPEG), 2 = Max màu (PNG RGB)
    @Volatile
    private var streamQualityMode = 1
    private var isFastForward = false
    private var isPaused = false
    private var savePrefix = "NES_game"

    private var insetLeft = 0
    private var insetRight = 0
    private var insetTop = 0
    private var insetBottom = 0

    private val rootDir by lazy { File(Environment.getExternalStorageDirectory(), "RetroM8") }
    private val savesDir by lazy { File(rootDir, "Saves").apply { mkdirs() } }
    private val biosDir by lazy { File(rootDir, "BIOS").apply { mkdirs() } }

    // Chơi 2 người qua Web Realtime
    private var coopServer: CoopWebServer? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var captureBitmap: Bitmap? = null
    private val captureBusy = AtomicBoolean(false)
    private val frameStream = ByteArrayOutputStream(131_072)

    private val captureRunnable = object : Runnable {
        override fun run() {
            val srv = coopServer ?: return
            if (!srv.isRunning()) return
            if (!isPaused && srv.hasStreamWatchers() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                captureFrameOnce(srv)
            }
            val delayMs = when (streamQualityMode) {
                0 -> 42L
                1 -> 55L
                else -> 75L
            }
            captureHandler?.postDelayed(this, delayMs)
        }
    }

    private val turboHandler = Handler(Looper.getMainLooper())
    private var turboAActive = false
    private var turboBActive = false
    private var turboPhase = false

    private val turboRunnable = object : Runnable {
        override fun run() {
            if (isPaused || (!turboAActive && !turboBActive)) return
            turboPhase = !turboPhase
            val action = if (turboPhase) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
            if (turboAActive) retroView.sendKeyEvent(action, KeyEvent.KEYCODE_BUTTON_A, 0)
            if (turboBActive) retroView.sendKeyEvent(action, KeyEvent.KEYCODE_BUTTON_B, 0)
            turboHandler.postDelayed(this, 55)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemUI()

        padSizeIndex = prefs.getInt("pref_pad_size", 0).coerceIn(0, 2)
        zoomMode = prefs.getInt("pref_zoom_mode_v2", 0).coerceIn(0, 2)
        streamQualityMode = prefs.getInt("pref_coop_quality", 1).coerceIn(0, 2)

        system = intent.getStringExtra("SYSTEM") ?: "NES"
        val romPath = intent.getStringExtra("ROM_PATH") ?: return finish()
        gameName = intent.getStringExtra("GAME_NAME") ?: "game"
        savePrefix = "${system}_${gameName}"

        when (system) {
            "SNES" -> {
                accentColor = Color.parseColor("#FF7E57C2")
                accentHex = "#7E57C2"
            }
            "GBA" -> {
                accentColor = Color.parseColor("#FF3949AB")
                accentHex = "#3949AB"
            }
            "PS1" -> {
                accentColor = Color.parseColor("#FFD81B60")
                accentHex = "#D81B60"
            }
            else -> {
                accentColor = Color.parseColor("#FFE53935")
                accentHex = "#E53935"
            }
        }

        if (system == "PS1") {
            preparePs1Bios()
        }

        val coreName = when (system) {
            "SNES" -> "libsnes9x.so"
            "GBA" -> "libmgba.so"
            "PS1" -> "libpcsx_rearmed.so"
            else -> "libfceumm.so"
        }
        val corePath = File(applicationInfo.nativeLibraryDir, coreName).absolutePath

        val sramFile = File(savesDir, "$savePrefix.srm")
        val data = GLRetroViewData(this).apply {
            coreFilePath = corePath
            gameFilePath = romPath
            systemDirectory = biosDir.absolutePath
            savesDirectory = savesDir.absolutePath
            rumbleEventsEnabled = true
            preferLowLatencyAudio = true
            if (system == "PS1") {
                variables = arrayOf(
                    Variable("pcsx_rearmed_bios", "auto"),
                    Variable("pcsx_rearmed_show_bios_bootlogo", "enabled")
                )
            }
            if (sramFile.exists()) {
                saveRAMState = runCatching { sramFile.readBytes() }.getOrNull()
            }
        }

        retroView = GLRetroView(this, data)
        lifecycle.addObserver(retroView)

        setupLayout()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    coopOverlay.visibility == View.VISIBLE -> coopOverlay.visibility = View.GONE
                    isPaused -> resumeGame()
                    else -> saveSramAndExit()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        if (isPaused) {
            retroView.post {
                if (isPaused) {
                    runCatching { retroView.onPause() }
                }
            }
        }
    }

    private fun preparePs1Bios() {
        val knownBios = setOf(
            "scph5500.bin",
            "scph5501.bin",
            "scph5502.bin",
            "scph1001.bin",
            "scph7001.bin",
            "psxonpsp660.bin"
        )
        val files = biosDir.listFiles()?.filter { it.isFile } ?: emptyList()
        files.forEach { file ->
            val lower = file.name.lowercase()
            if (lower in knownBios && file.name != lower) {
                val target = File(biosDir, lower)
                if (!target.exists()) {
                    runCatching { file.renameTo(target) }
                }
            }
        }
        val found = biosDir.listFiles()
            ?.filter { it.isFile && it.name.lowercase() in knownBios }
            ?.map { it.name }
            .orEmpty()

        val msg = if (found.isNotEmpty()) {
            "Đã nạp BIOS PS1: ${found.first()}"
        } else {
            "Thiếu BIOS trong /RetroM8/BIOS (đang chạy BIOS giả dễ đen màn)"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )
    }

    private fun padSizeLabel(): String = when (padSizeIndex) {
        0 -> "CỠ: M"
        1 -> "CỠ: L"
        else -> "CỠ: XL"
    }

    private fun qualityShortLabel(mode: Int): String = when (mode) {
        0 -> "🎬 MƯỢT"
        1 -> "🎬 NÉT"
        else -> "🎬 MAX"
    }

    private fun qualityDialogLabel(mode: Int): String = when (mode) {
        0 -> "🎬 CHẤT LƯỢNG: MƯỢT (480p)"
        1 -> "🎬 CHẤT LƯỢNG: NÉT (720p)"
        else -> "🎬 CHẤT LƯỢNG: MAX MÀU (PNG)"
    }

    private fun setupLayout() {
        rootView = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0D"))
        }

        rootView.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cutout = insets.displayCutout
                insetLeft = cutout?.safeInsetLeft ?: 0
                insetRight = cutout?.safeInsetRight ?: 0
                insetTop = cutout?.safeInsetTop ?: 0
                insetBottom = cutout?.safeInsetBottom ?: 0
            }
            rootView.post { updateGameViewport() }
            insets
        }

        gameContainer = FrameLayout(this).apply {
            addView(
                retroView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        rootView.addView(gameContainer)

        leftPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                dp(150),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
        }

        when (system) {
            "PS1" -> {
                val row = createRow(dp(34))
                val l2 = createHoldKeyButton("L2", KeyEvent.KEYCODE_BUTTON_L2, 1f)
                val l1 = createHoldKeyButton("L1", KeyEvent.KEYCODE_BUTTON_L1, 1f)
                shoulderButtons.addAll(listOf(l2, l1))
                shoulderRows.add(row)
                row.addView(l2)
                row.addView(l1)
                leftPanel.addView(row)
            }
            "SNES", "GBA" -> {
                val row = createRow(dp(34))
                val l = createHoldKeyButton("L", KeyEvent.KEYCODE_BUTTON_L1, 1f)
                shoulderButtons.add(l)
                shoulderRows.add(row)
                row.addView(l)
                leftPanel.addView(row)
            }
        }

        val selectRow = createRow(dp(28), topMarginPx = dp(4))
        val btnSelect = createHoldKeyButton("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, 1f)
        metaButtons.add(btnSelect)
        metaRows.add(selectRow)
        selectRow.addView(btnSelect)
        leftPanel.addView(selectRow)

        dpadView = DPadView(this, accentColor) { keyCode, pressed ->
            if (!isPaused) {
                val action = if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
                retroView.sendKeyEvent(action, keyCode, 0)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        leftPanel.addView(dpadView)

        val leftBottom = createRow(dp(28))
        val btnMenu = createActionChip("MENU") { saveSramAndExit() }
        val btnZoom = createActionChip("ZOOM") { cycleZoomMode() }
        btnSizeChip = createActionChip(padSizeLabel()) { cyclePadSize() }
        bottomChips.addAll(listOf(btnMenu, btnZoom, btnSizeChip))
        bottomChipRows.add(leftBottom)
        leftBottom.addView(btnMenu)
        leftBottom.addView(btnZoom)
        leftBottom.addView(btnSizeChip)
        leftPanel.addView(leftBottom)

        rightPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                dp(150),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END
            )
        }

        when (system) {
            "PS1" -> {
                val row = createRow(dp(34))
                val r1 = createHoldKeyButton("R1", KeyEvent.KEYCODE_BUTTON_R1, 1f)
                val r2 = createHoldKeyButton("R2", KeyEvent.KEYCODE_BUTTON_R2, 1f)
                shoulderButtons.addAll(listOf(r1, r2))
                shoulderRows.add(row)
                row.addView(r1)
                row.addView(r2)
                rightPanel.addView(row)
            }
            "SNES", "GBA" -> {
                val row = createRow(dp(34))
                val r = createHoldKeyButton("R", KeyEvent.KEYCODE_BUTTON_R1, 1f)
                shoulderButtons.add(r)
                shoulderRows.add(row)
                row.addView(r)
                rightPanel.addView(row)
            }
        }

        val startRow = createRow(dp(28), topMarginPx = dp(4))
        val btnStart = createHoldKeyButton("START", KeyEvent.KEYCODE_BUTTON_START, 1f)
        metaButtons.add(btnStart)
        metaRows.add(startRow)
        startRow.addView(btnStart)
        rightPanel.addView(startRow)

        actionPadView = ActionPadView(this, system) { btn, pressed ->
            if (!isPaused) handleActionPad(btn, pressed)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        rightPanel.addView(actionPadView)

        val rightBottom = createRow(dp(28))
        val btnSave = createActionChip("SAVE") { saveState() }
        val btnLoad = createActionChip("LOAD") { loadState() }
        val btnFast = createActionChip("2X") { toggleFastForward() }
        bottomChips.addAll(listOf(btnSave, btnLoad, btnFast))
        bottomChipRows.add(rightBottom)
        rightBottom.addView(btnSave)
        rightBottom.addView(btnLoad)
        rightBottom.addView(btnFast)
        rightPanel.addView(rightBottom)

        centerBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(28),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(6)
            }
        }

        btnPauseChip = createActionChip("⏸ PAUSE") { pauseGame() }.apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(74), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        btnCoopChip = createActionChip("👥 2P") { openCoopDialog() }.apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        btnQualityChip = createActionChip(qualityShortLabel(streamQualityMode)) { cycleStreamQuality() }.apply {
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFFDE68A"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        bottomChips.addAll(listOf(btnPauseChip, btnCoopChip, btnQualityChip))
        centerBottomBar.addView(btnPauseChip)
        centerBottomBar.addView(btnCoopChip)
        centerBottomBar.addView(btnQualityChip)

        pauseOverlay = buildPauseOverlay()
        coopOverlay = buildCoopOverlay()

        rootView.addView(leftPanel)
        rootView.addView(rightPanel)
        rootView.addView(centerBottomBar)
        rootView.addView(pauseOverlay)
        rootView.addView(coopOverlay)
        setContentView(rootView)

        rootView.post { updateGameViewport() }
    }

    private fun createRow(heightPx: Int, topMarginPx: Int = 0): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                heightPx
            ).apply {
                topMargin = topMarginPx
            }
        }
    }

    private fun buildPauseOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC0A0A0F"))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(18), dp(24), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2181820"))
                cornerRadius = dp(14).toFloat()
                setStroke(2, accentColor)
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(240),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val heading = TextView(this).apply {
            text = "⏸  TẠM DỪNG"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }

        val btnResume = createDialogButton("▶  TIẾP TỤC", accentColor, Color.WHITE) {
            resumeGame()
        }
        val btnExit = createDialogButton("🚪  THOÁT GAME", Color.parseColor("#FF252530"), Color.parseColor("#D8D8E4")) {
            saveSramAndExit()
        }

        card.addView(heading)
        card.addView(btnResume)
        card.addView(btnExit)
        overlay.addView(card)
        return overlay
    }

    private fun buildCoopOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC0A0A0F"))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F5171722"))
                cornerRadius = dp(14).toFloat()
                setStroke(2, Color.parseColor("#FF22C55E"))
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(340),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val title = TextView(this).apply {
            text = if (system == "GBA") "📺  XEM CHUNG QUA WEB" else "👥  CHƠI 2 NGƯỜI QUA WEB"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
        }

        val desc = TextView(this).apply {
            text = if (system == "GBA") {
                "GBA chỉ có 1 tay cầm. Máy 2 mở link trên trình duyệt để xem chung realtime."
            } else {
                "Máy 2 cần chung Wi-Fi (hoặc bắt Wi-Fi phát từ máy này), mở link dưới trên Safari/Chrome là chơi P2."
            }
            setTextColor(Color.parseColor("#B8B8C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }

        coopUrlText = TextView(this).apply {
            text = "http://..."
            setTextColor(Color.parseColor("#FF4ADE80"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF0D0D14"))
                cornerRadius = dp(8).toFloat()
                setStroke(1, Color.parseColor("#FF323244"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        coopStatusText = TextView(this).apply {
            text = "⏳ Đang chờ người chơi 2 vào link..."
            setTextColor(Color.parseColor("#E2E2F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }

        coopQualityBtn = createDialogButton(
            qualityDialogLabel(streamQualityMode),
            Color.parseColor("#FF3B2F14"),
            Color.parseColor("#FFFDE68A")
        ) {
            cycleStreamQuality()
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        val btnShare = createDialogButton("📤 CHIA SẺ", Color.parseColor("#FF16A34A"), Color.WHITE) {
            shareCoopLink()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(4)
            }
        }

        val btnCopy = createDialogButton("📋 SAO CHÉP", Color.parseColor("#FF2563EB"), Color.WHITE) {
            copyCoopLink()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4)
            }
        }
        actionRow.addView(btnShare)
        actionRow.addView(btnCopy)

        val closeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val btnStopCoop = createDialogButton("⏹ TẮT 2P", Color.parseColor("#FF3B1F26"), Color.parseColor("#FFFCA5A5")) {
            stopCoopServer()
            coopOverlay.visibility = View.GONE
            Toast.makeText(this, "Đã tắt phòng chơi 2 người", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(4)
            }
        }

        val btnKeepPlay = createDialogButton("▶ VÀO GAME", Color.parseColor("#FF282834"), Color.WHITE) {
            coopOverlay.visibility = View.GONE
            hideSystemUI()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4)
            }
        }
        closeRow.addView(btnStopCoop)
        closeRow.addView(btnKeepPlay)

        card.addView(title)
        card.addView(desc)
        card.addView(coopUrlText)
        card.addView(coopStatusText)
        card.addView(coopQualityBtn)
        card.addView(actionRow)
        card.addView(closeRow)
        overlay.addView(card)
        return overlay
    }

    private fun createDialogButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            maxLines = 1
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(9).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            setOnClickListener {
                hapticTick()
                onClick()
            }
        }
    }

    private fun openCoopDialog() {
        val srv = ensureCoopServerStarted()
        if (srv == null) {
            Toast.makeText(this, "Không mở được cổng mạng nội bộ", Toast.LENGTH_SHORT).show()
            return
        }
        coopUrlText.text = srv.getUrl()
        updateQualityUi()
        updateCoopUiStatus(srv.playerCount())
        coopOverlay.visibility = View.VISIBLE
    }

    private fun ensureCoopServerStarted(): CoopWebServer? {
        coopServer?.let { if (it.isRunning()) return it }

        val server = CoopWebServer(
            system = system,
            gameName = gameName,
            accentHex = accentHex,
            initialQuality = streamQualityMode,
            onP2Key = { keyCode, pressed ->
                if (!isPaused && system != "GBA") {
                    val action = if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
                    retroView.sendKeyEvent(action, keyCode, 1)
                }
            },
            onPlayerCountChanged = { count ->
                runOnUiThread {
                    updateCoopUiStatus(count)
                    val msg = if (count > 0) "Người chơi 2 đã vào phòng!" else "Người chơi 2 đã thoát"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            },
            onQualityChanged = { mode ->
                streamQualityMode = mode.coerceIn(0, 2)
                prefs.edit().putInt("pref_coop_quality", streamQualityMode).apply()
                runOnUiThread {
                    updateQualityUi()
                    Toast.makeText(this, qualityDialogLabel(streamQualityMode), Toast.LENGTH_SHORT).show()
                }
            }
        )
        if (server.start() == null) return null
        coopServer = server
        startCaptureLoop()
        updateCoopChipStyle(running = true, connected = false)
        return server
    }

    private fun cycleStreamQuality() {
        streamQualityMode = (streamQualityMode + 1) % 3
        prefs.edit().putInt("pref_coop_quality", streamQualityMode).apply()
        updateQualityUi()
        coopServer?.setQualityMode(streamQualityMode)
        Toast.makeText(this, qualityDialogLabel(streamQualityMode), Toast.LENGTH_SHORT).show()
    }

    private fun updateQualityUi() {
        btnQualityChip.text = qualityShortLabel(streamQualityMode)
        coopQualityBtn.text = qualityDialogLabel(streamQualityMode)
    }

    private fun startCaptureLoop() {
        if (captureThread != null) return
        captureThread = HandlerThread("RetroM8-CoopCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        captureHandler?.postDelayed(captureRunnable, 120L)
    }

    private fun captureFrameOnce(srv: CoopWebServer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val handler = captureHandler ?: return
        if (!retroView.isAttachedToWindow || retroView.width <= 0 || retroView.height <= 0) return
        if (!retroView.holder.surface.isValid) return
        if (!captureBusy.compareAndSet(false, true)) return

        val q = streamQualityMode
        val capW = when (q) {
            0 -> if (system == "GBA") 540 else 512
            1 -> if (system == "GBA") 780 else 768
            else -> if (system == "GBA") 540 else 512
        }
        val capH = when (q) {
            0 -> if (system == "GBA") 360 else 384
            1 -> if (system == "GBA") 520 else 576
            else -> if (system == "GBA") 360 else 384
        }

        var bmp = captureBitmap
        if (bmp == null || bmp.width != capW || bmp.height != capH) {
            bmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888)
            captureBitmap = bmp
        }
        val targetBmp = bmp
        val format = if (q == 2) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val jpegQ = if (q == 1) 95 else 88
        val mime = if (q == 2) "image/png" else "image/jpeg"

        runCatching {
            PixelCopy.request(retroView, targetBmp, { result ->
                try {
                    if (result == PixelCopy.SUCCESS && srv.isRunning()) {
                        frameStream.reset()
                        if (targetBmp.compress(format, jpegQ, frameStream)) {
                            srv.pushFrame(frameStream.toByteArray(), mime)
                        }
                    }
                } finally {
                    captureBusy.set(false)
                }
            }, handler)
        }.onFailure {
            captureBusy.set(false)
        }
    }

    private fun stopCoopServer() {
        captureHandler?.removeCallbacks(captureRunnable)
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        captureBitmap = null
        captureBusy.set(false)

        coopServer?.stop()
        coopServer = null
        updateCoopChipStyle(running = false, connected = false)
    }

    private fun updateCoopUiStatus(playerCount: Int) {
        val running = coopServer?.isRunning() == true
        coopStatusText.text = if (playerCount > 0) {
            "🟢 Đã kết nối $playerCount thiết bị P2 — sẵn sàng chiến!"
        } else {
            "⏳ Đang chờ người chơi 2 mở link trên trình duyệt..."
        }
        updateCoopChipStyle(running = running, connected = playerCount > 0)
    }

    private fun updateCoopChipStyle(running: Boolean, connected: Boolean) {
        btnCoopChip.text = if (connected) "👥 2P ●" else "👥 2P"
        btnQualityChip.visibility = if (running) View.VISIBLE else View.GONE
        btnCoopChip.background = GradientDrawable().apply {
            val bg = when {
                connected -> Color.parseColor("#CC15803D")
                running -> Color.parseColor("#CC1D4ED8")
                else -> Color.parseColor("#AA1B1B22")
            }
            val stroke = if (connected) Color.parseColor("#FF4ADE80") else Color.parseColor("#FF383844")
            setColor(bg)
            cornerRadius = 10f
            setStroke(1, stroke)
        }
    }

    private fun shareCoopLink() {
        val url = coopServer?.getUrl() ?: return
        val shareText = "Vào link này chơi 2 người game $gameName ($system) cùng tôi (mở bằng Chrome/Safari, cùng Wi-Fi): $url"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Chơi 2 người RetroM8")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        runCatching {
            startActivity(Intent.createChooser(intent, "Gửi link chơi 2 người"))
        }.onFailure {
            copyCoopLink()
        }
    }

    private fun copyCoopLink() {
        val url = coopServer?.getUrl() ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("RetroM8 2P Link", url))
        Toast.makeText(this, "Đã chép link: $url", Toast.LENGTH_SHORT).show()
    }

    private fun pauseGame() {
        if (isPaused) return
        isPaused = true
        stopAllTurbo()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { retroView.onPause() }
        pauseOverlay.visibility = View.VISIBLE
    }

    private fun resumeGame() {
        if (!isPaused) return
        isPaused = false
        pauseOverlay.visibility = View.GONE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching {
            retroView.onResume()
            retroView.frameSpeed = if (isFastForward) 2 else 1
        }
        hideSystemUI()
    }

    private fun stopAllTurbo() {
        turboAActive = false
        turboBActive = false
        turboHandler.removeCallbacks(turboRunnable)
        runCatching {
            retroView.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A, 0)
            retroView.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_B, 0)
        }
    }

    private fun handleActionPad(btn: String, pressed: Boolean) {
        val action = if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        if (system == "NES" || system == "GBA") {
            when (btn) {
                "A" -> retroView.sendKeyEvent(action, KeyEvent.KEYCODE_BUTTON_A, 0)
                "B" -> retroView.sendKeyEvent(action, KeyEvent.KEYCODE_BUTTON_B, 0)
                "X" -> setTurbo(isA = true, active = pressed)
                "Y" -> setTurbo(isA = false, active = pressed)
            }
        } else {
            val code = when (btn) {
                "A" -> KeyEvent.KEYCODE_BUTTON_A
                "B" -> KeyEvent.KEYCODE_BUTTON_B
                "X" -> KeyEvent.KEYCODE_BUTTON_X
                "Y" -> KeyEvent.KEYCODE_BUTTON_Y
                else -> return
            }
            retroView.sendKeyEvent(action, code, 0)
        }
    }

    private fun setTurbo(isA: Boolean, active: Boolean) {
        val wasRunning = turboAActive || turboBActive
        if (isA) {
            turboAActive = active
            if (!active) retroView.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A, 0)
        } else {
            turboBActive = active
            if (!active) retroView.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_B, 0)
        }
        val isRunning = turboAActive || turboBActive
        if (!wasRunning && isRunning) {
            turboHandler.post(turboRunnable)
        } else if (!isRunning) {
            turboHandler.removeCallbacks(turboRunnable)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createHoldKeyButton(label: String, keyCode: Int, weight: Float): TextView {
        val normalBg = GradientDrawable().apply {
            setColor(Color.parseColor("#CC232329"))
            cornerRadius = 12f
            setStroke(2, Color.parseColor("#FF42424C"))
        }
        val activeBg = GradientDrawable().apply {
            setColor(accentColor)
            cornerRadius = 12f
            setStroke(2, Color.WHITE)
        }

        return TextView(this).apply {
            text = label
            maxLines = 1
            includeFontPadding = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnTouchListener { _, event ->
                if (isPaused) return@setOnTouchListener true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        background = activeBg
                        hapticTick()
                        retroView.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode, 0)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        background = normalBg
                        retroView.sendKeyEvent(KeyEvent.ACTION_UP, keyCode, 0)
                    }
                }
                true
            }
        }
    }

    private fun createActionChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            maxLines = 1
            includeFontPadding = false
            setTextColor(Color.parseColor("#D0D0DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#AA1B1B22"))
                cornerRadius = 10f
                setStroke(1, Color.parseColor("#FF383844"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnClickListener {
                hapticTick()
                onClick()
            }
        }
    }

    private fun updateGameViewport() {
        val screenW = rootView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val screenH = rootView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val usableW = (screenW - insetLeft - insetRight).coerceAtLeast(1)
        val usableH = (screenH - insetTop - insetBottom).coerceAtLeast(1)
        val aspect = if (system == "GBA") 3f / 2f else 4f / 3f

        val shoulderH = (usableH * 0.095f).toInt().coerceIn(dp(28), dp(46))
        val metaH = (usableH * 0.080f).toInt().coerceIn(dp(24), dp(38))
        val chipH = (usableH * 0.078f).toInt().coerceIn(dp(24), dp(36))

        val shoulderFontPx = (shoulderH * 0.35f).coerceIn(dp(9).toFloat(), dp(15).toFloat())
        val metaFontPx = (metaH * 0.37f).coerceIn(dp(8).toFloat(), dp(14).toFloat())
        val chipFontPx = (chipH * 0.34f).coerceIn(dp(7).toFloat(), dp(12).toFloat())

        shoulderRows.forEach { it.layoutParams.height = shoulderH; it.requestLayout() }
        metaRows.forEach { it.layoutParams.height = metaH; it.requestLayout() }
        bottomChipRows.forEach { it.layoutParams.height = chipH; it.requestLayout() }

        shoulderButtons.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, shoulderFontPx) }
        metaButtons.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, metaFontPx) }
        bottomChips.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, chipFontPx) }

        val pauseW = (chipH * 2.55f).toInt()
        val coopW = (chipH * 2.20f).toInt()
        val qualW = (chipH * 2.45f).toInt()
        (btnPauseChip.layoutParams as LinearLayout.LayoutParams).width = pauseW
        (btnCoopChip.layoutParams as LinearLayout.LayoutParams).width = coopW
        (btnQualityChip.layoutParams as LinearLayout.LayoutParams).width = qualW
        (centerBottomBar.layoutParams as FrameLayout.LayoutParams).apply {
            height = chipH
            bottomMargin = insetBottom + dp(6)
        }
        centerBottomBar.requestLayout()

        val panelRatio = when (padSizeIndex) {
            0 -> 0.42f
            1 -> 0.48f
            else -> 0.54f
        }
        val desiredPanelW = (usableH * panelRatio).toInt()
        val maxPanelW = (usableW * 0.34f).toInt()
        val panelW = desiredPanelW.coerceIn(dp(124), maxPanelW)

        (leftPanel.layoutParams as FrameLayout.LayoutParams).apply {
            width = panelW
            leftMargin = insetLeft
            topMargin = insetTop
            bottomMargin = insetBottom
        }
        (rightPanel.layoutParams as FrameLayout.LayoutParams).apply {
            width = panelW
            rightMargin = insetRight
            topMargin = insetTop
            bottomMargin = insetBottom
        }
        leftPanel.requestLayout()
        rightPanel.requestLayout()
        dpadView.invalidate()
        actionPadView.invalidate()

        val bottomReserve = chipH + dp(14)
        val (targetW, targetH, bottomOffset) = if (zoomMode != 0) {
            val h = usableH
            val w = minOf(usableW, (h * aspect).toInt())
            Triple(w, h, 0)
        } else {
            val availW = (usableW - panelW * 2 - dp(8)).coerceAtLeast(dp(120))
            val availH = (usableH - bottomReserve).coerceAtLeast(dp(120))
            val hFromW = (availW / aspect).toInt()
            val (w, h) = if (hFromW <= availH) availW to hFromW else (availH * aspect).toInt() to availH
            Triple(w, h, bottomReserve / 2)
        }

        gameContainer.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER).apply {
            bottomMargin = bottomOffset
        }

        val alpha = when (zoomMode) {
            1 -> 0.65f
            2 -> 0.40f
            else -> 1.0f
        }
        leftPanel.alpha = alpha
        rightPanel.alpha = alpha
        centerBottomBar.alpha = alpha
    }

    private fun cyclePadSize() {
        padSizeIndex = (padSizeIndex + 1) % 3
        prefs.edit().putInt("pref_pad_size", padSizeIndex).apply()
        btnSizeChip.text = padSizeLabel()
        updateGameViewport()
        val msg = when (padSizeIndex) {
            0 -> "Cỡ phím: Vừa (M)"
            1 -> "Cỡ phím: To (L)"
            else -> "Cỡ phím: Siêu to (XL)"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun cycleZoomMode() {
        zoomMode = (zoomMode + 1) % 3
        prefs.edit().putInt("pref_zoom_mode_v2", zoomMode).apply()
        updateGameViewport()
        val msg = when (zoomMode) {
            0 -> "Màn hình: Vừa khung (không đè phím)"
            1 -> "Màn hình: Tràn viền (Phím mờ vừa)"
            else -> "Màn hình: Tràn viền (Phím siêu mờ)"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun toggleFastForward() {
        isFastForward = !isFastForward
        retroView.frameSpeed = if (isFastForward) 2 else 1
        Toast.makeText(this, if (isFastForward) "Tua nhanh 2X" else "Tốc độ 1X", Toast.LENGTH_SHORT).show()
    }

    private fun saveState() {
        Thread {
            val ok = runCatching {
                val bytes = retroView.serializeState()
                File(savesDir, "$savePrefix.state").writeBytes(bytes)
                true
            }.getOrDefault(false)
            runOnUiThread {
                Toast.makeText(this, if (ok) "Đã lưu màn!" else "Lỗi lưu màn", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun loadState() {
        val stateFile = File(savesDir, "$savePrefix.state")
        if (!stateFile.exists()) {
            Toast.makeText(this, "Chưa có file lưu màn", Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val ok = runCatching {
                retroView.unserializeState(stateFile.readBytes())
            }.getOrDefault(false)
            runOnUiThread {
                Toast.makeText(this, if (ok) "Đã nạp màn!" else "Không nạp được màn", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun saveSramAndExit() {
        stopCoopServer()
        runCatching {
            val sram = retroView.serializeSRAM()
            if (sram.isNotEmpty()) {
                File(savesDir, "$savePrefix.srm").writeBytes(sram)
            }
        }
        finish()
    }

    override fun onPause() {
        super.onPause()
        runCatching {
            val sram = retroView.serializeSRAM()
            if (sram.isNotEmpty()) {
                File(savesDir, "$savePrefix.srm").writeBytes(sram)
            }
        }
    }

    override fun onDestroy() {
        stopCoopServer()
        turboHandler.removeCallbacks(turboRunnable)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
// END PlayActivity
