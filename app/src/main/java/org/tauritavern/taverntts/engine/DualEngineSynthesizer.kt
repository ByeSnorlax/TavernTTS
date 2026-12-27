package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log

/**
 * Unified paragraph synthesizer:
 * 1. Splits each paragraph into Narrator / Dialogue / Named-Character segments via [DialogueSegmenter];
 * 2. Applies each role's independent `baseSpeed * globalSpeed` and `baseVolume` (solving natural speed mismatch);
 * 3. Routes to [KokoroLocalEngine] (offline primary) or [EdgeCloudEngine] (free cloud full Xiaoxiao),
 *    automatically falling back to [KokoroLocalEngine] if cloud is unreachable.
 */
object DualEngineSynthesizer {
    private const val TAG = "DualEngineSynthesizer"

    @Volatile
    var lastEngineUsedNote: String = "待命"
        private set

    fun synthesizeParagraph(
        context: Context,
        paragraph: String,
        speedOverride: Float? = null,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        val segments = DialogueSegmenter.segment(
            paragraph = paragraph,
            splitDialogue = settings.splitDialogue,
            unwrapEmphasisQuotes = settings.unwrapEmphasisQuotes
        )
        if (segments.isEmpty()) {
            return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)
        }

        val globalSpeed = (speedOverride ?: settings.globalSpeed).coerceIn(0.4f, 3.8f)
        val pcmParts = ArrayList<PcmChunk>(segments.size)

        for (seg in segments) {
            val roleCfg = resolveRoleConfig(seg, settings)
            val finalSpeed = (globalSpeed * roleCfg.baseSpeed).coerceIn(0.35f, 4.0f)
            val finalVol = roleCfg.baseVolume.coerceIn(0.2f, 2.2f)

            val chunk = when (settings.engineKind) {
                EngineKind.KOKORO_LOCAL -> {
                    lastEngineUsedNote = "本地离线 Kokoro"
                    KokoroLocalEngine.synthesize(
                        context = context,
                        text = seg.text,
                        sid = roleCfg.kokoroSid,
                        speed = finalSpeed,
                        volumeGain = finalVol,
                        settings = settings
                    )
                }
                EngineKind.EDGE_CLOUD -> {
                    val cloudText = DynamicLexiconManager.applyCloudTextPronunciations(seg.text, settings)
                    try {
                        val c = EdgeCloudEngine.synthesize(
                            context = context,
                            text = cloudText,
                            voiceName = roleCfg.edgeVoice,
                            speedMultiplier = finalSpeed,
                            volumeGain = finalVol,
                            pitchHz = roleCfg.edgePitchHz,
                            chromiumVersion = settings.edgeChromiumVersion
                        )
                        lastEngineUsedNote = "云端满血 (${roleCfg.edgeVoice.removePrefix("zh-CN-").removeSuffix("Neural")})"
                        c
                    } catch (cloudErr: Throwable) {
                        Log.w(TAG, "Edge cloud synthesis failed: ${cloudErr.message}")
                        if (settings.cloudAutoFallbackLocal && KokoroLocalEngine.isModelInstalled(context, settings.activeModelFolder)) {
                            lastEngineUsedNote = "云端断网 -> 已自动降级本地 Kokoro"
                            KokoroLocalEngine.synthesize(
                                context = context,
                                text = seg.text,
                                sid = roleCfg.kokoroSid,
                                speed = finalSpeed,
                                volumeGain = finalVol,
                                settings = settings
                            )
                        } else {
                            throw cloudErr
                        }
                    }
                }
            }
            if (chunk.pcm16Le.isNotEmpty()) {
                pcmParts.add(chunk)
            }
        }

        return PcmAudioUtils.concatPcmChunks(pcmParts, gapMs = 95)
    }

    private fun resolveRoleConfig(seg: VoiceSegment, settings: TtsSettings): RoleVoiceConfig {
        return when (seg.role) {
            SegmentRole.NARRATOR -> settings.narrator
            SegmentRole.DIALOGUE -> settings.dialogue
            SegmentRole.CHARACTER -> settings.roleMap[seg.speakerName] ?: settings.dialogue
        }
    }
}
