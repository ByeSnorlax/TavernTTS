package org.tauritavern.taverntts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tauritavern.taverntts.engine.DialogueSegmenter
import org.tauritavern.taverntts.engine.DynamicLexiconManager
import org.tauritavern.taverntts.engine.EdgeDrm
import org.tauritavern.taverntts.engine.SegmentRole

class EngineUnitTest {

    @Test
    fun edgeDrmV2MatchesUpstreamPythonTestVectors() {
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeDrm.generateSecMsGecV2(1700000000.0)
        )
        assertEquals(
            "F874552C7FD13031-CEC438FFEAD49307DE451F495958B7E8B89B84C29D840C23CC2F23EB7EAD28FE",
            EdgeDrm.generateSecMsGecV2(1798351600.0)
        )
    }

    @Test
    fun dialogueSegmenterUnwrapsEmphasisQuotesAndPreservesCharacterTags() {
        val sample = "这不过是一场所谓的“契约”罢了，她轻声说：“<<刘涛>>好，我答应你。”随后转身离开。"
        val segs = DialogueSegmenter.segment(
            paragraph = sample,
            splitDialogue = true,
            unwrapEmphasisQuotes = true
        )
        assertEquals(3, segs.size)
        assertEquals(SegmentRole.NARRATOR, segs[0].role)
        assertEquals("这不过是一场所谓的契约罢了，她轻声说：", segs[0].text)

        assertEquals(SegmentRole.CHARACTER, segs[1].role)
        assertEquals("刘涛", segs[1].speakerName)
        assertEquals("好，我答应你。", segs[1].text)

        assertEquals(SegmentRole.NARRATOR, segs[2].role)
        assertEquals("随后转身离开。", segs[2].text)
    }

    @Test
    fun dynamicLexiconSynthesizesCharacterNamesAndThirdToneSandhi() {
        val singles = mapOf(
            "刘" to listOf("l", "iou", "↗"),
            "涛" to listOf("t", "au", "→"),
            "碗" to listOf("u", "an", "↓"),
            "尔" to listOf("ɚ", "↓")
        )
        val liuTao = DynamicLexiconManager.synthesizePhonemesForChineseWord("刘涛", singles)
        assertEquals(listOf("l", "iou", "↗", "t", "au", "→"), liuTao)

        // Two consecutive Tone-3 ("↓") characters trigger Mandarin 3-3 -> 2-3 ("↗", "↓") sandhi
        val wanEr = DynamicLexiconManager.synthesizePhonemesForChineseWord("碗尔", singles)
        assertEquals(listOf("u", "an", "↗", "ɚ", "↓"), wanEr)
        assertTrue(DynamicLexiconManager.BUILTIN_POLYPHONE_HOMOPHONES.any { it.first == "摩挲" && it.second == "摹娑" })
    }

    @Test
    fun stagingDirWithLeadingDotPassesValidationWhenFilesPresent() {
        val tmpRoot = java.nio.file.Files.createTempDirectory("taverntts_test").toFile()
        try {
            val staging = java.io.File(tmpRoot, ".staging_kokoro-multi-lang-v1_1").apply { mkdirs() }
            java.io.RandomAccessFile(java.io.File(staging, "model.int8.onnx"), "rw").use { it.setLength(60_000_000L) }
            java.io.RandomAccessFile(java.io.File(staging, "voices.bin"), "rw").use { it.setLength(12_000_000L) }
            java.io.RandomAccessFile(java.io.File(staging, "tokens.txt"), "rw").use { it.setLength(512L) }
            java.io.RandomAccessFile(java.io.File(staging, "lexicon-zh.txt"), "rw").use { it.setLength(120_000L) }
            assertTrue(org.tauritavern.taverntts.engine.ModelRepository.isValidModelDir(staging))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun kokoroStreamingSplitterKeepsClausesCompactAndPreservesNames() {
        val para = "听见身后手机锁屏那声极轻的咔哒声，正在镜前拨顺右侧深棕长发的刘涛手指明显顿了半秒。透过宽大的全身镜面撞上诸铭扬望过来的深沉视线。"
        val settings = org.tauritavern.taverntts.engine.TtsSettings(
            characterNames = listOf("刘涛", "诸铭扬")
        )
        val pieces = DynamicLexiconManager.splitForKokoroStreaming(para, settings)
        assertTrue(pieces.size >= 3)
        assertTrue(pieces.all { it.length <= 32 })
        assertTrue(pieces.any { it.contains("刘涛") })
        assertTrue(pieces.any { it.contains("诸铭扬") })
    }

    @Test
    fun edgeCanonicalVoiceFormattingAndCatalogSanitization() {
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)",
            org.tauritavern.taverntts.engine.EdgeCloudEngine.formatCanonicalVoiceName("zh-CN-XiaoxiaoNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (zh-CN-liaoning, XiaobeiNeural)",
            org.tauritavern.taverntts.engine.EdgeCloudEngine.formatCanonicalVoiceName("zh-CN-liaoning-XiaobeiNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (zh-TW, HsiaoChenNeural)",
            org.tauritavern.taverntts.engine.EdgeCloudEngine.formatCanonicalVoiceName("zh-TW-HsiaoChenNeural")
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (en-US, AvaMultilingualNeural)",
            org.tauritavern.taverntts.engine.EdgeCloudEngine.formatCanonicalVoiceName("en-US-AvaMultilingualNeural")
        )

        val catalogIds = org.tauritavern.taverntts.engine.VoiceCatalog.edgeVoices.map { it.shortName }.toSet()
        assertTrue(catalogIds.contains("zh-CN-XiaoxiaoNeural"))
        assertTrue(catalogIds.contains("zh-CN-XiaoyiNeural"))
        assertTrue(catalogIds.contains("zh-TW-HsiaoChenNeural"))
        assertTrue(catalogIds.intersect(org.tauritavern.taverntts.engine.VoiceCatalog.REMOVED_AZURE_ONLY_VOICES).isEmpty())

        assertEquals(
            "zh-CN-XiaoyiNeural",
            org.tauritavern.taverntts.engine.VoiceCatalog.sanitizeEdgeVoice("zh-CN-XiaomengNeural", "zh-CN-XiaoyiNeural")
        )
    }

    @Test
    fun bridgeUtf8BodyReaderPreservesChineseAlongsideAsciiTokens() {
        val sample = "{\"chunks\":[\"正在镜前整理耳坠的刘涛，看着1080P和4K屏幕。“<<诸铭扬>>你好！”\"]}"
        val rawBytes = sample.toByteArray(Charsets.UTF_8)
        val decoded = org.tauritavern.taverntts.service.TavernBridgeServer.readExactUtf8(
            java.io.ByteArrayInputStream(rawBytes),
            rawBytes.size
        )
        assertEquals(sample, decoded)
    }

    @Test
    fun edgeStreamingSplitterExtractsFastLeadInAndPreservesFullText() {
        val para = "听见身后手机锁屏那声极轻的咔哒声，正在镜前拨顺右侧深棕长发的刘涛手指明显顿了半秒。透过宽大的全身镜面撞上诸铭扬望过来的深沉视线，她原本端庄舒展的白皙脸颊以肉眼可见的速度漫上一层薄薄的绯红。"
        val leadClauses = DynamicLexiconManager.splitForEdgeStreaming(para, isLeadSegment = true)
        assertTrue(leadClauses.size >= 3)
        // First lead-in clause is compact (<= 28 chars) for sub-second startup
        assertEquals("听见身后手机锁屏那声极轻的咔哒声，", leadClauses.first())
        assertEquals(para, leadClauses.joinToString(""))

        val followClauses = DynamicLexiconManager.splitForEdgeStreaming(para, isLeadSegment = false)
        // <= 140-char non-lead segment stays whole in one neural turn for native cross-sentence flow
        assertEquals(1, followClauses.size)
        assertEquals(para, followClauses.joinToString(""))
    }

    @Test
    fun outerDeadSilenceTrimmerStripsEncoderPaddingWithoutTouchingInteriorSpeech() {
        val sr = 24000
        // 200ms dead head silence + 100ms speech (with a 30ms quiet interior valley) + 350ms dead tail silence
        val headDead = ShortArray(sr / 5) { 10 }
        val active1 = ShortArray(sr / 20) { 4200 }
        val interiorValley = ShortArray((sr * 30) / 1000) { 0 }
        val active2 = ShortArray(sr / 20) { -3800 }
        val tailDead = ShortArray((sr * 350) / 1000) { -15 }
        val allSamples = headDead + active1 + interiorValley + active2 + tailDead

        val rawBytes = ByteArray(allSamples.size * 2)
        java.nio.ByteBuffer.wrap(rawBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            allSamples.forEach { putShort(it) }
        }

        val trimmed = org.tauritavern.taverntts.engine.PcmAudioUtils.trimOuterDeadSilence16Le(
            pcm = rawBytes,
            sampleRate = sr,
            thresholdAbs = 140,
            keepLeadMs = 10,
            keepTailMs = 18
        )
        val trimmedSamples = trimmed.size / 2
        // Expected: 10ms lead (240) + 50ms active1 (1200) + 30ms interiorValley (720) + 50ms active2 (1200) + 18ms tail (432) = 3792 samples
        assertEquals(3792, trimmedSamples)
    }

    @Test
    fun localMultiTtsRoleFormatterAndWavParserRoundTrip() {
        assertEquals(
            "哑光房门在身后合拢。",
            org.tauritavern.taverntts.engine.LocalMultiTtsEngine.formatTextForMultiTtsRole(
                "哑光房门在身后合拢。",
                SegmentRole.NARRATOR
            )
        )
        assertEquals(
            "“现在断网自动切回原本的本地晓晓了。”",
            org.tauritavern.taverntts.engine.LocalMultiTtsEngine.formatTextForMultiTtsRole(
                "现在断网自动切回原本的本地晓晓了。",
                SegmentRole.DIALOGUE
            )
        )

        // Default offline fallback is MULTITTS_XIAOXIAO (instead of Kokoro)
        val defaultSettings = org.tauritavern.taverntts.engine.TtsSettings()
        assertEquals(
            org.tauritavern.taverntts.engine.OfflineFallbackKind.MULTITTS_XIAOXIAO,
            defaultSettings.offlineFallbackKind
        )

        // Verify 16kHz 16-bit WAV round-trip (MultiTTS Narrator Xiaoxiao native sample rate)
        val samplePcm = ByteArray(3200) { idx -> (idx % 97).toByte() }
        val wav16k = org.tauritavern.taverntts.engine.PcmAudioUtils.wrapAsWav(samplePcm, sampleRate = 16000)
        val parsed = org.tauritavern.taverntts.engine.PcmAudioUtils.parseWavToPcm16Le(wav16k)
        assertEquals(16000, parsed.sampleRate)
        assertEquals(samplePcm.size, parsed.pcm16Le.size)
        assertTrue(samplePcm.contentEquals(parsed.pcm16Le))
    }

    @Test
    fun customVitsMeloLexiconFormatterAndVoicePackValidator() {
        val meloSingles = mapOf(
            "摹" to (listOf("m", "o") to listOf("2", "2")),
            "娑" to (listOf("s", "uo") to listOf("1", "1")),
            "碗" to (listOf("w", "an") to listOf("3", "3")),
            "尔" to (listOf("er") to listOf("3"))
        )

        val moSuoLine = org.tauritavern.taverntts.engine.CustomVitsLocalEngine.buildMeloLexiconLine(
            targetWord = "摩挲",
            readingHomophone = "摹娑",
            singles = meloSingles
        )
        assertEquals("摩挲 m o s uo 2 2 1 1", moSuoLine)

        // Two consecutive 3rd-tone characters apply Mandarin 3-3 -> 2-3 sandhi across all phones of first char
        val wanErLine = org.tauritavern.taverntts.engine.CustomVitsLocalEngine.buildMeloLexiconLine(
            targetWord = "碗尔",
            readingHomophone = "碗尔",
            singles = meloSingles
        )
        assertEquals("碗尔 w an er 2 2 3", wanErLine)
        // Token count after word MUST be strictly even so sherpa-onnx MeloTtsLexicon never aborts
        val tokensAfterWord = wanErLine!!.split(" ").drop(1)
        assertEquals(0, tokensAfterWord.size % 2)

        val tmpRoot = java.nio.file.Files.createTempDirectory("taverntts_custom_vits_test").toFile()
        try {
            val packDir = java.io.File(tmpRoot, "voice_blogger").apply { mkdirs() }
            java.io.RandomAccessFile(java.io.File(packDir, "model.onnx"), "rw").use { it.setLength(18_000_000L) }
            java.io.RandomAccessFile(java.io.File(packDir, "tokens.txt"), "rw").use { it.setLength(256L) }
            java.io.RandomAccessFile(java.io.File(packDir, "lexicon.txt"), "rw").use { it.setLength(32_000L) }
            java.io.File(packDir, "voice_meta.json").writeText("{\"name\":\"温柔博主\"}", Charsets.UTF_8)

            assertTrue(org.tauritavern.taverntts.engine.ModelRepository.isValidCustomVitsDir(packDir))
            assertEquals("温柔博主", org.tauritavern.taverntts.engine.CustomVitsLocalEngine.readVoiceDisplayName(packDir))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
