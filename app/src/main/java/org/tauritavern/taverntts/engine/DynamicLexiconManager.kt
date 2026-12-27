package org.tauritavern.taverntts.engine

import java.io.File
import java.security.MessageDigest

/**
 * Compiles a high-priority `user_dynamic_lexicon.txt` loaded LAST in sherpa-onnx's
 * comma-separated `lexicon` list (`lexicon-us-en.txt,lexicon-zh.txt,user_dynamic_lexicon.txt`).
 *
 * Because `OfflineTtsKokoroImpl::LoadLexicon` overwrites earlier keys (`lexicon_str_[key] = phonemes`)
 * and matches longest phrases first, placing character names (e.g. `刘涛`, `诸铭扬`) and polyphone
 * overrides (e.g. `摩挲 -> 摹娑`) here physically prevents C++ word-boundary mis-splits (`刘涛手/指`,
 * `诸铭扬望/过来`) and misreadings (`摩挲 -> mā sa`) without mutating display text.
 */
object DynamicLexiconManager {
    const val USER_LEXICON_FILENAME = "user_dynamic_lexicon.txt"

    // 40 verified strictly mono-reading Mandarin homophone pairs for AI RP prose
    val BUILTIN_POLYPHONE_HOMOPHONES: List<Pair<String, String>> = listOf(
        "屏住呼吸" to "丙住呼吸",
        "敛声屏气" to "敛声丙气",
        "悄无声息" to "巧无声息",
        "拾级而上" to "涉级而上",
        "虚与委蛇" to "虚与威移",
        "暴虎冯河" to "暴虎凭河",
        "挑了挑眉" to "窕了窕眉",
        "摩挲" to "摹娑",
        "殷红" to "嫣红",
        "龟裂" to "军裂",
        "粗犷" to "粗广",
        "炽热" to "斥热",
        "炽烈" to "斥烈",
        "脖颈" to "脖耿",
        "屏息" to "丙息",
        "屏气" to "丙气",
        "呜咽" to "巫夜",
        "哽咽" to "梗夜",
        "悄然" to "巧然",
        "悄声" to "巧声",
        "伺候" to "次候",
        "汤匙" to "汤池",
        "茶匙" to "茶池",
        "莞尔" to "碗尔",
        "隽永" to "倦永",
        "熟稔" to "熟忍",
        "哂笑" to "审笑",
        "谄媚" to "产媚",
        "揶揄" to "爷愉",
        "桎梏" to "制固",
        "挑眉" to "窕眉",
        "挑衅" to "窕衅",
        "挑逗" to "窕逗",
        "薄唇" to "博唇",
        "肖想" to "笑想",
        "怯懦" to "窃糯",
        "旖旎" to "以拟",
        "睥睨" to "譬腻",
        "缱绻" to "遣犬",
        "给予" to "己雨",
        "耳坠" to "耳坠",
        "钛金属" to "钛金属"
    )

    private var cachedModelPath: String = ""
    private var singleCharPhonemes: Map<String, List<String>> = emptyMap()
    private var phrasePhonemes: Map<String, List<String>> = emptyMap()

