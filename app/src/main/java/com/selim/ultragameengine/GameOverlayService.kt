package com.selim.ultragameengine

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.DisplayMetrics
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowManager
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class GameOverlayService : Service() {

    companion object {
        const val EXTRA_GAME_PACKAGE = "extra_game_package"

        // Sabit FPS modu: ısıya göre Hz'i kademeli düşür/çıkar. Tavan Hz 0 ise cihazın en yüksek hızı.
        const val EXTRA_STABLE_FPS = "extra_stable_fps"
        const val EXTRA_TARGET_HZ = "extra_target_hz"

        // Telemetri döngüsü 1,5 sn'dir; pahalı okumalar daha seyrek yapılır (her Shizuku okuması yeni bir işlem açar).
        private const val SOC_READ_EVERY = 2   // ≈3 sn
        private const val PING_EVERY = 4       // ≈6 sn
        private const val USAGE_CHECK_EVERY = 10 // ≈15 sn

        // Isı kaydı belleği bu boyutu geçerse yeni satır eklenmez (≈90 dk).
        private const val MAX_LOG_CHARS = 400_000

        // Oyun ön planda görülmeden bu süre geçerse (açılamadı) ayarlar geri alınır.
        private const val GAME_NEVER_STARTED_TIMEOUT_MS = 40_000L

        // Oyun bu kadar ölçüm (x1.5 sn) üst üste ön planda değilse oyun kapandı sayılır.
        private const val AWAY_POLLS_BEFORE_RESET = 8

        private const val PREFS_NAME = "ultra_engine_prefs"
        private const val KEY_EXPANDED = "hud_expanded"

        private val COLOR_OK = Color.parseColor("#00E5FF")
        private val COLOR_HOT = Color.parseColor("#FF5252")
        private val COLOR_MOVE = Color.parseColor("#FFFFFF")
    }

    private class Telemetry(
        val pingMs: Int,
        val cpuC: Float,
        val gpuC: Float,
        val batC: Float,
        val thermal: Int,
        val headroom: Float,   // NaN = cihaz desteklemiyor
        val displayHz: Float   // ekranın şu an gerçekten çalıştığı Hz; okunamazsa -1
    )

    private var windowManager: WindowManager? = null
    private var hudView: TextView? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var telemetryJob: Job? = null
    private var gamePackage: String = ""
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var expanded = false
    private var movingNow = false
    private var lastTelemetry: Telemetry? = null
    private var lastRenderKey = ""

    // Samsung GOS şu an gerçekten durdurulmuş mu (düzenli doğrulanır)?
    private var gosActive = false
    private var severeWarned = false

    // Sabit FPS modu (ısı sürücüsü). null = kapalı.
    private var governor: ThermalGovernor? = null
    private var governorAuto = false // kullanıcı Hz'i "Otomatik" bıraktı: tavana dönünce kilit kaldırılır
    private var verifyAtMs = 0L      // inişten sonra Hz'in gerçekten düşüp düşmediğini doğrulama zamanı
    private var verifyHz = 0

    // Pahalı okumaların son değerleri (her döngüde yeniden okunmaz).
    private var lastPing = -1
    private var lastSoc = SocTemps(-1f, -1f)
    private var usageAccessCached = false

    // Isı kaydı: oyun bitince İndirilenler klasörüne CSV olarak yazılır.
    private val thermalLog = StringBuilder(
        "sn,cpu_C,gpu_C,pil_C,termal_durum,headroom,ekran_hz,hedef_hz,ping_ms,gos_kapali\n"
    )
    private var sessionStartMs = 0L
    private var logSaved = false

    // Sürükleme sırasında pencere güncellemelerini kare başına en fazla bire indirmek için.
    private var moveScheduled = false
    private var targetX = 0
    private var targetY = 0

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundWithEmergencyAction()
        createHud()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (hudView == null) {
            // Üstte gösterme izni yoksa HUD eklenemedi; servisi sessizce kapat.
            stopSelf()
            return START_NOT_STICKY
        }
        gamePackage = intent?.getStringExtra(EXTRA_GAME_PACKAGE).orEmpty()
        setupGovernor(
            enabled = intent?.getBooleanExtra(EXTRA_STABLE_FPS, false) == true,
            ceilingHz = intent?.getIntExtra(EXTRA_TARGET_HZ, 0) ?: 0
        )
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch { telemetryLoop() }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Ekran döndüyse o yönün kayıtlı konumunu yükle ve ekran içinde tut.
        val params = hudParams ?: return
        loadPosition(params)
        hudView?.post { applyPosition(params.x, params.y) }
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

        val resetIntent = Intent(this, EmergencyRestoreReceiver::class.java).apply {
            action = EmergencyRestoreReceiver.ACTION_EMERGENCY_RESET
        }
        val resetPendingIntent = PendingIntent.getBroadcast(
            this,
            101,
            resetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Ultra Game Engine Aktif")
            .setContentText("Canlı telemetri çalışıyor. Çıkışta ayarları sıfırlayabilirsiniz.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_revert,
                    "AYARLARI SIFIRLA & KAPAT",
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

    // ---------------------------------------------------------------------------------------
    // HUD: dokun = büyüt/küçült, basılı tut = sürükle, bırak = konumu sabitle
    // ---------------------------------------------------------------------------------------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun pillBackground(accent: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor("#E6080B12"))
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), accent)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createHud() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        // FLAG_HARDWARE_ACCELERATED: servisten eklenen pencereler bu bayrak olmadan yazılımla çizilir ve sürüklerken takılır.
        // FLAG_NOT_TOUCH_MODAL: HUD'un dışındaki dokunuşlar doğrudan oyuna gider.
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        loadPosition(params)
        expanded = prefs.getBoolean(KEY_EXPANDED, false)

        val view = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = pillBackground(COLOR_OK)
            alpha = 0.9f
            text = buildHudText(null)
        }

        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var lastRawX = 0f
        var lastRawY = 0f

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                toggleExpanded()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                movingNow = true
                startX = params.x
                startY = params.y
                downRawX = lastRawX
                downRawY = lastRawY
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                view.background = pillBackground(COLOR_MOVE)
                view.alpha = 1f
            }
        })

        view.setOnTouchListener { _, event ->
            lastRawX = event.rawX
            lastRawY = event.rawY
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (movingNow) {
                        requestMove(
                            startX + (event.rawX - downRawX).roundToInt(),
                            startY + (event.rawY - downRawY).roundToInt()
                        )
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (movingNow) {
                        movingNow = false
                        savePosition()
                        view.alpha = 0.9f
                        renderHud(force = true)
                    }
                }
            }
            true
        }

        try {
            wm.addView(view, params)
            hudView = view
            hudParams = params
        } catch (_: Exception) {
            // İzin geri alınmış olabilir; hudView null kalır ve onStartCommand servisi kapatır.
            hudView = null
        }
    }

    private fun toggleExpanded() {
        expanded = !expanded
        prefs.edit().putBoolean(KEY_EXPANDED, expanded).apply()
        renderHud(force = true, reclamp = true)
    }

    private fun buildHudText(t: Telemetry?): String {
        if (t == null) return if (expanded) "ULTRA HUD\nölçülüyor..." else "● ..."
        val ping = if (t.pingMs >= 0) "${t.pingMs}ms" else "--"
        val cpu = if (t.cpuC > 0f) "%.1f°".format(t.cpuC) else "--"
        val gpu = if (t.gpuC > 0f) "%.1f°".format(t.gpuC) else "--"
        val bat = "%.1f°".format(t.batC)
        val thermal = SystemOptimizer.thermalLabelFor(t.thermal)
        val hz = if (t.displayHz > 0f) "%.0f".format(t.displayHz) else "--"
        val gov = governor
        return if (expanded) {
            "PING   " + ping.padStart(7) + "\n" +
                "CPU    " + cpu.padStart(7) + "\n" +
                "GPU    " + gpu.padStart(7) + "\n" +
                "PİL    " + bat.padStart(7) + "\n" +
                "TERMAL " + thermal.padStart(7) + "\n" +
                "HZ     " + hz.padStart(7) +
                (if (gov != null) {
                    "\nHEDEF  " + (if (governorAuto && gov.currentHz >= gov.ceilingHz) "serbest" else "${gov.currentHz}Hz").padStart(7)
                } else "") +
                (if (gosActive) "\nGOS    " + "KAPALI".padStart(7) else "")
        } else {
            // Negatif (okunamadı) değerler maxOf'ta zaten elenir.
            val hottest = maxOf(t.batC, t.cpuC, t.gpuC)
            val hottestLabel = "%.0f°".format(hottest)
            "● " + ping.padStart(5) + " " + hottestLabel.padStart(4) + (if (gosActive) " G" else "")
        }
    }

    // Metni yalnızca değiştiyse günceller; sabit genişlikli yazı sayesinde pencere her ölçümde yeniden boyutlanmaz.
    private fun renderHud(force: Boolean = false, reclamp: Boolean = false) {
        val view = hudView ?: return
        val t = lastTelemetry
        val hot = t != null && (t.batC >= 43f || t.cpuC >= 85f || t.gpuC >= 85f || t.thermal >= 2)
        val accent = if (hot) COLOR_HOT else COLOR_OK
        val plain = buildHudText(t)
        val key = "$expanded|$hot|$plain"
        if (!force && key == lastRenderKey) return
        lastRenderKey = key

        val text = SpannableString(plain)
        if (!expanded) {
            text.setSpan(ForegroundColorSpan(accent), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        view.text = text
        if (!movingNow) view.background = pillBackground(accent)
        if (reclamp) {
            view.post { hudParams?.let { applyPosition(it.x, it.y) } }
        }
    }

    // Parmak hareketi kare hızından hızlı gelir; her harekette değil, her karede bir kez konumu güncelle.
    private fun requestMove(x: Int, y: Int) {
        targetX = x
        targetY = y
        if (moveScheduled) return
        moveScheduled = true
        hudView?.postOnAnimation {
            moveScheduled = false
            applyPosition(targetX, targetY)
        }
    }

    private fun applyPosition(x: Int, y: Int) {
        val params = hudParams ?: return
        val view = hudView ?: return
        val (screenW, screenH) = screenSize()
        val maxX = (screenW - view.width).coerceAtLeast(0)
        val maxY = (screenH - view.height).coerceAtLeast(0)
        params.x = x.coerceIn(0, maxX)
        params.y = y.coerceIn(0, maxY)
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val wm = windowManager ?: return Pair(Int.MAX_VALUE, Int.MAX_VALUE)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    // Oyunlar çoğunlukla yatay oynanır; konumu dikey ve yatay için ayrı sakla.
    private fun orientationSuffix(): String =
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "l" else "p"

    private fun loadPosition(params: WindowManager.LayoutParams) {
        val suffix = orientationSuffix()
        params.x = prefs.getInt("hud_x_$suffix", dp(24))
        params.y = prefs.getInt("hud_y_$suffix", dp(48))
    }

    private fun savePosition() {
        val params = hudParams ?: return
        val suffix = orientationSuffix()
        prefs.edit()
            .putInt("hud_x_$suffix", params.x)
            .putInt("hud_y_$suffix", params.y)
            .apply()
    }

    // ---------------------------------------------------------------------------------------
    // Telemetri + oyun kapanınca otomatik sıfırlama
    // ---------------------------------------------------------------------------------------

    // Tüm okumalar arka plan thread'inde yapılır; ana thread yalnızca metni günceller (sürükleme akıcı kalır).
    // Ping ve CPU/GPU sıcaklığı her döngüde değil, seyrek okunur (her Shizuku okuması yeni bir işlem açar).
    private suspend fun readTelemetry(loop: Int): Telemetry = withContext(Dispatchers.IO) {
        if (loop % PING_EVERY == 0) lastPing = measurePing()
        if (loop % SOC_READ_EVERY == 0) lastSoc = SystemOptimizer.getSocTemperatures()
        val bat = SystemOptimizer.getBatteryTemperature(this@GameOverlayService)
        val thermal = SystemOptimizer.getThermalStatus(this@GameOverlayService)
        val headroom = SystemOptimizer.getThermalHeadroom(this@GameOverlayService)
        val hz = SystemOptimizer.getCurrentRefreshRate(this@GameOverlayService)
        Telemetry(lastPing, lastSoc.cpuC, lastSoc.gpuC, bat, thermal, headroom, hz)
    }

    // ---------------------------------------------------------------------------------------
    // Sabit FPS modu: ısıya göre Hz basamağı (mantık ThermalGovernor'da)
    // ---------------------------------------------------------------------------------------

    private fun setupGovernor(enabled: Boolean, ceilingHz: Int) {
        governor = null
        verifyAtMs = 0L
        if (!enabled) return
        val levels = SystemOptimizer.getSupportedRefreshRates(this)
        if (!ThermalGovernor.hasRoomToStep(levels)) return
        val g = ThermalGovernor(levels, ceilingHz, ThermalGovernor.MIN_STABLE_HZ)
        if (!g.canStep) return
        governor = g
        governorAuto = ceilingHz <= 0
    }

    // 0 = serin, 1.0 = sistemin "ciddi kısma" eşiği. Üç kaynağın en kötüsü alınır: bazı cihazlar headroom vermez (NaN),
    // bazıları termal durumu geç günceller.
    private fun heatPressure(t: Telemetry): Float {
        val fromHeadroom = if (t.headroom.isNaN()) 0f else t.headroom
        val fromStatus = when {
            t.thermal >= PowerManager.THERMAL_STATUS_SEVERE -> 1f
            t.thermal == PowerManager.THERMAL_STATUS_MODERATE -> 0.9f
            t.thermal == PowerManager.THERMAL_STATUS_LIGHT -> 0.7f
            else -> 0f
        }
        // Tahmini sıcaklık eşiği (doğrulanmadı): 55 °C → 0, 80 °C → 1.0. Isı kaydındaki verilerle ayarlanabilir.
        val soc = maxOf(t.cpuC, t.gpuC)
        val fromTemp = if (soc > 0f) ((soc - 55f) / 25f).coerceAtLeast(0f) else 0f
        return maxOf(fromHeadroom, fromStatus, fromTemp)
    }

    private suspend fun runGovernor(tel: Telemetry, now: Long) {
        val g = governor ?: return

        // Önceki iniş gerçekten tuttu mu? Tutmadıysa bu cihaz Hz kilidini yok sayıyor: kendini kapat, kilidi bırak.
        if (verifyAtMs != 0L && now >= verifyAtMs) {
            verifyAtMs = 0L
            if (tel.displayHz > verifyHz + 3f) {
                governor = null
                withContext(Dispatchers.IO) { SystemOptimizer.releaseRefreshLock(this@GameOverlayService) }
                Toast.makeText(
                    this,
                    "Bu cihaz Hz kilidini yok sayıyor (istenen $verifyHz Hz, gerçek ${tel.displayHz.roundToInt()} Hz). " +
                        "Sabit FPS modu kapatıldı; oyun içi FPS ayarını düşürmeyi dene.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }

        val prevHz = g.currentHz
        val newHz = g.update(now, heatPressure(tel)) ?: return

        // "Otomatik" seçiliyken tavana dönünce kilidi tamamen bırak (sabit 120 Hz, adaptif moddan daha çok ısıtır).
        val backToFree = governorAuto && newHz >= g.ceilingHz
        val ok = withContext(Dispatchers.IO) {
            if (backToFree) {
                SystemOptimizer.releaseRefreshLock(this@GameOverlayService)
                true
            } else {
                SystemOptimizer.setRefreshLock(this@GameOverlayService, newHz)
            }
        }
        if (!ok) {
            governor = null
            Toast.makeText(this, "Hz kilidi uygulanamadı; Sabit FPS modu kapatıldı.", Toast.LENGTH_LONG).show()
            return
        }
        verifyHz = newHz
        verifyAtMs = if (!backToFree && newHz < prevHz) now + 4_000L else 0L
    }

    // ---------------------------------------------------------------------------------------
    // Isı kaydı (CSV): sorunun tam olarak ne zaman ve hangi sıcaklıkta başladığını görmek için
    // ---------------------------------------------------------------------------------------

    private fun appendLog(t: Telemetry, now: Long) {
        if (sessionStartMs == 0L) sessionStartMs = now
        if (thermalLog.length > MAX_LOG_CHARS) return
        fun f(x: Float): String = String.format(Locale.US, "%.1f", x)
        thermalLog
            .append((now - sessionStartMs) / 1000).append(',')
            .append(f(t.cpuC)).append(',')
            .append(f(t.gpuC)).append(',')
            .append(f(t.batC)).append(',')
            .append(t.thermal).append(',')
            .append(if (t.headroom.isNaN()) "NaN" else String.format(Locale.US, "%.2f", t.headroom)).append(',')
            .append(f(t.displayHz)).append(',')
            .append(governor?.currentHz ?: 0).append(',')
            .append(t.pingMs).append(',')
            .append(if (gosActive) 1 else 0).append('\n')
    }

    // Oyun bitince kaydı İndirilenler klasörüne yazar (Android 10+; izin gerekmez).
    private fun saveThermalLog() {
        if (logSaved) return
        logSaved = true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (thermalLog.count { it == '\n' } < 8) return // çok kısa oturum: kaydetmeye değmez
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "ultra_isi_kaydi_$stamp.csv")
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { it.write(thermalLog.toString().toByteArray()) }
            Toast.makeText(this, "Isı kaydı İndirilenler klasörüne kaydedildi.", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }

    private suspend fun telemetryLoop() {
        val startedAt = System.currentTimeMillis()
        var lastQuery = startedAt - 5_000L
        var currentForeground: String? = null
        var sawGame = false
        var awayPolls = 0
        var loopCount = 0

        while (serviceScope.isActive) {
            val now = System.currentTimeMillis()

            val tel = readTelemetry(loopCount)
            lastTelemetry = tel
            runGovernor(tel, now)
            appendLog(tel, now)

            // --- Samsung GOS durdurulduysa: ~30 sn'de bir hâlâ kapalı mı doğrula (bir izleyici servis
            //     geri açabiliyor). GOS yalnızca oyun kapanınca ya da ACİL SIFIRLA ile geri açılır;
            //     oyunun ortasında kendiliğinden açılmaz. "Ciddi" ısınmada yalnızca bir kez uyarırız. ---
            if (SystemOptimizer.isGosPaused(this@GameOverlayService)) {
                if (loopCount % 20 == 0) {
                    gosActive = withContext(Dispatchers.IO) {
                        SystemOptimizer.ensureGosPaused(this@GameOverlayService)
                    }
                }
                if (tel.thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
                    if (!severeWarned) {
                        severeWarned = true
                        Toast.makeText(
                            this@GameOverlayService,
                            "Cihaz çok ısındı (Ciddi). GOS kapalı; FPS çok düşerse oyuna ara ver.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    severeWarned = false
                }
            } else {
                gosActive = false
                severeWarned = false
            }
            renderHud()

            // --- Oyun kapanınca otomatik sıfırla (Kullanım erişimi izni gerekir) ---
            if (loopCount % USAGE_CHECK_EVERY == 0) {
                usageAccessCached = withContext(Dispatchers.IO) {
                    SystemOptimizer.hasUsageAccess(this@GameOverlayService)
                }
            }
            val canTrack = gamePackage.isNotEmpty() && usageAccessCached
            if (canTrack) {
                val foreground = withContext(Dispatchers.IO) {
                    queryLatestForegroundPackage(lastQuery - 1_000L, now)
                }
                lastQuery = now
                if (foreground != null) currentForeground = foreground

                if (currentForeground == gamePackage) {
                    sawGame = true
                    awayPolls = 0
                } else if (sawGame) {
                    awayPolls++
                }

                val gameNeverStarted = !sawGame && now - startedAt > GAME_NEVER_STARTED_TIMEOUT_MS
                if (gameNeverStarted || awayPolls >= AWAY_POLLS_BEFORE_RESET) {
                    withContext(Dispatchers.IO) {
                        SystemOptimizer.restoreOriginalSystemSettings(this@GameOverlayService)
                    }
                    Toast.makeText(
                        this@GameOverlayService,
                        "Oyun kapandı. Ayarlar eski haline döndü.",
                        Toast.LENGTH_LONG
                    ).show()
                    stopSelf()
                    return
                }
            }

            loopCount++
            delay(1500)
        }
    }

    // [begin, end] aralığında ön plana gelen son uygulamanın paket adı.
    @Suppress("DEPRECATION")
    private fun queryLatestForegroundPackage(begin: Long, end: Long): String? {
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val events = usm.queryEvents(begin, end) ?: return null
            val event = UsageEvents.Event()
            var latest: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                // MOVE_TO_FOREGROUND (=1), Android 10+ için ACTIVITY_RESUMED ile aynı değerdir.
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    latest = event.packageName
                }
            }
            latest
        } catch (_: Exception) {
            null
        }
    }

    // Google DNS'e TCP bağlantı süresi; ulaşılamazsa -1. Yalnızca arka plan thread'inden çağrılır.
    private fun measurePing(): Int {
        return try {
            val start = System.currentTimeMillis()
            Socket().use { socket ->
                socket.connect(InetSocketAddress("8.8.8.8", 53), 1000)
            }
            (System.currentTimeMillis() - start).toInt()
        } catch (_: Exception) {
            -1
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        saveThermalLog()
        serviceScope.cancel()
        try {
            hudView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        }
        hudView = null
    }
}
