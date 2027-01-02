package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.security.MessageDigest

data class CustomVoicePackInfo(
    val folderName: String,
    val displayName: String,
    val sizeMb: Int
)

/**
 * Native Android `sherpa-onnx` engine for user-trained **MeloTTS / VITS** `.onnx` custom voice packs
 * (trained via our turnkey AutoDL script suite `tools/autodl-custom-voice/`).
 *
 * Includes automatic C++ `MeloTtsLexicon` dynamic word-boundary & polyphone injection: prepends
 * character card names (`刘涛`, `诸铭扬`) and 42 mono-reading polyphone fixes (`摩挲 -> 摹娑`) at the
 * top of `merged_melo_lexicon.txt` (since `MeloTtsLexicon` uses `unordered_map::insert` where first
 * entry wins + `PhraseMatcher` longest-match).
 */
object CustomVitsLocalEngine {
    private const val TAG = "CustomVitsLocalEngine"
    private const val MERGED_LEXICON_NAME = "merged_melo_lexicon.txt"

    private val lock = Any()
    private var tts: OfflineTts? = null
    private var loadedKey: String = ""
    private var sampleRateCached: Int = 44100
    private var numSpeakersCached: Int = 1

    private var cachedLexKey: String = ""
    private var singleCharMeloMap: Map<String, Pair<List<String>, List<String>>> = emptyMap()

    private val NAME_JSON_REGEX = Regex(""""name"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"""")

    fun readVoiceDisplayName(dir: File): String {
        val metaFile = File(dir, "voice_meta.json")
        if (metaFile.isFile) {
            try {
                val raw = metaFile.readText(Charsets.UTF_8)
                val m = NAME_JSON_REGEX.find(raw)
                if (m != null) {
                    val n = m.groupValues[1].replace("\\\"", "\"").trim()
                    if (n.isNotEmpty()) return n
                }
            } catch (_: Throwable) {
            }
        }
        return dir.name
    }

    fun isVoiceInstalled(context: Context, folderName: String = AppPrefs.current.activeCustomVoiceFolder): Boolean =
        ModelRepository.resolveCustomVoiceDir(context, folderName) != null ||
            ModelRepository.findAnyCustomVoiceDir(context) != null

    /**
     * Synthesizes `(phones, tones)` in MeloTTS lexicon format (`word p1 p2 ... t1 t2 ...`)
     * from single-character entries, applying Mandarin 3-3 -> 2-3 tone sandhi automatically.
     */
    internal fun buildMeloLexiconLine(
        targetWord: String,
        readingHomophone: String,
        singles: Map<String, Pair<List<String>, List<String>>>
    ): String? {
        val w = targetWord.trim()
        val r = readingHomophone.trim()
        if (w.isEmpty() || r.isEmpty() || w.contains(' ')) return null

        val charEntries = ArrayList<Pair<List<String>, List<String>>>(r.length)
        var i = 0
        while (i < r.length) {
            val cp = r.codePointAt(i)
            val ch = String(Character.toChars(cp))
            val entry = singles[ch] ?: return null
            if (entry.first.isEmpty() || entry.first.size != entry.second.size) return null
            charEntries.add(entry)
            i += Character.charCount(cp)
        }

        val allPhones = ArrayList<String>(charEntries.size * 2)
        val allTones = ArrayList<String>(charEntries.size * 2)

        for (idx in charEntries.indices) {
            val (phones, tonesOrig) = charEntries[idx]
            val tones = tonesOrig.toMutableList()
            if (idx + 1 < charEntries.size) {
                val nextTones = charEntries[idx + 1].second
                if (tones.isNotEmpty() && nextTones.isNotEmpty() &&
                    tones.last() == "3" && nextTones.last() == "3"
                ) {
                    for (tIdx in tones.indices) {
                        if (tones[tIdx] == "3") tones[tIdx] = "2"
                    }
                }
            }
            allPhones.addAll(phones)
            allTones.addAll(tones)
        }

        if (allPhones.isEmpty() || allPhones.size != allTones.size) return null
        return "$w ${allPhones.joinToString(" ")} ${allTones.joinToString(" ")}"
    }

    @Synchronized
    private fun ensureMergedLexicon(dir: File, settings: TtsSettings): Pair<File, Boolean> {
        val baseLex = File(dir, "lexicon.txt")
        if (!baseLex.isFile) return baseLex to false

        // Check whether base lexicon uses MeloTTS phone+tone format (even token count ending in digits)
        val key = "${baseLex.absolutePath}:${baseLex.length()}"
        if (cachedLexKey != key || singleCharMeloMap.isEmpty()) {
            val singles = HashMap<String, Pair<List<String>, List<String>>>(20_000)
            baseLex.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { raw ->
                    val parts = raw.trim().split(Regex("""\s+"""))
                    if (parts.size >= 3 && ((parts.size - 1) and 1) == 0) {
                        val word = parts[0]
                        if (word.codePointCount(0, word.length) == 1) {
                            val half = (parts.size - 1) / 2
                            val phones = parts.subList(1, 1 + half)
                            val tones = parts.subList(1 + half, parts.size)
                            if (tones.all { it.toIntOrNull() in 0..50 }) {
                                singles[word] = phones to tones
                            }
                        }
                    }
                }
            }
            singleCharMeloMap = singles
            cachedLexKey = key
        }

        if (singleCharMeloMap.size < 500) {
            // Non-Melo VITS lexicon format (e.g. Piper/character frontend): pass original lexicon untouched
            return baseLex to false
        }

        // In MeloTtsLexicon::InitLexicon, unordered_map::insert keeps the FIRST occurrence of each key,
        // so highest-priority rules go FIRST!
        val dynamicLines = LinkedHashMap<String, String>()

        for ((from, to) in DynamicLexiconManager.parseCustomRules(settings.customPronunciations)) {
            if (!to.contains(' ') && !dynamicLines.containsKey(from)) {
                buildMeloLexiconLine(from, to, singleCharMeloMap)?.let { dynamicLines[from] = it }
            }
        }
        for (name in settings.characterNames) {
            val clean = name.trim()
            if (clean.length >= 2 && !dynamicLines.containsKey(clean)) {
                buildMeloLexiconLine(clean, clean, singleCharMeloMap)?.let { dynamicLines[clean] = it }
            }
        }
        if (settings.enableBuiltinPolyphones) {
            for ((word, reading) in DynamicLexiconManager.BUILTIN_POLYPHONE_HOMOPHONES) {
                if (!dynamicLines.containsKey(word)) {
                    buildMeloLexiconLine(word, reading, singleCharMeloMap)?.let { dynamicLines[word] = it }
                }
            }
        }

        if (dynamicLines.isEmpty()) return baseLex to false

        val headerBlock = dynamicLines.values.joinToString("\n") + "\n"
        val sigFile = File(dir, ".merged_melo_sig")
        val mergedFile = File(dir, MERGED_LEXICON_NAME)
        val newSig = sha256Hex("$key|$headerBlock")
        val oldSig = if (sigFile.isFile) sigFile.readText(Charsets.UTF_8).trim() else ""

        if (newSig == oldSig && mergedFile.isFile && mergedFile.length() > baseLex.length()) {
            return mergedFile to false
        }

        mergedFile.outputStream().buffered(131_072).use { out ->
            out.write(headerBlock.toByteArray(Charsets.UTF_8))
            baseLex.inputStream().buffered(131_072).use { inp -> inp.copyTo(out) }
        }
        sigFile.writeText(newSig, Charsets.UTF_8)
        return mergedFile to true
    }

