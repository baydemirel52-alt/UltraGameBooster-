package com.selim.ultragameengine

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class GameOverlayService : Service() {

    companion object {
        const val EXTRA_TARGET_PKG = "extra_target_pkg"
        const val EXTRA_LOW_LATENCY_WIFI = "extra_low_latency_wifi"
        const val EXTRA_AUTO_RESTORE = "extra_auto_restore"
        const val EXTRA_ENABLE_CROSSHAIR = "extra_enable_crosshair"
        const val EXTRA_CROSSHAIR_STYLE = "extra_crosshair_style"
        const val EXTRA_FIXED_PERF_ACTIVE = "extra_fixed_perf_active"

        // Oyun içi geçici sistem pencereleri (yanlışlıkla çıkış sayılmaz)
        private val TRANSIENT_SYSTEM_PKGS = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.google.android.gms",
            "com.google.android.play.games",
            "com.samsung.android.game.gametools"
        )
    }

    private var windowManager: WindowManager? = null
    private var hudLayout: LinearLayout? = null
    private var hudBg: GradientDrawable? = null
    private var telemetryText: TextView? = null
    private var crosshairView: View? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var telemetryJob: Job? = null

    private var targetPkg: String = ""
    private var autoRestoreOnExit: Boolean = false
    private var fixedPerfActive: Boolean = false
    private var thermalProtectionTriggered: Boolean = false

    // Varsayılan: Perf Z tarzı minimalist küçük mod (dokununca detay açılır)
    private var detailedMode: Boolean = false

    // Son ölçülen değerler (dokununca 2 saniye beklemeden anında çizim için)
    private val recentPings = ArrayDeque<Int>(5)
    private var lastPingMs: Int = -1
    private var lastJitterMs: Int = 0
    private var lastFps: FpsSample? = null
    private var lastCpuC: Float = -1f
    private var lastBattery: BatteryPowerInfo = BatteryPowerInfo(0f, null, -1)
    private var lastRam: RamInfo = RamInfo(0L, 0L)
    private var lastThermal: ThermalSnapshot = ThermalSnapshot(0, "SERİN", null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundWithEmergencyAction()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        createPerfZMinimalHud()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent != null) {
            targetPkg = intent.getStringExtra(EXTRA_TARGET_PKG) ?: ""
            autoRestoreOnExit = intent.getBooleanExtra(EXTRA_AUTO_RESTORE, false)
            fixedPerfActive = intent.getBooleanExtra(EXTRA_FIXED_PERF_ACTIVE, false)
            thermalProtectionTriggered = false
            detailedMode = false
            lastFps = null
            lastCpuC = -1f

            val lowLatencyWifi = intent.getBooleanExtra(EXTRA_LOW_LATENCY_WIFI, true)
            updateWifiLock(lowLatencyWifi)

            val enableCrosshair = intent.getBooleanExtra(EXTRA_ENABLE_CROSSHAIR, false)
            val crosshairStyle = intent.getIntExtra(EXTRA_CROSSHAIR_STYLE, 0)
            updateCrosshairOverlay(enableCrosshair, crosshairStyle)
        }

        if (hudLayout == null) {
            createPerfZMinimalHud()
        }

        startTelemetryLoop()
        return START_NOT_STICKY
    }

    private fun startForegroundWithEmergencyAction() {
        val channelId = "ultra_engine_hud_channel"
        val channel = NotificationChannel(
            channelId,
            "Ultra Game Engine Telemetri",
            NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)

        val resetIntent = Intent(this, EmergencyRestoreReceiver::class.java)
        val resetPendingIntent = PendingIntent.getBroadcast(
            this,
            101,
            resetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Ultra Game Engine Aktif")
            .setContentText("Perf HUD çalışıyor (Dokun: Detay aç/kapat).")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_revert,
                    "SIFIRLA & KAPAT",
                    resetPendingIntent
                ).build()
            )
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun updateWifiLock(enable: Boolean) {
        try {
            if (enable) {
                if (wifiLock == null) {
                    val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "UltraGameEngine:LatencyLock")
                }
                if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } else {
                if (wifiLock?.isHeld == true) {
                    wifiLock?.release()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun updateCrosshairOverlay(enable: Boolean, style: Int) {
        removeCrosshairSafely()
        if (!enable || !Settings.canDrawOverlays(this)) return

        val sizePx = (44 * resources.displayMetrics.density).roundToInt()
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val view = CrosshairView(this, style)
        try {
            windowManager?.addView(view, params)
            crosshairView = view
        } catch (_: Exception) {
            crosshairView = null
        }
    }

    private fun removeCrosshairSafely() {
        crosshairView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        crosshairView = null
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun createPerfZMinimalHud() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f)
            y = dp(38f)
        }

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#A8080C14"))
            cornerRadius = dp(12f).toFloat()
            setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#5500E5FF"))
        }
        hudBg = bg

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = bg
        }

        telemetryText = TextView(this).apply {
            text = "•••"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setLineSpacing(dp(2f).toFloat(), 1f)
            includeFontPadding = false
        }
        hudLayout?.addView(telemetryText)

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var downTime = 0L

        hudLayout?.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    downTime = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val screenW = resources.displayMetrics.widthPixels
                    val screenH = resources.displayMetrics.heightPixels
                    val maxX = (screenW - view.width).coerceAtLeast(0)
                    val maxY = (screenH - view.height).coerceAtLeast(0)
                    params.x = (initialX + (event.rawX - initialTouchX).roundToInt()).coerceIn(0, maxX)
                    params.y = (initialY + (event.rawY - initialTouchY).roundToInt()).coerceIn(0, maxY)
                    try {
                        windowManager?.updateViewLayout(hudLayout, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(event.rawX - initialTouchX) + abs(event.rawY - initialTouchY)
                    if (moved < dp(8f) && System.currentTimeMillis() - downTime < 280L) {
                        detailedMode = !detailedMode
                        renderHud()
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(hudLayout, params)
        } catch (_: Exception) {
            hudLayout = null
            stopSelf()
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            var tick = 0
            var gameSeenInForeground = false
            var outsideGameStreak = 0

            while (isActive) {
                val shizukuOn = SystemOptimizer.isShizukuReady()

                // Ping + Jitter her ~4 saniyede bir ölçülür
                if (tick % 2 == 0) {
                    updatePingStats()
                }

                // Shizuku açıkken tek sorguda ön plan paketi al (hem FPS hem otomatik çıkış için)
                var fgPkg: String? = null
                if (shizukuOn) {
                    fgPkg = withContext(Dispatchers.IO) { SystemOptimizer.getForegroundPackage() }
                    lastFps = withContext(Dispatchers.IO) {
                        SystemOptimizer.readRealFpsSample(
                            preferredPkg = targetPkg.ifEmpty { null },
                            knownForegroundPkg = fgPkg
                        )
                    }
                    lastCpuC = withContext(Dispatchers.IO) { SystemOptimizer.getCpuTemperature() }
                } else {
                    lastFps = null
                    lastCpuC = -1f
                }

                // Standart canlı telemetri: Pil, Watt, RAM, Termal
                lastBattery = SystemOptimizer.getBatteryPowerInfo(this@GameOverlayService)
                lastRam = SystemOptimizer.getRamInfo(this@GameOverlayService)
                lastThermal = SystemOptimizer.getThermalSnapshot(this@GameOverlayService)

                // Termal Otomatik Koruma Sigortası
                val isOverheating = lastBattery.tempC >= 44.0f || lastCpuC >= 88.0f || lastThermal.statusCode >= 3
                if (isOverheating && fixedPerfActive && !thermalProtectionTriggered) {
                    thermalProtectionTriggered = true
                    withContext(Dispatchers.IO) {
                        SystemOptimizer.disableFixedPerformanceModeOnly()
                    }
                }

                renderHud()

                // Oyundan Çıkınca Otomatik Sıfırlama (~4-5 saniye içinde tetiklenir)
                if (autoRestoreOnExit && shizukuOn && targetPkg.isNotEmpty() && fgPkg != null) {
                    if (fgPkg == targetPkg) {
                        gameSeenInForeground = true
                        outsideGameStreak = 0
                    } else if (gameSeenInForeground && fgPkg !in TRANSIENT_SYSTEM_PKGS) {
                        outsideGameStreak++
                        if (outsideGameStreak >= 2) {
                            withContext(Dispatchers.IO) {
                                SystemOptimizer.restoreOriginalSystemSettingsSync(this@GameOverlayService)
                            }
                            Toast.makeText(
                                applicationContext,
                                "Oyundan çıkıldı, tüm ayarlar otomatik sıfırlandı.",
                                Toast.LENGTH_LONG
                            ).show()
                            stopSelf()
                            break
                        }
                    }
                }

                tick++
                delay(2000)
            }
        }
    }

    private fun renderHud() {
        val tv = telemetryText ?: return

        val colorMuted = Color.parseColor("#94A3B8")
        val colorDot = Color.parseColor("#475569")
        val colorWhite = Color.parseColor("#F1F5F9")
        val colorCyan = Color.parseColor("#00E5FF")
        val colorGreen = Color.parseColor("#00E676")
        val colorAmber = Color.parseColor("#FFB300")
        val colorRed = Color.parseColor("#FF5252")

        val isHot = lastBattery.tempC >= 44.0f || lastCpuC >= 88.0f || lastThermal.statusCode >= 3
        val isWarm = !isHot && (lastBattery.tempC >= 41.0f || lastCpuC >= 80.0f || lastThermal.statusCode == 2)

        val tempColor = when {
            isHot -> colorRed
            isWarm -> colorAmber
            else -> colorWhite
        }

        val borderColor = when {
            isHot -> Color.parseColor("#CCFF5252")
            isWarm -> Color.parseColor("#88FFB300")
            else -> Color.parseColor("#4800E5FF")
        }

        val strokePx = dp(1f).coerceAtLeast(1)
        hudBg?.setStroke(strokePx, borderColor)

        val sb = SpannableStringBuilder()
        val fps = lastFps
        val tempStr = String.format(Locale.US, "%.1f°", lastBattery.tempC)

        if (!detailedMode) {
            // PERF Z MİNİMALİST MOD: Sadece FPS ve Sıcaklık
            hudLayout?.setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            tv.textSize = 11f

            if (fps != null) {
                val fpsColor = when {
                    fps.avgFps >= 50 -> colorGreen
                    fps.avgFps >= 30 -> colorAmber
                    else -> colorRed
                }
                sb.appendColored("${fps.avgFps}", fpsColor)
                sb.appendColored(" FPS", colorMuted)
                sb.appendColored("  •  ", colorDot)
                sb.appendColored(tempStr, tempColor)
            } else if (lastCpuC > 0f) {
                sb.appendColored("CPU ", colorMuted)
                sb.appendColored("${lastCpuC.roundToInt()}°", if (lastCpuC >= 85f) colorRed else colorCyan)
                sb.appendColored("  •  ", colorDot)
                sb.appendColored(tempStr, tempColor)
            } else {
                sb.appendColored(tempStr, tempColor)
            }
        } else {
            // DOKUNUNCA AÇILAN KOMPAKT DETAY KARTI (2 ince satır, görüntüyü bozmaz)
            hudLayout?.setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            tv.textSize = 10.5f

            // Satır 1: FPS (varsa) + Ping/Jitter + RAM
            var row1HasContent = false
            if (fps != null) {
                val fpsColor = when {
                    fps.avgFps >= 50 -> colorGreen
                    fps.avgFps >= 30 -> colorAmber
                    else -> colorRed
                }
                sb.appendColored("${fps.avgFps}", fpsColor)
                sb.appendColored(" FPS", colorMuted)
                sb.appendColored(" (1% ${fps.low1PercentFps})", colorMuted)
                row1HasContent = true
            }

            if (lastPingMs >= 0) {
                if (row1HasContent) sb.appendColored("  •  ", colorDot)
                val pingColor = when {
                    lastPingMs <= 55 -> colorCyan
                    lastPingMs <= 100 -> colorAmber
                    else -> colorRed
                }
                sb.appendColored("${lastPingMs}ms", pingColor)
                sb.appendColored(" ±$lastJitterMs", colorMuted)
                row1HasContent = true
            }

            val ramGb = String.format(Locale.US, "%.1fG", lastRam.availMb / 1024f)
            if (row1HasContent) sb.appendColored("  •  ", colorDot)
            sb.appendColored("RAM ", colorMuted)
            sb.appendColored(ramGb, colorWhite)

            // Satır 2: CPU + Pil + Güç (W) + Termal Koruma
            sb.append("\n")
            var row2HasContent = false
            if (lastCpuC > 0f) {
                sb.appendColored("CPU ", colorMuted)
                sb.appendColored("${lastCpuC.roundToInt()}°", if (lastCpuC >= 85f) colorRed else colorCyan)
                row2HasContent = true
            }

            if (row2HasContent) sb.appendColored("  •  ", colorDot)
            sb.appendColored("PİL ", colorMuted)
            sb.appendColored(tempStr, tempColor)

            lastBattery.watts?.let { w ->
                sb.appendColored("  •  ", colorDot)
                sb.appendColored("${w}W", colorWhite)
            }

            if (thermalProtectionTriggered) {
                sb.appendColored("  •  ", colorDot)
                sb.appendColored("KORUMA", colorRed)
            } else {
                lastThermal.headroomPercent?.let { pct ->
                    sb.appendColored("  •  ", colorDot)
                    sb.appendColored("YÜK %$pct", if (pct >= 90) colorRed else colorMuted)
                }
            }
        }

        tv.text = sb
    }

    private fun SpannableStringBuilder.appendColored(text: String, colorInt: Int) {
        val start = length
        append(text)
        setSpan(ForegroundColorSpan(colorInt), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private suspend fun updatePingStats() = withContext(Dispatchers.IO) {
        val ms = try {
            val start = System.nanoTime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress("1.1.1.1", 443), 1200)
            }
            ((System.nanoTime() - start) / 1_000_000L).toInt()
        } catch (_: Exception) {
            -1
        }

        if (ms >= 0) {
            lastPingMs = ms
            if (recentPings.size >= 5) recentPings.removeFirst()
            recentPings.addLast(ms)
            if (recentPings.size >= 2) {
                var diffSum = 0
                for (i in 1 until recentPings.size) {
                    diffSum += abs(recentPings[i] - recentPings[i - 1])
                }
                lastJitterMs = diffSum / (recentPings.size - 1)
            }
        } else {
            lastPingMs = -1
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        telemetryJob?.cancel()
        serviceScope.cancel()
        updateWifiLock(false)
        removeCrosshairSafely()
        hudLayout?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        hudLayout = null
    }

    private class CrosshairView(context: Context, private val style: Int) : View(context) {
        private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC000000")
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 2.8f
        }
        private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF00E5FF")
            style = Paint.Style.FILL
        }
        private val dotOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC000000")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val gap = 6f
            val arm = 15f

            when (style) {
                1 -> {
                    canvas.drawCircle(cx, cy, 5.2f, dotOutlinePaint)
                    canvas.drawCircle(cx, cy, 3.2f, dotFillPaint)
                }
                2 -> {
                    canvas.drawCircle(cx, cy, 13f, outlinePaint)
                    canvas.drawCircle(cx, cy, 13f, corePaint)
                    canvas.drawCircle(cx, cy, 3.8f, dotOutlinePaint)
                    canvas.drawCircle(cx, cy, 2.2f, dotFillPaint)
                }
                else -> {
                    drawCross(canvas, cx, cy, gap, arm, outlinePaint)
                    drawCross(canvas, cx, cy, gap, arm, corePaint)
                    canvas.drawCircle(cx, cy, 2.2f, dotFillPaint)
                }
            }
        }

        private fun drawCross(canvas: Canvas, cx: Float, cy: Float, gap: Float, arm: Float, paint: Paint) {
            canvas.drawLine(cx - arm, cy, cx - gap, cy, paint)
            canvas.drawLine(cx + gap, cy, cx + arm, cy, paint)
            canvas.drawLine(cx, cy - arm, cx, cy - gap, paint)
            canvas.drawLine(cx, cy + gap, cx, cy + arm, paint)
        }
    }
}
