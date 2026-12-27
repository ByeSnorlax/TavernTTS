package org.tauritavern.taverntts.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class KokoroModelSpec(
    val folderName: String,
    val title: String,
    val subtitle: String,
    val archiveName: String,
    val approxSizeMb: Int
) {
    val officialUrl: String
        get() = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$archiveName"

    fun candidateUrls(mirrorMode: String): List<String> {
        val raw = officialUrl
        val ghfast = "https://ghfast.top/$raw"
        val ghproxy = "https://gh-proxy.com/$raw"
        return when (mirrorMode) {
            "ghfast" -> listOf(ghfast, ghproxy, raw)
            "ghproxy" -> listOf(ghproxy, ghfast, raw)
            "github" -> listOf(raw, ghfast, ghproxy)
            else -> listOf(ghfast, ghproxy, raw)
        }
    }
}

data class ModelDownloadProgress(
    val busy: Boolean = false,
    val targetFolder: String = "",
    val stage: String = "",
    val percent: Int = 0,
    val downloadedMb: Float = 0f,
    val totalMb: Float = 0f,
    val error: String? = null
)

object ModelRepository {
    private const val TAG = "ModelRepository"

    val AVAILABLE_MODELS: List<KokoroModelSpec> = listOf(
        KokoroModelSpec(
            folderName = "kokoro-multi-lang-v1_1",
            title = "Kokoro v1.1 多语中文满血版 (FP32 · 推荐一加 Ace 5)",
            subtitle = "103 位中英男女发音人 · 完整浮点精度音质最细腻",
            archiveName = "kokoro-multi-lang-v1_1.tar.bz2",
            approxSizeMb = 348
        ),
        KokoroModelSpec(
            folderName = "kokoro-int8-multi-lang-v1_1",
            title = "Kokoro v1.1 多语中文极速版 (INT8 · 轻量省空间)",
            subtitle = "103 位中英男女发音人 · 体积减半、极低内存占用",
            archiveName = "kokoro-int8-multi-lang-v1_1.tar.bz2",
            approxSizeMb = 140
        )
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _progress = MutableStateFlow(ModelDownloadProgress())
    val progress: StateFlow<ModelDownloadProgress> = _progress.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun modelsRootDir(context: Context): File =
        File(context.filesDir, "models").apply { mkdirs() }

    fun resolveModelDir(context: Context, folderName: String): File? {
        val dir = File(modelsRootDir(context), folderName)
        return if (isValidModelDir(dir)) dir else null
    }

    fun findAnyInstalledModelDir(context: Context): File? {
        val root = modelsRootDir(context)
        return root.listFiles()?.firstOrNull { isValidModelDir(it) }
    }

    fun listInstalledModelFolders(context: Context): Set<String> {
        val root = modelsRootDir(context)
        return root.listFiles()?.filter { isValidModelDir(it) }?.map { it.name }?.toSet() ?: emptySet()
    }

    fun isValidModelDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val hasOnnx = File(dir, "model.onnx").isFile || File(dir, "model.int8.onnx").isFile
        return hasOnnx && File(dir, "voices.bin").isFile && File(dir, "tokens.txt").isFile
    }

    fun deleteModel(context: Context, folderName: String) {
        KokoroLocalEngine.release()
        File(modelsRootDir(context), folderName).deleteRecursively()
    }

    fun cancelActiveDownload() {
        activeJob?.cancel()
        _progress.value = ModelDownloadProgress(stage = "已取消下载")
    }

    fun attachJob(job: Job) {
        activeJob = job
    }

