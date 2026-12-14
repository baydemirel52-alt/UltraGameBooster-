package com.selim.ultragameengine

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var monetizationManager: MonetizationManager
    private val shizukuReadyFlow = MutableStateFlow(false)

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == 1001) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            shizukuReadyFlow.value = granted && SystemOptimizer.isShizukuReady()
            val msg = if (granted) "Shizuku donanım yetkisi bağlandı!" else "Shizuku izni reddedildi."
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        shizukuReadyFlow.value = SystemOptimizer.isShizukuReady()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        shizukuReadyFlow.value = false
    }

    private fun requestShizukuAccess() {
        try {
            if (Shizuku.pingBinder()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    shizukuReadyFlow.value = true
                    Toast.makeText(this, "Shizuku zaten bağlı!", Toast.LENGTH_SHORT).show()
                } else {
                    Shizuku.requestPermission(1001)
                }
            } else {
                Toast.makeText(this, "Önce Shizuku uygulamasını başlatın.", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Shizuku bağlantısı kurulamadı.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SystemOptimizer.backupOriginalDisplay(this)
        SystemOptimizer.installCrashSafetyRestore(this)
        monetizationManager = MonetizationManager(this)

        shizukuReadyFlow.value = SystemOptimizer.isShizukuReady()
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF00E5FF),
                    secondary = Color(0xFF7C4DFF),
                    background = Color(0xFF080B12),
                    surface = Color(0xFF121824)
                )
            ) {
                UltraEngineMainScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        shizukuReadyFlow.value = SystemOptimizer.isShizukuReady()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        } catch (_: Exception) {
        }
    }

    @Composable
    fun UltraEngineMainScreen() {
        val scope = rememberCoroutineScope()
        val isProUnlocked by monetizationManager.isProUnlocked.collectAsState()
        val isDevMode by monetizationManager.isDevMode.collectAsState()
        val shizukuReady by shizukuReadyFlow.collectAsState()
        val isSamsung = remember { SystemOptimizer.isSamsungDevice() }

        var showDevDialog by remember { mutableStateOf(false) }
        var devCodeInput by remember { mutableStateOf("") }

        var installedApps by remember { mutableStateOf(emptyList<GameAppInfo>()) }
        var showAllApps by remember { mutableStateOf(false) }
        var gameListExpanded by remember { mutableStateOf(false) }
        var searchQuery by remember { mutableStateOf("") }
        var selectedGame by remember { mutableStateOf<GameAppInfo?>(null) }

        var resolutionScale by remember { mutableFloatStateOf(1.0f) }
        var targetHz by remember { mutableIntStateOf(0) }
        var enableDnd by remember { mutableStateOf(true) }
        var lowLatencyWifi by remember { mutableStateOf(true) }
        var cleanBackgroundApps by remember { mutableStateOf(true) }
        var disableBlurAndHeadsUp by remember { mutableStateOf(true) }
        var enableFastDns by remember { mutableStateOf(false) }
        var disableSamsungGos by remember { mutableStateOf(false) }
        var autoRestoreOnExit by remember { mutableStateOf(true) }
        var enableCrosshair by remember { mutableStateOf(false) }
        var crosshairStyle by remember { mutableIntStateOf(0) }

        var statusLog by remember { mutableStateOf("Motor hazır. Oyununuzu seçip optimizasyonu başlatın.") }
        var showShizukuWizard by remember { mutableStateOf(false) }
        var isBusy by remember { mutableStateOf(false) }

        // Anlık cihaz durumu (Standart modda da canlı çalışır)
        var batteryInfo by remember { mutableStateOf(SystemOptimizer.getBatteryPowerInfo(this@MainActivity)) }
        var ramInfo by remember { mutableStateOf(SystemOptimizer.getRamInfo(this@MainActivity)) }
        var thermalInfo by remember { mutableStateOf(SystemOptimizer.getThermalSnapshot(this@MainActivity)) }

        fun applyLoadedProfile(prof: GameProfile) {
            resolutionScale = prof.resolutionScale
            targetHz = prof.targetHz
            enableDnd = prof.enableDnd
            lowLatencyWifi = prof.lowLatencyWifi
            cleanBackgroundApps = prof.cleanBackgroundApps
            disableBlurAndHeadsUp = prof.disableBlurAndHeadsUp
            enableFastDns = prof.enableFastDns
            disableSamsungGos = prof.disableSamsungGos
            autoRestoreOnExit = prof.autoRestoreOnExit
            enableCrosshair = prof.enableCrosshair
            crosshairStyle = prof.crosshairStyle
        }

        LaunchedEffect(showAllApps) {
            val loaded = withContext(Dispatchers.IO) {
                SystemOptimizer.getInstalledGames(this@MainActivity, includeAllLaunchable = showAllApps)
            }
            installedApps = loaded
            if (selectedGame == null && loaded.isNotEmpty()) {
                selectedGame = loaded.first()
                applyLoadedProfile(SystemOptimizer.loadProfile(this@MainActivity, loaded.first().packageName))
            }
        }

        LaunchedEffect(Unit) {
            while (true) {
                batteryInfo = SystemOptimizer.getBatteryPowerInfo(this@MainActivity)
                ramInfo = SystemOptimizer.getRamInfo(this@MainActivity)
                thermalInfo = SystemOptimizer.getThermalSnapshot(this@MainActivity)
                delay(4000)
            }
        }

        val filteredApps = remember(installedApps, searchQuery) {
            val q = searchQuery.trim()
            if (q.isEmpty()) installedApps
            else installedApps.filter {
                it.name.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF080B12))
                .systemBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            // ÜST BAŞLIK
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ULTRA GAME ENGINE",
                        color = Color(0xFF00E5FF),
                        fontSize = 19.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = if (shizukuReady) "MOD: ULTRA DONANIM (SHIZUKU AKTİF)" else "MOD: STANDART OPTİMİZASYON",
                        color = if (shizukuReady) Color(0xFF00E676) else Color(0xFFFFB300),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Button(
                    enabled = !isBusy,
                    onClick = {
                        isBusy = true
                        scope.launch {
                            stopService(Intent(this@MainActivity, GameOverlayService::class.java))
                            val msg = SystemOptimizer.restoreOriginalSystemSettings(this@MainActivity)
                            statusLog = msg
                            isBusy = false
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("ACİL SIFIRLA", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // CANLI CİHAZ TELEMETRİ ŞERİDİ
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF101725), RoundedCornerShape(10.dp))
                    .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val ramAvailGb = String.format(Locale.US, "%.1f", ramInfo.availMb / 1024f)
                val ramTotalGb = String.format(Locale.US, "%.1f", ramInfo.totalMb / 1024f)
                Text("PİL: ${batteryInfo.tempC}°C", color = Color(0xFF00E5FF), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(
                    "TERMAL: ${thermalInfo.statusLabel}" + (thermalInfo.headroomPercent?.let { " (%$it)" } ?: ""),
                    color = if (thermalInfo.statusCode >= 3) Color(0xFFFF5252) else Color(0xFF00E676),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Text("RAM: $ramAvailGb/$ramTotalGb GB", color = Color(0xFFCBD5E1), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(8.dp))

            // KAYDIRILABİLİR ANA İÇERİK
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // SHIZUKU REHBER KARTI
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF121824)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (shizukuReady) "Shizuku Donanım Yetkisi Bağlı" else "Donanım Kilidini Aç (Shizuku)",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                                TextButton(onClick = {
                                    shizukuReadyFlow.value = SystemOptimizer.isShizukuReady()
                                    showShizukuWizard = !showShizukuWizard
                                }) {
                                    Text(if (showShizukuWizard) "Gizle" else "Kurulum", color = Color(0xFF00E5FF))
                                }
                            }

                            if (showShizukuWizard) {
                                Text(
                                    text = "Oyun bazlı çözünürlük, CPU sıcaklığı, arka plan temizliği ve GOS kontrolü için Rootsuz ADB gerekir:\n" +
                                        "1. Shizuku uygulamasını indirip açın.\n" +
                                        "2. Geliştirici Seçenekleri -> Kablosuz Hata Ayıklama ile Shizuku'yu başlatın.\n" +
                                        "3. 'Yetki Bağla' butonuna basın.",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 12.sp
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api")))
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                                    ) {
                                        Text("1. Shizuku", fontSize = 11.sp)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            try {
                                                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                                            } catch (_: Exception) {
                                                startActivity(Intent(Settings.ACTION_SETTINGS))
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                                    ) {
                                        Text("2. Geliştirici", fontSize = 11.sp)
                                    }
                                    Button(
                                        onClick = { requestShizukuAccess() },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                                    ) {
                                        Text("3. Yetki Bağla", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                // PRO & GİZLİ GELİŞTİRİCİ MODU KARTI (DOKUNULMADI)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A142E)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF7C4DFF), RoundedCornerShape(12.dp))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .pointerInput(Unit) {
                                        detectTapGestures(onLongPress = { showDevDialog = true })
                                    }
                            ) {
                                Text(
                                    text = if (isDevMode) "ULTRA PRO AKTİF (GELİŞTİRİCİ)" else if (isProUnlocked) "ULTRA PRO AKTİF (${monetizationManager.getRemainingRewardMinutes()} dk)" else "ULTRA DONANIM AYARLARI KİLİTLİ",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                                Text(
                                    text = "Reklam izleyerek 3 saat ücretsiz açın veya Ömür Boyu Pro'ya geçin.",
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 11.sp
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    onClick = {
                                        monetizationManager.showRewardedAdFor3Hours(this@MainActivity) {}
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("Reklam (3s)", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                                Button(
                                    onClick = {
                                        monetizationManager.launchProPurchaseFlow(this@MainActivity)
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C4DFF)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("PRO Al", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                // 1. OYUN SEÇİMİ (SINIRSIZ + ARAMALI + TÜM UYGULAMALAR)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF121824)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(12.dp))
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("1. Seçili Oyun", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                    Text(
                                        text = selectedGame?.name ?: "Oyun bulunamadı — aşağıdan seçin",
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                    selectedGame?.let {
                                        Text(it.packageName, color = Color(0xFF64748B), fontSize = 11.sp)
                                    }
                                }
                                OutlinedButton(
                                    onClick = { gameListExpanded = !gameListExpanded },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        if (gameListExpanded) "Listeyi Kapat" else "Değiştir (${installedApps.size})",
                                        fontSize = 11.sp
                                    )
                                }
                            }

                            if (gameListExpanded || selectedGame == null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = { Text("Oyun veya paket ara...", fontSize = 12.sp) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Listede görünmeyen oyunlar için tüm uygulamalar:", color = Color(0xFF94A3B8), fontSize = 11.sp)
                                    Switch(checked = showAllApps, onCheckedChange = { showAllApps = it })
                                }
                            }
                        }
                    }
                }

                if (gameListExpanded || selectedGame == null) {
                    items(filteredApps, key = { it.packageName }) { game ->
                        val isSelected = selectedGame?.packageName == game.packageName
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isSelected) Color(0xFF1E293B) else Color(0xFF121824),
                                    RoundedCornerShape(8.dp)
                                )
                                .border(
                                    1.dp,
                                    if (isSelected) Color(0xFF00E5FF) else Color.Transparent,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable {
                                    selectedGame = game
                                    applyLoadedProfile(SystemOptimizer.loadProfile(this@MainActivity, game.packageName))
                                    gameListExpanded = false
                                }
                                .padding(10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(game.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(game.packageName, color = Color(0xFF64748B), fontSize = 11.sp)
                            }
                            if (isSelected) {
                                Text("SEÇİLİ", color = Color(0xFF00E5FF), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // 2. STANDART OPTİMİZASYONLAR & OYUNCU ARAÇLARI
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF121824)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("2. Standart Optimizasyonlar & HUD Araçları", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Spacer(modifier = Modifier.height(4.dp))

                            SettingSwitchRow(
                                label = "Rahatsız Etmeyin (Bildirim Sustur)",
                                checked = enableDnd,
                                onCheckedChange = {
                                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                                    if (it && !nm.isNotificationPolicyAccessGranted) {
                                        startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                                    }
                                    enableDnd = it
                                }
                            )

                            SettingSwitchRow(
                                label = "Düşük Gecikmeli Wi-Fi Donanım Kilidi",
                                checked = lowLatencyWifi,
                                onCheckedChange = { lowLatencyWifi = it }
                            )

                            SettingSwitchRow(
                                label = "Oyun İçi Nişangah (Crosshair Overlay)",
                                checked = enableCrosshair,
                                onCheckedChange = { enableCrosshair = it }
                            )

                            if (enableCrosshair) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(0 to "Artı", 1 to "Nokta", 2 to "Halka").forEach { (id, title) ->
                                        FilterChip(
                                            selected = crosshairStyle == id,
                                            onClick = { crosshairStyle = id },
                                            label = { Text(title, fontSize = 11.sp) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. ULTRA DONANIM MOTORU (SHIZUKU YETKİSİ YOKSA TAMAMEN KİLİTLİ)
                item {
                    val labelColor = if (shizukuReady) Color.White else Color(0xFF475569)
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (shizukuReady) Color(0xFF121824) else Color(0xFF0E131D)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(
                                1.dp,
                                if (shizukuReady) Color(0xFF1E293B) else Color(0xFF332A14),
                                RoundedCornerShape(12.dp)
                            )
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val scalePercent = (resolutionScale * 100f).roundToInt()
                            val scaleHint = if (scalePercent >= 100) "Orijinal Çözünürlük" else "GPU Yükünü Düşürür"

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (shizukuReady) "3. Ultra Donanım Motoru (Shizuku)" else "3. Ultra Donanım Motoru (KİLİTLİ)",
                                    color = if (shizukuReady) Color(0xFF00E5FF) else Color(0xFFFFB300),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                if (!shizukuReady) {
                                    Button(
                                        onClick = { requestShizukuAccess() },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFB300)),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text("Yetki Ver", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }

                            if (!shizukuReady) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Shizuku yetkisi olmadan bu bölümdeki hiçbir donanım ayarı çalışmaz ve kilitlidir.",
                                    color = Color(0xFFFFB300),
                                    fontSize = 11.sp
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Oyun Render Ölçekleme: %$scalePercent ($scaleHint)",
                                color = labelColor,
                                fontSize = 12.sp
                            )
                            listOf(100, 90, 85, 80, 75, 70).chunked(3).forEach { row ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    row.forEach { pct ->
                                        FilterChip(
                                            selected = shizukuReady && scalePercent == pct,
                                            enabled = shizukuReady,
                                            onClick = { resolutionScale = pct / 100f },
                                            label = { Text(if (pct == 100) "Orijinal" else "%$pct", fontSize = 12.sp) }
                                        )
                                    }
                                }
                            }
                            if (shizukuReady && isSamsung && scalePercent < 100) {
                                Text(
                                    text = "Samsung notu: Game Booster içindeki 'Ekran çözünürlüğü' tiki açıksa bu ayarı ezebilir; önce o tiki kapatın.",
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.5.sp
                                )
                            }

                            Text("Ekran Hz & FPS Tavanı (Dokunma = telefonun ayarı):", color = labelColor, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0 to "Dokunma", 60 to "60 Hz", 90 to "90 Hz", 120 to "120 Hz").forEach { (hz, title) ->
                                    FilterChip(
                                        selected = shizukuReady && targetHz == hz,
                                        enabled = shizukuReady,
                                        onClick = { targetHz = hz },
                                        label = { Text(title, fontSize = 12.sp) }
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))

                            SettingSwitchRow(
                                label = "Gerçek Arka Plan RAM Temizliği (am kill-all)",
                                checked = shizukuReady && cleanBackgroundApps,
                                enabled = shizukuReady,
                                onCheckedChange = { cleanBackgroundApps = it }
                            )

                            SettingSwitchRow(
                                label = "GPU Blur & Açılır Bildirim Şeridini Kapat",
                                checked = shizukuReady && disableBlurAndHeadsUp,
                                enabled = shizukuReady,
                                onCheckedChange = { disableBlurAndHeadsUp = it }
                            )

                            SettingSwitchRow(
                                label = "Hızlı Özel DNS (Cloudflare 1.1.1.1)",
                                checked = shizukuReady && enableFastDns,
                                enabled = shizukuReady,
                                onCheckedChange = { enableFastDns = it }
                            )

                            if (isSamsung) {
                                SettingSwitchRow(
                                    label = "Samsung GOS Kapat (Game Booster Korunur)",
                                    checked = shizukuReady && disableSamsungGos,
                                    enabled = shizukuReady,
                                    onCheckedChange = { disableSamsungGos = it }
                                )
                                if (shizukuReady && disableSamsungGos) {
                                    Text(
                                        text = "Sadece GOS/SmartFPS kapatılır (Bypass Charging çalışır). Donanım termal limiti (SSRM) root olmadan kapanmaz. Oyun kapanınca veya Acil Sıfırla ile geri açılır.",
                                        color = Color(0xFF94A3B8),
                                        fontSize = 10.5.sp
                                    )
                                }
                            }

                            SettingSwitchRow(
                                label = "Oyun Kapanınca Otomatik Sıfırla",
                                checked = shizukuReady && autoRestoreOnExit,
                                enabled = shizukuReady,
                                onCheckedChange = { autoRestoreOnExit = it }
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            OutlinedButton(
                                enabled = shizukuReady && selectedGame != null && !isBusy,
                                onClick = {
                                    val pkg = selectedGame?.packageName ?: return@OutlinedButton
                                    isBusy = true
                                    statusLog = "'${selectedGame?.name}' için ART derleme yapılıyor (10-30 sn sürebilir)..."
                                    scope.launch {
                                        statusLog = SystemOptimizer.prepareGameMaintenance(pkg)
                                        isBusy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (isBusy) "İşlem Yapılıyor..." else "Oyunu Hazırla (Tek Seferlik ART Derleme)",
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }
                }

                // DURUM LOGU & GİZLİLİK POLİTİKASI
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusLog,
                            color = Color(0xFF94A3B8),
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://baydemirel52-alt.github.io/")))
                        }) {
                            Text("Gizlilik Politikası", color = Color(0xFF64748B), fontSize = 11.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // MOTORU ATEŞLE BUTONU
            Button(
                enabled = !isBusy,
                onClick = {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        Toast.makeText(this@MainActivity, "HUD ve Nişangah için 'Üstte Göster' izni verin.", Toast.LENGTH_LONG).show()
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                        return@Button
                    }

                    val needsProHardware = shizukuReady && resolutionScale < 0.99f
                    if (needsProHardware && !monetizationManager.checkAccessStatus()) {
                        Toast.makeText(this@MainActivity, "Donanım ölçekleme için yukarıdan 1 kısa reklam izleyin veya Pro'ya geçin!", Toast.LENGTH_LONG).show()
                        return@Button
                    }

                    val pkg = selectedGame?.packageName ?: ""
                    val profile = GameProfile(
                        packageName = pkg,
                        resolutionScale = resolutionScale,
                        targetHz = targetHz,
                        enableDnd = enableDnd,
                        lowLatencyWifi = lowLatencyWifi,
                        cleanBackgroundApps = cleanBackgroundApps,
                        disableBlurAndHeadsUp = disableBlurAndHeadsUp,
                        enableFastDns = enableFastDns,
                        disableSamsungGos = if (isSamsung) disableSamsungGos else false,
                        autoRestoreOnExit = autoRestoreOnExit,
                        enableCrosshair = enableCrosshair,
                        crosshairStyle = crosshairStyle
                    )
                    if (pkg.isNotEmpty()) {
                        SystemOptimizer.saveProfile(this@MainActivity, profile)
                    }

                    isBusy = true
                    scope.launch {
                        statusLog = SystemOptimizer.applyOptimizationProfile(this@MainActivity, profile)
                        val hudIntent = Intent(this@MainActivity, GameOverlayService::class.java).apply {
                            putExtra(GameOverlayService.EXTRA_TARGET_PKG, pkg)
                            putExtra(GameOverlayService.EXTRA_LOW_LATENCY_WIFI, lowLatencyWifi)
                            putExtra(GameOverlayService.EXTRA_AUTO_RESTORE, shizukuReady && autoRestoreOnExit)
                            putExtra(GameOverlayService.EXTRA_ENABLE_CROSSHAIR, enableCrosshair)
                            putExtra(GameOverlayService.EXTRA_CROSSHAIR_STYLE, crosshairStyle)
                        }
                        startForegroundService(hudIntent)
                        isBusy = false
                        if (pkg.isNotEmpty()) {
                            val launchIntent = packageManager.getLaunchIntentForPackage(pkg)?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            if (launchIntent != null) {
                                startActivity(launchIntent)
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF)),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Text(
                    text = if (isBusy) "UYGULANIYOR..." else "MOTORU ATEŞLE & OYUNU BAŞLAT",
                    color = Color.Black,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 14.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            if (!isDevMode) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { ctx ->
                        AdView(ctx).apply {
                            setAdSize(AdSize.BANNER)
                            adUnitId = "ca-app-pub-3940256099942544/6300978111"
                            loadAd(AdRequest.Builder().build())
                        }
                    }
                )
            }

            // GİZLİ GELİŞTİRİCİ MODU DİALOGU (DOKUNULMADI)
            if (showDevDialog) {
                AlertDialog(
                    onDismissRequest = { showDevDialog = false },
                    title = { Text(if (isDevMode) "Geliştirici modu açık" else "Geliştirici kodu") },
                    text = {
                        if (isDevMode) {
                            Text("Reklamlar kapalı, Pro açık.")
                        } else {
                            OutlinedTextField(
                                value = devCodeInput,
                                onValueChange = { devCodeInput = it },
                                singleLine = true
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            if (isDevMode) {
                                monetizationManager.disableDevMode()
                            } else if (!monetizationManager.tryEnableDevMode(devCodeInput)) {
                                Toast.makeText(this@MainActivity, "Kod yanlış", Toast.LENGTH_SHORT).show()
                            }
                            devCodeInput = ""
                            showDevDialog = false
                        }) { Text(if (isDevMode) "Kapat" else "Aç") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDevDialog = false }) { Text("Vazgeç") }
                    }
                )
            }
        }
    }

    @Composable
    private fun SettingSwitchRow(
        label: String,
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = if (enabled) Color.White else Color(0xFF475569),
                fontSize = 12.sp,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange
            )
        }
    }
}