    fun ensureLoaded(context: Context, settings: TtsSettings = AppPrefs.current): Boolean {
        synchronized(lock) {
            val dir = ModelRepository.resolveCustomVoiceDir(context, settings.activeCustomVoiceFolder)
                ?: ModelRepository.findAnyCustomVoiceDir(context)
                ?: return false

            val onnxFile = File(dir, "model.onnx").takeIf { it.isFile }
                ?: File(dir, "model.int8.onnx").takeIf { it.isFile }
                ?: return false
            val tokensFile = File(dir, "tokens.txt").takeIf { it.isFile } ?: return false
            val (lexFile, lexChanged) = ensureMergedLexicon(dir, settings)
            if (!lexFile.isFile) return false

            val fstCandidates = listOf(
                "phone-zh.fst", "date-zh.fst", "number-zh.fst",
                "phone.fst", "date.fst", "number.fst"
            )
            val ruleFsts = fstCandidates.mapNotNull { name ->
                File(dir, name).takeIf { it.isFile }?.absolutePath
            }.joinToString(",")

            val key = "${onnxFile.absolutePath}|threads=${settings.numThreads}|lex=${lexFile.lastModified()}"
            if (tts != null && loadedKey == key && !lexChanged) {
                return true
            }

            try { tts?.free() } catch (_: Throwable) {}
            tts = null

            return try {
                val cfg = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = onnxFile.absolutePath,
                            lexicon = lexFile.absolutePath,
                            tokens = tokensFile.absolutePath,
                            noiseScale = 0.6f,
                            noiseScaleW = 0.8f,
                            lengthScale = 1.0f
                        ),
                        numThreads = settings.numThreads.coerceIn(1, 8),
                        debug = false,
                        provider = "cpu"
                    ),
                    ruleFsts = ruleFsts,
                    maxNumSentences = 1,
                    silenceScale = 1.0f
                )
                val instance = OfflineTts(assetManager = null, config = cfg)
                tts = instance
                loadedKey = key
                sampleRateCached = instance.sampleRate().takeIf { it > 0 } ?: 44100
                numSpeakersCached = instance.numSpeakers().takeIf { it > 0 } ?: 1
                Log.i(TAG, "Loaded Custom VITS/Melo voice from ${dir.name} (sr=$sampleRateCached, speakers=$numSpeakersCached)")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed loading Custom VITS/Melo voice from ${dir.name}", e)
                tts = null
                loadedKey = ""
                false
            }
        }
    }

    fun synthesize(
        context: Context,
        text: String,
        speed: Float,
        volumeGain: Float,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        if (text.isBlank()) return PcmChunk(ByteArray(0), sampleRateCached)
        synchronized(lock) {
            if (!ensureLoaded(context, settings)) {
                throw IllegalStateException("尚未导入私人定制语音包，请先在「模型库」导入训练导出的 .zip 语音包")
            }
            val engine = tts ?: throw IllegalStateException("私人语音引擎未就绪")
            val safeSpeed = speed.coerceIn(0.35f, 4.0f)
            val genCfg = GenerationConfig(
                silenceScale = 1.0f,
                speed = safeSpeed,
                sid = 0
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
                if (isVoiceInstalled(appCtx)) {
                    ensureLoaded(appCtx, AppPrefs.current)
                }
            } catch (_: Throwable) {
            }
        }.apply {
            name = "CustomVitsPrewarmThread"
            isDaemon = true
            start()
        }
    }

    fun release() {
        synchronized(lock) {
            try { tts?.free() } catch (_: Throwable) {}
            tts = null
            loadedKey = ""
        }
    }

    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