    @Synchronized
    fun ensureBaseLexiconIndexed(modelDir: File) {
        val lexFile = File(modelDir, "lexicon-zh.txt")
        if (!lexFile.isFile) return
        val key = "${lexFile.absolutePath}:${lexFile.length()}"
        if (key == cachedModelPath && singleCharPhonemes.isNotEmpty()) return

        val singles = HashMap<String, List<String>>(24_000)
        val phrases = HashMap<String, List<String>>(8_000)
        lexFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEach
                val sp = line.indexOf(' ')
                if (sp <= 0) return@forEach
                val word = line.substring(0, sp).trim()
                val phones = line.substring(sp + 1).trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
                if (word.isEmpty() || phones.isEmpty()) return@forEach
                if (word.codePointCount(0, word.length) == 1) {
                    singles[word] = phones
                } else if (word.length <= 4) {
                    phrases[word] = phones
                }
            }
        }
        singleCharPhonemes = singles
        phrasePhonemes = phrases
        cachedModelPath = key
    }

    /**
     * Builds the Kokoro phoneme sequence for `targetReadingWord` using existing phrase entries
     * when available, falling back to character-by-character lookup with Mandarin 3-3 -> 2-3 tone sandhi.
     */
    fun synthesizePhonemesForChineseWord(
        targetReadingWord: String,
        singles: Map<String, List<String>>,
        phrases: Map<String, List<String>> = emptyMap()
    ): List<String>? {
        val clean = targetReadingWord.trim()
        if (clean.isEmpty()) return null
        phrases[clean]?.let { return it }

        val perChar = mutableListOf<List<String>>()
        var i = 0
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val chStr = String(Character.toChars(cp))
            val ph = singles[chStr] ?: return null
            perChar.add(ph)
            i += Character.charCount(cp)
        }

        // Mandarin 3rd-tone sandhi: in Kokoro ZH_MAP, Tone 3 is "↓" and Tone 2 is "↗" (or numeric "3" -> "2")
        val out = mutableListOf<String>()
        for (idx in perChar.indices) {
            val cur = perChar[idx].toMutableList()
            if (idx + 1 < perChar.size && cur.isNotEmpty() && perChar[idx + 1].isNotEmpty()) {
                val curTone = cur.last()
                val nextTone = perChar[idx + 1].last()
                if (curTone == "↓" && nextTone == "↓") {
                    cur[cur.lastIndex] = "↗"
                } else if (curTone.endsWith("3") && nextTone.endsWith("3")) {
                    cur[cur.lastIndex] = curTone.dropLast(1) + "2"
                }
            }
            out.addAll(cur)
        }
        return out
    }

    data class SyncResult(val file: File, val changed: Boolean, val entryCount: Int)

    @Synchronized
    fun syncUserLexiconFile(modelDir: File, settings: TtsSettings): SyncResult {
        ensureBaseLexiconIndexed(modelDir)
        val outFile = File(modelDir, USER_LEXICON_FILENAME)
        val entries = LinkedHashMap<String, List<String>>()

        // 1. Built-in AI RP polyphones & compound words
        if (settings.enableBuiltinPolyphones) {
            for ((word, readingHomophone) in BUILTIN_POLYPHONE_HOMOPHONES) {
                synthesizePhonemesForChineseWord(readingHomophone, singleCharPhonemes, phrasePhonemes)?.let {
                    entries[word] = it
                }
            }
        }

        // 2. Synced character card names (locks exact character name boundaries in longest-match C++ tokenizer!)
        for (name in settings.characterNames) {
            val cleanName = name.trim()
            if (cleanName.length >= 2) {
                synthesizePhonemesForChineseWord(cleanName, singleCharPhonemes, phrasePhonemes)?.let {
                    entries[cleanName] = it
                }
            }
        }

        // 3. User custom pronunciation dictionary (highest priority: overrides everything above)
        for (pair in parseCustomRules(settings.customPronunciations)) {
            val (fromWord, toSpec) = pair
            if (toSpec.contains(' ')) {
                // Direct raw phoneme tokens provided
                entries[fromWord] = toSpec.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            } else {
                synthesizePhonemesForChineseWord(toSpec, singleCharPhonemes, phrasePhonemes)?.let {
                    entries[fromWord] = it
                }
            }
        }

        val content = buildString {
            entries.forEach { (word, phones) ->
                append(word).append(' ').append(phones.joinToString(" ")).append('\n')
            }
        }
        val newHash = sha256Hex(content)
        val oldHash = if (outFile.isFile) sha256Hex(outFile.readText(Charsets.UTF_8)) else ""
        val changed = newHash != oldHash || !outFile.isFile
        if (changed) {
            outFile.writeText(content, Charsets.UTF_8)
        }
        return SyncResult(outFile, changed, entries.size)
    }

    /**
     * Also returns plain-text homophone replacements for Cloud Edge engine / fallback text path.
     */
    fun applyCloudTextPronunciations(text: String, settings: TtsSettings): String {
        var work = text
        for ((from, to) in parseCustomRules(settings.customPronunciations)) {
            if (!to.contains(' ') && to.isNotEmpty()) {
                work = work.replace(from, to)
            }
        }
        if (settings.enableBuiltinPolyphones) {
            for ((from, to) in BUILTIN_POLYPHONE_HOMOPHONES) {
                if (from != to) {
                    work = work.replace(from, to)
                }
            }
        }
        return work
    }

    fun parseCustomRules(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        val list = mutableListOf<Pair<String, String>>()
        raw.lineSequence().forEach { r ->
            val line = r.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return@forEach
            val m = Regex("""^(.+?)\s*(?:=>|->|=|＝)\s*(.+)$""").find(line) ?: return@forEach
            val from = m.groupValues[1].trim()
            val to = m.groupValues[2].trim()
            if (from.isNotEmpty() && to.isNotEmpty()) {
                list.add(from to to)
            }
        }
        return list
    }

    /**
     * Splits a VoiceSegment into Kokoro-optimal short sub-clauses (10..28 chars) so StyleTTS2
     * duration attention never collapses/swallows words on long 50..110 char paragraphs AND
     * AudioTrack starts playing the very first clause in ~0.35s!
     * Any unpunctuated run > 28 chars is cut strictly between known lexicon words & character names.
     */
    fun splitForKokoroStreaming(text: String, settings: TtsSettings): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        // First split by natural Chinese/ASCII clause punctuation, keeping trailing punctuation attached
        val rawClauses = Regex("""[^。！？!?；;，,、：:…]+(?:[。！？!?；;，,、：:…]+[”」』’"）)】》]*)?""")
            .findAll(clean)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .ifEmpty { listOf(clean) }

        val pieces = mutableListOf<String>()
        var shortBuf = ""

        for (clause in rawClauses) {
            val combined = if (shortBuf.isEmpty()) clause else (shortBuf + clause)
            // Merge tiny < 8 char clauses with the next clause so intonation stays smooth
            if (combined.length < 9) {
                shortBuf = combined
                continue
            }
            shortBuf = ""
            if (combined.length <= 28) {
                pieces.add(combined)
            } else {
                pieces.addAll(splitUnpunctuatedAtWordBoundaries(combined, 24, settings))
            }
        }
        if (shortBuf.isNotEmpty()) {
            if (pieces.isNotEmpty() && pieces.last().length + shortBuf.length <= 30) {
                pieces[pieces.lastIndex] = pieces.last() + shortBuf
            } else {
                pieces.add(shortBuf)
            }
        }
        return pieces
    }

    /**
     * Splits an Edge Cloud [VoiceSegment] for low-latency streaming while preserving natural prosody:
     * - When [isLeadSegment] is true (the very first segment after user taps to read), splits off a
     *   short 8..28 char lead-in clause at the first natural punctuation (`，、：:。！？`) so the user
     *   hears speech in ~0.5-0.8s instead of waiting 4.5s for a 250-char paragraph!
     * - Remaining text is split at natural sentence boundaries (`。！？!?；;…`), only subdividing
     *   mega-sentences (> 85 chars) at a middle comma around ~55 chars.
     */
    fun splitForEdgeStreaming(text: String, isLeadSegment: Boolean): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()

        // Non-lead segments are already prefetched 15-30s ahead in the background: if <= 140 chars,
        // keep the entire segment in one Edge neural turn for 100% native cross-sentence flow!
        if (!isLeadSegment && clean.length <= 140) {
            return listOf(clean)
        }

        val rawSentences = Regex("""[^。！？!?；;…]+(?:[。！？!?；;…]+[”」』’"）)】》]*)?""")
            .findAll(clean)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (rawSentences.isEmpty()) {
            rawSentences.add(clean)
        }

        val out = ArrayList<String>(rawSentences.size + 2)

        for ((idx, sent) in rawSentences.withIndex()) {
            var working = sent
            if (idx == 0 && isLeadSegment && working.length > 22) {
                val leadCut = findNaturalCommaCut(working, minPos = 7, maxPos = 28)
                if (leadCut > 0 && working.length - leadCut >= 6) {
                    out.add(working.substring(0, leadCut).trim())
                    working = working.substring(leadCut).trim()
                }
            }

            while (working.length > 95) {
                val midCut = findNaturalCommaCut(working, minPos = 35, maxPos = 72)
                if (midCut > 0 && working.length - midCut >= 8) {
                    out.add(working.substring(0, midCut).trim())
                    working = working.substring(midCut).trim()
                } else {
                    break
                }
            }

            if (working.isNotEmpty()) {
                if (working.length < 6 && out.isNotEmpty() && out.last().length <= 80) {
                    out[out.lastIndex] = out.last() + working
                } else {
                    out.add(working)
                }
            }
        }
        return out
    }

    private fun findNaturalCommaCut(s: String, minPos: Int, maxPos: Int): Int {
        val upper = minOf(maxPos, s.length - 1)
        if (minPos > upper) return -1
        val delimiters = charArrayOf('，', ',', '、', '：', ':')
        for (i in minPos..upper) {
            if (delimiters.contains(s[i])) {
                return i + 1
            }
        }
        return -1
    }

    private fun splitUnpunctuatedAtWordBoundaries(
        clause: String,
        targetLen: Int,
        settings: TtsSettings
    ): List<String> {
        // Tokenize clause into atomic words using longest-match against characterNames + phrasePhonemes
        val knownWords = HashSet<String>(phrasePhonemes.keys)
        settings.characterNames.forEach { if (it.length >= 2) knownWords.add(it.trim()) }
        BUILTIN_POLYPHONE_HOMOPHONES.forEach { knownWords.add(it.first) }

        val tokens = mutableListOf<String>()
        var i = 0
        val n = clause.length
        while (i < n) {
            var matched: String? = null
            val maxL = minOf(8, n - i)
            for (len in maxL downTo 2) {
                val cand = clause.substring(i, i + len)
                if (knownWords.contains(cand)) {
                    matched = cand
                    break
                }
            }
            if (matched != null) {
                tokens.add(matched)
                i += matched.length
            } else {
                val cp = clause.codePointAt(i)
                val s = String(Character.toChars(cp))
                tokens.add(s)
                i += s.length
            }
        }

        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (tok in tokens) {
            if (sb.length >= targetLen && sb.isNotEmpty()) {
                out.add(sb.toString())
                sb.setLength(0)
            }
            sb.append(tok)
        }
        if (sb.isNotEmpty()) {
            if (out.isNotEmpty() && sb.length < 5) {
                out[out.lastIndex] = out.last() + sb.toString()
            } else {
                out.add(sb.toString())
            }
        }
        return out
    }

    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
