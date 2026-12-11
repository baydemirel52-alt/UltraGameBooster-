package com.selim.ultragameengine

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class GameAppInfo(
    val name: String,
    val packageName: String,
    val isDetectedGame: Boolean = true
)

data class GameProfile(
    val packageName: String,
    val resolutionScale: Float = 1.0f,
    val targetHz: Int = 120,
    val enableDnd: Boolean = true,
    val lowLatencyWifi: Boolean = true,
    val fixedPerformanceMode: Boolean = false,
    val cleanBackgroundApps: Boolean = true,
    val disableBlurAndHeadsUp: Boolean = true,
    val enableFastDns: Boolean = false,
    val autoRestoreOnExit: Boolean = true,
    val enableCrosshair: Boolean = false,
    val crosshairStyle: Int = 0
)

data class FpsSample(
    val avgFps: Int,
    val low1PercentFps: Int
)

data class ThermalSnapshot(
    val statusCode: Int,
    val statusLabel: String,
    val headroomPercent: Int?
)

data class BatteryPowerInfo(
    val tempC: Float,
    val watts: Float?,
    val levelPercent: Int
)

data class RamInfo(
    val availMb: Long,
    val totalMb: Long
)

object SystemOptimizer {
    private const val PREFS_NAME = "ultra_engine_prefs"
    private const val KEY_ORIG_WIDTH = "orig_width"
    private const val KEY_ORIG_HEIGHT = "orig_height"
    private const val KEY_ORIG_DENSITY = "orig_density"
    private const val KEY_IS_MODIFIED = "is_display_modified"
    private const val KEY_USED_WM_SIZE = "used_wm_size"
    private const val KEY_LAST_GAME_PKG = "last_game_pkg"
    private const val KEY_ORIG_PEAK_HZ = "orig_peak_hz"
    private const val KEY_ORIG_MIN_HZ = "orig_min_hz"
    private const val KEY_ORIG_HEADS_UP = "orig_heads_up"
    private const val KEY_ORIG_DNS_MODE = "orig_dns_mode"
    private const val KEY_ORIG_DNS_SPEC = "orig_dns_spec"
    private const val KEY_ORIG_DND_FILTER = "orig_dnd_filter"
    private const val KEY_MODIFIED_BLUR = "modified_blur"
    private const val KEY_MODIFIED_DNS = "modified_dns"
    private const val KEY_MODIFIED_FIXED_PERF = "modified_fixed_perf"

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
    private val RESUMED_PKG_REGEX = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")

    @Volatile
    private var cachedCpuZonePaths: List<String>? = null

    @Volatile
    private var cachedSurfaceLayer: String? = null

    @Volatile
    private var lastSurfaceLayerPkg: String? = null

    @Volatile
    private var lastFpsFrameTimestampNs: Long = 0L

    @Volatile
    private var fpsStaleCount: Int = 0

    @Volatile
    private var lastHeadroomQueryMs: Long = 0L

    @Volatile
    private var cachedHeadroomPercent: Int? = null

    private val shizukuNewProcessMethod: Method? by lazy {
        try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply {
                isAccessible = true
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deadlock ve sonsuz bekleme korumalı Shizuku kabuk komutu.
     * stderr akışı stdout'a yönlendirilir ve timeout aşılırsa süreç zorla sonlandırılır.
     */
    fun runShizukuCommand(cmd: String, timeoutMs: Long = 4000L): String {
        if (!isShizukuReady()) return ""
        return try {
            val method = shizukuNewProcessMethod ?: return ""
            val process = method.invoke(null, arrayOf("sh", "-c", "($cmd) 2>&1"), null, null) as? Process
                ?: return ""

            val outputBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        outputBuilder.append(reader.readText())
                    }
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            readerThread.join(400)
            outputBuilder.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    fun backupOriginalDisplay(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_ORIG_WIDTH, 0) != 0) return

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        val densityDpi: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
            densityDpi = context.resources.configuration.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            rawW = metrics.widthPixels
            rawH = metrics.heightPixels
            densityDpi = metrics.densityDpi
        }

        // Telefon yatay tutulsa bile her zaman dikey (kısa x uzun) olarak kaydet
        val portraitW = min(rawW, rawH)
        val portraitH = max(rawW, rawH)

        if (portraitW > 0 && portraitH > 0) {
            prefs.edit()
                .putInt(KEY_ORIG_WIDTH, portraitW)
                .putInt(KEY_ORIG_HEIGHT, portraitH)
                .putInt(KEY_ORIG_DENSITY, densityDpi)
                .apply()
        }
    }

