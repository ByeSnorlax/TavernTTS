package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File

object KokoroLocalEngine {
    private const val TAG = "KokoroLocalEngine"

    private val lock = Any()
    private var tts: OfflineTts? = null
    private var loadedModelKey: String = ""
    private var numSpeakersCached: Int = 103
    private var sampleRateCached: Int = 24000

    fun isModelInstalled(context: Context, folderName: String = AppPrefs.current.activeModelFolder): Boolean {
        val dir = ModelRepository.resolveModelDir(context, folderName) ?: return false
        val hasOnnx = File(dir, "model.onnx").isFile || File(dir, "model.int8.onnx").isFile
        return hasOnnx && File(dir, "voices.bin").isFile && File(dir, "tokens.txt").isFile
    }

    fun ensureLoaded(context: Context, settings: TtsSettings = AppPrefs.current): Boolean {
        synchronized(lock) {
            val dir = ModelRepository.resolveModelDir(context, settings.activeModelFolder)
                ?: ModelRepository.findAnyInstalledModelDir(context)
                ?: return false

            val onnxFile = File(dir, "model.onnx").takeIf { it.isFile }
                ?: File(dir, "model.int8.onnx").takeIf { it.isFile }
                ?: return false
            val voicesFile = File(dir, "voices.bin").takeIf { it.isFile } ?: return false
            val tokensFile = File(dir, "tokens.txt").takeIf { it.isFile } ?: return false

            val syncRes = DynamicLexiconManager.syncUserLexiconFile(dir, settings)

            val lexFiles = mutableListOf<String>()
            File(dir, "lexicon-zh.txt").takeIf { it.isFile }?.let { lexFiles.add(it.absolutePath) }
            File(dir, "lexicon-us-en.txt").takeIf { it.isFile }?.let { lexFiles.add(it.absolutePath) }
            if (syncRes.file.isFile && syncRes.entryCount > 0) {
                // Loaded LAST so user_dynamic_lexicon.txt overrides base lexicon-zh.txt in sherpa-onnx!
                lexFiles.add(syncRes.file.absolutePath)
            }

            val dictSubDir = File(dir, "dict").takeIf { it.isDirectory }?.absolutePath ?: ""

            val fstCandidates = listOf(
                "phone-zh.fst", "date-zh.fst", "number-zh.fst",
                "phone.fst", "date.fst", "number.fst"
            )
            val ruleFsts = fstCandidates.mapNotNull { name ->
                File(dir, name).takeIf { it.isFile }?.absolutePath
            }.joinToString(",")

            val modelKey = "${onnxFile.absolutePath}|threads=${settings.numThreads}|lex=${syncRes.file.lastModified()}"
            if (tts != null && loadedModelKey == modelKey && !syncRes.changed) {
                return true
            }

            try {
                tts?.free()
            } catch (_: Exception) {
            }
            tts = null

            return try {
                val cfg = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        kokoro = OfflineTtsKokoroModelConfig(
                            model = onnxFile.absolutePath,
                            voices = voicesFile.absolutePath,
                            tokens = tokensFile.absolutePath,
                            dataDir = "",
                            dictDir = dictSubDir,
                            lexicon = lexFiles.joinToString(",")
                        ),
                        numThreads = settings.numThreads.coerceIn(1, 8),
                        debug = false,
                        provider = "cpu"
                    ),
                    ruleFsts = ruleFsts,
                    maxNumSentences = 1,
                    // CRITICAL: must be 1.0f! Kotlin Tts.kt defaulted to 0.2f which triggered
                    // ScaleSilence(0.2f) energy stripping and chopped quiet consonants/syllables!
                    silenceScale = 1.0f
                )
                val instance = OfflineTts(assetManager = null, config = cfg)
                tts = instance
                loadedModelKey = modelKey
                sampleRateCached = instance.sampleRate().takeIf { it > 0 } ?: 24000
                numSpeakersCached = instance.numSpeakers().takeIf { it > 0 } ?: 103
                Log.i(TAG, "Loaded Kokoro model from ${dir.name} (speakers=$numSpeakersCached, sr=$sampleRateCached, userLex=${syncRes.entryCount})")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize Kokoro OfflineTts", e)
                tts = null
                loadedModelKey = ""
                false
            }
        }
    }

    fun synthesize(
        context: Context,
        text: String,
        sid: Int,
        speed: Float,
        volumeGain: Float,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        if (text.isBlank()) return PcmChunk(ByteArray(0), sampleRateCached)
        synchronized(lock) {
            if (!ensureLoaded(context, settings)) {
                throw IllegalStateException("本地离线模型尚未安装，请先在「离线模型库」下载或导入 Kokoro v1.1 模型")
            }
            val engine = tts ?: throw IllegalStateException("Kokoro 引擎未就绪")
            val safeSid = sid.coerceIn(0, (numSpeakersCached - 1).coerceAtLeast(0))
            val safeSpeed = speed.coerceIn(0.35f, 4.0f)

            // CRITICAL: silenceScale = 1.0f disables ScaleSilence waveform chopping, and
            // max_words_in_sentence = 32 keeps Kokoro within its trained StyleTTS2 phoneme window!
            val genCfg = GenerationConfig(
                silenceScale = 1.0f,
                speed = safeSpeed,
                sid = safeSid,
                extra = mapOf(
                    "min_words_in_sentence" to "3",
                    "max_words_in_sentence" to "32"
                )
            )
            val generated = engine.generateWithConfig(text, genCfg)
            val sr = generated.sampleRate.takeIf { it > 0 } ?: sampleRateCached
            val pcm16 = PcmAudioUtils.floatToPcm16Le(generated.samples, volumeGain)
            return PcmChunk(pcm16, sr)
        }
    }

    fun prewarmAsync(context: Context) {
        val appCtx = context.applicationContext
        Thread {
            try {
                if (isModelInstalled(appCtx)) {
                    ensureLoaded(appCtx, AppPrefs.current)
                }
            } catch (_: Throwable) {
            }
        }.apply {
            name = "KokoroPrewarmThread"
            isDaemon = true
            start()
        }
    }

    fun release() {
        synchronized(lock) {
            try {
                tts?.free()
            } catch (_: Exception) {
            }
            tts = null
            loadedModelKey = ""
        }
    }
}
