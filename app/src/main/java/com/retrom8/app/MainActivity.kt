package com.retrom8.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private var currentSystem = "NES"
    private val tabButtons = mutableMapOf<String, Button>()
    private val bottomButtons = mutableListOf<Button>()

    private lateinit var rootLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var statusText: TextView
    private lateinit var wifiBanner: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var btnWifi: Button
    private lateinit var btnReload: Button

    // Giữ nguyên thư mục gốc để tương thích toàn bộ ROM, BIOS và file save cũ
    private val rootDir: File by lazy {
        File(Environment.getExternalStorageDirectory(), "RetroM8")
    }

    private var wifiServer: WifiRomServer? = null
    private var waitingAllFilesPermission = false

    private var insetLeft = 0
    private var insetRight = 0
    private var insetTop = 0
    private var insetBottom = 0
    private var itemTextPx = 0f

    private val systemColors = mapOf(
        "NES" to "#FFE53935",
        "SNES" to "#FF7E57C2",
        "GBA" to "#FF3949AB",
        "PS1" to "#FFD81B60"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemUI()
        buildLayout()
        checkPermissionsAndLoad()
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        if (waitingAllFilesPermission) {
            waitingAllFilesPermission = false
            ensureFolders()
            loadGames()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemUI()
        rootLayout.post { applyResponsiveMetrics() }
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )
    }

    private fun buildLayout() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111114"))
            setPadding(dp(14), dp(8), dp(14), dp(10))
        }

        rootLayout.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cutout = insets.displayCutout
                insetLeft = cutout?.safeInsetLeft ?: 0
                insetRight = cutout?.safeInsetRight ?: 0
                insetTop = cutout?.safeInsetTop ?: 0
                insetBottom = cutout?.safeInsetBottom ?: 0
            }
            rootLayout.post { applyResponsiveMetrics() }
            insets
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }

        titleText = TextView(this).apply {
            text = "RETROBOX"
            maxLines = 1
            includeFontPadding = false
            setTextColor(Color.parseColor("#FFE53935"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), 0, dp(12), 0)
        }

        statusText = TextView(this).apply {
            setTextColor(Color.parseColor("#9E9EA8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            includeFontPadding = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        headerRow.addView(titleText)
        headerRow.addView(statusText)
        rootLayout.addView(headerRow)

        wifiBanner = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundBg("#FF1B4D3E", "#FF43A047")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        rootLayout.addView(wifiBanner)

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        scrollView.addView(listContainer)
        rootLayout.addView(scrollView)

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { topMargin = dp(8) }
        }

        val tabs = listOf(
            "NES" to "NES",
            "SNES" to "SNES",
            "GBA" to "GBA",
            "PS1" to "PS1"
        )
        tabs.forEach { (sys, label) ->
            val btn = createBottomButton(label, 1f) { switchSystem(sys) }
            tabButtons[sys] = btn
            bottomButtons.add(btn)
            bottomBar.addView(btn)
        }

        btnWifi = createBottomButton("📡 Wi-Fi", 1.15f) { toggleWifiServer() }.apply {
            background = roundBg("#FF1E3A2F", "#FF2E7D32")
        }
        btnReload = createBottomButton("↻ Quét", 0.95f) { loadGames() }.apply {
            background = roundBg("#FF24242B", "#FF383844")
        }

        bottomButtons.add(btnWifi)
        bottomButtons.add(btnReload)
        bottomBar.addView(btnWifi)
        bottomBar.addView(btnReload)
        rootLayout.addView(bottomBar)

        setContentView(rootLayout)
        rootLayout.post { applyResponsiveMetrics() }
    }

    private fun applyResponsiveMetrics() {
        val screenW = rootLayout.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val screenH = rootLayout.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val usableW = (screenW - insetLeft - insetRight).coerceAtLeast(1)
        val usableH = (screenH - insetTop - insetBottom).coerceAtLeast(1)
        val shortSide = minOf(usableW, usableH).toFloat()

        val padH = (shortSide * 0.032f).toInt().coerceIn(dp(10), dp(22))
        val padTop = (shortSide * 0.020f).toInt().coerceIn(dp(6), dp(14))
        val padBottom = (shortSide * 0.022f).toInt().coerceIn(dp(8), dp(16))
        rootLayout.setPadding(
            insetLeft + padH,
            insetTop + padTop,
            insetRight + padH,
            insetBottom + padBottom
        )

        val titlePx = (shortSide * 0.052f).coerceIn(dp(15).toFloat(), dp(24).toFloat())
        val statusPx = (shortSide * 0.033f).coerceIn(dp(10).toFloat(), dp(15).toFloat())
        val bannerPx = (shortSide * 0.036f).coerceIn(dp(11).toFloat(), dp(16).toFloat())
        itemTextPx = (shortSide * 0.040f).coerceIn(dp(12).toFloat(), dp(18).toFloat())

        titleText.setTextSize(TypedValue.COMPLEX_UNIT_PX, titlePx)
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_PX, statusPx)
        wifiBanner.setTextSize(TypedValue.COMPLEX_UNIT_PX, bannerPx)

        val barH = (shortSide * 0.115f).toInt().coerceIn(dp(38), dp(54))
        (bottomBar.layoutParams as LinearLayout.LayoutParams).height = barH
        bottomBar.requestLayout()

        val tabFontByHeight = barH * 0.30f
        val tabFontByWidth = (usableW / 6.2f) * 0.21f
        val tabTextPx = minOf(tabFontByHeight, tabFontByWidth).coerceIn(dp(9).toFloat(), dp(15).toFloat())
        bottomButtons.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, tabTextPx) }

        val itemPadV = (shortSide * 0.028f).toInt().coerceIn(dp(9), dp(15))
        val itemPadH = (shortSide * 0.036f).toInt().coerceIn(dp(12), dp(20))
        for (i in 0 until listContainer.childCount) {
            val child = listContainer.getChildAt(i)
            if (child is Button) {
                child.setTextSize(TypedValue.COMPLEX_UNIT_PX, itemTextPx)
                child.setPadding(itemPadH, itemPadV, itemPadH, itemPadV)
            } else if (child is TextView) {
                child.setTextSize(TypedValue.COMPLEX_UNIT_PX, itemTextPx)
            }
        }
    }

    private fun createBottomButton(label: String, weight: Float, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(4), 0, dp(4), 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                weight
            ).apply { setMargins(dp(3), 0, dp(3), 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun roundBg(fillHex: String, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(8).toFloat()
            if (strokeHex != null) setStroke(2, Color.parseColor(strokeHex))
        }
    }

    private fun updateTabStyles() {
        val accent = systemColors[currentSystem] ?: "#FFE53935"
        titleText.setTextColor(Color.parseColor(accent))
        tabButtons.forEach { (sys, btn) ->
            val color = if (sys == currentSystem) systemColors[sys] ?: "#FFE53935" else "#FF1D1D24"
            val stroke = if (sys == currentSystem) "#FFFFFFFF" else "#FF2E2E38"
            btn.background = roundBg(color, stroke)
        }
    }

    private fun switchSystem(sys: String) {
        currentSystem = sys
        updateTabStyles()
        loadGames()
    }

    private fun toggleWifiServer() {
        val current = wifiServer
        if (current != null && current.isRunning) {
            current.stop()
            wifiServer = null
            wifiBanner.visibility = View.GONE
            btnWifi.text = "📡 Wi-Fi"
            btnWifi.background = roundBg("#FF1E3A2F", "#FF2E7D32")
            return
        }

        ensureFolders()
        val server = WifiRomServer(rootDir, 8080) { sys, fileName ->
            runOnUiThread {
                Toast.makeText(this, "Đã nhận [$sys]: $fileName", Toast.LENGTH_SHORT).show()
                if (sys == currentSystem) loadGames()
            }
        }
        val ip = server.start()
        if (ip == null) {
            Toast.makeText(this, "Hãy bật kết nối Wi-Fi trước!", Toast.LENGTH_SHORT).show()
            return
        }
        wifiServer = server
        wifiBanner.text = "📡 Mở trình duyệt trên PC/điện thoại vào:  http://$ip:8080  để gửi ROM"
        wifiBanner.visibility = View.VISIBLE
        btnWifi.text = "⏹ Tắt"
        btnWifi.background = roundBg("#FF6D1B1B", "#FFE53935")
    }

    private fun checkPermissionsAndLoad() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) {
                ensureFolders()
                switchSystem("NES")
            } else {
                waitingAllFilesPermission = true
                Toast.makeText(this, "Cấp quyền truy cập tệp để RetroBox đọc ROM", Toast.LENGTH_LONG).show()
                val opened = runCatching {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                    true
                }.getOrDefault(false)
                if (!opened) {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
                switchSystem("NES")
            }
            return
        }

        val perms = arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        val granted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            ensureFolders()
            switchSystem("NES")
        } else {
            ActivityCompat.requestPermissions(this, perms, 100)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        ensureFolders()
        switchSystem("NES")
    }

    private fun ensureFolders() {
        listOf("NES", "SNES", "GBA", "PS1", "BIOS", "Saves").forEach {
            File(rootDir, it).mkdirs()
        }
    }

    private fun loadGames() {
        listContainer.removeAllViews()
        val folder = File(rootDir, currentSystem)
        if (!folder.exists()) folder.mkdirs()

        val validExts = when (currentSystem) {
            "NES" -> setOf("nes", "zip")
            "SNES" -> setOf("sfc", "smc", "zip")
            "GBA" -> setOf("gba", "zip")
            else -> setOf("chd", "pbp", "cue", "iso", "img")
        }

        val allFiles = folder.listFiles()?.filter { it.isFile } ?: emptyList()
        val cueNames = allFiles.filter { it.extension.equals("cue", true) }
            .map { it.nameWithoutExtension.lowercase() }.toSet()

        val roms = allFiles.filter { file ->
            val ext = file.extension.lowercase()
            when {
                ext in validExts -> true
                currentSystem == "PS1" && ext == "bin" && file.nameWithoutExtension.lowercase() !in cueNames -> true
                else -> false
            }
        }.sortedBy { it.name.lowercase() }

        statusText.text = "/RetroM8/$currentSystem  •  ${roms.size} game"

        val textPx = if (itemTextPx > 0f) itemTextPx else dp(14).toFloat()

        if (roms.isEmpty()) {
            val hintText = when (currentSystem) {
                "NES" -> "Chép file .nes / .zip vào RetroM8/NES hoặc bấm '📡 Wi-Fi' ở dưới."
                "SNES" -> "Chép file .sfc / .smc / .zip vào RetroM8/SNES hoặc bấm '📡 Wi-Fi' ở dưới."
                "GBA" -> "Chép file .gba / .zip vào RetroM8/GBA hoặc bấm '📡 Wi-Fi' ở dưới."
                else -> "Chép file .chd / .pbp / .iso / .cue+.bin vào RetroM8/PS1.\nChép thêm scph5500.bin / scph5501.bin vào RetroM8/BIOS để tránh đen màn hình."
            }
            val hint = TextView(this).apply {
                text = "Chưa có game $currentSystem nào.\n\n$hintText"
                setTextColor(Color.parseColor("#B0B0BC"))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx)
                setPadding(dp(8), dp(16), dp(8), dp(12))
            }
            listContainer.addView(hint)
            return
        }

        roms.forEach { rom ->
            val item = Button(this).apply {
                text = "▸  ${rom.nameWithoutExtension}"
                isAllCaps = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(14), dp(11))
                minHeight = 0
                minimumHeight = 0
                background = roundBg("#FF1C1C23", "#FF2E2E38")
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    val intent = Intent(this@MainActivity, PlayActivity::class.java).apply {
                        putExtra("SYSTEM", currentSystem)
                        putExtra("ROM_PATH", rom.absolutePath)
                        putExtra("GAME_NAME", rom.nameWithoutExtension)
                    }
                    startActivity(intent)
                }
            }
            listContainer.addView(item)
        }

        rootLayout.post { applyResponsiveMetrics() }
    }

    override fun onDestroy() {
        wifiServer?.stop()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
// END MainActivity
