package org.tauritavern.taverntts

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tauritavern.taverntts.engine.*
import org.tauritavern.taverntts.service.PlaybackController
import org.tauritavern.taverntts.service.PlaybackSnapshot
import org.tauritavern.taverntts.service.TavernPlaybackService
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppPrefs.init(this)
        PlaybackController.init(this)
        requestNotifPermissionIfNeeded()
        TavernPlaybackService.ensureRunning(this)
        val bootSettings = AppPrefs.current
        if (bootSettings.engineKind == EngineKind.EDGE_CLOUD) {
            EdgeCloudEngine.prewarmConnectionsAsync(2, bootSettings.edgeChromiumVersion)
        }
        if (bootSettings.engineKind == EngineKind.MULTITTS_LOCAL ||
            (bootSettings.cloudAutoFallbackLocal && bootSettings.offlineFallbackKind == OfflineFallbackKind.MULTITTS_XIAOXIAO)
        ) {
            LocalMultiTtsEngine.prewarmAsync(this, bootSettings)
        }
        if (bootSettings.engineKind == EngineKind.CUSTOM_VITS) {
            CustomVitsLocalEngine.prewarmAsync(this)
        }
        AppSelfUpdater.checkUpdate(silent = true)

        setContent {
            val darkScheme = darkColorScheme(
                primary = Color(0xFF38BDF8),
                onPrimary = Color(0xFF082F49),
                secondary = Color(0xFF10B981),
                background = Color(0xFF0B1120),
                surface = Color(0xFF151E32),
                surfaceVariant = Color(0xFF1E293B),
                onBackground = Color(0xFFF1F5F9),
                onSurface = Color(0xFFE2E8F0)
            )
            MaterialTheme(colorScheme = darkScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    TavernTtsMainScreen()
                }
            }
        }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }
}

