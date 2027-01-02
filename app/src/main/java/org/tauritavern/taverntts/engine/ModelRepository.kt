package org.tauritavern.taverntts.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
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
    private const val IO_BUF_SIZE = 262_144 // 256 KB buffer for faster BZip2 streaming

    // Application-wide SupervisorJob scope so switching tabs or minimizing the Activity NEVER cancels downloads/decompression!
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            subtitle = "103 位中英男女发音人 · 体积减半、解压更快",
            archiveName = "kokoro-int8-multi-lang-v1_1.tar.bz2",
            approxSizeMb = 140
        )
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _progress = MutableStateFlow(ModelDownloadProgress())
    val progress: StateFlow<ModelDownloadProgress> = _progress.asStateFlow()

    private val _modelsChangedTick = MutableStateFlow(0)
    val modelsChangedTick: StateFlow<Int> = _modelsChangedTick.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun modelsRootDir(context: Context): File =
        File(context.filesDir, "models").apply { mkdirs() }

    fun customVoicesRootDir(context: Context): File =
        File(context.filesDir, "custom_voices").apply { mkdirs() }

    fun resolveCustomVoiceDir(context: Context, folderName: String): File? {
        if (folderName.isBlank()) return null
        val dir = File(customVoicesRootDir(context), folderName)
        return if (isValidCustomVitsDir(dir)) dir else null
    }

    fun findAnyCustomVoiceDir(context: Context): File? {
        val root = customVoicesRootDir(context)
        return root.listFiles()?.firstOrNull { !it.name.startsWith(".") && isValidCustomVitsDir(it) }
    }

    fun listInstalledCustomVoices(context: Context): List<CustomVoicePackInfo> {
        val root = customVoicesRootDir(context)
        val dirs = root.listFiles()?.filter { !it.name.startsWith(".") && isValidCustomVitsDir(it) }
            ?: emptyList()
        return dirs.sortedBy { it.name }.map { dir ->
            val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            CustomVoicePackInfo(
                folderName = dir.name,
                displayName = CustomVitsLocalEngine.readVoiceDisplayName(dir),
                sizeMb = (bytes / 1048576L).toInt().coerceAtLeast(1)
            )
        }
    }

    fun isValidCustomVitsDir(dir: File): Boolean = validateCustomVitsDirDetail(dir) == null

    fun validateCustomVitsDirDetail(dir: File): String? {
        if (!dir.isDirectory) return "目录不存在"
        val fp32 = File(dir, "model.onnx")
        val int8 = File(dir, "model.int8.onnx")
        val onnxOk = (fp32.isFile && fp32.length() > 10_000_000L) ||
            (int8.isFile && int8.length() > 8_000_000L)
        if (!onnxOk) {
            return "缺少 model.onnx (或体积异常 <10MB)"
        }
        val tokens = File(dir, "tokens.txt")
        if (!tokens.isFile || tokens.length() < 40L) {
            return "缺少 tokens.txt"
        }
        val lex = File(dir, "lexicon.txt")
        if (!lex.isFile || lex.length() < 5_000L) {
            return "缺少 lexicon.txt"
        }
        return null
    }

    fun deleteCustomVoice(context: Context, folderName: String) {
        CustomVitsLocalEngine.release()
        File(customVoicesRootDir(context), folderName).deleteRecursively()
        val remaining = findAnyCustomVoiceDir(context)
        AppPrefs.update { cur ->
            if (cur.activeCustomVoiceFolder == folderName) {
                cur.copy(activeCustomVoiceFolder = remaining?.name.orEmpty())
            } else cur
        }
        _modelsChangedTick.value++
    }

    fun resolveModelDir(context: Context, folderName: String): File? {
        val dir = File(modelsRootDir(context), folderName)
        return if (isValidModelDir(dir)) dir else null
    }

    fun findAnyInstalledModelDir(context: Context): File? {
        val root = modelsRootDir(context)
        return root.listFiles()?.firstOrNull { !it.name.startsWith(".") && isValidModelDir(it) }
    }

    fun listInstalledModelFolders(context: Context): Set<String> {
        val root = modelsRootDir(context)
        return root.listFiles()
            ?.filter { !it.name.startsWith(".") && isValidModelDir(it) }
            ?.map { it.name }
            ?.toSet() ?: emptySet()
    }

    /**
     * Strict completeness check: verifies minimum real file sizes so a previously interrupted
     * extraction can never masquerade as a valid installed model.
     * Note: do NOT reject `dir.name.startsWith(".")` here because `stagingDir` is `.staging_*`!
     */
    fun isValidModelDir(dir: File): Boolean = validateModelDirDetail(dir) == null

    fun validateModelDirDetail(dir: File): String? {
        if (!dir.isDirectory) return "目录不存在"
        val fp32 = File(dir, "model.onnx")
        val int8 = File(dir, "model.int8.onnx")
        val onnxOk = (fp32.isFile && fp32.length() > 150_000_000L) ||
            (int8.isFile && int8.length() > 40_000_000L)
        if (!onnxOk) {
            return "缺少 model(.int8).onnx 或体积不完整 (fp32=${fp32.length() / 1048576}MB, int8=${int8.length() / 1048576}MB)"
        }
        val voices = File(dir, "voices.bin")
        if (!voices.isFile || voices.length() < 5_000_000L) {
            return "voices.bin 缺失或不完整 (${voices.length() / 1048576}MB)"
        }
        val tokens = File(dir, "tokens.txt")
        if (!tokens.isFile || tokens.length() < 100L) {
            return "tokens.txt 缺失 (${tokens.length()}B)"
        }
        val lexZh = File(dir, "lexicon-zh.txt")
        if (!lexZh.isFile || lexZh.length() < 50_000L) {
            return "lexicon-zh.txt 缺失或不完整 (${lexZh.length() / 1024}KB)"
        }
        return null
    }

    fun deleteModel(context: Context, folderName: String) {
        KokoroLocalEngine.release()
        File(modelsRootDir(context), folderName).deleteRecursively()
        _modelsChangedTick.value++
    }

    fun cancelActiveDownload() {
        activeJob?.cancel(CancellationException("用户手动取消"))
        activeJob = null
        _progress.value = ModelDownloadProgress(stage = "已手动取消下载/解压")
    }

    fun startDownloadInBackground(
        context: Context,
        spec: KokoroModelSpec,
        mirrorMode: String = "auto"
    ) {
        if (_progress.value.busy) return
        val appCtx = context.applicationContext
        activeJob = repoScope.launch {
            downloadAndInstallInternal(appCtx, spec, mirrorMode)
            _modelsChangedTick.value++
        }
    }

    fun startImportInBackground(
        context: Context,
        uri: Uri,
        displayName: String,
        onComplete: ((Result<File>) -> Unit)? = null
    ) {
        if (_progress.value.busy) return
        val appCtx = context.applicationContext
        activeJob = repoScope.launch {
            val res = importLocalArchiveInternal(appCtx, uri, displayName)
            _modelsChangedTick.value++
            onComplete?.invoke(res)
        }
    }

    private suspend fun downloadAndInstallInternal(
        context: Context,
        spec: KokoroModelSpec,
        mirrorMode: String
    ): Result<File> {
        val tmpArchive = File(context.cacheDir, "${spec.folderName}.download.tar.bz2")
        val stagingDir = File(modelsRootDir(context), ".staging_${spec.folderName}")
        try {
            stagingDir.deleteRecursively()
            _progress.value = ModelDownloadProgress(
                busy = true,
                targetFolder = spec.folderName,
                stage = "正在连接加速源（切换标签页或退后台不会中断）...",
                percent = 1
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
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.w(TAG, "Mirror failed ($url): ${e.message}")
                    lastErr = e
                }
            }
            if (!downloaded) {
                throw (lastErr ?: RuntimeException("所有下载线路均连接失败，请切换网络或使用本地导入"))
            }

            stagingDir.mkdirs()
            _progress.value = _progress.value.copy(
                stage = "下载完成，开始 BZip2 流式解压（约需 30~60 秒，请稍候）...",
                percent = 90
            )

            FileInputStream(tmpArchive).use { fis ->
                extractTarBz2IntoModelDir(
                    input = BufferedInputStream(fis, IO_BUF_SIZE),
                    destDir = stagingDir,
                    expectedUncompressedMb = if (spec.approxSizeMb > 250) 410f else 195f
                )
            }

            val invalidReason = validateModelDirDetail(stagingDir)
            if (invalidReason != null) {
                throw IllegalStateException("解压校验未通过：$invalidReason")
            }

            val destDir = File(modelsRootDir(context), spec.folderName)
            KokoroLocalEngine.release()
            destDir.deleteRecursively()
            if (!stagingDir.renameTo(destDir)) {
                stagingDir.copyRecursively(destDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            File(destDir, ".install_complete").writeText("ok", Charsets.UTF_8)
            try { tmpArchive.delete() } catch (_: Exception) {}

            AppPrefs.update { it.copy(activeModelFolder = destDir.name) }
            KokoroLocalEngine.prewarmAsync(context)
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = destDir.name,
                stage = "✅ 模型 ${destDir.name} 安装并校验完成！现在可以直接朗读了。",
                percent = 100
            )
            return Result.success(destDir)
        } catch (ce: CancellationException) {
            stagingDir.deleteRecursively()
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = spec.folderName,
                stage = "已取消"
            )
            return Result.failure(ce)
        } catch (e: Throwable) {
            Log.e(TAG, "Model download/install failed", e)
            stagingDir.deleteRecursively()
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = spec.folderName,
                stage = "安装失败",
                error = e.message ?: "未知错误"
            )
            return Result.failure(e)
        } finally {
            try { tmpArchive.delete() } catch (_: Exception) {}
            try { stagingDir.deleteRecursively() } catch (_: Exception) {}
        }
    }

    private suspend fun importLocalArchiveInternal(
        context: Context,
        uri: Uri,
        displayName: String
    ): Result<File> {
        val lower = displayName.lowercase()
        val folderName = when {
            lower.contains("int8") && lower.contains("v1_1") -> "kokoro-int8-multi-lang-v1_1"
            lower.contains("v1_1") -> "kokoro-multi-lang-v1_1"
            lower.contains("v1_0") -> "kokoro-multi-lang-v1_0"
            else -> displayName.substringBefore('.').ifBlank { "kokoro-custom-imported" }
        }
        val stagingDir = File(modelsRootDir(context), ".staging_$folderName")
        try {
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            _progress.value = ModelDownloadProgress(
                busy = true,
                targetFolder = folderName,
                stage = "正在解压本地模型包 $displayName ...",
                percent = 10
            )

            context.contentResolver.openInputStream(uri)?.use { rawIn ->
                val buffered = BufferedInputStream(rawIn, IO_BUF_SIZE)
                if (lower.endsWith(".zip")) {
                    extractZipIntoModelDir(buffered, stagingDir)
                } else {
                    extractTarBz2IntoModelDir(buffered, stagingDir, 410f)
                }
            } ?: throw IllegalStateException("无法读取所选文件")

            flattenSingleNestedSubfolderIfNeeded(stagingDir)

            // Auto-detect whether the user imported a Custom VITS/MeloTTS voice pack (`lexicon.txt` without `voices.bin`)
            // vs an official Kokoro pack (`voices.bin` + `lexicon-zh.txt`)!
            val isCustomVits = isValidCustomVitsDir(stagingDir) && !File(stagingDir, "voices.bin").isFile
            if (isCustomVits) {
                val safeCustomFolder = displayName
                    .substringBeforeLast('.')
                    .replace(Regex("""[^a-zA-Z0-9_\-\u4e00-\u9fff]"""), "_")
                    .trim('_')
                    .ifBlank { "custom_voice" }
                val customDest = File(customVoicesRootDir(context), safeCustomFolder)
                CustomVitsLocalEngine.release()
                customDest.deleteRecursively()
                if (!stagingDir.renameTo(customDest)) {
                    stagingDir.copyRecursively(customDest, overwrite = true)
                    stagingDir.deleteRecursively()
                }
                val label = CustomVitsLocalEngine.readVoiceDisplayName(customDest)
                AppPrefs.update {
                    it.copy(
                        activeCustomVoiceFolder = customDest.name,
                        engineKind = EngineKind.CUSTOM_VITS
                    )
                }
                CustomVitsLocalEngine.prewarmAsync(context)
                _progress.value = ModelDownloadProgress(
                    busy = false,
                    targetFolder = customDest.name,
                    stage = "✅ 私人定制语音包「$label」导入成功并已自动启用！现在可以直接试听了。",
                    percent = 100
                )
                return Result.success(customDest)
            }

            val invalidReason = validateModelDirDetail(stagingDir)
            if (invalidReason != null) {
                throw IllegalStateException("压缩包校验未通过：$invalidReason")
            }

            val destDir = File(modelsRootDir(context), folderName)
            KokoroLocalEngine.release()
            destDir.deleteRecursively()
            if (!stagingDir.renameTo(destDir)) {
                stagingDir.copyRecursively(destDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            File(destDir, ".install_complete").writeText("ok", Charsets.UTF_8)

            AppPrefs.update { it.copy(activeModelFolder = destDir.name) }
            KokoroLocalEngine.prewarmAsync(context)
            _progress.value = ModelDownloadProgress(
                busy = false,
                targetFolder = destDir.name,
                stage = "✅ 本地模型 ${destDir.name} 导入校验成功！",
                percent = 100
            )
            return Result.success(destDir)
        } catch (e: Throwable) {
            Log.e(TAG, "Local archive import failed", e)
            stagingDir.deleteRecursively()
            _progress.value = ModelDownloadProgress(
                busy = false,
                stage = "本地导入失败",
                error = e.message ?: "未知错误"
            )
            return Result.failure(e)
        } finally {
            try { stagingDir.deleteRecursively() } catch (_: Exception) {}
        }
    }

    private suspend fun downloadUrlToFile(url: String, outFile: File, approxMb: Int) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "TavernTTS-Android/1.0.1")
            .build()
        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw RuntimeException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw RuntimeException("Empty response body")
            val totalBytes = body.contentLength().takeIf { it > 0 } ?: (approxMb.toLong() * 1048576L)
            val totalMb = totalBytes / 1048576f

            body.byteStream().use { input ->
                BufferedOutputStream(FileOutputStream(outFile), IO_BUF_SIZE).use { output ->
                    val buf = ByteArray(IO_BUF_SIZE)
                    var downloaded = 0L
                    var lastEmit = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 200) {
                            lastEmit = now
                            val pct = ((downloaded * 88L) / totalBytes).toInt().coerceIn(1, 88)
                            _progress.value = _progress.value.copy(
                                percent = pct,
                                downloadedMb = downloaded / 1048576f,
                                totalMb = totalMb
                            )
                        }
                    }
                    output.flush()
                }
            }
        }
    }

    private suspend fun extractTarBz2IntoModelDir(
        input: InputStream,
        destDir: File,
        expectedUncompressedMb: Float
    ) {
        BZip2CompressorInputStream(input, true).use { bzIn ->
            TarArchiveInputStream(bzIn).use { tarIn ->
                val buf = ByteArray(IO_BUF_SIZE)
                var extractedBytes = 0L
                var lastEmit = 0L
                var entry = tarIn.nextEntry
                while (entry != null) {
                    coroutineContext.ensureActive()
                    if (!entry.isDirectory) {
                        val relPath = stripTopDirectory(entry.name)
                        if (shouldKeepModelEntry(relPath)) {
                            val target = safeResolveChild(destDir, relPath)
                            target.parentFile?.mkdirs()
                            val shortName = relPath.substringAfterLast('/')
                            BufferedOutputStream(FileOutputStream(target), IO_BUF_SIZE).use { fos ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val r = tarIn.read(buf)
                                    if (r < 0) break
                                    fos.write(buf, 0, r)
                                    extractedBytes += r
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmit > 250) {
                                        lastEmit = now
                                        val extMb = extractedBytes / 1048576f
                                        val ratio = (extMb / expectedUncompressedMb).coerceIn(0f, 1f)
                                        val pct = 90 + (ratio * 9f).toInt()
                                        _progress.value = _progress.value.copy(
                                            stage = "正在解压 $shortName（已解压 ${String.format(Locale.US, "%.0f", extMb)} MB，切页面不会中断）...",
                                            percent = pct
                                        )
                                    }
                                }
                                fos.flush()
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
            val buf = ByteArray(IO_BUF_SIZE)
            var extractedBytes = 0L
            var lastEmit = 0L
            var entry = zipIn.nextEntry
            while (entry != null) {
                coroutineContext.ensureActive()
                if (!entry.isDirectory) {
                    val relPath = stripTopDirectory(entry.name)
                    if (shouldKeepModelEntry(relPath)) {
                        val target = safeResolveChild(destDir, relPath)
                        target.parentFile?.mkdirs()
                        val shortName = relPath.substringAfterLast('/')
                        BufferedOutputStream(FileOutputStream(target), IO_BUF_SIZE).use { fos ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val r = zipIn.read(buf)
                                if (r < 0) break
                                fos.write(buf, 0, r)
                                extractedBytes += r
                                val now = System.currentTimeMillis()
                                if (now - lastEmit > 250) {
                                    lastEmit = now
                                    val extMb = extractedBytes / 1048576f
                                    _progress.value = _progress.value.copy(
                                        stage = "正在解压 $shortName（已解压 ${String.format(Locale.US, "%.0f", extMb)} MB）...",
                                        percent = 95
                                    )
                                }
                            }
                            fos.flush()
                        }
                    }
                }
                entry = zipIn.nextEntry
            }
        }
    }

    private fun flattenSingleNestedSubfolderIfNeeded(dir: File) {
        if (File(dir, "model.onnx").isFile || File(dir, "model.int8.onnx").isFile) return
        val children = dir.listFiles()?.filter { !it.name.startsWith("__MACOSX") } ?: return
        val singleDir = children.singleOrNull { it.isDirectory } ?: return
        if (File(singleDir, "model.onnx").isFile || File(singleDir, "model.int8.onnx").isFile) {
            singleDir.listFiles()?.forEach { child ->
                val target = File(dir, child.name)
                if (!child.renameTo(target)) {
                    child.copyRecursively(target, overwrite = true)
                    child.deleteRecursively()
                }
            }
            singleDir.deleteRecursively()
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
