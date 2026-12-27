package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log

data class SynthesisSubTask(
    val text: String,
    val roleConfig: RoleVoiceConfig,
    val finalSpeed: Float,
    val finalVol: Float,
    val pauseAfterMs: Int,
    val allowFallback: Boolean = true
)

/**
 * Unified paragraph synthesizer supporting:
 * - Fast lead-in + multi-sentence streaming ([buildSubTasks] with `isLeadParagraph`) for both
 *   Kokoro Local and Edge Cloud;
 * - Speculative first-clause pre-warming ([prewarmLeadTextAsync]) when the user taps a sentence;
 * - Direct single-role voice preview ([buildRolePreviewSubTasks]) with zero silent fallback;
 * - Whole-paragraph synthesis ([synthesizeParagraph]) for Android System `TextToSpeechService` & `/forward`.
 */
object DualEngineSynthesizer {
    private const val TAG = "DualEngineSynthesizer"

    @Volatile
    var lastEngineUsedNote: String = "待命"
        private set

    fun buildSubTasks(
        context: Context,
        paragraph: String,
        speedOverride: Float? = null,
        settings: TtsSettings = AppPrefs.current,
        allowFallback: Boolean = true,
        isLeadParagraph: Boolean = false
    ): List<SynthesisSubTask> {
        val segments = DialogueSegmenter.segment(
            paragraph = paragraph,
            splitDialogue = settings.splitDialogue,
            unwrapEmphasisQuotes = settings.unwrapEmphasisQuotes
        )
        if (segments.isEmpty()) return emptyList()

        if (settings.engineKind == EngineKind.KOKORO_LOCAL) {
            ModelRepository.resolveModelDir(context, settings.activeModelFolder)?.let {
                DynamicLexiconManager.ensureBaseLexiconIndexed(it)
            }
        }

        val globalSpeed = (speedOverride ?: settings.globalSpeed).coerceIn(0.4f, 3.8f)
        val tasks = ArrayList<SynthesisSubTask>(segments.size * 3)

        segments.forEachIndexed { segIdx, seg ->
            val roleCfg = resolveRoleConfig(seg, settings)
            appendRoleTasks(
                tasks = tasks,
                rawText = seg.text,
                roleCfg = roleCfg,
                globalSpeed = globalSpeed,
                settings = settings,
                allowFallback = allowFallback,
                isLeadSegment = isLeadParagraph && segIdx == 0
            )
        }
        return tasks
    }

    /**
     * Speculatively pre-warms connection pool (and first lead-in clause MP3 in Edge mode, or ONNX
     * runtime in Kokoro mode) right when the user single-taps a sentence in TT Tavern.
     */
    fun prewarmLeadTextAsync(
        context: Context,
        leadParagraph: String,
        settings: TtsSettings = AppPrefs.current
    ) {
        if (settings.engineKind == EngineKind.KOKORO_LOCAL) {
            KokoroLocalEngine.prewarmAsync(context)
            return
        }
        EdgeCloudEngine.prewarmConnectionsAsync(2, settings.edgeChromiumVersion)
        if (leadParagraph.isBlank()) return
        val firstTask = buildSubTasks(
            context = context,
            paragraph = leadParagraph,
            speedOverride = null,
            settings = settings,
            allowFallback = false,
            isLeadParagraph = true
        ).firstOrNull() ?: return
        val cloudText = DynamicLexiconManager.applyCloudTextPronunciations(firstTask.text, settings)
        EdgeCloudEngine.prewarmMp3ClauseAsync(
            text = cloudText,
            voiceName = firstTask.roleConfig.edgeVoice,
            speedMultiplier = firstTask.finalSpeed,
            pitchHz = firstTask.roleConfig.edgePitchHz,
            chromiumVersion = settings.edgeChromiumVersion
        )
    }

    fun buildRolePreviewSubTasks(
        context: Context,
        sampleText: String,
        roleConfig: RoleVoiceConfig,
        settings: TtsSettings = AppPrefs.current
    ): List<SynthesisSubTask> {
        val clean = sampleText.trim().trim('“', '”', '"', '「', '」')
        if (clean.isEmpty()) return emptyList()

        if (settings.engineKind == EngineKind.KOKORO_LOCAL) {
            ModelRepository.resolveModelDir(context, settings.activeModelFolder)?.let {
                DynamicLexiconManager.ensureBaseLexiconIndexed(it)
            }
        }

        val globalSpeed = settings.globalSpeed.coerceIn(0.4f, 3.8f)
        val tasks = ArrayList<SynthesisSubTask>(4)
        appendRoleTasks(
            tasks = tasks,
            rawText = clean,
            roleCfg = roleConfig,
            globalSpeed = globalSpeed,
            settings = settings,
            allowFallback = false,
            isLeadSegment = true
        )
        return tasks
    }