    private fun backupSystemSettingsBeforeModify(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_IS_MODIFIED, false)) return

        val editor = prefs.edit()
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                editor.putInt(KEY_ORIG_DND_FILTER, nm.currentInterruptionFilter)
            }
        } catch (_: Exception) {
        }

        if (isShizukuReady()) {
            editor.putString(KEY_ORIG_PEAK_HZ, runShizukuCommand("settings get system peak_refresh_rate"))
            editor.putString(KEY_ORIG_MIN_HZ, runShizukuCommand("settings get system min_refresh_rate"))
            editor.putString(KEY_ORIG_HEADS_UP, runShizukuCommand("settings get global heads_up_notifications_enabled"))
            editor.putString(KEY_ORIG_DNS_MODE, runShizukuCommand("settings get global private_dns_mode"))
            editor.putString(KEY_ORIG_DNS_SPEC, runShizukuCommand("settings get global private_dns_specifier"))
        }
        editor.apply()
    }

    fun installCrashSafetyRestore(context: Context) {
        val appContext = context.applicationContext
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_IS_MODIFIED, false)) {
                val t = Thread {
                    try {
                        restoreOriginalSystemSettingsSync(appContext, fastMode = true)
                    } catch (_: Exception) {
                    }
                }
                t.start()
                try {
                    t.join(1500)
                } catch (_: Exception) {
                }
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    suspend fun applyOptimizationProfile(context: Context, profile: GameProfile): String = withContext(Dispatchers.IO) {
        backupOriginalDisplay(context)
        backupSystemSettingsBeforeModify(context)
        resetFpsMonitor()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val logs = mutableListOf<String>()
        val safePkg = if (SAFE_PKG_REGEX.matches(profile.packageName)) profile.packageName else ""

        // 1. STANDART MOD: Rahatsız Etmeyin (DND)
        if (profile.enableDnd) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.isNotificationPolicyAccessGranted) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    logs.add("DND: Oyun içi bildirimler susturuldu.")
                } else {
                    logs.add("DND: İzin verilmediği için atlandı.")
                }
            } catch (_: Exception) {
            }
        }

        // Wi-Fi Low-Latency kilidi GameOverlayService tarafından Foreground ömrü boyunca tutulur
        if (profile.lowLatencyWifi) {
            logs.add("Ağ: Düşük gecikmeli Wi-Fi donanım kilidi HUD servisiyle aktif.")
        }

        // 2. SHIZUKU ULTRA MOD
        if (isShizukuReady()) {
            val editor = prefs.edit()
            editor.putBoolean(KEY_IS_MODIFIED, true)
            if (safePkg.isNotEmpty()) {
                editor.putString(KEY_LAST_GAME_PKG, safePkg)
            }

            // 2A. Gerçek Arka Plan RAM Temizliği (am kill-all)
            if (profile.cleanBackgroundApps) {
                val beforeMb = getRamInfo(context).availMb
                runShizukuCommand("am kill-all")
                val afterMb = getRamInfo(context).availMb
                val gained = max(0L, afterMb - beforeMb)
                logs.add("RAM: Arka plan süreçleri temizlendi (+$gained MB açıldı, Boş: ${afterMb} MB).")
            }

            // 2B. Sürüm Duyarlı Oyun Ölçekleme & GameManager (Çift ölçekleme YOK)
            val scaleStr = String.format(Locale.US, "%.2f", profile.resolutionScale.coerceIn(0.60f, 1.0f))
            val useScale = profile.resolutionScale < 0.99f

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && safePkg.isNotEmpty()) {
                // Android 14+
                runShizukuCommand("cmd game mode performance $safePkg")
                val setCmd = buildString {
                    append("cmd game set --mode performance")
                    if (useScale) append(" --downscale $scaleStr")
                    append(" --fps ${profile.targetHz}")
                    append(" $safePkg")
                }
                runShizukuCommand(setCmd)
                logs.add("Game API (A14+): Performans modu" + (if (useScale) ", %${(profile.resolutionScale * 100).roundToInt()} ölçek" else "") + ", ${profile.targetHz} FPS tavanı.")
            } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU && safePkg.isNotEmpty()) {
                // Android 13
                runShizukuCommand("cmd game mode performance $safePkg")
                val overlayVal = if (useScale) {
                    "mode=2,downscaleFactor=$scaleStr,fps=${profile.targetHz}"
                } else {
                    "mode=2,fps=${profile.targetHz}"
                }
                runShizukuCommand("device_config put game_overlay $safePkg $overlayVal")
                logs.add("Game API (A13): Performans modu" + (if (useScale) ", %${(profile.resolutionScale * 100).roundToInt()} ölçek" else "") + ", ${profile.targetHz} FPS.")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && safePkg.isNotEmpty()) {
                // Android 12
                runShizukuCommand("cmd game mode performance $safePkg")
                if (useScale) {
                    runShizukuCommand("cmd game downscale $scaleStr $safePkg")
                }
                logs.add("Game API (A12): Performans modu" + (if (useScale) " ve %${(profile.resolutionScale * 100).roundToInt()} ölçek" else "") + " aktif.")
            } else if (useScale) {
                // Sadece Android 11 ve altı için güvenli wm size yedek yolu
                val origW = prefs.getInt(KEY_ORIG_WIDTH, 1080)
                val origH = prefs.getInt(KEY_ORIG_HEIGHT, 2400)
                val origDensity = prefs.getInt(KEY_ORIG_DENSITY, 0)
                val targetW = ((origW * profile.resolutionScale).roundToInt() / 8) * 8
                val targetH = (((targetW.toFloat() * origH / origW).roundToInt()) / 2) * 2
                if (targetW >= 480 && targetH >= 800) {
                    runShizukuCommand("wm size ${targetW}x${targetH}")
                    if (origDensity > 0 && origW > 0) {
                        val targetDensity = (origDensity.toFloat() * targetW / origW).roundToInt()
                        runShizukuCommand("wm density $targetDensity")
                    }
                    editor.putBoolean(KEY_USED_WM_SIZE, true)
                    logs.add("GPU Ölçekleme (Legacy): ${targetW}x${targetH} uygulandı.")
                }
            }

            // 2C. Ekran Yenileme Hızı (Hz) Kilidi
            val hzStr = String.format(Locale.US, "%.1f", profile.targetHz.toFloat())
            runShizukuCommand("settings put system peak_refresh_rate $hzStr")
            runShizukuCommand("settings put system min_refresh_rate $hzStr")
            logs.add("Ekran: ${profile.targetHz} Hz kilitlendi.")

            // 2D. Sabit Yüksek Performans Modu (Frekans düşüşünü azaltır)
            if (profile.fixedPerformanceMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runShizukuCommand("cmd power set-fixed-performance-mode-enabled true")
                editor.putBoolean(KEY_MODIFIED_FIXED_PERF, true)
                logs.add("CPU/GPU: Sabit performans modu aktif (44°C+ otomatik kapanır).")
            }

            // 2E. GPU Blur & Bildirim Şeridi (Heads-up) Kapatma
            if (profile.disableBlurAndHeadsUp) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runShizukuCommand("wm disable-blur 1")
                }
                runShizukuCommand("settings put global heads_up_notifications_enabled 0")
                editor.putBoolean(KEY_MODIFIED_BLUR, true)
                logs.add("Arayüz: Pencere bulanıklığı ve açılır bildirim şeritleri kapatıldı.")
            }

            // 2F. Hızlı Özel DNS (Cloudflare 1.1.1.1)
            if (profile.enableFastDns && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runShizukuCommand("settings put global private_dns_mode hostname")
                runShizukuCommand("settings put global private_dns_specifier one.one.one.one")
                editor.putBoolean(KEY_MODIFIED_DNS, true)
                logs.add("DNS: Cloudflare (one.one.one.one) Özel DNS aktif.")
            }

            editor.apply()
        } else {
            logs.add("Mod: Standart Mod aktif (Donanım ölçekleme/FPS/RAM için Shizuku bağlayın).")
        }

        logs.joinToString("\n")
    }

    /**
     * Tek seferlik ART derleme ve önbellek temizliği (oyun başlatmayı dondurmaması için ayrı çalışır).
     */
    suspend fun prepareGameMaintenance(packageName: String): String = withContext(Dispatchers.IO) {
        if (!isShizukuReady()) return@withContext "Bakım aracı için Shizuku bağlantısı gerekiyor."
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Geçersiz paket adı."

        runShizukuCommand("pm trim-caches 512M", timeoutMs = 8000L)
        val compileOut = runShizukuCommand("cmd package compile -m speed-profile $packageName", timeoutMs = 45_000L)
        if (compileOut.contains("Success", ignoreCase = true) || compileOut.isEmpty()) {
            "Hazırlık tamamlandı: Önbellek temizlendi ve '$packageName' ART profili optimize edildi."
        } else {
            "Önbellek temizlendi. ART sonucu: ${compileOut.take(120)}"
        }
    }

    suspend fun restoreOriginalSystemSettings(context: Context): String = withContext(Dispatchers.IO) {
        restoreOriginalSystemSettingsSync(context, fastMode = false)
    }

    fun restoreOriginalSystemSettingsSync(context: Context, fastMode: Boolean = false): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val timeout = if (fastMode) 1200L else 4000L

        // 1. DND'yi orijinal haline döndür
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                val origFilter = prefs.getInt(KEY_ORIG_DND_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
                nm.setInterruptionFilter(origFilter)
            }
        } catch (_: Exception) {
        }

        // 2. Shizuku ayarlarını tam olarak geri yükle
        if (isShizukuReady()) {
            val lastPkg = prefs.getString(KEY_LAST_GAME_PKG, "") ?: ""
            if (lastPkg.isNotEmpty() && SAFE_PKG_REGEX.matches(lastPkg)) {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                        runShizukuCommand("cmd game reset $lastPkg", timeout)
                        runShizukuCommand("cmd game mode standard $lastPkg", timeout)
                    }
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU -> {
                        runShizukuCommand("device_config delete game_overlay $lastPkg", timeout)
                        runShizukuCommand("cmd game mode standard $lastPkg", timeout)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        runShizukuCommand("cmd game downscale disable $lastPkg", timeout)
                        runShizukuCommand("cmd game mode standard $lastPkg", timeout)
                    }
                }
            }

            if (prefs.getBoolean(KEY_USED_WM_SIZE, false)) {
                runShizukuCommand("wm size reset", timeout)
                runShizukuCommand("wm density reset", timeout)
            }

            // Hz ayarlarını orijinal değerine (veya fabrika null durumuna) döndür
            restoreSetting("system", "peak_refresh_rate", prefs.getString(KEY_ORIG_PEAK_HZ, null), timeout)
            restoreSetting("system", "min_refresh_rate", prefs.getString(KEY_ORIG_MIN_HZ, null), timeout)

            if (prefs.getBoolean(KEY_MODIFIED_FIXED_PERF, false)) {
                runShizukuCommand("cmd power set-fixed-performance-mode-enabled false", timeout)
            }

            if (prefs.getBoolean(KEY_MODIFIED_BLUR, false)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runShizukuCommand("wm disable-blur 0", timeout)
                }
                val origHeadsUp = prefs.getString(KEY_ORIG_HEADS_UP, "1")
                restoreSetting("global", "heads_up_notifications_enabled", origHeadsUp ?: "1", timeout)
            }

            if (prefs.getBoolean(KEY_MODIFIED_DNS, false)) {
                restoreSetting("global", "private_dns_mode", prefs.getString(KEY_ORIG_DNS_MODE, null), timeout)
                restoreSetting("global", "private_dns_specifier", prefs.getString(KEY_ORIG_DNS_SPEC, null), timeout)
            }

            clearModifiedFlags(context)
            resetFpsMonitor()
            return "Tüm oyun ölçekleme, Hz, DNS, performans ve bildirim ayarları orijinal haline döndürüldü."
        }

        clearModifiedFlags(context)
        return "Standart bildirim ve HUD ayarları sıfırlandı."
    }

    fun disableFixedPerformanceModeOnly() {
        if (!isShizukuReady()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runShizukuCommand("cmd power set-fixed-performance-mode-enabled false", timeoutMs = 2000L)
        }
    }

    fun clearModifiedFlags(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_IS_MODIFIED, false)
            .putBoolean(KEY_USED_WM_SIZE, false)
            .putBoolean(KEY_MODIFIED_BLUR, false)
            .putBoolean(KEY_MODIFIED_DNS, false)
            .putBoolean(KEY_MODIFIED_FIXED_PERF, false)
            .apply()
    }

    private fun restoreSetting(namespace: String, key: String, origVal: String?, timeout: Long) {
        val cleaned = origVal?.trim()
        if (cleaned.isNullOrEmpty() || cleaned.equals("null", ignoreCase = true)) {
            runShizukuCommand("settings delete $namespace $key", timeout)
        } else if (SAFE_PKG_REGEX.matches(cleaned) || cleaned.matches(Regex("^[0-9.a-zA-Z_-]+$"))) {
            runShizukuCommand("settings put $namespace $key $cleaned", timeout)
        } else {
            runShizukuCommand("settings delete $namespace $key", timeout)
        }
    }

    // --- TELEMETRİ: Pil, Güç (Watt), RAM, Termal Tahmin ---
    fun getBatteryPowerInfo(context: Context): BatteryPowerInfo {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val levelPercent = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        var watts: Float? = null
        try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val rawCurrent = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
            if (rawCurrent != Int.MIN_VALUE && rawCurrent != 0) {
                val absRaw = abs(rawCurrent.toLong())
                // Standart HAL mikroamper (µA), bazı cihazlar miliamper (mA) döner
                val ma = if (absRaw > 15_000L) absRaw / 1000f else absRaw.toFloat()
                val volts = if (voltageMv in 2500..12000) voltageMv / 1000f else 3.85f
                val w = (ma * volts) / 1000f
                if (w in 0.2f..45.0f) {
                    watts = (w * 10f).roundToInt() / 10f
                }
            }
        } catch (_: Exception) {
        }

        return BatteryPowerInfo(tempC = tempC, watts = watts, levelPercent = levelPercent)
    }

    fun getRamInfo(context: Context): RamInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return RamInfo(
            availMb = info.availMem / (1024L * 1024L),
            totalMb = info.totalMem / (1024L * 1024L)
        )
    }

    fun getThermalSnapshot(context: Context): ThermalSnapshot {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val statusCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pm.currentThermalStatus
        } else {
            0
        }

        val label = when (statusCode) {
            0 -> "SERİN"
            1 -> "ILIK"
            2 -> "ISINIYOR"
            3 -> "SICAK"
            4 -> "KRİTİK"
            else -> "ACİL"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val now = System.currentTimeMillis()
            // Android resmi hız sınırına uyum: en fazla 12 saniyede bir sorgula
            if (now - lastHeadroomQueryMs >= 12_000L) {
                lastHeadroomQueryMs = now
                try {
                    val h = pm.getThermalHeadroom(10)
                    if (!h.isNaN() && h >= 0f) {
                        cachedHeadroomPercent = (h * 100f).roundToInt().coerceIn(0, 150)
                    }
                } catch (_: Exception) {
                }
            }
        }

        return ThermalSnapshot(
            statusCode = statusCode,
            statusLabel = label,
            headroomPercent = cachedHeadroomPercent
        )
    }

    // --- TELEMETRİ (Shizuku): CPU Sıcaklığı, Gerçek FPS ve Ön Plan Tespiti ---
    fun getCpuTemperature(): Float {
        if (!isShizukuReady()) return -1f
        return try {
            val paths = cachedCpuZonePaths ?: resolveCpuThermalZonePaths()
            if (paths.isEmpty()) return -1f
            val maxC = runShizukuCommand("cat " + paths.joinToString(" ") + " 2>/dev/null", timeoutMs = 2000L)
                .lines()
                .mapNotNull { it.trim().toFloatOrNull() }
                .map { raw -> if (raw > 1000f) raw / 1000f else if (raw > 100f) raw / 10f else raw }
                .filter { it in 20f..120f }
                .maxOrNull() ?: return -1f
            (maxC * 10f).roundToInt() / 10f
        } catch (_: Exception) {
            -1f
        }
    }

    private fun resolveCpuThermalZonePaths(): List<String> {
        val zones = runShizukuCommand(
            "for z in /sys/class/thermal/thermal_zone*; do echo \"\$z \$(cat \$z/type 2>/dev/null)\"; done",
            timeoutMs = 3000L
        ).lines().mapNotNull { line ->
            val parts = line.trim().split(" ", limit = 2)
            if (parts.size == 2) parts[0] to parts[1].lowercase(Locale.US) else null
        }

        var cpuZones = zones.filter { (_, type) ->
            type.contains("cpu") || type.contains("soc") || type.contains("big") ||
                type.contains("little") || type == "mid" || type.contains("cluster")
        }
        if (cpuZones.isEmpty()) {
            cpuZones = zones.filter { (_, type) -> type.contains("tsens") }.take(8)
        }
        val paths = cpuZones.map { "${it.first}/temp" }
        cachedCpuZonePaths = paths
        return paths
    }

    fun getForegroundPackage(): String? {
        if (!isShizukuReady()) return null
        val out = runShizukuCommand(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -n 1",
            timeoutMs = 2000L
        )
        return RESUMED_PKG_REGEX.find(out)?.groupValues?.getOrNull(1)
    }

    fun resetFpsMonitor() {
        cachedSurfaceLayer = null
        lastSurfaceLayerPkg = null
        lastFpsFrameTimestampNs = 0L
        fpsStaleCount = 0
    }

    /**
     * SurfaceFlinger kare zaman damgalarından gerçek FPS ve %1 Low (drop) ölçümü.
     * Okuyamazsa sahte sayı üretmez, null döner.
     */
    fun readRealFpsSample(preferredPkg: String?): FpsSample? {
        if (!isShizukuReady()) return null
        val targetPkg = preferredPkg?.takeIf { it.isNotEmpty() } ?: getForegroundPackage() ?: return null
        if (!SAFE_PKG_REGEX.matches(targetPkg)) return null

        if (lastSurfaceLayerPkg != targetPkg) {
            cachedSurfaceLayer = null
            lastSurfaceLayerPkg = targetPkg
            lastFpsFrameTimestampNs = 0L
            fpsStaleCount = 0
        }

        val layer = cachedSurfaceLayer ?: resolveSurfaceLayerForPackage(targetPkg)?.also {
            cachedSurfaceLayer = it
        } ?: return null

        val safeLayer = layer.replace("'", "'\\''")
        val raw = runShizukuCommand("dumpsys SurfaceFlinger --latency '$safeLayer'", timeoutMs = 2000L)
        val lines = raw.lines()
        if (lines.size < 5) {
            cachedSurfaceLayer = null
            return null
        }

        val presentTimes = ArrayList<Long>(lines.size)
        for (i in 1 until lines.size) {
            val parts = lines[i].trim().split('\t', ' ')
            if (parts.size >= 2) {
                val actualNs = parts[1].toLongOrNull() ?: continue
                if (actualNs > 0L && actualNs != Long.MAX_VALUE) {
                    presentTimes.add(actualNs)
                }
            }
        }

        if (presentTimes.size < 4) {
            fpsStaleCount++
            if (fpsStaleCount >= 3) cachedSurfaceLayer = null
            return null
        }

        presentTimes.sort()
        val newest = presentTimes.last()
        if (newest == lastFpsFrameTimestampNs) {
            fpsStaleCount++
            if (fpsStaleCount >= 3) cachedSurfaceLayer = null
            return null
        }

        fpsStaleCount = 0
        lastFpsFrameTimestampNs = newest

        // Son 2 saniyelik pencerede gerçek kare aralıklarını al
        val windowStart = newest - 2_000_000_000L
        val recent = presentTimes.filter { it >= windowStart }
        if (recent.size < 3) return null

        val deltasMs = ArrayList<Double>(recent.size)
        for (i in 1 until recent.size) {
            val dtMs = (recent[i] - recent[i - 1]) / 1_000_000.0
            if (dtMs in 2.0..500.0) {
                deltasMs.add(dtMs)
            }
        }
        if (deltasMs.isEmpty()) return null

        val avgDt = deltasMs.average()
        if (avgDt <= 0.0) return null
        val avgFps = (1000.0 / avgDt).roundToInt().coerceIn(1, 240)

        // En yavaş karelerden %1 Low hesabı
        deltasMs.sortDescending()
        val worstCount = max(1, (deltasMs.size * 0.05).roundToInt())
        val worstAvgDt = deltasMs.take(worstCount).average()
        val lowFps = if (worstAvgDt > 0.0) {
            (1000.0 / worstAvgDt).roundToInt().coerceIn(1, avgFps)
        } else {
            avgFps
        }

        return FpsSample(avgFps = avgFps, low1PercentFps = lowFps)
    }

    private fun resolveSurfaceLayerForPackage(pkg: String): String? {
        val listOut = runShizukuCommand("dumpsys SurfaceFlinger --list", timeoutMs = 2000L)
        if (listOut.isEmpty()) return null

        val matching = listOut.lines()
            .map { it.trim() }
            .filter {
                it.contains(pkg) &&
                    !it.contains("GameOverlayService") &&
                    !it.contains("Splash Screen") &&
                    !it.contains("SnapshotStartingWindow")
            }

        if (matching.isEmpty()) return null

        return matching.firstOrNull { it.contains("SurfaceView[") && it.contains("BLAST") }
            ?: matching.firstOrNull { it.contains("SurfaceView[") }
            ?: matching.firstOrNull { it.contains("BLAST") }
            ?: matching.firstOrNull()
    }

    // --- OYUN TARAMA (Android 11-15 Launcher Uyumlu, Sınırsız) ---
    fun getInstalledGames(context: Context, includeAllLaunchable: Boolean = false): List<GameAppInfo> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(mainIntent, 0)
        }

        val gameKeywords = listOf(
            "tencent", "pubg", "dts.freefire", "activision", "riotgames",
            "mihoyo", "hoyoverse", "genshin", "mobile.legends", "supercell",
            "roblox", "ea.game", "gameloft", "epicgames", "mojang", "minecraft",
            "axlebolt", "standoff", "netease", "konami", "carx", "garena",
            "miniclip", "krafton", "proxima", "wargaming", "zynga", "bandainamco"
        )

        val seenPackages = HashSet<String>()
        val results = mutableListOf<GameAppInfo>()

        for (ri in resolveInfos) {
            val appInfo = ri.activityInfo?.applicationInfo ?: continue
            val pkg = appInfo.packageName
            if (!seenPackages.add(pkg)) continue
            if (pkg == context.packageName || pkg == "moe.shizuku.privileged.api") continue

            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isGameCategory = appInfo.category == ApplicationInfo.CATEGORY_GAME
            @Suppress("DEPRECATION")
            val isLegacyGame = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            val pkgLower = pkg.lowercase(Locale.US)
            val matchesKeyword = gameKeywords.any { pkgLower.contains(it) }
            val isDetectedGame = (!isSystem && (isGameCategory || isLegacyGame || matchesKeyword)) || matchesKeyword

            if (isDetectedGame || (includeAllLaunchable && !isSystem)) {
                val label = ri.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                results.add(GameAppInfo(name = label, packageName = pkg, isDetectedGame = isDetectedGame))
            }
        }

        return results.sortedWith(compareByDescending<GameAppInfo> { it.isDetectedGame }.thenBy { it.name.lowercase(Locale.getDefault()) })
    }

    // --- PROFİL KAYIT / YÜKLEME ---
    fun saveProfile(context: Context, profile: GameProfile) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val p = profile.packageName
        prefs.edit()
            .putFloat("${p}_scale", profile.resolutionScale)
            .putInt("${p}_hz", profile.targetHz)
            .putBoolean("${p}_dnd", profile.enableDnd)
            .putBoolean("${p}_wifi", profile.lowLatencyWifi)
            .putBoolean("${p}_fixed_perf", profile.fixedPerformanceMode)
            .putBoolean("${p}_clean_bg", profile.cleanBackgroundApps)
            .putBoolean("${p}_blur_hu", profile.disableBlurAndHeadsUp)
            .putBoolean("${p}_fast_dns", profile.enableFastDns)
            .putBoolean("${p}_auto_exit", profile.autoRestoreOnExit)
            .putBoolean("${p}_crosshair", profile.enableCrosshair)
            .putInt("${p}_crosshair_style", profile.crosshairStyle)
            .apply()
    }

    fun loadProfile(context: Context, packageName: String): GameProfile {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return GameProfile(
            packageName = packageName,
            resolutionScale = prefs.getFloat("${packageName}_scale", 1.0f),
            targetHz = prefs.getInt("${packageName}_hz", 120),
            enableDnd = prefs.getBoolean("${packageName}_dnd", true),
            lowLatencyWifi = prefs.getBoolean("${packageName}_wifi", true),
            fixedPerformanceMode = prefs.getBoolean("${packageName}_fixed_perf", false),
            cleanBackgroundApps = prefs.getBoolean("${packageName}_clean_bg", true),
            disableBlurAndHeadsUp = prefs.getBoolean("${packageName}_blur_hu", true),
            enableFastDns = prefs.getBoolean("${packageName}_fast_dns", false),
            autoRestoreOnExit = prefs.getBoolean("${packageName}_auto_exit", true),
            enableCrosshair = prefs.getBoolean("${packageName}_crosshair", false),
            crosshairStyle = prefs.getInt("${packageName}_crosshair_style", 0)
        )
    }
}