    suspend fun downloadAndInstall(
        context: Context,
        spec: KokoroModelSpec,
        mirrorMode: String = "auto"
    ): Result<File> = withContext(Dispatchers.IO) {
        val tmpArchive = File(context.cacheDir, "${spec.folderName}.download.tar.bz2")
        try {
            _progress.value = ModelDownloadProgress(
                busy = true,
                targetFolder = spec.folderName,
                stage = "正在连接加速源...",
                percent = 0
            )
            var downloaded = false
            var lastErr: Throwable? = null
            for ((idx, url) in spec.candidateUrls(mirrorMode).withIndex()) {
                coroutineContext.ensureActive()
                try {
                    _progress.value = _progress.value.copy(
                        stage = "正在从线路 ${idx + 1} 下载 ${spec.archiveName}..."
                    )
                    downloadUrlToFile(url, tmpArchive, spec.approxSizeMb)
                    downloaded = true
                    break
                } catch (e: Throwable) {
                    coroutineContext.ensureActive()
                    Log.w(TAG, "Mirror failed ($url): ${e.message}")
                    lastErr = e
                }
            }
            if (!downloaded) {
                throw (lastErr ?: RuntimeException("所有下载线路均连接失败，请尝试切换网络或使用本地导入"))
            }

            _progress.value = _progress.value.copy(
                stage = "下载完成，正在解压模型文件（自动跳过冗余语音库加速）...",
                percent = 96
            )
            val destDir = File(modelsRootDir(context), spec.folderName)
            destDir.deleteRecursively()
            destDir.mkdirs()

            FileInputStream(tmpArchive).use { fis ->
                extractTarBz2IntoModelDir(BufferedInputStream(fis, 65536), destDir)
            }

            if (!isValidModelDir(destDir)) {
                throw IllegalStateException("解压后未检测到完整的 model.onnx / voices.bin / tokens.txt")
            }

            KokoroLocalEngine.release()
            AppPrefs.update { it.copy(activeModelFolder = destDir.name) }
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = destDir.name,
                stage = "✅ 模型 ${destDir.name} 安装就绪！",
                percent = 100
            )
            Result.success(destDir)
        } catch (e: Throwable) {
            Log.e(TAG, "Model download/install failed", e)
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = spec.folderName,
                stage = "安装失败",
                error = e.message ?: "未知错误"
            )
            Result.failure(e)
        } finally {
            try { tmpArchive.delete() } catch (_: Exception) {}
        }
    }

    suspend fun importLocalArchive(
        context: Context,
        uri: Uri,
        displayName: String
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val lower = displayName.lowercase()
            val folderName = when {
                lower.contains("int8") && lower.contains("v1_1") -> "kokoro-int8-multi-lang-v1_1"
                lower.contains("v1_1") -> "kokoro-multi-lang-v1_1"
                lower.contains("v1_0") -> "kokoro-multi-lang-v1_0"
                else -> displayName.substringBefore('.').ifBlank { "kokoro-custom-imported" }
            }
            _progress.value = ModelDownloadProgress(
                busy = true,
                targetFolder = folderName,
                stage = "正在从本地压缩包导入 $displayName ...",
                percent = 30
            )
            val destDir = File(modelsRootDir(context), folderName)
            destDir.deleteRecursively()
            destDir.mkdirs()

            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                val buffered = BufferedInputStream(rawIn, 65536)
                if (lower.endsWith(".zip")) {
                    extractZipIntoModelDir(buffered, destDir)
                } else {
                    extractTarBz2IntoModelDir(buffered, destDir)
                }
            } ?: throw IllegalStateException("无法读取所选文件")

            if (!isValidModelDir(destDir)) {
                destDir.deleteRecursively()
                throw IllegalStateException("压缩包内未找到 model(.int8).onnx + voices.bin + tokens.txt")
            }

            KokoroLocalEngine.release()
            AppPrefs.update { it.copy(activeModelFolder = destDir.name) }
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = destDir.name,
                stage = "✅ 本地模型 ${destDir.name} 导入成功！",
                percent = 100
            )
            Result.success(destDir)
        } catch (e: Throwable) {
            Log.e(TAG, "Local archive import failed", e)
            _progress.value = ModelDownloadProgress(
                busy = false,
                stage = "本地导入失败",
                error = e.message ?: "未知错误"
            )
            Result.failure(e)
        }
    }

    private suspend fun downloadUrlToFile(url: String, outFile: File, approxMb: Int) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TavernTTS-Android/1.0")
            .build()
        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw RuntimeException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw RuntimeException("Empty response body")
            val totalBytes = body.contentLength().takeIf { it > 0 } ?: (approxMb.toLong() * 1048576L)
            val totalMb = totalBytes / 1048576f

            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(65536)
                    var downloaded = 0L
                    var lastEmit = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 180) {
                            lastEmit = now
                            val pct = ((downloaded * 94L) / totalBytes).toInt().coerceIn(1, 94)
                            _progress.value = _progress.value.copy(
                                percent = pct,
                                downloadedMb = downloaded / 1048576f,
                                totalMb = totalMb
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun extractTarBz2IntoModelDir(input: InputStream, destDir: File) {
        BZip2CompressorInputStream(input, true).use { bzIn ->
            TarArchiveInputStream(bzIn).use { tarIn ->
                val buf = ByteArray(65536)
                var entry = tarIn.nextEntry
                while (entry != null) {
                    coroutineContext.ensureActive()
                    if (!entry.isDirectory) {
                        val relPath = stripTopDirectory(entry.name)
                        if (shouldKeepModelEntry(relPath)) {
                            val target = safeResolveChild(destDir, relPath)
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { fos ->
                                while (true) {
                                    val r = tarIn.read(buf)
                                    if (r < 0) break
                                    fos.write(buf, 0, r)
                                }
                            }
                        }
                    }
                    entry = tarIn.nextEntry
                }
            }
        }
    }

    private suspend fun extractZipIntoModelDir(input: InputStream, destDir: File) {
        ZipArchiveInputStream(input).use { zipIn ->
            val buf = ByteArray(65536)
            var entry = zipIn.nextEntry
            while (entry != null) {
                coroutineContext.ensureActive()
                if (!entry.isDirectory) {
                    val relPath = stripTopDirectory(entry.name)
                    if (shouldKeepModelEntry(relPath)) {
                        val target = safeResolveChild(destDir, relPath)
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { fos ->
                            while (true) {
                                val r = zipIn.read(buf)
                                if (r < 0) break
                                fos.write(buf, 0, r)
                            }
                        }
                    }
                }
                entry = zipIn.nextEntry
            }
        }
    }

    private fun stripTopDirectory(entryName: String): String {
        val clean = entryName.replace('\\', '/').trimStart('/', '.')
        val slash = clean.indexOf('/')
        if (slash <= 0) return clean
        val firstSeg = clean.substring(0, slash)
        return if (firstSeg.startsWith("kokoro") || firstSeg.contains("multi-lang")) {
            clean.substring(slash + 1)
        } else {
            clean
        }
    }

    private fun shouldKeepModelEntry(relPath: String): Boolean {
        if (relPath.isEmpty()) return false
        // sherpa-onnx v2.0.4 uses lexicon-*.txt directly and ignores espeak-ng-data/ (thousands of tiny files)
        if (relPath.startsWith("espeak-ng-data/") || relPath.contains("/espeak-ng-data/")) return false
        if (relPath.endsWith(".wav") || relPath.endsWith(".mp3")) return false
        return true
    }

    private fun safeResolveChild(parent: File, relPath: String): File {
        val out = File(parent, relPath)
        val canonicalParent = parent.canonicalPath
        val canonicalOut = out.canonicalPath
        require(canonicalOut.startsWith(canonicalParent)) { "Invalid archive entry path: $relPath" }
        return out
    }
}