    private fun appendRoleTasks(
        tasks: MutableList<SynthesisSubTask>,
        rawText: String,
        roleCfg: RoleVoiceConfig,
        globalSpeed: Float,
        settings: TtsSettings,
        allowFallback: Boolean,
        isLeadSegment: Boolean
    ) {
        val finalSpeed = (globalSpeed * roleCfg.baseSpeed).coerceIn(0.35f, 4.0f)
        val finalVol = roleCfg.baseVolume.coerceIn(0.2f, 2.2f)
        val speedScale = finalSpeed.coerceIn(0.75f, 2.4f)

        if (settings.engineKind == EngineKind.KOKORO_LOCAL) {
            val clauses = DynamicLexiconManager.splitForKokoroStreaming(rawText, settings)
            clauses.forEachIndexed { idx, clause ->
                val baseMs = when {
                    clause.endsWith("，") || clause.endsWith(",") || clause.endsWith("、") ||
                        clause.endsWith("：") || clause.endsWith(":") -> 80f
                    idx == clauses.lastIndex -> 145f
                    else -> 145f
                }
                val endPause = (baseMs / speedScale).toInt().coerceIn(30, 190)
                tasks.add(SynthesisSubTask(clause, roleCfg, finalSpeed, finalVol, endPause, allowFallback))
            }
        } else {
            val clauses = DynamicLexiconManager.splitForEdgeStreaming(rawText, isLeadSegment)
            clauses.forEach { clause ->
                // After trimming outer dead MP3 zero-padding (keeping 10ms head + 18ms tail = 28ms),
                // use the exact same tight speed-scaled breath (~145ms / speed) for both intra-paragraph
                // sentence breaks AND inter-paragraph breaks so transitions are completely imperceptible!
                val baseMs = if (
                    clause.endsWith("，") || clause.endsWith(",") || clause.endsWith("、") ||
                    clause.endsWith("：") || clause.endsWith(":")
                ) 75f else 145f
                val endPause = (baseMs / speedScale).toInt().coerceIn(25, 185)
                tasks.add(SynthesisSubTask(clause, roleCfg, finalSpeed, finalVol, endPause, allowFallback))
            }
        }
    }

    fun executeSubTask(
        context: Context,
        task: SynthesisSubTask,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        return when (settings.engineKind) {
            EngineKind.KOKORO_LOCAL -> {
                lastEngineUsedNote = "本地离线 Kokoro (#${task.roleConfig.kokoroSid})"
                KokoroLocalEngine.synthesize(
                    context = context,
                    text = task.text,
                    sid = task.roleConfig.kokoroSid,
                    speed = task.finalSpeed,
                    volumeGain = task.finalVol,
                    settings = settings
                )
            }
            EngineKind.EDGE_CLOUD -> {
                val cloudText = DynamicLexiconManager.applyCloudTextPronunciations(task.text, settings)
                val safeVoice = VoiceCatalog.sanitizeEdgeVoice(
                    task.roleConfig.edgeVoice,
                    "zh-CN-XiaoxiaoNeural"
                )
                try {
                    val c = EdgeCloudEngine.synthesize(
                        context = context,
                        text = cloudText,
                        voiceName = safeVoice,
                        speedMultiplier = task.finalSpeed,
                        volumeGain = task.finalVol,
                        pitchHz = task.roleConfig.edgePitchHz,
                        chromiumVersion = settings.edgeChromiumVersion
                    )
                    val pitchTag = when {
                        task.roleConfig.edgePitchHz > 0 -> " +${task.roleConfig.edgePitchHz}Hz"
                        task.roleConfig.edgePitchHz < 0 -> " ${task.roleConfig.edgePitchHz}Hz"
                        else -> ""
                    }
                    lastEngineUsedNote = "云端满血 (${VoiceCatalog.shortEdgeLabel(safeVoice)}$pitchTag)"
                    c
                } catch (unsupportedErr: EdgeCloudEngine.EdgeVoiceUnsupportedException) {
                    throw unsupportedErr
                } catch (cloudErr: Throwable) {
                    Log.w(TAG, "Edge cloud synthesis failed: ${cloudErr.message}")
                    if (
                        task.allowFallback &&
                        settings.cloudAutoFallbackLocal &&
                        KokoroLocalEngine.isModelInstalled(context, settings.activeModelFolder)
                    ) {
                        lastEngineUsedNote = "⚠️ 云端断网 -> 已降级本地 Kokoro"
                        KokoroLocalEngine.synthesize(
                            context = context,
                            text = task.text,
                            sid = task.roleConfig.kokoroSid,
                            speed = task.finalSpeed,
                            volumeGain = task.finalVol,
                            settings = settings
                        )
                    } else {
                        throw cloudErr
                    }
                }
            }
        }
    }

    fun synthesizeParagraph(
        context: Context,
        paragraph: String,
        speedOverride: Float? = null,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        val tasks = buildSubTasks(context, paragraph, speedOverride, settings, isLeadParagraph = false)
        if (tasks.isEmpty()) return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)
        val parts = ArrayList<PcmChunk>(tasks.size)
        for (t in tasks) {
            val c = executeSubTask(context, t, settings)
            val trimmed = PcmAudioUtils.trimOuterDeadSilence16Le(c.pcm16Le, c.sampleRate)
            if (trimmed.isNotEmpty()) {
                val pad = PcmAudioUtils.silence16Le(t.pauseAfterMs, c.sampleRate)
                parts.add(PcmChunk(trimmed + pad, c.sampleRate))
            }
        }
        return PcmAudioUtils.concatPcmChunks(parts, gapMs = 0)
    }

    private fun resolveRoleConfig(seg: VoiceSegment, settings: TtsSettings): RoleVoiceConfig {
        return when (seg.role) {
            SegmentRole.NARRATOR -> settings.narrator
            SegmentRole.DIALOGUE -> settings.dialogue
            SegmentRole.CHARACTER -> settings.roleMap[seg.speakerName] ?: settings.dialogue
        }
    }
}
