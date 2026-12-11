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
import android.graphics.drawable.GradientDrawable
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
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
    private var detailedMode: Boolean = true

    private val recentPings = ArrayDeque<Int>(5)
    private var lastPingMs: Int = -1
    private var lastJitterMs: Int = 0
    private var pingFailCount: Int = 0
    private var pingTotalCount: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        // Android 8+ kuralı: startForegroundService sonrası derhal startForeground çağrılmalı
        startForegroundWithEmergencyAction()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        createDraggableTelemetryHud()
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

            val lowLatencyWifi = intent.getBooleanExtra(EXTRA_LOW_LATENCY_WIFI, true)
            updateWifiLock(lowLatencyWifi)

            val enableCrosshair = intent.getBooleanExtra(EXTRA_ENABLE_CROSSHAIR, false)
            val crosshairStyle = intent.getIntExtra(EXTRA_CROSSHAIR_STYLE, 0)
            updateCrosshairOverlay(enableCrosshair, crosshairStyle)
        }

        if (hudLayout == null) {
            createDraggableTelemetryHud()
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
            .setContentText("HUD çalışıyor (Dokun: Mini/Detaylı). Çıkışta sıfırlayabilirsiniz.")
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

    @SuppressLint("ClickableViewAccessibility")
    private fun createDraggableTelemetryHud() {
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
            x = 28
            y = 90
        }

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#D40A0E17"))
            cornerRadius = 22f
            setStroke(2, Color.parseColor("#00E5FF"))
        }
        hudBg = bg

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 12)
            background = bg
        }

        telemetryText = TextView(this).apply {
            text = "ULTRA HUD | Ölçülüyor..."
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 11.5f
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
                    if (moved < 18f && System.currentTimeMillis() - downTime < 260L) {
                        detailedMode = !detailedMode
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
            var lastFps: FpsSample? = null
            var lastCpuC = -1f

            while (isActive) {
                val shizukuOn = SystemOptimizer.isShizukuReady()

                // Ping + Jitter her 2 döngüde bir (~4 sn) ölçülür: radyo/pil dostu
                if (tick % 2 == 0) {
                    updatePingStats()
                }

                // Shizuku canlı FPS & CPU sıcaklığı
                if (shizukuOn) {
                    lastFps = withContext(Dispatchers.IO) {
                        SystemOptimizer.readRealFpsSample(targetPkg.ifEmpty { null })
                    }
                    lastCpuC = withContext(Dispatchers.IO) {
                        SystemOptimizer.getCpuTemperature()
                    }
                } else {
                    lastFps = null
                    lastCpuC = -1f
                }

                // Standart canlı telemetri: Pil, Watt, RAM, Termal Darboğaz
                val battery = SystemOptimizer.getBatteryPowerInfo(this@GameOverlayService)
                val ram = SystemOptimizer.getRamInfo(this@GameOverlayService)
                val thermal = SystemOptimizer.getThermalSnapshot(this@GameOverlayService)

                // Termal Otomatik Koruma Sigortası
                val isOverheating = battery.tempC >= 44.0f || lastCpuC >= 88.0f || thermal.statusCode >= 3
                if (isOverheating && fixedPerfActive && !thermalProtectionTriggered) {
                    thermalProtectionTriggered = true
                    withContext(Dispatchers.IO) {
                        SystemOptimizer.disableFixedPerformanceModeOnly()
                    }
                }

                // HUD metnini güncelle
                val pingLabel = if (lastPingMs >= 0) "${lastPingMs}ms ±${lastJitterMs}" else "AĞ --"
                val fpsLabel = when {
                    lastFps != null -> if (detailedMode) {
                        "${lastFps.avgFps} FPS (1% ${lastFps.low1PercentFps})"
                    } else {
                        "${lastFps.avgFps} FPS"
                    }
                    shizukuOn -> "FPS --"
                    else -> null
                }

                val wattText = battery.watts?.let { " ${it}W" } ?: ""
                val ramGb = String.format(java.util.Locale.US, "%.1fG", ram.availMb / 1024f)
                val headroomText = thermal.headroomPercent?.let { " %$it" } ?: ""

                val hudText = if (detailedMode) {
                    val line1Parts = buildList {
                        fpsLabel?.let { add(it) }
                        add(pingLabel)
                        add("RAM $ramGb")
                    }
                    val line2Parts = buildList {
                        if (lastCpuC > 0f) add("CPU ${lastCpuC}°")
                        add("PİL ${battery.tempC}°$wattText")
                        add(if (thermalProtectionTriggered) "TERMAL KORUMA" else "${thermal.statusLabel}$headroomText")
                    }
                    line1Parts.joinToString(" | ") + "\n" + line2Parts.joinToString(" | ")
                } else {
                    val miniParts = buildList {
                        fpsLabel?.let { add(it) }
                        add(if (lastPingMs >= 0) "${lastPingMs}ms" else "--")
                        if (lastCpuC > 0f) add("C ${lastCpuC.roundToInt()}°")
                        add("P ${battery.tempC}°")
                    }
                    miniParts.joinToString(" | ")
                }

                telemetryText?.text = hudText
                val accentColor = when {
                    isOverheating -> Color.parseColor("#FF5252")
                    thermal.statusCode == 2 || battery.tempC >= 41.5f -> Color.parseColor("#FFB300")
                    else -> Color.parseColor("#00E5FF")
                }
                telemetryText?.setTextColor(accentColor)
                hudBg?.setStroke(2, accentColor)

                // Oyundan Çıkınca Otomatik Sıfırlama (Her ~6 sn kontrol)
                if (autoRestoreOnExit && shizukuOn && targetPkg.isNotEmpty() && tick % 3 == 2) {
                    val fgPkg = withContext(Dispatchers.IO) { SystemOptimizer.getForegroundPackage() }
                    if (fgPkg == targetPkg) {
                        gameSeenInForeground = true
                        outsideGameStreak = 0
                    } else if (gameSeenInForeground && fgPkg != null && fgPkg != packageName) {
                        outsideGameStreak++
                        if (outsideGameStreak >= 2) {
                            withContext(Dispatchers.IO) {
                                SystemOptimizer.restoreOriginalSystemSettingsSync(this@GameOverlayService)
                            }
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

    private suspend fun updatePingStats() = withContext(Dispatchers.IO) {
        pingTotalCount++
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
            pingFailCount++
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
                    // Sadece Nokta
                    canvas.drawCircle(cx, cy, 5.2f, dotOutlinePaint)
                    canvas.drawCircle(cx, cy, 3.2f, dotFillPaint)
                }
                2 -> {
                    // Halka + Nokta
                    canvas.drawCircle(cx, cy, 13f, outlinePaint)
                    canvas.drawCircle(cx, cy, 13f, corePaint)
                    canvas.drawCircle(cx, cy, 3.8f, dotOutlinePaint)
                    canvas.drawCircle(cx, cy, 2.2f, dotFillPaint)
                }
                else -> {
                    // Klasik Artı Nişangah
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