@Composable
private fun TavernTtsMainScreen() {
    val context = LocalContext.current
    val settings by AppPrefs.state.collectAsState()
    val playback by PlaybackController.snapshot.collectAsState()
    val serviceRunning by TavernPlaybackService.isRunning.collectAsState()
    val dlProgress by ModelRepository.progress.collectAsState()
    val repoModelsTick by ModelRepository.modelsChangedTick.collectAsState()
    val appUpdate by AppSelfUpdater.state.collectAsState()
    var showUpdateDialog by remember { mutableStateOf(false) }

    var selectedTab by remember { mutableIntStateOf(0) }
    var installedTick by remember { mutableIntStateOf(0) }
    val installedModels = remember(installedTick, repoModelsTick, dlProgress.busy, settings.activeModelFolder) {
        ModelRepository.listInstalledModelFolders(context)
    }
    val activeModelDir = remember(installedTick, repoModelsTick, dlProgress.busy, settings.activeModelFolder) {
        ModelRepository.resolveModelDir(context, settings.activeModelFolder)
            ?: ModelRepository.findAnyInstalledModelDir(context)
    }
    val kokoroVoices = remember(activeModelDir?.absolutePath) {
        VoiceCatalog.loadKokoroVoicesFromModelDir(activeModelDir)
    }

    Scaffold(
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF111827))
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("🔊 TavernTTS", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "v${BuildConfig.VERSION_NAME}",
                            fontSize = 11.sp,
                            color = Color(0xFF38BDF8),
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(Color(0xFF0C4A6E).copy(alpha = 0.55f))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                    val badgeColor = if (serviceRunning) Color(0xFF10B981) else Color(0xFFF59E0B)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val updBg = if (appUpdate.hasUpdate) Color(0xFFD97706) else Color(0xFF1E293B)
                        val updText = when {
                            appUpdate.downloading -> "下载 ${appUpdate.downloadPercent}%"
                            appUpdate.hasUpdate -> "🔄 更新 v${appUpdate.latestVersion}"
                            appUpdate.checking -> "检查中..."
                            else -> "🔄 检查更新"
                        }
                        Text(
                            updText,
                            fontSize = 11.5.sp,
                            color = Color.White,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(updBg)
                                .clickable {
                                    showUpdateDialog = true
                                    if (!appUpdate.hasUpdate && !appUpdate.downloading) {
                                        AppSelfUpdater.checkUpdate(silent = false)
                                    }
                                }
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                        Text(
                            if (serviceRunning) "● 8775" else "○ 离线",
                            fontSize = 12.sp,
                            color = badgeColor,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF111827)) {
                val tabs = listOf(
                    "控制台" to Icons.Default.GraphicEq,
                    "模型库" to Icons.Default.Download,
                    "音色语速" to Icons.Default.RecordVoiceOver,
                    "词典防断" to Icons.Default.MenuBook
                )
                tabs.forEachIndexed { index, (label, icon) ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.5.sp) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (selectedTab) {
                0 -> DashboardTab(
                    context = context,
                    settings = settings,
                    playback = playback,
                    serviceRunning = serviceRunning,
                    installedModels = installedModels,
                    onGoModelTab = { selectedTab = 1 }
                )
                1 -> ModelManagerTab(
                    context = context,
                    settings = settings,
                    dlProgress = dlProgress,
                    installedModels = installedModels,
                    onModelsChanged = { installedTick++ }
                )
                2 -> VoiceAndSpeedTab(
                    context = context,
                    settings = settings,
                    playback = playback,
                    kokoroVoices = kokoroVoices
                )
                3 -> LexiconTab(
                    context = context,
                    settings = settings
                )
            }
        }
    }

    if (showUpdateDialog) {
        AlertDialog(
            onDismissRequest = { if (!appUpdate.downloading) showUpdateDialog = false },
            title = {
                Text(
                    if (appUpdate.hasUpdate) "🎉 发现新版本 v${appUpdate.latestVersion}"
                    else "🔄 应用内一键更新 (当前 v${BuildConfig.VERSION_NAME})"
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (appUpdate.statusMessage.isNotBlank()) {
                        Text(appUpdate.statusMessage, fontSize = 13.sp, color = Color(0xFF38BDF8))
                    }
                    if (!appUpdate.errorMessage.isNullOrBlank()) {
                        Text("❌ ${appUpdate.errorMessage}", fontSize = 12.5.sp, color = Color(0xFFF87171))
                    }
                    if (appUpdate.downloading) {
                        LinearProgressIndicator(
                            progress = { (appUpdate.downloadPercent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            "${String.format(Locale.US, "%.1f", appUpdate.downloadedMb)} / ${String.format(Locale.US, "%.1f", appUpdate.totalMb)} MB (${appUpdate.downloadPercent}%)",
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    if (appUpdate.changelog.isNotBlank()) {
                        Text(
                            appUpdate.changelog.take(600),
                            fontSize = 12.5.sp,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                }
            },
            confirmButton = {
                when {
                    appUpdate.readyApkPath != null && !appUpdate.downloading -> {
                        Button(onClick = { AppSelfUpdater.installReadyApk(context) }) {
                            Text("📦 立即覆盖安装")
                        }
                    }
                    appUpdate.hasUpdate -> {
                        Button(
                            onClick = { AppSelfUpdater.downloadAndInstall(context) },
                            enabled = !appUpdate.downloading
                        ) {
                            Text(if (appUpdate.downloading) "正在加速下载..." else "⬇️ 一键下载并覆盖安装")
                        }
                    }
                    else -> {
                        Button(
                            onClick = { AppSelfUpdater.checkUpdate(silent = false) },
                            enabled = !appUpdate.checking && !appUpdate.downloading
                        ) {
                            Text("重新检查")
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showUpdateDialog = false },
                    enabled = !appUpdate.downloading
                ) {
                    Text("关闭")
                }
            }
        )
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun DashboardTab(
    context: Context,
    settings: TtsSettings,
    playback: PlaybackSnapshot,
    serviceRunning: Boolean,
    installedModels: Set<String>,
    onGoModelTab: () -> Unit
) {
    val localReady = installedModels.isNotEmpty()
    val customVoices = remember(settings.activeCustomVoiceFolder, settings.engineKind, installedModels) {
        ModelRepository.listInstalledCustomVoices(context)
    }
    val detectedMultiTts = remember(settings.externalTtsPackage, settings.engineKind, settings.offlineFallbackKind) {
        LocalMultiTtsEngine.resolveTargetEngine(context, settings.externalTtsPackage)
    }

    if (settings.engineKind == EngineKind.KOKORO_LOCAL && !localReady) {
        SectionCard(title = "⚠️ 尚未下载 Kokoro 模型包", highlightColor = Color(0xFFF59E0B)) {
            Text(
                "你选择了 Kokoro 离线引擎但尚未下载其模型包。若手机已装有原本的 MultiTTS 离线晓晓，可直接切到「本地离线晓晓 (MultiTTS)」或「免费云端满血晓晓」免下载直接使用！",
                fontSize = 13.sp,
                color = Color(0xFFFDE68A)
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { AppPrefs.update { it.copy(engineKind = EngineKind.MULTITTS_LOCAL) } },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("用原本的本地晓晓")
                }
                OutlinedButton(onClick = onGoModelTab, modifier = Modifier.weight(1f)) {
                    Text("去下载 Kokoro")
                }
            }
        }
    }

    // Core Multi-Engine Switcher
    SectionCard(title = "🚀 发声引擎切换（云端满血 + 断网秒切本地晓晓）") {
        EngineKind.entries.forEach { kind ->
            val selected = settings.engineKind == kind
            val selectEngine = {
                AppPrefs.update { it.copy(engineKind = kind) }
                when (kind) {
                    EngineKind.EDGE_CLOUD -> EdgeCloudEngine.prewarmConnectionsAsync(2, settings.edgeChromiumVersion)
                    EngineKind.MULTITTS_LOCAL -> LocalMultiTtsEngine.prewarmAsync(context, settings)
                    EngineKind.CUSTOM_VITS -> CustomVitsLocalEngine.prewarmAsync(context)
                    EngineKind.KOKORO_LOCAL -> KokoroLocalEngine.prewarmAsync(context)
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) Color(0xFF0284C7).copy(alpha = 0.24f) else Color(0xFF0F172A))
                    .border(
                        width = 1.dp,
                        color = if (selected) Color(0xFF38BDF8) else Color(0xFF334155),
                        shape = RoundedCornerShape(10.dp)
                    )
                    .clickable { selectEngine() }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { selectEngine() }
                )
                Spacer(Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(kind.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    val desc = when (kind) {
                        EngineKind.EDGE_CLOUD ->
                            "0 元免 Key 微软 Edge 云端母版（支持双满血晓晓调音），断网 0ms 自动切回本地晓晓"
                        EngineKind.MULTITTS_LOCAL -> {
                            if (detectedMultiTts != null) {
                                "✅ 已连通本机 ${detectedMultiTts.label} (${detectedMultiTts.packageName}) · 纯离线复用你原本的双晓晓 + 段间无缝续播"
                            } else {
                                "⚠️ 未检测到本机 MultiTTS 应用，请确认已安装 MultiTTS 并配好离线晓晓"
                            }
                        }
                        EngineKind.CUSTOM_VITS -> {
                            val activePack = customVoices.find { it.folderName == settings.activeCustomVoiceFolder }
                                ?: customVoices.firstOrNull()
                            if (activePack != null) {
                                "✅ 当前私人声线：${activePack.displayName}（纯手机离线极速推理 · 支持旁白晓晓+对白私人声线混搭）"
                            } else {
                                "在 AutoDL 训练导出的 .zip 语音包可在「模型库」一键导入，纯手机离线朗读"
                            }
                        }
                        EngineKind.KOKORO_LOCAL -> {
                            if (localReady) "✅ 已装模型：${settings.activeModelFolder}（备用纯离线 103 音色）"
                            else "备用纯离线模型（用原本的本地晓晓则无需下载此项）"
                        }
                    }
                    Text(desc, fontSize = 12.sp, color = Color(0xFF94A3B8))
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (settings.engineKind == EngineKind.CUSTOM_VITS) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "🎭 仅角色对白用私人声线（旁白继续用晓晓）",
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = settings.customVoiceDialogueOnly,
                    onCheckedChange = { v -> AppPrefs.update { it.copy(customVoiceDialogueOnly = v) } }
                )
            }
        }

        if (settings.engineKind == EngineKind.EDGE_CLOUD) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("断网时自动无缝降级到离线语音", fontSize = 13.5.sp)
                Switch(
                    checked = settings.cloudAutoFallbackLocal,
                    onCheckedChange = { v -> AppPrefs.update { it.copy(cloudAutoFallbackLocal = v) } }
                )
            }
            if (settings.cloudAutoFallbackLocal) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("断网降级目标：", fontSize = 12.5.sp, color = Color(0xFF94A3B8))
                    OfflineFallbackKind.entries.forEach { fb ->
                        FilterChip(
                            selected = settings.offlineFallbackKind == fb,
                            onClick = {
                                AppPrefs.update { it.copy(offlineFallbackKind = fb) }
                                if (fb == OfflineFallbackKind.MULTITTS_XIAOXIAO) {
                                    LocalMultiTtsEngine.prewarmAsync(context, settings)
                                }
                            },
                            label = { Text(fb.label, fontSize = 11.5.sp) }
                        )
                    }
                }
            }
        }

        val showMultiTtsCalib = settings.engineKind == EngineKind.MULTITTS_LOCAL ||
            (settings.engineKind == EngineKind.EDGE_CLOUD &&
                settings.cloudAutoFallbackLocal &&
                settings.offlineFallbackKind == OfflineFallbackKind.MULTITTS_XIAOXIAO)

        if (showMultiTtsCalib) {
            Spacer(Modifier.height(6.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0F172A))
                    .border(1.dp, Color(0xFF1E3A5F), RoundedCornerShape(10.dp))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    if (detectedMultiTts != null)
                        "🟢 本地晓晓就绪：已绑定 ${detectedMultiTts.label}（免开 8774 转发，自动区分旁白与“对话”双晓晓）"
                    else
                        "🟠 未检出 MultiTTS：请确认手机已安装 MultiTTS 并在系统设置允许其关联启动",
                    fontSize = 12.sp,
                    color = if (detectedMultiTts != null) Color(0xFF34D399) else Color(0xFFFBBF24)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "本地晓晓语速对齐：${String.format(Locale.US, "%.2f", settings.multiTtsSpeedFactor)}x",
                        fontSize = 12.5.sp,
                        color = Color(0xFFE2E8F0)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        FilledTonalButton(
                            onClick = {
                                AppPrefs.update {
                                    it.copy(multiTtsSpeedFactor = (it.multiTtsSpeedFactor - 0.15f).coerceIn(0.4f, 4.0f))
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                        ) { Text("-0.15", fontSize = 11.5.sp) }
                        FilledTonalButton(
                            onClick = { AppPrefs.update { it.copy(multiTtsSpeedFactor = 1.0f) } },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                        ) { Text("1.0", fontSize = 11.5.sp) }
                        FilledTonalButton(
                            onClick = {
                                AppPrefs.update {
                                    it.copy(multiTtsSpeedFactor = (it.multiTtsSpeedFactor + 0.15f).coerceIn(0.4f, 4.0f))
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp)
                        ) { Text("+0.15", fontSize = 11.5.sp) }
                    }
                }
                OutlinedButton(
                    onClick = {
                        PlaybackController.previewLocalMultiTtsOfflineXiaoxiao(context) { err ->
                            Toast.makeText(context, "本地晓晓试听失败：$err", Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    Text("🔔 免断网一键试听「原本的本地离线晓晓」", fontSize = 12.sp)
                }
            }
        }
    }

    // Precision Global Speed Stepper (Mistouch-Free!)
    SectionCard(title = "⏩ 全局朗读倍速（精准步进防误触）") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "当前全局倍速：${String.format(Locale.US, "%.2f", settings.globalSpeed)}x",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = Color(0xFF38BDF8)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(
                    onClick = { PlaybackController.updateLiveSpeed(settings.globalSpeed - 0.1f) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) { Text("-0.1") }
                FilledTonalButton(
                    onClick = { PlaybackController.updateLiveSpeed(settings.globalSpeed + 0.1f) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) { Text("+0.1") }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(1.0f, 1.25f, 1.5f, 1.8f, 2.2f, 2.6f).forEach { preset ->
                val active = kotlin.math.abs(settings.globalSpeed - preset) < 0.03f
                OutlinedButton(
                    onClick = { PlaybackController.updateLiveSpeed(preset) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = if (active) Color(0xFF0284C7).copy(alpha = 0.3f) else Color.Transparent
                    )
                ) {
                    Text("${preset}x", fontSize = 12.sp)
                }
            }
        }
    }

    // Live Playback & Stress-Test Verification Card
    SectionCard(title = "🎧 实时播控 & 酒馆易断词段落一键实测") {
        Text(
            text = if (playback.playing) {
                "正在朗读：${playback.title} [段 ${playback.chunkIndex + 1}/${playback.totalChunks}] (${playback.engineNote})"
            } else {
                "状态：待命 (${playback.engineNote})"
            },
            fontSize = 13.sp,
            color = if (playback.playing) Color(0xFF38BDF8) else Color(0xFF94A3B8)
        )
        if (playback.currentText.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                playback.currentText,
                fontSize = 12.5.sp,
                color = Color(0xFFCBD5E1),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!playback.lastError.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text("⚠️ ${playback.lastError}", fontSize = 12.5.sp, color = Color(0xFFF87171))
        }
        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val testChunks = listOf(
                        "听见身后手机锁屏那声极轻的咔哒声，正在镜前拨顺右侧深棕长发的刘涛手指明显顿了半秒。透过宽大的全身镜面撞上诸铭扬望过来的深沉视线，她原本端庄舒展的白皙脸颊以肉眼可见的速度漫上一层薄薄的绯红，一直烧到了刚戴好珍珠耳坠的耳垂根部。",
                        "诸铭扬垂眸看着那行字，指腹在冰凉的钛金属边框上轻轻摩挲了一下，随即按灭屏幕，轻声开口：“<<诸铭扬>>这不过是一场所谓的“契约”罢了，你不用屏住呼吸。”",
                        "“<<刘涛>>好，我知道了。”她挑了挑眉，殷红的薄唇微启。"
                    )
                    PlaybackController.startSession(
                        context = context,
                        chunks = testChunks,
                        startIndex = 0,
                        speakerTitle = "断词与双音色实测",
                        characters = listOf("刘涛", "诸铭扬")
                    )
                },
                modifier = Modifier.weight(1.5f)
            ) {
                Text("▶ 实测易断词+双音色")
            }
            OutlinedButton(
                onClick = { PlaybackController.togglePlayPause() },
                enabled = playback.playing,
                modifier = Modifier.weight(1f)
            ) {
                Text(if (playback.paused) "继续" else "暂停")
            }
            OutlinedButton(
                onClick = { PlaybackController.stop() },
                enabled = playback.playing,
                modifier = Modifier.weight(0.8f)
            ) {
                Text("停止")
            }
        }
    }

    // ColorOS Keep-Alive & System TTS Integration Shortcuts
    SectionCard(title = "🛡️ 一加 ColorOS 后台保活 & 系统全局 TTS") {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) == true

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    if (serviceRunning) TavernPlaybackService.stopService(context)
                    else TavernPlaybackService.ensureRunning(context)
                },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (serviceRunning) "关闭后台桥接" else "启动 8775 桥接")
            }
            OutlinedButton(
                onClick = {
                    try {
                        context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {
                        Toast.makeText(context, "请在系统设置中搜索：文字转语音", Toast.LENGTH_LONG).show()
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Text("系统首选 TTS 设置")
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                try {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(i)
                } catch (_: Exception) {
                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (ignoringBattery) "✅ 已加入电池无限制白名单（锁屏不断流）"
                else "⚡ 一键申请电池优化白名单（防 ColorOS 锁屏冻结）"
            )
        }
    }
}

@Composable
private fun ModelManagerTab(
    context: Context,
    settings: TtsSettings,
    dlProgress: ModelDownloadProgress,
    installedModels: Set<String>,
    onModelsChanged: () -> Unit
) {
    var mirrorMode by remember { mutableStateOf("auto") }
    val customVoices = remember(dlProgress.busy, settings.activeCustomVoiceFolder, installedModels) {
        ModelRepository.listInstalledCustomVoices(context)
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val name = queryDisplayName(context, uri) ?: "custom_voice_pack.zip"
            ModelRepository.startImportInBackground(context, uri, name)
        }
    }

    SectionCard(title = "🎤 私人定制声线包（AutoDL 自训练 .zip 一键导入）", highlightColor = Color(0xFF38BDF8)) {
        Text(
            "把在 AutoDL 上用博主 MP3 训练导出的 TavernTTS_VoicePack_xxx.zip 传到手机，点下方按钮一键导入即可纯本地离线为你朗读！（也兼容导入本地 Kokoro .tar.bz2 包）",
            fontSize = 12.5.sp,
            color = Color(0xFFCBD5E1)
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = { filePicker.launch(arrayOf("*/*")) },
            enabled = !dlProgress.busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("🎤 从手机导入私人训练语音包 (.zip)")
        }

        if (customVoices.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            customVoices.forEach { pack ->
                val isUsing = settings.engineKind == EngineKind.CUSTOM_VITS &&
                    (settings.activeCustomVoiceFolder == pack.folderName || settings.activeCustomVoiceFolder.isBlank())
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0F172A))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("🎙️ ${pack.displayName}", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Text("${pack.folderName} · ${pack.sizeMb} MB", fontSize = 11.5.sp, color = Color(0xFF94A3B8))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = {
                                CustomVitsLocalEngine.release()
                                AppPrefs.update {
                                    it.copy(
                                        activeCustomVoiceFolder = pack.folderName,
                                        engineKind = EngineKind.CUSTOM_VITS
                                    )
                                }
                                onModelsChanged()
                            },
                            enabled = !isUsing
                        ) {
                            Text(if (isUsing) "使用中" else "启用", fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = {
                                ModelRepository.deleteCustomVoice(context, pack.folderName)
                                onModelsChanged()
                            }
                        ) {
                            Text("删除", color = Color(0xFFF87171), fontSize = 12.sp)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }

    SectionCard(title = "📦 Kokoro v1.1-zh 离线语音包管理") {
        Text(
            "模型只需下载一次并保存在应用私有目录，后续升级 TavernTTS APK 绝不会丢失模型。一加 Ace 5 内存充裕，推荐首选满血 FP32 版！",
            fontSize = 12.5.sp,
            color = Color(0xFF94A3B8)
        )
        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("下载线路：", fontSize = 12.5.sp)
            listOf("auto" to "自动加速", "ghfast" to "镜像1", "ghproxy" to "镜像2", "github" to "直连").forEach { (id, label) ->
                FilterChip(
                    selected = mirrorMode == id,
                    onClick = { mirrorMode = id },
                    label = { Text(label, fontSize = 11.5.sp) }
                )
            }
        }

        if (dlProgress.busy || dlProgress.stage.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0F172A))
                    .padding(10.dp)
            ) {
                Text(dlProgress.stage, fontSize = 12.5.sp, color = Color(0xFF38BDF8))
                if (dlProgress.busy) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (dlProgress.percent / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${String.format(Locale.US, "%.1f", dlProgress.downloadedMb)} / ${String.format(Locale.US, "%.1f", dlProgress.totalMb)} MB (${dlProgress.percent}%)",
                            fontSize = 11.5.sp,
                            color = Color(0xFF94A3B8)
                        )
                        TextButton(onClick = { ModelRepository.cancelActiveDownload() }) {
                            Text("取消", color = Color(0xFFF87171))
                        }
                    }
                }
                if (!dlProgress.error.isNullOrBlank()) {
                    Text("❌ ${dlProgress.error}", fontSize = 12.sp, color = Color(0xFFF87171))
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = { filePicker.launch(arrayOf("*/*")) },
            enabled = !dlProgress.busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("📁 从手机本地导入模型包 (.tar.bz2 / .zip)")
        }
    }

    ModelRepository.AVAILABLE_MODELS.forEach { spec ->
        val installed = installedModels.contains(spec.folderName)
        val isActive = installed && settings.activeModelFolder == spec.folderName
        SectionCard(
            title = spec.title,
            highlightColor = if (isActive) Color(0xFF10B981) else null
        ) {
            Text("${spec.subtitle} · 约 ${spec.approxSizeMb} MB", fontSize = 12.5.sp, color = Color(0xFF94A3B8))
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!installed) {
                    Button(
                        onClick = {
                            ModelRepository.startDownloadInBackground(context, spec, mirrorMode)
                        },
                        enabled = !dlProgress.busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("⬇️ 一键下载安装")
                    }
                } else {
                    Button(
                        onClick = {
                            KokoroLocalEngine.release()
                            AppPrefs.update { it.copy(activeModelFolder = spec.folderName, engineKind = EngineKind.KOKORO_LOCAL) }
                            onModelsChanged()
                        },
                        enabled = !isActive,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isActive) "✅ 当前正在使用" else "切换为此模型")
                    }
                    OutlinedButton(
                        onClick = {
                            ModelRepository.deleteModel(context, spec.folderName)
                            onModelsChanged()
                        },
                        enabled = !dlProgress.busy
                    ) {
                        Text("删除", color = Color(0xFFF87171))
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceAndSpeedTab(
    context: Context,
    settings: TtsSettings,
    playback: PlaybackSnapshot,
    kokoroVoices: List<KokoroVoiceItem>
) {
    val edgeVoices by VoiceCatalog.edgeVoicesFlow.collectAsState()
    val scope = rememberCoroutineScope()
    var syncingVoices by remember { mutableStateOf(false) }

    SectionCard(title = "🎭 旁白 / 对话分角色设置") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0F172A))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "当前配置引擎：${settings.engineKind.label}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF38BDF8)
                )
                if (playback.playing) {
                    Text(
                        "🔊 ${playback.title} · ${playback.engineNote}",
                        fontSize = 11.5.sp,
                        color = Color(0xFF10B981)
                    )
                } else if (!playback.lastError.isNullOrBlank()) {
                    Text(
                        "❌ ${playback.lastError}",
                        fontSize = 11.5.sp,
                        color = Color(0xFFF87171)
                    )
                }
            }
            if (playback.playing) {
                TextButton(onClick = { PlaybackController.stop() }) {
                    Text("停止", color = Color(0xFFF87171), fontSize = 12.sp)
                }
            } else {
                TextButton(
                    onClick = {
                        val all = EngineKind.entries
                        val nextKind = all[(all.indexOf(settings.engineKind) + 1) % all.size]
                        AppPrefs.update { it.copy(engineKind = nextKind) }
                    }
                ) {
                    Text("切引擎", fontSize = 12.sp)
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("自动拆分引号对白并使用对话音色", fontSize = 13.5.sp)
            Switch(
                checked = settings.splitDialogue,
                onCheckedChange = { v -> AppPrefs.update { it.copy(splitDialogue = v) } }
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("句中 1~4 字「强调短引号」转连读不断句", fontSize = 13.5.sp)
            Switch(
                checked = settings.unwrapEmphasisQuotes,
                onCheckedChange = { v -> AppPrefs.update { it.copy(unwrapEmphasisQuotes = v) } }
            )
        }

        if (settings.engineKind == EngineKind.CUSTOM_VITS) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "🎭 仅角色对白用私人声线（旁白继续用晓晓）",
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = settings.customVoiceDialogueOnly,
                    onCheckedChange = { v -> AppPrefs.update { it.copy(customVoiceDialogueOnly = v) } }
                )
            }
        }

        if (settings.engineKind == EngineKind.EDGE_CLOUD) {
            Spacer(Modifier.height(8.dp))
            Text(
                "✨ 云端快捷搭档（喜欢晓晓的感情？点「双满血晓晓」即可免导配置拥有两个不同音调的晓晓）：",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8)
            )
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(
                    onClick = {
                        AppPrefs.update {
                            it.copy(
                                narrator = it.narrator.copy(
                                    edgeVoice = "zh-CN-XiaoxiaoNeural",
                                    edgePitchHz = 0,
                                    baseSpeed = 1.0f
                                ),
                                dialogue = it.dialogue.copy(
                                    edgeVoice = "zh-CN-XiaoxiaoNeural",
                                    edgePitchHz = 6,
                                    baseSpeed = 1.04f
                                )
                            )
                        }
                        Toast.makeText(context, "已配好双满血晓晓：旁白 0Hz + 对话微甜 +6Hz！", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1.15f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) { Text("✨ 双满血晓晓", fontSize = 11.5.sp) }

                OutlinedButton(
                    onClick = {
                        AppPrefs.update {
                            it.copy(
                                narrator = it.narrator.copy(edgeVoice = "zh-CN-XiaoxiaoNeural", edgePitchHz = 0),
                                dialogue = it.dialogue.copy(edgeVoice = "zh-CN-XiaoyiNeural", edgePitchHz = 0)
                            )
                        }
                        Toast.makeText(context, "已配好：旁白晓晓 + 对话晓伊", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) { Text("晓晓+晓伊", fontSize = 11.5.sp) }

                OutlinedButton(
                    onClick = {
                        AppPrefs.update {
                            it.copy(
                                narrator = it.narrator.copy(edgeVoice = "zh-CN-XiaoxiaoNeural", edgePitchHz = 0),
                                dialogue = it.dialogue.copy(edgeVoice = "zh-TW-HsiaoChenNeural", edgePitchHz = 0)
                            )
                        }
                        Toast.makeText(context, "已配好：旁白晓晓 + 对话晓臻(温柔台腔)", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) { Text("晓晓+晓臻", fontSize = 11.5.sp) }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    syncingVoices = true
                    scope.launch {
                        val res = runCatching {
                            withContext(Dispatchers.IO) {
                                EdgeCloudEngine.refreshOfficialVoices(settings.edgeChromiumVersion)
                            }
                        }
                        syncingVoices = false
                        res.onSuccess { list ->
                            Toast.makeText(
                                context,
                                "✅ 已从微软官方同步 ${list.size} 款可用中文/多语音色",
                                Toast.LENGTH_SHORT
                            ).show()
                        }.onFailure { err ->
                            Toast.makeText(
                                context,
                                "同步失败：${err.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                },
                enabled = !syncingVoices,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (syncingVoices) "正在连接微软官方同步可用音色..."
                    else "🔄 从微软官方同步最新可用音色 (当前 ${edgeVoices.size} 款均实测可用)",
                    fontSize = 12.sp
                )
            }
        }
    }

    RoleVoiceEditorCard(
        title = "📖 旁白发音人（独立基准语速与音量校准）",
        roleConfig = settings.narrator,
        engineKind = settings.engineKind,
        kokoroVoices = kokoroVoices,
        edgeVoices = edgeVoices,
        onUpdate = { next -> AppPrefs.update { it.copy(narrator = next) } },
        onPreview = {
            PlaybackController.previewRoleVoice(
                context = context,
                roleConfig = settings.narrator,
                sampleText = "哑光黑胡桃木房门在身后沉稳合拢，指腹在冰凉的钛金属边框上轻轻摩挲了一下。",
                roleTitle = "旁白音色试听",
                role = SegmentRole.NARRATOR,
                onErrorMain = { msg ->
                    Toast.makeText(context, "旁白试听失败：$msg", Toast.LENGTH_LONG).show()
                }
            )
        }
    )

    RoleVoiceEditorCard(
        title = "💬 对话发音人（解决两音色天生语速不一）",
        roleConfig = settings.dialogue,
        engineKind = settings.engineKind,
        kokoroVoices = kokoroVoices,
        edgeVoices = edgeVoices,
        onUpdate = { next -> AppPrefs.update { it.copy(dialogue = next) } },
        onPreview = {
            PlaybackController.previewRoleVoice(
                context = context,
                roleConfig = settings.dialogue,
                sampleText = "你好呀，现在有网用满血晓晓，断网自动切回原本的本地双晓晓了。",
                roleTitle = "对话音色试听",
                role = SegmentRole.DIALOGUE,
                onErrorMain = { msg ->
                    Toast.makeText(context, "对话试听失败：$msg", Toast.LENGTH_LONG).show()
                }
            )
        }
    )
}

@Composable
private fun RoleVoiceEditorCard(
    title: String,
    roleConfig: RoleVoiceConfig,
    engineKind: EngineKind,
    kokoroVoices: List<KokoroVoiceItem>,
    edgeVoices: List<EdgeVoiceItem>,
    onUpdate: (RoleVoiceConfig) -> Unit,
    onPreview: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    SectionCard(title = title) {
        if (engineKind == EngineKind.MULTITTS_LOCAL) {
            Text(
                "当前音色：自动使用你 MultiTTS 内设好的旁白 / 对话离线晓晓",
                fontSize = 13.sp,
                color = Color(0xFF34D399)
            )
        } else if (engineKind == EngineKind.CUSTOM_VITS) {
            Text(
                "当前音色：使用你自训练导入的私人定制声线（可单独微调旁白/对话基准语速与音量）",
                fontSize = 13.sp,
                color = Color(0xFF38BDF8)
            )
        } else {
            val currentLabel = if (engineKind == EngineKind.KOKORO_LOCAL) {
                kokoroVoices.find { it.sid == roleConfig.kokoroSid }?.displayName
                    ?: "Kokoro 音色 #${roleConfig.kokoroSid}"
            } else {
                val safeId = VoiceCatalog.sanitizeEdgeVoice(roleConfig.edgeVoice, "zh-CN-XiaoxiaoNeural")
                edgeVoices.find { it.shortName == safeId }?.displayName ?: safeId
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("当前音色：$currentLabel ▼", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.heightIn(max = 360.dp)
                ) {
                    if (engineKind == EngineKind.KOKORO_LOCAL) {
                        kokoroVoices.forEach { item ->
                            DropdownMenuItem(
                                text = { Text(item.displayName, fontSize = 13.sp) },
                                onClick = {
                                    expanded = false
                                    onUpdate(roleConfig.copy(kokoroSid = item.sid))
                                }
                            )
                        }
                    } else {
                        edgeVoices.forEach { item ->
                            DropdownMenuItem(
                                text = { Text("[${item.gender}] ${item.displayName}", fontSize = 13.sp) },
                                onClick = {
                                    expanded = false
                                    onUpdate(roleConfig.copy(edgeVoice = item.shortName))
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("基准语速校准：${String.format(Locale.US, "%.2f", roleConfig.baseSpeed)}x", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseSpeed = (roleConfig.baseSpeed - 0.05f).coerceIn(0.6f, 1.6f))) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("-0.05", fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseSpeed = 1.0f)) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("1.0", fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseSpeed = (roleConfig.baseSpeed + 0.05f).coerceIn(0.6f, 1.6f))) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("+0.05", fontSize = 12.sp) }
            }
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("基准音量校准：${String.format(Locale.US, "%.2f", roleConfig.baseVolume)}x", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseVolume = (roleConfig.baseVolume - 0.05f).coerceIn(0.4f, 1.8f))) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("-0.05", fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseVolume = 1.0f)) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("1.0", fontSize = 12.sp) }
                FilledTonalButton(
                    onClick = { onUpdate(roleConfig.copy(baseVolume = (roleConfig.baseVolume + 0.05f).coerceIn(0.4f, 1.8f))) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                ) { Text("+0.05", fontSize = 12.sp) }
            }
        }

        if (engineKind == EngineKind.EDGE_CLOUD) {
            Spacer(Modifier.height(6.dp))
            val pitchDisp = if (roleConfig.edgePitchHz >= 0) "+${roleConfig.edgePitchHz}Hz" else "${roleConfig.edgePitchHz}Hz"
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("云端音调微调：$pitchDisp", fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    FilledTonalButton(
                        onClick = { onUpdate(roleConfig.copy(edgePitchHz = (roleConfig.edgePitchHz - 2).coerceIn(-24, 24))) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("-2Hz", fontSize = 12.sp) }
                    FilledTonalButton(
                        onClick = { onUpdate(roleConfig.copy(edgePitchHz = 0)) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("0Hz", fontSize = 12.sp) }
                    FilledTonalButton(
                        onClick = { onUpdate(roleConfig.copy(edgePitchHz = (roleConfig.edgePitchHz + 2).coerceIn(-24, 24))) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) { Text("+2Hz", fontSize = 12.sp) }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onPreview, modifier = Modifier.fillMaxWidth()) {
            Text("🔔 试听此角色音色")
        }
    }
}

@Composable
private fun LexiconTab(
    context: Context,
    settings: TtsSettings
) {
    var newCharName by remember { mutableStateOf("") }
    var customDictText by remember(settings.customPronunciations) { mutableStateOf(settings.customPronunciations) }
    var edgeVerText by remember(settings.edgeChromiumVersion) { mutableStateOf(settings.edgeChromiumVersion) }

    SectionCard(title = "🛡️ 酒馆角色名动态词库（物理杜绝「刘涛手/指」）") {
        Text(
            "使用酒馆「模式 3：TavernTTS 原生直连」朗读时，酒馆会自动把当前卡角色名同步到这里并写入 C++ 最长匹配词典；你也可以手动添加。",
            fontSize = 12.5.sp,
            color = Color(0xFF94A3B8)
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newCharName,
                onValueChange = { newCharName = it },
                placeholder = { Text("输入角色名，如：刘涛、诸铭扬", fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(onClick = {
                val n = newCharName.trim()
                if (n.length >= 2) {
                    AppPrefs.mergeSyncedCharacters(listOf(n))
                    newCharName = ""
                }
            }) {
                Text("添加")
            }
        }
        if (settings.characterNames.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                "已锁定专有人名 (${settings.characterNames.size})：${settings.characterNames.joinToString("、")}",
                fontSize = 12.5.sp,
                color = Color(0xFF38BDF8)
            )
            TextButton(onClick = { AppPrefs.update { it.copy(characterNames = emptyList()) } }) {
                Text("清空角色名单", fontSize = 12.sp, color = Color(0xFFF87171))
            }
        }
    }

    SectionCard(title = "📖 多音字纠偏 & 自定义同音词典") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("启用内置 42 组 AI 小说多音字词典 (摩挲/殷红/屏息等)", fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(
                checked = settings.enableBuiltinPolyphones,
                onCheckedChange = { v -> AppPrefs.update { it.copy(enableBuiltinPolyphones = v) } }
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = customDictText,
            onValueChange = { customDictText = it },
            label = { Text("自定义读音替换（每行一条 原词=同音字）") },
            placeholder = { Text("摩挲=摹娑\n某生僻词=同音字") },
            minLines = 4,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                AppPrefs.update {
                    it.copy(
                        customPronunciations = customDictText,
                        edgeChromiumVersion = edgeVerText.trim().ifBlank { "143.0.3650.75" }
                    )
                }
                Toast.makeText(context, "词典与协议参数已保存并热生效！", Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("💾 保存词典并立即更新底层分词器")
        }
    }

    SectionCard(title = "☁️ 云端 Edge 协议参数（免重装防失效）") {
        OutlinedTextField(
            value = edgeVerText,
            onValueChange = { edgeVerText = it },
            label = { Text("Edge Chromium 版本号 (Sec-MS-GEC v2)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SectionCard(
    title: String,
    highlightColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = 1.dp,
                color = highlightColor ?: Color(0xFF1E293B),
                shape = RoundedCornerShape(14.dp)
            )
            .padding(14.dp)
    ) {
        Text(
            text = title,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = highlightColor ?: Color(0xFF38BDF8)
        )
        Spacer(Modifier.height(10.dp))
        content()
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    } catch (_: Exception) {
        null
    }
}
