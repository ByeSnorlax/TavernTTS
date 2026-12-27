package org.tauritavern.taverntts.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.tauritavern.taverntts.BuildConfig
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class AppUpdateState(
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val hasUpdate: Boolean = false,
    val latestVersion: String = BuildConfig.VERSION_NAME,
    val changelog: String = "",
    val apkDownloadUrl: String = "",
    val downloadPercent: Int = 0,
    val downloadedMb: Float = 0f,
    val totalMb: Float = 0f,
    val readyApkPath: String? = null,
    val statusMessage: String = "",
    val errorMessage: String? = null
)

object AppSelfUpdater {
    private const val TAG = "AppSelfUpdater"
    private const val GITHUB_REPO = "ByeSnorlax/TavernTTS"
    private const val LATEST_API = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    fun checkUpdate(silent: Boolean = false) {
        if (_state.value.checking || _state.value.downloading) return
        scope.launch {
            _state.value = _state.value.copy(
                checking = true,
                errorMessage = null,
                statusMessage = if (silent) "" else "正在检查 GitHub 最新版本..."
            )
            try {
                val req = Request.Builder()
                    .url(LATEST_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "TavernTTS-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                val jsonStr = client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    resp.body?.string() ?: throw RuntimeException("空响应")
                }
                val obj = JSONObject(jsonStr)
                val tag = obj.optString("tag_name", "").removePrefix("v").trim()
                val body = obj.optString("body", "").trim()
                val assets = obj.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url", "")
                            break
                        }
                    }
                }
                val newer = tag.isNotEmpty() && compareSemver(tag, BuildConfig.VERSION_NAME) > 0 && apkUrl.isNotEmpty()
                _state.value = _state.value.copy(
                    checking = false,
                    hasUpdate = newer,
                    latestVersion = tag.ifEmpty { BuildConfig.VERSION_NAME },
                    changelog = body,
                    apkDownloadUrl = apkUrl,
                    statusMessage = if (newer) "🎉 发现新版本 v$tag，可一键下载覆盖安装！"
                    else "当前 v${BuildConfig.VERSION_NAME} 已是最新版本"
                )
            } catch (e: Throwable) {
                Log.w(TAG, "Check update failed: ${e.message}")
                _state.value = _state.value.copy(
                    checking = false,
                    statusMessage = "",
                    errorMessage = if (silent) null else "检查更新失败：${e.message}"
                )
            }
        }
    }

    fun downloadAndInstall(context: Context) {
        val appCtx = context.applicationContext
        val rawUrl = _state.value.apkDownloadUrl
        val targetVer = _state.value.latestVersion
        if (rawUrl.isBlank() || _state.value.downloading) return

        scope.launch {
            val outApk = File(appCtx.cacheDir, "TavernTTS-v$targetVer-update.apk")
            _state.value = _state.value.copy(
                downloading = true,
                downloadPercent = 1,
                errorMessage = null,
                statusMessage = "正在通过加速镜像下载 v$targetVer 安装包..."
            )
            val mirrors = listOf(
                "https://ghfast.top/$rawUrl",
                "https://gh-proxy.com/$rawUrl",
                rawUrl
            )
            var ok = false
            var lastErr: Throwable? = null
            for ((idx, url) in mirrors.withIndex()) {
                try {
                    _state.value = _state.value.copy(
                        statusMessage = "正在从线路 ${idx + 1} 下载 v$targetVer APK..."
                    )
                    downloadApkFile(url, outApk)
                    if (outApk.isFile && outApk.length() > 2_000_000L) {
                        ok = true
                        break
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "APK mirror failed ($url): ${e.message}")
                    lastErr = e
                }
            }

            if (!ok) {
                _state.value = _state.value.copy(
                    downloading = false,
                    errorMessage = "下载失败：${lastErr?.message ?: "所有线路不可达"}"
                )
                return@launch
            }

            _state.value = _state.value.copy(
                downloading = false,
                downloadPercent = 100,
                readyApkPath = outApk.absolutePath,
                statusMessage = "✅ 下载完成，正在调起系统覆盖安装（模型与配置完整保留）..."
            )
            triggerInstallIntent(appCtx, outApk)
        }
    }

    fun installReadyApk(context: Context) {
        val path = _state.value.readyApkPath ?: return
        val f = File(path)
        if (f.isFile) {
            triggerInstallIntent(context, f)
        }
    }

    fun triggerInstallIntent(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                _state.value = _state.value.copy(
                    statusMessage = "请先在弹出的系统设置中开启「允许安装未知应用」，返回后点「立即安装已下载更新」即可！"
                )
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
                return
            }
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun downloadApkFile(url: String, outApk: File) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TavernTTS-Android/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
            val body = resp.body ?: throw RuntimeException("Empty body")
            val total = body.contentLength().takeIf { it > 0 } ?: (26L * 1048576L)
            val totalMb = total / 1048576f
            body.byteStream().use { input ->
                BufferedOutputStream(FileOutputStream(outApk), 131_072).use { output ->
                    val buf = ByteArray(131_072)
                    var got = 0L
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        got += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 160) {
                            lastEmit = now
                            val pct = ((got * 99L) / total).toInt().coerceIn(1, 99)
                            _state.value = _state.value.copy(
                                downloadPercent = pct,
                                downloadedMb = got / 1048576f,
                                totalMb = totalMb
                            )
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    fun compareSemver(vA: String, vB: String): Int {
        fun parse(v: String): List<Int> =
            v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parse(vA)
        val b = parse(vB)
        val maxLen = maxOf(a.size, b.size, 3)
        for (i in 0 until maxLen) {
            val na = a.getOrElse(i) { 0 }
            val nb = b.getOrElse(i) { 0 }
            if (na != nb) return na.compareTo(nb)
        }
        return 0
    }
}
