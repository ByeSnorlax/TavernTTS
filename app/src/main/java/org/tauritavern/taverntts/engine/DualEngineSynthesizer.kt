package org.tauritavern.taverntts.engine

import android.content.Context
import android.util.Log

data class SynthesisSubTask(
    val text: String,
    val role: SegmentRole,
    val roleConfig: RoleVoiceConfig,
    val finalSpeed: Float,
    val finalVol: Float,
    val pauseAfterMs: Int,
    val allowFallback: Boolean = true
)

/**
 * Unified paragraph synthesizer supporting:
 * - **Edge Cloud Full Xiaoxiao** (`EDGE_CLOUD`) with automatic 0ms offline failover to the user's
 *   **Original Local Offline Xiaoxiao in MultiTTS** (`MULTITTS_XIAOXIAO`, default) or `KOKORO_LOCAL`;
 * - **Direct Local Offline Xiaoxiao (`MULTITTS_LOCAL`)** via Android IBinder `synthesizeToFile`;
 * - **Local Kokoro v1.1-zh (`KOKORO_LOCAL`)** via `sherpa-onnx`.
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
                role = seg.role,
                roleCfg = roleCfg,
                globalSpeed = globalSpeed,
                settings = settings,
                allowFallback = allowFallback,
                isLeadSegment = isLeadParagraph && segIdx == 0
            )
        }
        return tasks
    }

    fun prewarmLeadTextAsync(
        context: Context,
        leadParagraph: String,
        settings: TtsSettings = AppPrefs.current
    ) {
        when (settings.engineKind) {
            EngineKind.KOKORO_LOCAL -> {
                KokoroLocalEngine.prewarmAsync(context)
                return
            }
            EngineKind.CUSTOM_VITS -> {
                CustomVitsLocalEngine.prewarmAsync(context)
                if (settings.customVoiceDialogueOnly && EdgeCloudEngine.isNetworkLikelyAvailable(context)) {
                    EdgeCloudEngine.prewarmConnectionsAsync(1, settings.edgeChromiumVersion)
                }
                return
            }
            EngineKind.MULTITTS_LOCAL -> {
                LocalMultiTtsEngine.prewarmAsync(context, settings)
                return
            }
            EngineKind.EDGE_CLOUD -> {
                if (settings.cloudAutoFallbackLocal &&
                    settings.offlineFallbackKind == OfflineFallbackKind.MULTITTS_XIAOXIAO
                ) {
                    LocalMultiTtsEngine.prewarmAsync(context, settings)
                }
                if (!EdgeCloudEngine.isNetworkLikelyAvailable(context)) {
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
        }
    }

    fun buildRolePreviewSubTasks(
        context: Context,
        sampleText: String,
        roleConfig: RoleVoiceConfig,
        role: SegmentRole = SegmentRole.NARRATOR,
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
            role = role,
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
        role: SegmentRole,
        roleCfg: RoleVoiceConfig,
        globalSpeed: Float,
        settings: TtsSettings,
        allowFallback: Boolean,
        isLeadSegment: Boolean
    ) {
        val finalSpeed = (globalSpeed * roleCfg.baseSpeed).coerceIn(0.35f, 4.0f)
        val finalVol = roleCfg.baseVolume.coerceIn(0.2f, 2.2f)
        val speedScale = finalSpeed.coerceIn(0.75f, 2.4f)

        val useLocalClauseSplit = settings.engineKind == EngineKind.KOKORO_LOCAL ||
            (settings.engineKind == EngineKind.CUSTOM_VITS &&
                !(settings.customVoiceDialogueOnly && role == SegmentRole.NARRATOR))

        if (useLocalClauseSplit) {
            val clauses = DynamicLexiconManager.splitForKokoroStreaming(rawText, settings)
            clauses.forEachIndexed { idx, clause ->
                val baseMs = when {
                    clause.endsWith("，") || clause.endsWith(",") || clause.endsWith("、") ||
                        clause.endsWith("：") || clause.endsWith(":") -> 80f
                    idx == clauses.lastIndex -> 145f
                    else -> 145f
                }
                val endPause = (baseMs / speedScale).toInt().coerceIn(30, 190)
                tasks.add(SynthesisSubTask(clause, role, roleCfg, finalSpeed, finalVol, endPause, allowFallback))
            }
        } else {
            val clauses = DynamicLexiconManager.splitForEdgeStreaming(rawText, isLeadSegment)
            clauses.forEach { clause ->
                val baseMs = if (
                    clause.endsWith("，") || clause.endsWith(",") || clause.endsWith("、") ||
                    clause.endsWith("：") || clause.endsWith(":")
                ) 75f else 145f
                val endPause = (baseMs / speedScale).toInt().coerceIn(25, 185)
                tasks.add(SynthesisSubTask(clause, role, roleCfg, finalSpeed, finalVol, endPause, allowFallback))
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
            EngineKind.CUSTOM_VITS -> {
                // Optional RP Hybrid Mode: narrator uses Xiaoxiao (Cloud Edge -> Offline MultiTTS fallback),
                // while character dialogue speaks in the user's custom trained voice!
                if (settings.customVoiceDialogueOnly && task.role == SegmentRole.NARRATOR) {
                    return executeSubTask(
                        context = context,
                        task = task,
                        settings = settings.copy(engineKind = EngineKind.EDGE_CLOUD)
                    )
                }
                val dir = ModelRepository.resolveCustomVoiceDir(context, settings.activeCustomVoiceFolder)
                    ?: ModelRepository.findAnyCustomVoiceDir(context)
                val label = dir?.let { CustomVitsLocalEngine.readVoiceDisplayName(it) } ?: "私人声线"
                lastEngineUsedNote = "🎤 私人声线 ($label)"
                CustomVitsLocalEngine.synthesize(
                    context = context,
                    text = task.text,
                    speed = task.finalSpeed,
                    volumeGain = task.finalVol,
                    settings = settings
                )
            }
            EngineKind.MULTITTS_LOCAL -> {
                val fixedText = DynamicLexiconManager.applyCloudTextPronunciations(task.text, settings)
                lastEngineUsedNote = "本地离线晓晓 (MultiTTS)"
                LocalMultiTtsEngine.synthesize(
                    context = context,
                    text = fixedText,
                    role = task.role,
                    speedMultiplier = task.finalSpeed,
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
                    Log.w(TAG, "Edge cloud unavailable (${cloudErr.message}), checking offline fallback...")
                    if (task.allowFallback && settings.cloudAutoFallbackLocal) {
                        executeOfflineFallback(context, task, cloudText, settings, cloudErr)
                    } else {
                        throw cloudErr
                    }
                }
            }
        }
    }

    private fun executeOfflineFallback(
        context: Context,
        task: SynthesisSubTask,
        correctedText: String,
        settings: TtsSettings,
        originalErr: Throwable
    ): PcmChunk {
        val hasMultiTts = LocalMultiTtsEngine.isAnyExternalEngineAvailable(context, settings.externalTtsPackage)
        val hasCustomVits = CustomVitsLocalEngine.isVoiceInstalled(context, settings.activeCustomVoiceFolder)
        val hasKokoro = KokoroLocalEngine.isModelInstalled(context, settings.activeModelFolder)

        if (settings.offlineFallbackKind == OfflineFallbackKind.CUSTOM_VITS && hasCustomVits) {
            lastEngineUsedNote = "📴 断网降级 -> 私人声线"
            return CustomVitsLocalEngine.synthesize(
                context = context,
                text = task.text,
                speed = task.finalSpeed,
                volumeGain = task.finalVol,
                settings = settings
            )
        }

        if (settings.offlineFallbackKind == OfflineFallbackKind.MULTITTS_XIAOXIAO) {
            if (hasMultiTts) {
                return try {
                    val c = LocalMultiTtsEngine.synthesize(
                        context = context,
                        text = correctedText,
                        role = task.role,
                        speedMultiplier = task.finalSpeed,
                        volumeGain = task.finalVol,
                        settings = settings
                    )
                    lastEngineUsedNote = "📴 断网降级 -> 本地离线晓晓"
                    c
                } catch (mttsErr: Throwable) {
                    Log.w(TAG, "MultiTTS fallback failed (${mttsErr.message})")
                    if (hasKokoro) {
                        lastEngineUsedNote = "📴 断网降级 -> 本地 Kokoro"
                        KokoroLocalEngine.synthesize(
                            context = context,
                            text = task.text,
                            sid = task.roleConfig.kokoroSid,
                            speed = task.finalSpeed,
                            volumeGain = task.finalVol,
                            settings = settings
                        )
                    } else {
                        throw mttsErr
                    }
                }
            } else if (hasKokoro) {
                lastEngineUsedNote = "📴 断网降级 -> 本地 Kokoro (未装MultiTTS)"
                return KokoroLocalEngine.synthesize(
                    context = context,
                    text = task.text,
                    sid = task.roleConfig.kokoroSid,
                    speed = task.finalSpeed,
                    volumeGain = task.finalVol,
                    settings = settings
                )
            }
            throw originalErr
        } else {
            if (hasKokoro) {
                lastEngineUsedNote = "📴 断网降级 -> 本地 Kokoro"
                return KokoroLocalEngine.synthesize(
                    context = context,
                    text = task.text,
                    sid = task.roleConfig.kokoroSid,
                    speed = task.finalSpeed,
                    volumeGain = task.finalVol,
                    settings = settings
                )
            } else if (hasMultiTts) {
                val c = LocalMultiTtsEngine.synthesize(
                    context = context,
                    text = correctedText,
                    role = task.role,
                    speedMultiplier = task.finalSpeed,
                    volumeGain = task.finalVol,
                    settings = settings
                )
                lastEngineUsedNote = "📴 断网降级 -> 本地离线晓晓"
                return c
            }
            throw originalErr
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
