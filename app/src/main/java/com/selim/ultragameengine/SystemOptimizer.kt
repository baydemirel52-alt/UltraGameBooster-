package com.selim.ultragameengine

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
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
    val disableSamsungGos: Boolean = false,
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

data class CmdResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false
) {
    val ok: Boolean
        get() = !timedOut && exitCode == 0 &&
            !output.contains("Exception", ignoreCase = true) &&
            !output.contains("Error:", ignoreCase = true) &&
            !output.contains("Unknown command", ignoreCase = true) &&
            !output.contains("Unsupported", ignoreCase = true) &&
            !output.contains("Failed", ignoreCase = true)
}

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
    private const val KEY_ORIG_REFRESH_MODE = "orig_refresh_mode"
    private const val KEY_ORIG_HEADS_UP = "orig_heads_up"
    private const val KEY_ORIG_DISABLE_BLUR = "orig_disable_blur"
    private const val KEY_ORIG_DNS_MODE = "orig_dns_mode"
    private const val KEY_ORIG_DNS_SPEC = "orig_dns_spec"
    private const val KEY_ORIG_DND_FILTER = "orig_dnd_filter"
    private const val KEY_ORIG_GAME_TEMP_CTRL = "orig_game_temp_ctrl"
    private const val KEY_MODIFIED_BLUR = "modified_blur"
    private const val KEY_MODIFIED_DNS = "modified_dns"
    private const val KEY_MODIFIED_FIXED_PERF = "modified_fixed_perf"
    private const val KEY_MODIFIED_SAMSUNG_GOS = "modified_samsung_gos"
    private const val KEY_DISABLED_GOS_PKGS = "disabled_gos_pkgs"

    // Game Booster (gametools) bilinçli olarak hariç tutulur; Bypass Charging bozulmaz
    private val SAMSUNG_GOS_PACKAGES = listOf(
        "com.samsung.android.game.gos",
        "com.sec.android.smartfpsadjuster"
    )

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
    private val USER_PKG_REGEX = Regex("\\bu\\d+\\s+([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
    private val RESUMED_PKG_REGEX = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
    private val THERMAL_SERVICE_CPU_REGEX = Regex("Temperature\\{mValue=([0-9.]+),\\s*mType=0\\b")

    @Volatile
    private var cachedCpuZonePaths: List<String>? = null

    @Volatile
    private var useThermalServiceFallback: Boolean = false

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

    fun isSamsungDevice(): Boolean {
        return Build.MANUFACTURER.equals("samsung", ignoreCase = true)
    }

    fun isShizukuReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Shizuku 13.1.5 uyumlu komut çalıştırıcı.
     * ShizukuRemoteProcess.exitValue() IllegalArgumentException fırlattığı için
     * Java'nın 2 parametreli waitFor(timeout, unit) metodu çağrılmaz.
     */
    fun runShizukuExec(cmd: String, timeoutMs: Long = 4000L): CmdResult {
        if (!isShizukuReady()) return CmdResult(-1, "Shizuku bağlı değil")
        return try {
            val method = shizukuNewProcessMethod ?: return CmdResult(-1, "newProcess erişilemedi")
            val process = method.invoke(null, arrayOf("sh", "-c", "($cmd) 2>&1"), null, null) as? Process
                ?: return CmdResult(-1, "Süreç başlatılamadı")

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

            var exitCode = -1
            val waiterThread = Thread {
                try {
                    exitCode = process.waitFor()
                } catch (_: Exception) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            waiterThread.join(timeoutMs)
            val timedOut = waiterThread.isAlive
            if (timedOut) {
                try {
                    process.destroy()
                } catch (_: Exception) {
                }
            }
            readerThread.join(500)
            CmdResult(exitCode = exitCode, output = outputBuilder.toString().trim(), timedOut = timedOut)
        } catch (e: Exception) {
            CmdResult(-1, e.message ?: "Bilinmeyen hata")
        }
    }

    fun runShizukuCommand(cmd: String, timeoutMs: Long = 4000L): String {
        return runShizukuExec(cmd, timeoutMs).output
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
            editor.putString(KEY_ORIG_DISABLE_BLUR, runShizukuCommand("settings get global disable_window_blurs"))
            editor.putString(KEY_ORIG_DNS_MODE, runShizukuCommand("settings get global private_dns_mode"))
            editor.putString(KEY_ORIG_DNS_SPEC, runShizukuCommand("settings get global private_dns_specifier"))
            if (isSamsungDevice()) {
                editor.putString(KEY_ORIG_REFRESH_MODE, runShizukuCommand("settings get secure refresh_rate_mode"))
                editor.putString(KEY_ORIG_GAME_TEMP_CTRL, runShizukuCommand("settings get secure game_auto_temperature_control"))
            }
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
        cachedCpuZonePaths = null
        useThermalServiceFallback = false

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

        if (profile.lowLatencyWifi) {
            logs.add("Ağ: Düşük gecikmeli Wi-Fi donanım kilidi HUD servisiyle aktif.")
        }

        // 2. SHIZUKU ULTRA MOD
        if (isShizukuReady()) {
            val probe = runShizukuExec("id -u", timeoutMs = 2500L)
            if (!probe.ok || probe.output.isEmpty()) {
                logs.add("HATA: Shizuku kabuğu yanıt vermedi (${probe.output.take(80)}). Shizuku'yu yeniden başlatın.")
                return@withContext logs.joinToString("\n")
            }

            prefs.edit().apply {
                putBoolean(KEY_IS_MODIFIED, true)
                if (safePkg.isNotEmpty()) {
                    putString(KEY_LAST_GAME_PKG, safePkg)
                }
            }.apply()

            // 2A. Gerçek Arka Plan RAM Temizliği (am kill-all)
            if (profile.cleanBackgroundApps) {
                val beforeMb = getRamInfo(context).availMb
                val ramRes = runShizukuExec("am kill-all")
                val afterMb = getRamInfo(context).availMb
                val gained = max(0L, afterMb - beforeMb)
                if (ramRes.ok) {
                    logs.add("RAM: Arka plan süreçleri temizlendi (+$gained MB açıldı, Boş: ${afterMb} MB).")
                } else {
                    logs.add("RAM: Temizleme reddedildi (${ramRes.output.take(60)}).")
                }
            }

            // 2B. Sürüm Duyarlı Oyun Ölçekleme & GameManager (Doğrulamalı)
            val scaleStr = String.format(Locale.US, "%.2f", profile.resolutionScale.coerceIn(0.60f, 1.0f))
            val useScale = profile.resolutionScale < 0.99f

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && safePkg.isNotEmpty()) {
                val setCmd = buildString {
                    append("cmd game set")
                    if (useScale) append(" --downscale $scaleStr")
                    append(" --fps ${profile.targetHz}")
                    append(" $safePkg")
                }
                val setRes = runShizukuExec(setCmd)
                if (setRes.ok) {
                    logs.add("Game API (A14+): Uygulandı" + (if (useScale) " (%${(profile.resolutionScale * 100).roundToInt()} ölçek, " else " (") + "${profile.targetHz} FPS tavanı).")
                } else {
                    val perfRes = runShizukuExec("cmd game mode performance $safePkg")
                    if (perfRes.ok) {
                        logs.add("Game API (A14+): Performans modu aktif (Özel ölçekleme desteklenmedi).")
                    } else {
                        logs.add("Game API (A14+): Oyun/sistem reddetti (${setRes.output.take(70)}).")
                    }
                }
            } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU && safePkg.isNotEmpty()) {
                val overlayVal = if (useScale) {
                    "mode=2,downscaleFactor=$scaleStr,fps=${profile.targetHz}"
                } else {
                    "mode=2,fps=${profile.targetHz}"
                }
                val r1 = runShizukuExec("device_config put game_overlay $safePkg $overlayVal")
                val r2 = runShizukuExec("cmd game mode performance $safePkg")
                if (r1.ok || r2.ok) {
                    logs.add("Game API (A13): Uygulandı" + (if (useScale) " (%${(profile.resolutionScale * 100).roundToInt()} ölçek, " else " (") + "${profile.targetHz} FPS).")
                } else {
                    logs.add("Game API (A13): Sistem reddetti (${r2.output.take(70)}).")
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && safePkg.isNotEmpty()) {
                val r1 = runShizukuExec("cmd game mode performance $safePkg")
                val r2 = if (useScale) runShizukuExec("cmd game downscale $scaleStr $safePkg") else CmdResult(0, "")
                if (r1.ok || r2.ok) {
                    logs.add("Game API (A12): Performans modu" + (if (useScale && r2.ok) " ve %${(profile.resolutionScale * 100).roundToInt()} ölçek" else "") + " aktif.")
                } else {
                    logs.add("Game API (A12): Sistem reddetti.")
                }
            } else if (useScale) {
                val origW = prefs.getInt(KEY_ORIG_WIDTH, 1080)
                val origH = prefs.getInt(KEY_ORIG_HEIGHT, 2400)
                val origDensity = prefs.getInt(KEY_ORIG_DENSITY, 0)
                val targetW = ((origW * profile.resolutionScale).roundToInt() / 8) * 8
                val targetH = (((targetW.toFloat() * origH / origW).roundToInt()) / 2) * 2
                if (targetW >= 480 && targetH >= 800) {
                    val wmRes = runShizukuExec("wm size ${targetW}x${targetH}")
                    if (wmRes.ok) {
                        if (origDensity > 0 && origW > 0) {
                            val targetDensity = (origDensity.toFloat() * targetW / origW).roundToInt()
                            runShizukuExec("wm density $targetDensity")
                        }
                        prefs.edit().putBoolean(KEY_USED_WM_SIZE, true).apply()
                        logs.add("GPU Ölçekleme (Legacy): ${targetW}x${targetH} uygulandı.")
                    } else {
                        logs.add("GPU Ölçekleme: Engellendi.")
                    }
                }
            }

            // 2C. Ekran Yenileme Hızı (Hz) Kilidi
            val hzStr = String.format(Locale.US, "%.1f", profile.targetHz.toFloat())
            if (isSamsungDevice()) {
                val modeVal = if (profile.targetHz <= 60) "0" else "1"
                runShizukuExec("settings put secure refresh_rate_mode $modeVal")
            }
            val peakRes = runShizukuExec("settings put system peak_refresh_rate $hzStr")
            val minRes = runShizukuExec("settings put system min_refresh_rate $hzStr")
            if (peakRes.ok && minRes.ok) {
                logs.add("Ekran: ${profile.targetHz} Hz hedefi uygulandı.")
            } else {
                logs.add("Ekran: Hz kilidi sistem tarafından engellendi.")
            }

            // 2D. Sabit Yüksek Performans Modu (Doğrulamalı)
            if (profile.fixedPerformanceMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val perfRes = runShizukuExec("cmd power set-fixed-performance-mode-enabled true")
                if (perfRes.ok) {
                    prefs.edit().putBoolean(KEY_MODIFIED_FIXED_PERF, true).apply()
                    logs.add("CPU/GPU: Sabit performans modu aktif (44°C+ otomatik kapanır).")
                } else {
                    logs.add("CPU/GPU: Cihaz sabit performans modunu desteklemiyor (${perfRes.output.take(60)}).")
                }
            }

            // 2E. GPU Blur (Samsung uyumlu) & Bildirim Şeridi (Heads-up) Kapatma
            if (profile.disableBlurAndHeadsUp) {
                val blurSettingRes = runShizukuExec("settings put global disable_window_blurs 1")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runShizukuExec("wm disable-blur 1")
                }
                val headsUpRes = runShizukuExec("settings put global heads_up_notifications_enabled 0")
                if (blurSettingRes.ok || headsUpRes.ok) {
                    prefs.edit().putBoolean(KEY_MODIFIED_BLUR, true).apply()
                    logs.add("Arayüz: Pencere bulanıklığı ve açılır bildirim şeritleri kapatıldı.")
                } else {
                    logs.add("Arayüz: Blur/bildirim ayarı engellendi.")
                }
            }

            // 2F. Hızlı Özel DNS (Cloudflare 1.1.1.1)
            if (profile.enableFastDns && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val d1 = runShizukuExec("settings put global private_dns_mode hostname")
                val d2 = runShizukuExec("settings put global private_dns_specifier one.one.one.one")
                if (d1.ok && d2.ok) {
                    prefs.edit().putBoolean(KEY_MODIFIED_DNS, true).apply()
                    logs.add("DNS: Cloudflare (one.one.one.one) Özel DNS aktif.")
                } else {
                    logs.add("DNS: Özel DNS değiştirilemedi.")
                }
            }

            // 2G. Samsung GOS Kapatma (Sadece Samsung cihazlar, gerçek doğrulamalı)
            if (isSamsungDevice()) {
                if (profile.disableSamsungGos) {
                    if (!prefs.contains(KEY_ORIG_GAME_TEMP_CTRL)) {
                        val origTemp = runShizukuCommand("settings get secure game_auto_temperature_control")
                        prefs.edit().putString(KEY_ORIG_GAME_TEMP_CTRL, origTemp).apply()
                    }

                    val disabledNow = mutableListOf<String>()
                    val blockedNow = mutableListOf<String>()
                    for (gosPkg in SAMSUNG_GOS_PACKAGES) {
                        val pathRes = runShizukuExec("pm path $gosPkg")
                        if (!pathRes.output.contains("package:")) continue

                        val disableRes = runShizukuExec("pm disable-user --user 0 $gosPkg")
                        runShizukuExec("am force-stop $gosPkg")
                        if (disableRes.exitCode == 0 && disableRes.output.contains("disabled", ignoreCase = true)) {
                            disabledNow.add(gosPkg)
                        } else {
                            blockedNow.add("$gosPkg (${disableRes.output.take(40)})")
                        }
                    }

                    val tempRes = runShizukuExec("settings put secure game_auto_temperature_control 0")
                    if (disabledNow.isNotEmpty() || tempRes.ok) {
                        val combinedDisabled = prefs.getString(KEY_DISABLED_GOS_PKGS, "")
                            ?.split(",")
                            ?.filter { it.isNotBlank() }
                            ?.toMutableSet() ?: mutableSetOf()
                        combinedDisabled.addAll(disabledNow)

                        prefs.edit()
                            .putBoolean(KEY_MODIFIED_SAMSUNG_GOS, true)
                            .putString(KEY_DISABLED_GOS_PKGS, combinedDisabled.joinToString(","))
                            .apply()
                    }

                    when {
                        disabledNow.isNotEmpty() -> {
                            logs.add("Samsung GOS: ${disabledNow.size} paket kapatıldı (Game Booster korundu, çıkışta/sıfırlamada geri açılır).")
                        }
                        blockedNow.isNotEmpty() -> {
                            logs.add("Samsung GOS: One UI paket kapatmayı engelledi; otomatik termal kısıcı (0) " + (if (tempRes.ok) "uygulandı." else "de engellendi."))
                        }
                        else -> {
                            logs.add("Samsung GOS: Cihazda GOS/SmartFPS paketi yok; termal kısıcı (0) " + (if (tempRes.ok) "uygulandı." else "engellendi."))
                        }
                    }
                } else if (prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)) {
                    if (restoreSamsungGos(prefs, timeout = 4000L)) {
                        logs.add("Samsung GOS: Anahtar kapalı olduğu için orijinal haline geri açıldı.")
                    }
                }
            }
        } else {
            logs.add("Mod: Standart Mod aktif (Donanım ölçekleme/FPS/RAM/GOS için Shizuku bağlayın).")
        }

        logs.joinToString("\n")
    }

    suspend fun prepareGameMaintenance(packageName: String): String = withContext(Dispatchers.IO) {
        if (!isShizukuReady()) return@withContext "Bakım aracı için Shizuku bağlantısı gerekiyor."
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Geçersiz paket adı."

        runShizukuExec("pm trim-caches 512M", timeoutMs = 8000L)
        val compileRes = runShizukuExec("cmd package compile -m speed-profile $packageName", timeoutMs = 45_000L)
        if (compileRes.ok || compileRes.output.contains("Success", ignoreCase = true)) {
            "Hazırlık tamamlandı: Önbellek temizlendi ve '$packageName' ART profili optimize edildi."
        } else {
            "Önbellek temizlendi. ART sonucu: ${compileRes.output.take(120)}"
        }
    }

    suspend fun restoreOriginalSystemSettings(context: Context): String = withContext(Dispatchers.IO) {
        restoreOriginalSystemSettingsSync(context, fastMode = false)
    }

    fun restoreOriginalSystemSettingsSync(context: Context, fastMode: Boolean = false): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val timeout = if (fastMode) 1500L else 4000L

        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                val origFilter = prefs.getInt(KEY_ORIG_DND_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
                nm.setInterruptionFilter(origFilter)
            }
        } catch (_: Exception) {
        }

        if (isShizukuReady()) {
            val lastPkg = prefs.getString(KEY_LAST_GAME_PKG, "") ?: ""
            if (lastPkg.isNotEmpty() && SAFE_PKG_REGEX.matches(lastPkg)) {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                        runShizukuExec("cmd game reset $lastPkg", timeout)
                        runShizukuExec("cmd game mode standard $lastPkg", timeout)
                    }
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU -> {
                        runShizukuExec("device_config delete game_overlay $lastPkg", timeout)
                        runShizukuExec("cmd game mode standard $lastPkg", timeout)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        runShizukuExec("cmd game downscale disable $lastPkg", timeout)
                        runShizukuExec("cmd game mode standard $lastPkg", timeout)
                    }
                }
            }

            if (prefs.getBoolean(KEY_USED_WM_SIZE, false)) {
                runShizukuExec("wm size reset", timeout)
                runShizukuExec("wm density reset", timeout)
            }

            restoreSetting("system", "peak_refresh_rate", prefs.getString(KEY_ORIG_PEAK_HZ, null), timeout)
            restoreSetting("system", "min_refresh_rate", prefs.getString(KEY_ORIG_MIN_HZ, null), timeout)
            if (isSamsungDevice() && prefs.contains(KEY_ORIG_REFRESH_MODE)) {
                restoreSetting("secure", "refresh_rate_mode", prefs.getString(KEY_ORIG_REFRESH_MODE, null), timeout)
            }

            if (prefs.getBoolean(KEY_MODIFIED_FIXED_PERF, false)) {
                runShizukuExec("cmd power set-fixed-performance-mode-enabled false", timeout)
            }

            if (prefs.getBoolean(KEY_MODIFIED_BLUR, false)) {
                restoreSetting("global", "disable_window_blurs", prefs.getString(KEY_ORIG_DISABLE_BLUR, null), timeout)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runShizukuExec("wm disable-blur 0", timeout)
                }
                val origHeadsUp = prefs.getString(KEY_ORIG_HEADS_UP, "1")
                restoreSetting("global", "heads_up_notifications_enabled", origHeadsUp ?: "1", timeout)
            }

            if (prefs.getBoolean(KEY_MODIFIED_DNS, false)) {
                restoreSetting("global", "private_dns_mode", prefs.getString(KEY_ORIG_DNS_MODE, null), timeout)
                restoreSetting("global", "private_dns_specifier", prefs.getString(KEY_ORIG_DNS_SPEC, null), timeout)
            }

            val gosRestored = restoreSamsungGos(prefs, timeout)

            clearModifiedFlags(context)
            resetFpsMonitor()
            return if (gosRestored) {
                "Tüm oyun ölçekleme, Hz, DNS, performans, bildirim ayarları ve Samsung GOS orijinal haline döndürüldü."
            } else {
                "Tüm oyun ölçekleme, Hz, DNS, performans ve bildirim ayarları orijinal haline döndürüldü."
            }
        }

        val hasPendingShizukuChanges = prefs.getBoolean(KEY_IS_MODIFIED, false) ||
            prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)
        return if (hasPendingShizukuChanges) {
            "Standart bildirim ayarları sıfırlandı. Shizuku bağlı olmadığı için donanım/GOS ayarları sıfırlanamadı — Shizuku'yu başlatıp tekrar Sıfırla'ya basın."
        } else {
            "Standart bildirim ve HUD ayarları sıfırlandı."
        }
    }

    private fun restoreSamsungGos(prefs: SharedPreferences, timeout: Long): Boolean {
        if (!prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false) || !isSamsungDevice()) return false

        val disabledPkgs = prefs.getString(KEY_DISABLED_GOS_PKGS, "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && SAFE_PKG_REGEX.matches(it) }
            ?: emptyList()

        for (gosPkg in disabledPkgs) {
            runShizukuExec("pm enable --user 0 $gosPkg", timeout)
        }

        restoreSetting(
            "secure",
            "game_auto_temperature_control",
            prefs.getString(KEY_ORIG_GAME_TEMP_CTRL, null),
            timeout
        )

        prefs.edit()
            .putBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)
            .remove(KEY_DISABLED_GOS_PKGS)
            .remove(KEY_ORIG_GAME_TEMP_CTRL)
            .apply()

        return true
    }

    fun disableFixedPerformanceModeOnly() {
        if (!isShizukuReady()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runShizukuExec("cmd power set-fixed-performance-mode-enabled false", timeoutMs = 2000L)
        }
    }

    fun clearModifiedFlags(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_IS_MODIFIED, false)
            .putBoolean(KEY_USED_WM_SIZE, false)
            .putBoolean(KEY_MODIFIED_BLUR, false)
            .putBoolean(KEY_MODIFIED_DNS, false)
            .putBoolean(KEY_MODIFIED_FIXED_PERF, false)
            .putBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)
            .remove(KEY_DISABLED_GOS_PKGS)
            .remove(KEY_ORIG_PEAK_HZ)
            .remove(KEY_ORIG_MIN_HZ)
            .remove(KEY_ORIG_REFRESH_MODE)
            .remove(KEY_ORIG_HEADS_UP)
            .remove(KEY_ORIG_DISABLE_BLUR)
            .remove(KEY_ORIG_DNS_MODE)
            .remove(KEY_ORIG_DNS_SPEC)
            .remove(KEY_ORIG_DND_FILTER)
            .remove(KEY_ORIG_GAME_TEMP_CTRL)
            .apply()
    }

    private fun restoreSetting(namespace: String, key: String, origVal: String?, timeout: Long) {
        val cleaned = origVal?.trim()
        if (cleaned.isNullOrEmpty() || cleaned.equals("null", ignoreCase = true)) {
            runShizukuExec("settings delete $namespace $key", timeout)
        } else if (SAFE_PKG_REGEX.matches(cleaned) || cleaned.matches(Regex("^[0-9.a-zA-Z_-]+$"))) {
            runShizukuExec("settings put $namespace $key $cleaned", timeout)
        } else {
            runShizukuExec("settings delete $namespace $key", timeout)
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

        val baseLabel = when (statusCode) {
            0 -> "SERİN"
            1 -> "ILIK"
            2 -> "ISINIYOR"
            3 -> "SICAK"
            4 -> "KRİTİK"
            else -> "ACİL"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val now = System.currentTimeMillis()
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

        val displayLabel = if (cachedHeadroomPercent != null) "$baseLabel · YÜK" else baseLabel
        return ThermalSnapshot(
            statusCode = statusCode,
            statusLabel = displayLabel,
            headroomPercent = cachedHeadroomPercent
        )
    }

    // --- TELEMETRİ (Shizuku): CPU Sıcaklığı (/sys/class/thermal + dumpsys thermalservice yedeği) ---
    fun getCpuTemperature(): Float {
        if (!isShizukuReady()) return -1f
        return try {
            if (!useThermalServiceFallback) {
                val paths = cachedCpuZonePaths ?: resolveCpuThermalZonePaths()
                if (paths.isNotEmpty()) {
                    val maxC = runShizukuCommand("cat " + paths.joinToString(" ") + " 2>/dev/null", timeoutMs = 2000L)
                        .lines()
                        .mapNotNull { it.trim().toFloatOrNull() }
                        .map { raw -> if (raw > 1000f) raw / 1000f else if (raw > 100f) raw / 10f else raw }
                        .filter { it in 20f..120f }
                        .maxOrNull()
                    if (maxC != null) {
                        return (maxC * 10f).roundToInt() / 10f
                    }
                }
                useThermalServiceFallback = true
            }
            readCpuTempFromThermalService()
        } catch (_: Exception) {
            -1f
        }
    }

    private fun readCpuTempFromThermalService(): Float {
        val out = runShizukuCommand("dumpsys thermalservice", timeoutMs = 2500L)
        if (out.isEmpty()) return -1f
        val maxC = THERMAL_SERVICE_CPU_REGEX.findAll(out)
            .mapNotNull { it.groupValues[1].toFloatOrNull() }
            .filter { it in 20f..120f }
            .maxOrNull() ?: return -1f
        return (maxC * 10f).roundToInt() / 10f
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
                type.contains("little") || type == "mid" || type.contains("cluster") ||
                type.contains("ap")
        }
        if (cpuZones.isEmpty()) {
            cpuZones = zones.filter { (_, type) -> type.contains("tsens") }.take(8)
        }
        val paths = cpuZones.map { "${it.first}/temp" }
        cachedCpuZonePaths = paths
        return paths
    }

    /**
     * Samsung One UI & Android 11-16 uyumlu ön plan paket tespiti.
     * "mResumedActivity: null" satırlarını atlar, önce topResumedActivity sonra dumpsys window mFocusedApp okur.
     */
    fun getForegroundPackage(): String? {
        if (!isShizukuReady()) return null

        val actOut = runShizukuCommand(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | grep -v 'null'",
            timeoutMs = 2000L
        )
        extractPackageFromLines(actOut, priorityKeyword = "topResumedActivity")?.let { return it }

        val winOut = runShizukuCommand(
            "dumpsys window displays | grep -E 'mFocusedApp|mCurrentFocus' | grep -v 'null'",
            timeoutMs = 2000L
        )
        return extractPackageFromLines(winOut, priorityKeyword = "mFocusedApp")
    }

    private fun extractPackageFromLines(raw: String, priorityKeyword: String): String? {
        if (raw.isEmpty()) return null
        val lines = raw.lines().filter { it.isNotBlank() }

        val prioritized = lines.filter { it.contains(priorityKeyword) } +
            lines.filterNot { it.contains(priorityKeyword) }

        for (line in prioritized) {
            val pkg = USER_PKG_REGEX.find(line)?.groupValues?.getOrNull(1)
                ?: RESUMED_PKG_REGEX.find(line)?.groupValues?.getOrNull(1)
            if (!pkg.isNullOrBlank() && SAFE_PKG_REGEX.matches(pkg)) {
                return pkg
            }
        }
        return null
    }

    fun resetFpsMonitor() {
        cachedSurfaceLayer = null
        lastSurfaceLayerPkg = null
        lastFpsFrameTimestampNs = 0L
        fpsStaleCount = 0
    }

    /**
     * SurfaceFlinger kare zaman damgalarından gerçek FPS ve %1 Low ölçümü.
     * Birden fazla SurfaceView/BLAST katmanı varsa gerçekten kare çizen katmanı seçer; okuyamazsa null döner.
     */
    fun readRealFpsSample(preferredPkg: String?, knownForegroundPkg: String? = null): FpsSample? {
        if (!isShizukuReady()) return null
        val fgPkg = knownForegroundPkg ?: getForegroundPackage()
        if (fgPkg == "com.selim.ultragameengine") return null

        val targetPkg = when {
            !fgPkg.isNullOrEmpty() && !preferredPkg.isNullOrEmpty() && fgPkg != preferredPkg -> return null
            !fgPkg.isNullOrEmpty() -> fgPkg
            !preferredPkg.isNullOrEmpty() -> preferredPkg
            else -> return null
        }
        if (!SAFE_PKG_REGEX.matches(targetPkg)) return null

        if (lastSurfaceLayerPkg != targetPkg) {
            cachedSurfaceLayer = null
            lastSurfaceLayerPkg = targetPkg
            lastFpsFrameTimestampNs = 0L
            fpsStaleCount = 0
        }

        val cached = cachedSurfaceLayer
        if (cached != null) {
            val sample = queryFpsFromLayer(cached)
            if (sample != null) return sample
            fpsStaleCount++
            if (fpsStaleCount >= 2) {
                cachedSurfaceLayer = null
                fpsStaleCount = 0
            }
            return null
        }

        val candidates = resolveSurfaceLayersForPackage(targetPkg)
        for (layer in candidates) {
            val sample = queryFpsFromLayer(layer)
            if (sample != null) {
                cachedSurfaceLayer = layer
                fpsStaleCount = 0
                return sample
            }
        }
        return null
    }

    private fun queryFpsFromLayer(layer: String): FpsSample? {
        val safeLayer = layer.replace("'", "'\\''")
        val raw = runShizukuCommand("dumpsys SurfaceFlinger --latency '$safeLayer'", timeoutMs = 1800L)
        val lines = raw.lines()
        if (lines.size < 5) return null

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

        if (presentTimes.size < 4) return null

        presentTimes.sort()
        val newest = presentTimes.last()
        if (newest == lastFpsFrameTimestampNs) return null
        lastFpsFrameTimestampNs = newest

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

    private fun resolveSurfaceLayersForPackage(pkg: String): List<String> {
        val listOut = runShizukuCommand("dumpsys SurfaceFlinger --list", timeoutMs = 2000L)
        if (listOut.isEmpty()) return emptyList()

        val matching = listOut.lines()
            .map { it.trim() }
            .filter {
                it.contains(pkg) &&
                    !it.contains("GameOverlayService") &&
                    !it.contains("Splash Screen") &&
                    !it.contains("SnapshotStartingWindow")
            }

        if (matching.isEmpty()) return emptyList()

        return matching.sortedBy { layer ->
            when {
                layer.contains("SurfaceView[") && layer.contains("BLAST") -> 0
                layer.contains("SurfaceView[") -> 1
                layer.contains("BLAST") -> 2
                else -> 3
            }
        }.take(4)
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
            .putBoolean("${p}_samsung_gos", profile.disableSamsungGos)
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
            disableSamsungGos = prefs.getBoolean("${packageName}_samsung_gos", false),
            autoRestoreOnExit = prefs.getBoolean("${packageName}_auto_exit", true),
            enableCrosshair = prefs.getBoolean("${packageName}_crosshair", false),
            crosshairStyle = prefs.getInt("${packageName}_crosshair_style", 0)
        )
    }
}
