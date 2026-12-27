package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log

data class SynthesisSubTask(
    val text: String,
    val roleConfig: RoleVoiceConfig,
    val finalSpeed: Float,
    val finalVol: Float,
    val pauseAfterMs: Int
)

/**
 * Unified paragraph synthesizer supporting BOTH:
 * - Streaming sub-clause synthesis ([buildSubTasks] + [executeSubTask]) so the first 15-char clause
 *   plays out in ~0.35s while remaining clauses synthesize concurrently in the background;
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
        settings: TtsSettings = AppPrefs.current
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

        for (seg in segments) {
            val roleCfg = resolveRoleConfig(seg, settings)
            val finalSpeed = (globalSpeed * roleCfg.baseSpeed).coerceIn(0.35f, 4.0f)
            val finalVol = roleCfg.baseVolume.coerceIn(0.2f, 2.2f)

            if (settings.engineKind == EngineKind.KOKORO_LOCAL) {
                val clauses = DynamicLexiconManager.splitForKokoroStreaming(seg.text, settings)
                clauses.forEachIndexed { idx, clause ->
                    val endPause = when {
                        idx == clauses.lastIndex -> 95
                        clause.endsWith("。") || clause.endsWith("！") || clause.endsWith("？") ||
                            clause.endsWith("!") || clause.endsWith("?") || clause.endsWith("；") -> 110
                        else -> 45
                    }
                    tasks.add(SynthesisSubTask(clause, roleCfg, finalSpeed, finalVol, endPause))
                }
            } else {
                // Edge Cloud handles full VoiceSegment (~100-250 chars) in ~0.4s with rich cross-sentence prosody
                tasks.add(SynthesisSubTask(seg.text, roleCfg, finalSpeed, finalVol, 95))
            }
        }
        return tasks
    }

    fun executeSubTask(
        context: Context,
        task: SynthesisSubTask,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        return when (settings.engineKind) {
            EngineKind.KOKORO_LOCAL -> {
                lastEngineUsedNote = "本地离线 Kokoro"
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
                try {
                    val c = EdgeCloudEngine.synthesize(
                        context = context,
                        text = cloudText,
                        voiceName = task.roleConfig.edgeVoice,
                        speedMultiplier = task.finalSpeed,
                        volumeGain = task.finalVol,
                        pitchHz = task.roleConfig.edgePitchHz,
                        chromiumVersion = settings.edgeChromiumVersion
                    )
                    lastEngineUsedNote = "云端满血 (${task.roleConfig.edgeVoice.removePrefix("zh-CN-").removeSuffix("Neural")})"
                    c
                } catch (cloudErr: Throwable) {
                    Log.w(TAG, "Edge cloud synthesis failed: ${cloudErr.message}")
                    if (settings.cloudAutoFallbackLocal && KokoroLocalEngine.isModelInstalled(context, settings.activeModelFolder)) {
                        lastEngineUsedNote = "云端断网 -> 已降级本地 Kokoro"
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
        val tasks = buildSubTasks(context, paragraph, speedOverride, settings)
        if (tasks.isEmpty()) return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)
        val parts = ArrayList<PcmChunk>(tasks.size)
        for (t in tasks) {
            val c = executeSubTask(context, t, settings)
            if (c.pcm16Le.isNotEmpty()) {
                val pad = PcmAudioUtils.silence16Le(t.pauseAfterMs, c.sampleRate)
                parts.add(PcmChunk(c.pcm16Le + pad, c.sampleRate))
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
