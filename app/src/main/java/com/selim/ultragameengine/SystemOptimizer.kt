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
import kotlinx.coroutines.delay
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
    // 0 = "Dokunma": ekran Hz'i ve FPS tavanı değiştirilmez
    val targetHz: Int = 0,
    val enableDnd: Boolean = true,
    val lowLatencyWifi: Boolean = true,
    val cleanBackgroundApps: Boolean = true,
    val disableBlurAndHeadsUp: Boolean = true,
    val enableFastDns: Boolean = false,
    val disableSamsungGos: Boolean = false,
    val autoRestoreOnExit: Boolean = true,
    val enableCrosshair: Boolean = false,
    val crosshairStyle: Int = 0
)

data class ThermalSnapshot(
    val statusCode: Int,
    val statusLabel: String,
    val headroomPercent: Int?
)

data class BatteryPowerInfo(
    val tempC: Float,
    val levelPercent: Int
)

data class RamInfo(
    val availMb: Long,
    val totalMb: Long
)

data class GameState(
    val processAlive: Boolean,
    val hasScreen: Boolean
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
    private const val KEY_APPLIED_SCALE_PREFIX = "applied_scale_"
    private const val KEY_COMPAT_SCALED_PKGS = "compat_scaled_pkgs"
    private const val KEY_ORIG_DND_FILTER = "orig_dnd_filter"
    private const val KEY_DND_CHANGED = "dnd_changed"
    private const val KEY_MODIFIED_BLUR = "modified_blur"
    private const val KEY_MODIFIED_FIXED_PERF = "modified_fixed_perf"
    private const val KEY_MODIFIED_SAMSUNG_GOS = "modified_samsung_gos"
    private const val KEY_DISABLED_GOS_PKGS = "disabled_gos_pkgs"

    // Değiştirdiğimiz sistem ayarları. backupKey yalnızca ayara dokunduysak kayıtlıdır.
    private data class SystemSetting(val namespace: String, val key: String, val backupKey: String)

    private data class GameApiSnapshot(
        val currentMode: String?,
        val downscale: String?,
        val rawModes: String,
        val rawConfigs: String
    )

    private data class CompatDownscaleState(
        val readable: Boolean,
        val activePercent: Int?,
        val masterEnabled: Boolean
    )

    private val PEAK_HZ = SystemSetting("system", "peak_refresh_rate", "orig_peak_hz")
    private val MIN_HZ = SystemSetting("system", "min_refresh_rate", "orig_min_hz")
    private val REFRESH_MODE = SystemSetting("secure", "refresh_rate_mode", "orig_refresh_mode")
    private val HEADS_UP = SystemSetting("global", "heads_up_notifications_enabled", "orig_heads_up")
    private val DISABLE_BLUR = SystemSetting("global", "disable_window_blurs", "orig_disable_blur")
    private val DNS_MODE = SystemSetting("global", "private_dns_mode", "orig_dns_mode")
    private val DNS_SPEC = SystemSetting("global", "private_dns_specifier", "orig_dns_spec")
    private val GAME_TEMP_CTRL = SystemSetting("secure", "game_auto_temperature_control", "orig_game_temp_ctrl")

    private val ALL_SETTINGS = listOf(
        PEAK_HZ, MIN_HZ, REFRESH_MODE, HEADS_UP, DISABLE_BLUR, DNS_MODE, DNS_SPEC, GAME_TEMP_CTRL
    )

    // Game Booster (gametools) bilinçli olarak hariç tutulur; Bypass Charging bozulmaz
    private val SAMSUNG_GOS_PACKAGES = listOf(
        "com.samsung.android.game.gos",
        "com.sec.android.smartfpsadjuster"
    )

    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9._]+$")
    private val USER_PKG_REGEX = Regex("\\bu\\d+\\s+([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
    private val RESUMED_PKG_REGEX = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
    private val THERMAL_SERVICE_CPU_REGEX = Regex("Temperature\\{mValue=([0-9.]+),\\s*mType=0\\b")
    private val CURRENT_MODE_REGEX = Regex("current\\s+mode\\s*[:=]\\s*([a-zA-Z0-9_]+)", RegexOption.IGNORE_CASE)
    private val DOWNSCALE_VALUE_REGEX = Regex("(?:downscaleFactor|downscale|scaling)\\s*[:=]\\s*([0-9.]+|disable)", RegexOption.IGNORE_CASE)
    private val COMPAT_MASTER_REGEX = Regex("name\\s*=\\s*DOWNSCALED\\b")
    private val COMPAT_RATIO_REGEX = Regex("name\\s*=\\s*DOWNSCALE_(\\d+)\\b")

    @Volatile
    private var cachedCpuZonePaths: List<String>? = null

    @Volatile
    private var useThermalServiceFallback: Boolean = false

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

    private fun readGameApiSnapshot(packageName: String): GameApiSnapshot {
        val modesOut = runShizukuCommand("cmd game list-modes $packageName", timeoutMs = 2000L)
        val configsOut = runShizukuCommand("cmd game list-configs $packageName", timeoutMs = 2000L)
        val currentMode = CURRENT_MODE_REGEX.find(modesOut)?.groupValues?.getOrNull(1)
        val customLine = configsOut.lines().firstOrNull { line ->
            line.contains("mode=4", ignoreCase = true) || line.contains("custom", ignoreCase = true)
        } ?: configsOut
        val downscale = DOWNSCALE_VALUE_REGEX.find(customLine)?.groupValues?.getOrNull(1)
            ?: DOWNSCALE_VALUE_REGEX.find(configsOut)?.groupValues?.getOrNull(1)
        return GameApiSnapshot(
            currentMode = currentMode,
            downscale = downscale,
            rawModes = modesOut,
            rawConfigs = configsOut
        )
    }

    private fun readCompatDownscaleState(packageName: String, timeoutMs: Long = 2500L): CompatDownscaleState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return CompatDownscaleState(readable = false, activePercent = null, masterEnabled = false)
        }
        val res = runShizukuExec("dumpsys platform_compat | grep 'DOWNSCALE'", timeoutMs = timeoutMs)
        if (res.timedOut || res.output.isBlank()) {
            return CompatDownscaleState(readable = false, activePercent = null, masterEnabled = false)
        }
        val pkgTrueRegex = Regex("\\b${Regex.escape(packageName)}\\s*=\\s*true\\b")
        var masterEnabled = false
        var activePct: Int? = null
        for (line in res.output.lines()) {
            if (!pkgTrueRegex.containsMatchIn(line)) continue
            if (COMPAT_MASTER_REGEX.containsMatchIn(line)) {
                masterEnabled = true
            } else {
                val pct = COMPAT_RATIO_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (pct != null && (activePct == null || pct > activePct)) {
                    activePct = pct
                }
            }
        }
        return CompatDownscaleState(
            readable = true,
            activePercent = if (masterEnabled) activePct else null,
            masterEnabled = masterEnabled
        )
    }

    private fun clearCompatDownscale(packageName: String, timeoutMs: Long, fastMode: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val resetRes = runShizukuExec("am compat reset-all $packageName", timeoutMs = timeoutMs)
        if (fastMode) return resetRes.ok

        val state = readCompatDownscaleState(packageName, timeoutMs = min(timeoutMs, 2500L))
        if (state.readable && (state.masterEnabled || state.activePercent != null)) {
            runShizukuExec("am compat disable DOWNSCALED $packageName", timeoutMs = timeoutMs)
            val retryState = readCompatDownscaleState(packageName, timeoutMs = min(timeoutMs, 2500L))
            return !(retryState.masterEnabled || retryState.activePercent != null)
        }
        return resetRes.ok || (state.readable && !state.masterEnabled && state.activePercent == null)
    }

    private fun getCompatScaledPackages(prefs: SharedPreferences): MutableSet<String> {
        return prefs.getString(KEY_COMPAT_SCALED_PKGS, "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && SAFE_PKG_REGEX.matches(it) }
            ?.toMutableSet() ?: mutableSetOf()
    }

    private fun saveCompatScaledPackages(prefs: SharedPreferences, packages: Set<String>) {
        prefs.edit()
            .putString(KEY_COMPAT_SCALED_PKGS, packages.joinToString(","))
            .apply()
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

    // Bir ayarı değiştirmeden ÖNCE asıl değerini bir kez saklar. Okunamazsa false döner ve ayara dokunulmaz.
    private fun rememberOriginal(prefs: SharedPreferences, setting: SystemSetting): Boolean {
        if (prefs.contains(setting.backupKey)) return true
        val res = runShizukuExec("settings get ${setting.namespace} ${setting.key}")
        if (!res.ok) return false
        prefs.edit().putString(setting.backupKey, res.output).apply()
        return true
    }

    private fun changeSetting(prefs: SharedPreferences, setting: SystemSetting, value: String): Boolean {
        if (!rememberOriginal(prefs, setting)) return false
        return runShizukuExec("settings put ${setting.namespace} ${setting.key} $value").ok
    }

    // Yalnızca bizim değiştirdiğimiz ayarı geri alır. Başarısız olursa yedek saklanır, sonra tekrar denenir.
    private fun restoreSettingIfChanged(prefs: SharedPreferences, setting: SystemSetting, timeout: Long): Boolean {
        if (!prefs.contains(setting.backupKey)) return true
        val ok = restoreSetting(setting.namespace, setting.key, prefs.getString(setting.backupKey, null), timeout)
        if (ok) prefs.edit().remove(setting.backupKey).apply()
        return ok
    }

    fun installCrashSafetyRestore(context: Context) {
        val appContext = context.applicationContext
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_IS_MODIFIED, false) ||
                prefs.getBoolean(KEY_DND_CHANGED, false) ||
                getCompatScaledPackages(prefs).isNotEmpty()
            ) {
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
        cachedCpuZonePaths = null
        useThermalServiceFallback = false

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val logs = mutableListOf<String>()
        val safePkg = if (SAFE_PKG_REGEX.matches(profile.packageName)) profile.packageName else ""

        // 1. STANDART MOD: Rahatsız Etmeyin (DND)
        if (profile.enableDnd) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (!nm.isNotificationPolicyAccessGranted) {
                    logs.add("DND: İzin verilmediği için atlandı.")
                } else if (nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                    prefs.edit()
                        .putInt(KEY_ORIG_DND_FILTER, nm.currentInterruptionFilter)
                        .putBoolean(KEY_DND_CHANGED, true)
                        .apply()
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    logs.add("DND: Oyun içi bildirimler susturuldu.")
                } else {
                    // Zaten açık: asıl değerin üstüne yazma, kullanıcının kendi modunu sahiplenme
                    logs.add("DND: Zaten açıktı, değiştirilmedi.")
                }
            } catch (_: Exception) {
            }
        } else {
            restoreDnd(context, prefs)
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

            // Eski sürümden kalma Sabit Performans Modu açıksa temizle (frekans düşürmesini engelle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && prefs.getBoolean(KEY_MODIFIED_FIXED_PERF, false)) {
                runShizukuExec("cmd power set-fixed-performance-mode-enabled false", timeoutMs = 2000L)
                prefs.edit().putBoolean(KEY_MODIFIED_FIXED_PERF, false).apply()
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

            // 2B. Oyun Ölçekleme (Android 12+: Birincil am compat + Yedek cmd game, Doğrulamalı)
            val normalizedScale = normalizeScale(profile.resolutionScale)
            val targetScalePct = (normalizedScale * 100f).roundToInt()
            // Android cmd game metni birebir karşılaştırır: "0.7" geçerli, "0.70" geçersiz
            val scaleStr = (targetScalePct / 100.0).toString()
            val useScale = targetScalePct < 100
            val prevAppliedScalePct = if (safePkg.isNotEmpty()) {
                prefs.getInt(KEY_APPLIED_SCALE_PREFIX + safePkg, 100)
            } else {
                100
            }
            var needsRestartForScale = false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && safePkg.isNotEmpty()) {
                val beforeCompat = readCompatDownscaleState(safePkg)
                val trackedCompatPkgs = getCompatScaledPackages(prefs)

                if (!useScale) {
                    // Orijinal çözünürlük (%100): tüm ölçek kayıtlarını temizle, sadece istenirse FPS tavanı / performans modu uygula
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                            runShizukuExec("cmd game set --downscale disable $safePkg")
                            runShizukuExec("cmd game reset $safePkg")
                            if (profile.targetHz > 0) {
                                val fpsRes = runShizukuExec("cmd game set --fps ${profile.targetHz} $safePkg")
                                runShizukuExec("cmd game mode custom $safePkg")
                                logs.add(
                                    if (fpsRes.ok) "GPU Ölçekleme: Orijinal (%100), ${profile.targetHz} FPS tavanı aktif."
                                    else "GPU Ölçekleme: Orijinal (%100), Performans modu aktif."
                                )
                            } else {
                                val perfRes = runShizukuExec("cmd game mode performance $safePkg")
                                logs.add(
                                    if (perfRes.ok) "GPU Ölçekleme: Orijinal (%100), Performans modu aktif."
                                    else "GPU Ölçekleme: Orijinal (%100)."
                                )
                            }
                        }
                        Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU -> {
                            if (profile.targetHz > 0) {
                                runShizukuExec("device_config put game_overlay $safePkg mode=2,fps=${profile.targetHz}")
                            } else {
                                runShizukuExec("device_config delete game_overlay $safePkg")
                            }
                            runShizukuExec("cmd game mode performance $safePkg")
                            logs.add("GPU Ölçekleme: Orijinal (%100), Performans modu aktif.")
                        }
                        else -> {
                            runShizukuExec("cmd game downscale disable $safePkg")
                            runShizukuExec("cmd game mode performance $safePkg")
                            logs.add("GPU Ölçekleme: Orijinal (%100), Performans modu aktif.")
                        }
                    }

                    val hadActiveCompat = beforeCompat.masterEnabled ||
                        beforeCompat.activePercent != null ||
                        prevAppliedScalePct < 100 ||
                        trackedCompatPkgs.contains(safePkg)

                    if (hadActiveCompat) {
                        val cleared = clearCompatDownscale(safePkg, timeoutMs = 4000L, fastMode = false)
                        if (cleared) {
                            trackedCompatPkgs.remove(safePkg)
                            saveCompatScaledPackages(prefs, trackedCompatPkgs)
                            needsRestartForScale = true
                        } else {
                            logs.add("DİKKAT: Önceki ölçek kilidi temizlenemedi, ACİL SIFIRLA'ya basın.")
                        }
                    }
                    prefs.edit().putInt(KEY_APPLIED_SCALE_PREFIX + safePkg, 100).apply()
                } else {
                    // Önce Game API mod / FPS ayarı uygulanır (sonra uygulanırsa am compat ölçeğini ezebilir)
                    when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                            runShizukuExec("cmd game reset $safePkg")
                            if (profile.targetHz > 0) {
                                runShizukuExec("cmd game set --fps ${profile.targetHz} $safePkg")
                                runShizukuExec("cmd game mode custom $safePkg")
                            } else {
                                runShizukuExec("cmd game mode performance $safePkg")
                            }
                        }
                        Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU -> {
                            if (profile.targetHz > 0) {
                                runShizukuExec("device_config put game_overlay $safePkg mode=2,fps=${profile.targetHz}")
                            } else {
                                runShizukuExec("device_config delete game_overlay $safePkg")
                            }
                            runShizukuExec("cmd game mode performance $safePkg")
                        }
                        else -> {
                            runShizukuExec("cmd game mode performance $safePkg")
                        }
                    }

                    // Birincil yol: Android PlatformCompat alt katmanı (Samsung One UI ve AOSP'ta doğrudan çalışır)
                    val compatCmd = "am compat reset-all $safePkg >/dev/null 2>&1; " +
                        "am compat enable DOWNSCALED $safePkg && " +
                        "am compat enable DOWNSCALE_$targetScalePct $safePkg"
                    val compatRes = runShizukuExec(compatCmd)
                    val afterCompat = readCompatDownscaleState(safePkg)
                    val compatVerified = afterCompat.masterEnabled && afterCompat.activePercent == targetScalePct

                    val fpsSuffix = if (profile.targetHz > 0) ", ${profile.targetHz} FPS tavanı" else ""

                    if (compatVerified || (compatRes.ok && !afterCompat.readable)) {
                        trackedCompatPkgs.add(safePkg)
                        saveCompatScaledPackages(prefs, trackedCompatPkgs)
                        prefs.edit().putInt(KEY_APPLIED_SCALE_PREFIX + safePkg, targetScalePct).apply()

                        val alreadySameScale = beforeCompat.masterEnabled &&
                            beforeCompat.activePercent == targetScalePct &&
                            prevAppliedScalePct == targetScalePct
                        if (!alreadySameScale) {
                            needsRestartForScale = true
                        }

                        logs.add(
                            if (compatVerified) "GPU Ölçekleme (Compat): Doğrulandı (%$targetScalePct aktif$fpsSuffix)."
                            else "GPU Ölçekleme (Compat): %$targetScalePct uygulandı$fpsSuffix."
                        )
                    } else {
                        // Yedek yol: am compat engellendiyse standart cmd game ölçeklemesini dene
                        var fallbackApplied = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val setCmd = buildString {
                                append("cmd game set --downscale $scaleStr")
                                if (profile.targetHz > 0) append(" --fps ${profile.targetHz}")
                                append(" $safePkg")
                            }
                            val setRes = runShizukuExec(setCmd)
                            if (setRes.ok) {
                                runShizukuExec("cmd game mode custom $safePkg")
                                val snap = readGameApiSnapshot(safePkg)
                                val snapFloat = snap.downscale?.toFloatOrNull()
                                val verified = snap.currentMode.equals("custom", ignoreCase = true) &&
                                    ((snapFloat != null && abs(snapFloat - normalizedScale) < 0.01f) ||
                                        snap.rawConfigs.contains(scaleStr))
                                if (verified) {
                                    fallbackApplied = true
                                    if (prevAppliedScalePct != targetScalePct) needsRestartForScale = true
                                    prefs.edit().putInt(KEY_APPLIED_SCALE_PREFIX + safePkg, targetScalePct).apply()
                                    logs.add("GPU Ölçekleme (Game API): Doğrulandı (%$targetScalePct aktif$fpsSuffix).")
                                }
                            }
                        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU) {
                            val overlayVal = buildString {
                                append("mode=2,downscaleFactor=$scaleStr")
                                if (profile.targetHz > 0) append(",fps=${profile.targetHz}")
                            }
                            val r1 = runShizukuExec("device_config put game_overlay $safePkg $overlayVal")
                            val r2 = runShizukuExec("cmd game mode performance $safePkg")
                            if (r1.ok || r2.ok) {
                                fallbackApplied = true
                                if (prevAppliedScalePct != targetScalePct) needsRestartForScale = true
                                prefs.edit().putInt(KEY_APPLIED_SCALE_PREFIX + safePkg, targetScalePct).apply()
                                logs.add("GPU Ölçekleme (A13 Game API): %$targetScalePct uygulandı$fpsSuffix.")
                            }
                        } else {
                            val r2 = runShizukuExec("cmd game downscale $scaleStr $safePkg")
                            if (r2.ok) {
                                fallbackApplied = true
                                if (prevAppliedScalePct != targetScalePct) needsRestartForScale = true
                                prefs.edit().putInt(KEY_APPLIED_SCALE_PREFIX + safePkg, targetScalePct).apply()
                                logs.add("GPU Ölçekleme (A12 Game API): %$targetScalePct uygulandı.")
                            }
                        }

                        if (!fallbackApplied) {
                            logs.add(
                                "GPU Ölçekleme: Sistem reddetti (${compatRes.output.take(70)})." +
                                    if (isSamsungDevice()) " Samsung Game Booster çözünürlük tikini kapatıp deneyin." else ""
                            )
                        }
                    }
                }
            } else if (useScale) {
                val origW = prefs.getInt(KEY_ORIG_WIDTH, 1080)
                val origH = prefs.getInt(KEY_ORIG_HEIGHT, 2400)
                val origDensity = prefs.getInt(KEY_ORIG_DENSITY, 0)
                val targetW = ((origW * normalizedScale).roundToInt() / 8) * 8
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
            if (profile.targetHz > 0) {
                val hzStr = String.format(Locale.US, "%.1f", profile.targetHz.toFloat())
                if (isSamsungDevice()) {
                    val modeVal = if (profile.targetHz <= 60) "0" else "1"
                    changeSetting(prefs, REFRESH_MODE, modeVal)
                }
                val peakOk = changeSetting(prefs, PEAK_HZ, hzStr)
                val minOk = changeSetting(prefs, MIN_HZ, hzStr)
                if (peakOk && minOk) {
                    logs.add("Ekran: ${profile.targetHz} Hz hedefi uygulandı.")
                } else {
                    logs.add("Ekran: Hz kilidi sistem tarafından engellendi.")
                }
            } else {
                // Daha önce kilitlediysek telefonun kendi ayarına dön
                var restored = true
                for (setting in listOf(REFRESH_MODE, PEAK_HZ, MIN_HZ)) {
                    if (!restoreSettingIfChanged(prefs, setting, 4000L)) restored = false
                }
                logs.add(
                    if (restored) "Ekran: Hz ayarına dokunulmadı."
                    else "Ekran: Önceki Hz kilidi kaldırılamadı, ACİL SIFIRLA'ya basın."
                )
            }

            // 2D. GPU Blur (Samsung uyumlu) & Bildirim Şeridi (Heads-up) Kapatma
            if (profile.disableBlurAndHeadsUp) {
                val blurOk = changeSetting(prefs, DISABLE_BLUR, "1")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && prefs.contains(DISABLE_BLUR.backupKey)) {
                    runShizukuExec("wm disable-blur 1")
                }
                val headsUpOk = changeSetting(prefs, HEADS_UP, "0")
                if (blurOk || headsUpOk) {
                    prefs.edit().putBoolean(KEY_MODIFIED_BLUR, true).apply()
                    logs.add("Arayüz: Pencere bulanıklığı ve açılır bildirim şeritleri kapatıldı.")
                } else {
                    logs.add("Arayüz: Blur/bildirim ayarı engellendi.")
                }
            }

            // 2E. Hızlı Özel DNS (Cloudflare 1.1.1.1)
            if (profile.enableFastDns && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val modeOk = changeSetting(prefs, DNS_MODE, "hostname")
                val specOk = changeSetting(prefs, DNS_SPEC, "one.one.one.one")
                if (modeOk && specOk) {
                    logs.add("DNS: Cloudflare (one.one.one.one) Özel DNS aktif.")
                } else {
                    logs.add("DNS: Özel DNS değiştirilemedi.")
                }
            }

            // 2F. Samsung GOS Kapatma (Sadece Samsung cihazlar, gerçek doğrulamalı)
            if (isSamsungDevice()) {
                if (profile.disableSamsungGos) {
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

                    val tempOk = changeSetting(prefs, GAME_TEMP_CTRL, "0")
                    if (disabledNow.isNotEmpty() || tempOk) {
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
                            logs.add("Samsung GOS: ${disabledNow.size} paket kapatıldı (Game Booster korundu, oyun kapanınca/sıfırlamada geri açılır).")
                        }
                        blockedNow.isNotEmpty() -> {
                            logs.add("Samsung GOS: One UI paket kapatmayı engelledi; otomatik termal kısıcı (0) " + (if (tempOk) "uygulandı." else "de engellendi."))
                        }
                        else -> {
                            logs.add("Samsung GOS: Cihazda GOS/SmartFPS paketi yok; termal kısıcı (0) " + (if (tempOk) "uygulandı." else "engellendi."))
                        }
                    }
                } else if (prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)) {
                    logs.add(
                        if (restoreSamsungGos(prefs, timeout = 4000L)) "Samsung GOS: Anahtar kapalı olduğu için geri açıldı."
                        else "Samsung GOS: Geri AÇILAMADI, ACİL SIFIRLA'ya basın."
                    )
                }
            }

            // 2G. Kontrollü Yeniden Başlatma (Ölçek değiştiyse soğuk başlatma zorunlu)
            if (needsRestartForScale && safePkg.isNotEmpty()) {
                val pidOut = runShizukuCommand("pidof $safePkg", timeoutMs = 1500L)
                if (pidOut.isNotBlank()) {
                    val stopRes = runShizukuExec("am force-stop $safePkg", timeoutMs = 2500L)
                    if (stopRes.ok) {
                        delay(350L)
                        logs.add("Yeniden Başlatma: Yeni ölçeğin işlemesi için oyun sıfırdan başlatılıyor.")
                    }
                }
            }
        } else {
            logs.add("Mod: Standart Mod aktif (Donanım ölçekleme/RAM/GOS için Shizuku bağlayın).")
        }

        logs.joinToString("\n")
    }

    suspend fun prepareGameMaintenance(packageName: String): String = withContext(Dispatchers.IO) {
        if (!isShizukuReady()) return@withContext "Bakım aracı için Shizuku bağlantısı gerekiyor."
        if (!SAFE_PKG_REGEX.matches(packageName)) return@withContext "Geçersiz paket adı."

        val compileRes = runShizukuExec("cmd package compile -m speed-profile $packageName", timeoutMs = 45_000L)
        if (compileRes.ok || compileRes.output.contains("Success", ignoreCase = true)) {
            "Hazırlık tamamlandı: '$packageName' için ART derlemesi yapıldı."
        } else {
            "ART derlemesi yapılamadı: ${compileRes.output.take(120)}"
        }
    }

    suspend fun restoreOriginalSystemSettings(context: Context): String = withContext(Dispatchers.IO) {
        restoreOriginalSystemSettingsSync(context, fastMode = false)
    }

    fun restoreOriginalSystemSettingsSync(context: Context, fastMode: Boolean = false): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val timeout = if (fastMode) 1500L else 4000L

        val dndRestored = restoreDnd(context, prefs)
        val trackedCompatPkgs = getCompatScaledPackages(prefs)

        // Hiçbir ekran/GOS/ölçek ayarını değiştirmediysek hiçbirine dokunma
        val pending = prefs.getBoolean(KEY_IS_MODIFIED, false) ||
            prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false) ||
            trackedCompatPkgs.isNotEmpty() ||
            ALL_SETTINGS.any { prefs.contains(it.backupKey) }
        if (!pending) {
            return if (dndRestored) "Rahatsız Etmeyin eski haline döndürüldü." else "Geri alınacak bir değişiklik yoktu."
        }
        if (!isShizukuReady()) {
            return "Shizuku bağlı olmadığı için ekran/GOS/ölçek ayarları geri alınamadı. Shizuku'yu başlatıp ACİL SIFIRLA'ya tekrar basın."
        }

        var allOk = true

        val lastPkg = prefs.getString(KEY_LAST_GAME_PKG, "") ?: ""
        val pkgsToReset = linkedSetOf<String>()
        pkgsToReset.addAll(trackedCompatPkgs)
        if (lastPkg.isNotEmpty() && SAFE_PKG_REGEX.matches(lastPkg)) {
            pkgsToReset.add(lastPkg)
        }

        val remainingCompatPkgs = mutableSetOf<String>()
        for (pkg in pkgsToReset) {
            val hadScaleOverride = trackedCompatPkgs.contains(pkg) ||
                prefs.getInt(KEY_APPLIED_SCALE_PREFIX + pkg, 100) < 100

            val gameCommands = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                    listOf(
                        "cmd game set --downscale disable $pkg",
                        "cmd game reset $pkg",
                        "cmd game mode standard $pkg"
                    )
                Build.VERSION.SDK_INT == Build.VERSION_CODES.TIRAMISU ->
                    listOf("device_config delete game_overlay $pkg", "cmd game mode standard $pkg")
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    listOf("cmd game downscale disable $pkg", "cmd game mode standard $pkg")
                else -> emptyList()
            }
            gameCommands.forEach { runShizukuExec(it, timeout) }

            val compatOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hadScaleOverride) {
                clearCompatDownscale(pkg, timeout, fastMode)
            } else {
                true
            }

            if (compatOk) {
                prefs.edit().remove(KEY_APPLIED_SCALE_PREFIX + pkg).apply()
                // Ölçek değiştirilmişse arka plandaki süreç eski düşük çözünürlükte kalmasın
                if (!fastMode && hadScaleOverride) {
                    runShizukuExec("am force-stop $pkg", timeout)
                }
            } else {
                remainingCompatPkgs.add(pkg)
                allOk = false
            }
        }

        saveCompatScaledPackages(prefs, remainingCompatPkgs)
        if (remainingCompatPkgs.isEmpty()) {
            prefs.edit().remove(KEY_LAST_GAME_PKG).apply()
        }

        if (prefs.getBoolean(KEY_USED_WM_SIZE, false)) {
            val sizeOk = runShizukuExec("wm size reset", timeout).ok
            val densityOk = runShizukuExec("wm density reset", timeout).ok
            if (sizeOk && densityOk) prefs.edit().putBoolean(KEY_USED_WM_SIZE, false).apply() else allOk = false
        }

        // Eski sürümden kalma Sabit Performans Modu açıksa kesin kapat
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && prefs.getBoolean(KEY_MODIFIED_FIXED_PERF, false)) {
            if (runShizukuExec("cmd power set-fixed-performance-mode-enabled false", timeout).ok) {
                prefs.edit().putBoolean(KEY_MODIFIED_FIXED_PERF, false).apply()
            } else {
                allOk = false
            }
        }

        // Önce blur'u aç, sonra asıl ayar değerini yaz (kullanıcının değeri korunur)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && prefs.getBoolean(KEY_MODIFIED_BLUR, false)) {
            runShizukuExec("wm disable-blur 0", timeout)
        }

        val gosWasPending = prefs.getBoolean(KEY_MODIFIED_SAMSUNG_GOS, false)
        val gosOk = !gosWasPending || restoreSamsungGos(prefs, timeout)

        for (setting in ALL_SETTINGS) {
            if (!restoreSettingIfChanged(prefs, setting, timeout)) allOk = false
        }

        if (allOk && gosOk) {
            prefs.edit()
                .putBoolean(KEY_IS_MODIFIED, false)
                .putBoolean(KEY_MODIFIED_BLUR, false)
                .apply()
        }

        return when {
            !gosOk -> "DİKKAT: Samsung GOS geri açılamadı. Shizuku açıkken ACİL SIFIRLA'ya tekrar basın."
            !allOk -> "DİKKAT: Bazı ayarlar/ölçek geri alınamadı. Shizuku'yu kontrol edip ACİL SIFIRLA'ya tekrar basın."
            gosWasPending -> "Tüm ayarlar ve oyun ölçeği eski haline döndü, Samsung GOS geri açıldı."
            else -> "Tüm ayarlar ve oyun ölçeği eski haline döndü."
        }
    }

    // Rahatsız Etmeyin'i yalnızca biz açtıysak eski haline döndürür.
    private fun restoreDnd(context: Context, prefs: SharedPreferences): Boolean {
        if (!prefs.getBoolean(KEY_DND_CHANGED, false)) return false
        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.isNotificationPolicyAccessGranted) return false
            val orig = prefs.getInt(KEY_ORIG_DND_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
            nm.setInterruptionFilter(orig)
            prefs.edit().putBoolean(KEY_DND_CHANGED, false).remove(KEY_ORIG_DND_FILTER).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    // null = okunamadı
    private fun isPackageDisabled(packageName: String, timeout: Long): Boolean? {
        val res = runShizukuExec("pm list packages -d $packageName", timeout)
        if (!res.ok) return null
        return res.output.lines().any { it.trim() == "package:$packageName" }
    }

    // true: geri açılacak bir şey kalmadı. false: en az biri açılamadı, kayıt saklanır.
    private fun restoreSamsungGos(prefs: SharedPreferences, timeout: Long): Boolean {
        if (!isSamsungDevice()) return true

        val disabledPkgs = prefs.getString(KEY_DISABLED_GOS_PKGS, "")
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && SAFE_PKG_REGEX.matches(it) }
            ?: emptyList()

        val stillDisabled = disabledPkgs.filter { pkg ->
            runShizukuExec("pm enable --user 0 $pkg", timeout)
            isPackageDisabled(pkg, timeout) != false
        }
        val tempOk = restoreSettingIfChanged(prefs, GAME_TEMP_CTRL, timeout)
        val done = stillDisabled.isEmpty() && tempOk

        prefs.edit()
            .putString(KEY_DISABLED_GOS_PKGS, stillDisabled.joinToString(","))
            .putBoolean(KEY_MODIFIED_SAMSUNG_GOS, !done)
            .apply()

        return done
    }

    private fun restoreSetting(namespace: String, key: String, origVal: String?, timeout: Long): Boolean {
        val cleaned = origVal?.trim()
        val command = if (!cleaned.isNullOrEmpty() && !cleaned.equals("null", ignoreCase = true) &&
            cleaned.matches(Regex("^[0-9.a-zA-Z_-]+$"))
        ) {
            "settings put $namespace $key $cleaned"
        } else {
            "settings delete $namespace $key"
        }
        return runShizukuExec(command, timeout).ok
    }

    // --- TELEMETRİ: Pil Sıcaklığı, RAM, Termal Tahmin (Watt kaldırıldı) ---
    fun getBatteryPowerInfo(context: Context): BatteryPowerInfo {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val levelPercent = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        return BatteryPowerInfo(tempC = tempC, levelPercent = levelPercent)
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

    // --- TELEMETRİ (Shizuku): Hafif CPU Sıcaklığı Okuyucu ---
    fun getCpuTemperature(): Float {
        if (!isShizukuReady()) return -1f
        return try {
            if (!useThermalServiceFallback) {
                val paths = cachedCpuZonePaths ?: resolveCpuThermalZonePaths()
                if (paths.isNotEmpty()) {
                    val maxC = runShizukuCommand("cat " + paths.joinToString(" ") + " 2>/dev/null", timeoutMs = 1500L)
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
        val out = runShizukuCommand("dumpsys thermalservice", timeoutMs = 2000L)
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
            timeoutMs = 2500L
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
     * Oyun arka planda mı bekliyor, yoksa gerçekten kapandı mı? Süreç ve açık ekran (activity) sayısına bakar.
     * Okunamazsa null döner.
     */
    fun getGameState(packageName: String): GameState? {
        if (!isShizukuReady() || !SAFE_PKG_REGEX.matches(packageName)) return null
        val res = runShizukuExec(
            "echo PID=\$(pidof $packageName); " +
                "echo SCREENS=\$(dumpsys activity activities | grep -E 'Hist +#' | grep -cF ' $packageName/'); echo END",
            timeoutMs = 2500L
        )
        if (res.timedOut) return null
        val lines = res.output.lines().map { it.trim() }
        if ("END" !in lines) return null
        val pid = lines.firstOrNull { it.startsWith("PID=") }?.removePrefix("PID=") ?: return null
        val screens = lines.firstOrNull { it.startsWith("SCREENS=") }?.removePrefix("SCREENS=")?.toIntOrNull()
            ?: return null
        return GameState(processAlive = pid.isNotBlank(), hasScreen = screens > 0)
    }

    /**
     * Oyun süreci yaşıyor mu? Sadece pidof çalıştırır: getGameState'teki dumpsys'ten çok daha ucuzdur.
     * Okunamazsa null döner.
     */
    fun isGameProcessAlive(packageName: String): Boolean? {
        if (!isShizukuReady() || !SAFE_PKG_REGEX.matches(packageName)) return null
        val res = runShizukuExec("pidof $packageName; echo END", timeoutMs = 1500L)
        if (res.timedOut) return null
        val lines = res.output.lines().map { it.trim() }
        if ("END" !in lines) return null
        // pidof sadece sayılardan oluşan PID listesi basar; hata metni (ör. "not found") PID sayılmaz
        return lines.any { it.isNotEmpty() && it[0].isDigit() }
    }

    /**
     * Samsung One UI & Android 11-16 uyumlu ön plan paket tespiti (sadece otomatik çıkış açıkken çağrılır).
     */
    fun getForegroundPackage(): String? {
        if (!isShizukuReady()) return null

        val actOut = runShizukuCommand(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | grep -v 'null'",
            timeoutMs = 1800L
        )
        extractPackageFromLines(actOut, priorityKeyword = "topResumedActivity")?.let { return it }

        val winOut = runShizukuCommand(
            "dumpsys window displays | grep -E 'mFocusedApp|mCurrentFocus' | grep -v 'null'",
            timeoutMs = 1800L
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

    // Android yalnızca belirli ölçekleri kabul eder: 0.7 - 0.9 (0.05 adım) veya kapalı
    fun normalizeScale(scale: Float): Float {
        val pct = (scale * 100f).roundToInt()
        return if (pct >= 98) 1.0f else ((pct / 5) * 5).coerceIn(70, 90) / 100f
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
            resolutionScale = normalizeScale(prefs.getFloat("${packageName}_scale", 1.0f)),
            targetHz = prefs.getInt("${packageName}_hz", 0),
            enableDnd = prefs.getBoolean("${packageName}_dnd", true),
            lowLatencyWifi = prefs.getBoolean("${packageName}_wifi", true),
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
