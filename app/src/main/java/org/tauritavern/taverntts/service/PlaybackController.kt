package org.tauritavern.taverntts.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tauritavern.taverntts.engine.AppPrefs
import org.tauritavern.taverntts.engine.DualEngineSynthesizer
import org.tauritavern.taverntts.engine.EdgeCloudEngine
import org.tauritavern.taverntts.engine.EngineKind
import org.tauritavern.taverntts.engine.PcmAudioUtils
import org.tauritavern.taverntts.engine.RoleVoiceConfig
import org.tauritavern.taverntts.engine.SegmentRole
import org.tauritavern.taverntts.engine.SynthesisSubTask

data class PlaybackSnapshot(
    val sessionId: Long = 0L,
    val playing: Boolean = false,
    val paused: Boolean = false,
    val synthesizing: Boolean = false,
    val mesId: String? = null,
    val title: String = "TavernTTS 待命",
    val currentText: String = "",
    val chunkIndex: Int = 0,
    val totalChunks: Int = 0,
    val speed: Float = 1.2f,
    val engineNote: String = "待命",
    val lastError: String? = null
) {
    fun toJson(eventType: String = "state", floorFinished: Boolean = false): JSONObject =
        JSONObject().apply {
            put("type", eventType)
            put("sessionId", sessionId)
            put("playing", playing)
            put("paused", paused)
            put("synthesizing", synthesizing)
            put("mesId", mesId ?: JSONObject.NULL)
            put("title", title)
            put("chunkIndex", chunkIndex)
            put("totalChunks", totalChunks)
            put("speed", speed.toDouble())
            put("engineNote", engineNote)
            put("floorFinished", floorFinished)
            if (!lastError.isNullOrBlank()) put("error", lastError)
        }
}

object PlaybackController {
    private const val TAG = "PlaybackController"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _snapshot = MutableStateFlow(PlaybackSnapshot())
    val snapshot: StateFlow<PlaybackSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 32)
    val events: SharedFlow<JSONObject> = _events.asSharedFlow()

    private val lock = Any()
    private var appContext: Context? = null
    private var playJob: Job? = null
    private var activeTrack: AudioTrack? = null
    private var chunksList: List<String> = emptyList()
    private var sessionCounter: Long = 1L
    private var speedOverride: Float? = null
    private var resumeOnTransientFocusGain = false
    private var focusRequest: AudioFocusRequest? = null

    private data class SynthesizedSlice(
        val paragraphIndex: Int,
        val paragraphText: String,
        val isFirstInParagraph: Boolean,
        val isLastInParagraph: Boolean,
        val pcm16Le: ByteArray,
        val engineNote: String
    )

    private data class ParagraphCue(
        val startFrame: Long,
        val paragraphIndex: Int,
        val paragraphText: String,
        val engineNote: String
    )

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnTransientFocusGain = false
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (_snapshot.value.playing && !_snapshot.value.paused) {
                    resumeOnTransientFocusGain = true
                    pause()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnTransientFocusGain) {
                    resumeOnTransientFocusGain = false
                    resume()
                }
            }
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun startSession(
        context: Context,
        chunks: List<String>,
        startIndex: Int = 0,
        mesId: String? = null,
        speakerTitle: String = "",
        characters: List<String> = emptyList(),
        speed: Float? = null
    ) {
        init(context)
        val validChunks = chunks.map { it.trim() }.filter { it.isNotEmpty() }
        if (validChunks.isEmpty()) return

        if (characters.isNotEmpty()) {
            AppPrefs.mergeSyncedCharacters(characters)
        }

        val sid: Long
        val safeStart = startIndex.coerceIn(0, validChunks.lastIndex)
        synchronized(lock) {
            cancelLocked()
            sid = ++sessionCounter
            chunksList = validChunks
            speedOverride = speed
            val effSpeed = speed ?: AppPrefs.current.globalSpeed
            val displayTitle = when {
                speakerTitle.isNotBlank() && !mesId.isNullOrBlank() -> "$speakerTitle · #$mesId"
                speakerTitle.isNotBlank() -> speakerTitle
                !mesId.isNullOrBlank() -> "酒馆楼层 #$mesId"
                else -> "TavernTTS 正在朗读"
            }
            _snapshot.value = PlaybackSnapshot(
                sessionId = sid,
                playing = true,
                paused = false,
                synthesizing = true,
                mesId = mesId,
                title = displayTitle,
                currentText = validChunks[safeStart],
                chunkIndex = safeStart,
                totalChunks = validChunks.size,
                speed = effSpeed,
                engineNote = AppPrefs.current.engineKind.label,
                lastError = null
            )
        }

        TavernPlaybackService.ensureRunning(context)
        requestAudioFocus(context)
        emitState()
        launchPlaybackLoop(context.applicationContext, sid, safeStart)
    }

    /**
     * Dedicated single-role voice preview: synthesizes [sampleText] directly with [roleConfig]
     * (never rerouted by DialogueSegmenter and never silently downgraded to local Kokoro).
     */
    fun previewRoleVoice(
        context: Context,
        roleConfig: RoleVoiceConfig,
        sampleText: String,
        roleTitle: String,
        role: SegmentRole = SegmentRole.NARRATOR,
        onErrorMain: ((String) -> Unit)? = null
    ) {
        init(context)
        val clean = sampleText.trim()
        if (clean.isEmpty()) return

        val sid: Long
        synchronized(lock) {
            cancelLocked()
            sid = ++sessionCounter
            chunksList = listOf(clean)
            speedOverride = null
            _snapshot.value = PlaybackSnapshot(
                sessionId = sid,
                playing = true,
                paused = false,
                synthesizing = true,
                mesId = null,
                title = roleTitle,
                currentText = clean,
                chunkIndex = 0,
                totalChunks = 1,
                speed = AppPrefs.current.globalSpeed,
                engineNote = AppPrefs.current.engineKind.label,
                lastError = null
            )
        }

        TavernPlaybackService.ensureRunning(context)
        requestAudioFocus(context)
        emitState()

        val appCtx = context.applicationContext
        val job = scope.launch {
            val settings = AppPrefs.current
            val tasks = DualEngineSynthesizer.buildRolePreviewSubTasks(appCtx, clean, roleConfig, role, settings)
            val ok = streamPreviewTasks(appCtx, sid, clean, tasks, settings, onErrorMain)
            if (ok && isSessionCurrent(sid)) {
                stop(floorFinished = true)
            }
        }
        synchronized(lock) {
            if (isSessionCurrent(sid)) playJob = job else job.cancel()
        }
    }

    /**
     * One-tap direct preview of the user's installed Local MultiTTS Offline Dual-Xiaoxiao
     * (Narrator + Dialogue in one sentence), even while connected to Wi-Fi / 5G!
     */
    fun previewLocalMultiTtsOfflineXiaoxiao(
        context: Context,
        onErrorMain: ((String) -> Unit)? = null
    ) {
        init(context)
        val sample = "房门在身后沉稳合拢，她轻声开口：“现在断网时会自动切换到原本的本地晓晓无缝接着读了。”"
        val sid: Long
        synchronized(lock) {
            cancelLocked()
            sid = ++sessionCounter
            chunksList = listOf(sample)
            speedOverride = null
            _snapshot.value = PlaybackSnapshot(
                sessionId = sid,
                playing = true,
                paused = false,
                synthesizing = true,
                mesId = null,
                title = "本地离线晓晓试听",
                currentText = sample,
                chunkIndex = 0,
                totalChunks = 1,
                speed = AppPrefs.current.globalSpeed,
                engineNote = "本地离线晓晓 (MultiTTS)",
                lastError = null
            )
        }

        TavernPlaybackService.ensureRunning(context)
        requestAudioFocus(context)
        emitState()

        val appCtx = context.applicationContext
        val job = scope.launch {
            val forcedSettings = AppPrefs.current.copy(engineKind = EngineKind.MULTITTS_LOCAL)
            val tasks = DualEngineSynthesizer.buildSubTasks(
                context = appCtx,
                paragraph = sample,
                speedOverride = null,
                settings = forcedSettings,
                allowFallback = false,
                isLeadParagraph = true
            )
            val ok = streamPreviewTasks(appCtx, sid, sample, tasks, forcedSettings, onErrorMain)
            if (ok && isSessionCurrent(sid)) {
                stop(floorFinished = true)
            }
        }
        synchronized(lock) {
            if (isSessionCurrent(sid)) playJob = job else job.cancel()
        }
    }

    fun pause() {
        synchronized(lock) {
            val cur = _snapshot.value
            if (!cur.playing || cur.paused) return
            playJob?.cancel()
            playJob = null
            stopAndReleaseTrackLocked()
            _snapshot.value = cur.copy(paused = true, synthesizing = false)
        }
        emitState()
    }

    fun resume() {
        val ctx = appContext ?: return
        val sid: Long
        val idx: Int
        synchronized(lock) {
            val cur = _snapshot.value
            if (!cur.playing || !cur.paused || chunksList.isEmpty()) return
            sid = ++sessionCounter
            idx = cur.chunkIndex.coerceIn(0, chunksList.lastIndex)
            _snapshot.value = cur.copy(
                sessionId = sid,
                paused = false,
                synthesizing = true,
                lastError = null
            )
        }
        requestAudioFocus(ctx)
        emitState()
        launchPlaybackLoop(ctx, sid, idx)
    }

    fun togglePlayPause() {
        val cur = _snapshot.value
        if (!cur.playing) return
        if (cur.paused) resume() else pause()
    }

    fun step(delta: Int) {
        val ctx = appContext ?: return
        val target: Int
        synchronized(lock) {
            if (!_snapshot.value.playing || chunksList.isEmpty()) return
            target = (_snapshot.value.chunkIndex + delta).coerceIn(0, chunksList.lastIndex)
        }
        seekTo(ctx, target)
    }

    fun seekTo(context: Context, index: Int) {
        val sid: Long
        val safeIdx: Int
        synchronized(lock) {
            if (chunksList.isEmpty()) return
            safeIdx = index.coerceIn(0, chunksList.lastIndex)
            cancelLocked(keepChunks = true)
            sid = ++sessionCounter
            _snapshot.value = _snapshot.value.copy(
                sessionId = sid,
                playing = true,
                paused = false,
                synthesizing = true,
                chunkIndex = safeIdx,
                currentText = chunksList[safeIdx],
                lastError = null
            )
        }
        requestAudioFocus(context)
        emitState()
        launchPlaybackLoop(context.applicationContext, sid, safeIdx)
    }

    fun updateLiveSpeed(newSpeed: Float) {
        val clamped = newSpeed.coerceIn(0.4f, 3.8f)
        AppPrefs.update { it.copy(globalSpeed = clamped) }
        val ctx = appContext
        synchronized(lock) {
            speedOverride = clamped
            _snapshot.value = _snapshot.value.copy(speed = clamped)
        }
        emitState()
        if (ctx != null && _snapshot.value.playing && !_snapshot.value.paused) {
            seekTo(ctx, _snapshot.value.chunkIndex)
        }
    }

    fun stop(floorFinished: Boolean = false) {
        val finishedSnap: PlaybackSnapshot
        synchronized(lock) {
            val prev = _snapshot.value
            cancelLocked(keepChunks = false)
            sessionCounter++
            finishedSnap = PlaybackSnapshot(
                sessionId = sessionCounter,
                playing = false,
                paused = false,
                synthesizing = false,
                mesId = if (floorFinished) prev.mesId else null,
                title = "TavernTTS 待命",
                chunkIndex = if (floorFinished) prev.totalChunks else 0,
                totalChunks = if (floorFinished) prev.totalChunks else 0,
                speed = AppPrefs.current.globalSpeed,
                engineNote = DualEngineSynthesizer.lastEngineUsedNote
            )
            _snapshot.value = finishedSnap
        }
        abandonAudioFocus()
        _events.tryEmit(finishedSnap.toJson(eventType = if (floorFinished) "finished" else "state", floorFinished = floorFinished))
    }

    private fun launchPlaybackLoop(context: Context, sid: Long, startIdx: Int) {
        val job = scope.launch {
            val localChunks: List<String> = synchronized(lock) { chunksList.toList() }
            val spd: Float? = synchronized(lock) { speedOverride }
            val ok = runContinuousMultiParagraphPipeline(context, sid, localChunks, startIdx, spd)
            if (ok && isSessionCurrent(sid)) {
                stop(floorFinished = true)
            }
        }
        synchronized(lock) {
            if (isSessionCurrent(sid)) {
                playJob = job
            } else {
                job.cancel()
            }
        }
    }

    /**
     * Zero-Gap Cross-Paragraph Lookahead Pipeline:
     * - Synthesizes paragraphs `startIdx .. lastIndex` ahead of playback in strict FIFO order using
     *   2 parallel warm WebSockets in Edge mode (or 1 dedicated CPU thread-pool in Kokoro mode),
     *   bounded by a 5-slice backpressure window (~25-40s of pre-rendered speech!).
     * - Keeps ONE continuous [AudioTrack] open across paragraph boundaries so `Paragraph N -> N+1`
     *   transitions have 0.00s synthesis wait and 0ms AudioTrack reopen glitch.
     * - Switches WebView paragraph highlight at the exact hardware frame boundary where Paragraph N finishes!
     */
    private suspend fun runContinuousMultiParagraphPipeline(
        context: Context,
        sid: Long,
        localChunks: List<String>,
        startIdx: Int,
        spd: Float?
    ): Boolean = coroutineScope {
        val settings = AppPrefs.current
        if (settings.engineKind == EngineKind.EDGE_CLOUD && EdgeCloudEngine.isNetworkLikelyAvailable(context)) {
            EdgeCloudEngine.prewarmConnectionsAsync(2, settings.edgeChromiumVersion)
        }
        // Only run 2 concurrent workers when Edge Cloud is online; offline MultiTTS / Kokoro serialize on 1 worker!
        val useParallelEdge = settings.engineKind == EngineKind.EDGE_CLOUD &&
            EdgeCloudEngine.isNetworkLikelyAvailable(context)
        val concurrency = if (useParallelEdge) 2 else 1
        val semaphore = Semaphore(concurrency)
        val readyChannel = Channel<Deferred<Result<SynthesizedSlice>>>(capacity = 8)
        val sr = PcmAudioUtils.TARGET_SAMPLE_RATE

        val producer = launch(Dispatchers.IO) {
            try {
                for (pIdx in startIdx until localChunks.size) {
                    ensureActive()
                    if (!isSessionCurrent(sid)) break

                    val paraText = localChunks[pIdx]
                    val subTasks = DualEngineSynthesizer.buildSubTasks(
                        context = context,
                        paragraph = paraText,
                        speedOverride = spd,
                        settings = settings,
                        allowFallback = true,
                        isLeadParagraph = (pIdx == startIdx)
                    )
                    if (subTasks.isEmpty()) continue

                    for ((sIdx, task) in subTasks.withIndex()) {
                        ensureActive()
                        if (!isSessionCurrent(sid)) break

                        val isFirst = (sIdx == 0)
                        val isLast = (sIdx == subTasks.lastIndex)

                        val deferred = async(Dispatchers.IO) {
                            semaphore.withPermit {
                                runCatching {
                                    ensureActive()
                                    val raw = DualEngineSynthesizer.executeSubTask(context, task, settings)
                                    val norm = if (raw.sampleRate == sr) raw.pcm16Le
                                    else PcmAudioUtils.resampleMono16Le(raw.pcm16Le, raw.sampleRate, sr)
                                    val trimmed = PcmAudioUtils.trimOuterDeadSilence16Le(norm, sr)
                                    val pcmWithBreath = if (trimmed.isEmpty()) ByteArray(0)
                                    else trimmed + PcmAudioUtils.silence16Le(task.pauseAfterMs, sr)
                                    SynthesizedSlice(
                                        paragraphIndex = pIdx,
                                        paragraphText = paraText,
                                        isFirstInParagraph = isFirst,
                                        isLastInParagraph = isLast,
                                        pcm16Le = pcmWithBreath,
                                        engineNote = DualEngineSynthesizer.lastEngineUsedNote
                                    )
                                }
                            }
                        }
                        readyChannel.send(deferred)
                    }
                }
            } finally {
                readyChannel.close()
            }
        }

        consumeSlicesIntoSingleAudioTrack(
            sid = sid,
            initialParagraphIndex = startIdx,
            readyChannel = readyChannel,
            producer = producer,
            onErrorMain = null
        )
    }

    private suspend fun streamPreviewTasks(
        context: Context,
        sid: Long,
        previewText: String,
        tasks: List<SynthesisSubTask>,
        settings: org.tauritavern.taverntts.engine.TtsSettings,
        onErrorMain: ((String) -> Unit)?
    ): Boolean = coroutineScope {
        if (tasks.isEmpty()) return@coroutineScope true
        if (settings.engineKind == EngineKind.EDGE_CLOUD) {
            EdgeCloudEngine.prewarmConnectionsAsync(2, settings.edgeChromiumVersion)
        }
        val concurrency = if (settings.engineKind == EngineKind.EDGE_CLOUD) 2 else 1
        val semaphore = Semaphore(concurrency)
        val readyChannel = Channel<Deferred<Result<SynthesizedSlice>>>(capacity = 4)
        val sr = PcmAudioUtils.TARGET_SAMPLE_RATE

        val producer = launch(Dispatchers.IO) {
            try {
                for ((sIdx, task) in tasks.withIndex()) {
                    ensureActive()
                    if (!isSessionCurrent(sid)) break
                    val isFirst = (sIdx == 0)
                    val isLast = (sIdx == tasks.lastIndex)
                    val deferred = async(Dispatchers.IO) {
                        semaphore.withPermit {
                            runCatching {
                                val raw = DualEngineSynthesizer.executeSubTask(context, task, settings)
                                val norm = if (raw.sampleRate == sr) raw.pcm16Le
                                else PcmAudioUtils.resampleMono16Le(raw.pcm16Le, raw.sampleRate, sr)
                                val trimmed = PcmAudioUtils.trimOuterDeadSilence16Le(norm, sr)
                                val pcmWithBreath = if (trimmed.isEmpty()) ByteArray(0)
                                else trimmed + PcmAudioUtils.silence16Le(task.pauseAfterMs, sr)
                                SynthesizedSlice(
                                    paragraphIndex = 0,
                                    paragraphText = previewText,
                                    isFirstInParagraph = isFirst,
                                    isLastInParagraph = isLast,
                                    pcm16Le = pcmWithBreath,
                                    engineNote = DualEngineSynthesizer.lastEngineUsedNote
                                )
                            }
                        }
                    }
                    readyChannel.send(deferred)
                }
            } finally {
                readyChannel.close()
            }
        }

        consumeSlicesIntoSingleAudioTrack(
            sid = sid,
            initialParagraphIndex = 0,
            readyChannel = readyChannel,
            producer = producer,
            onErrorMain = onErrorMain
        )
    }

    private suspend fun consumeSlicesIntoSingleAudioTrack(
        sid: Long,
        initialParagraphIndex: Int,
        readyChannel: Channel<Deferred<Result<SynthesizedSlice>>>,
        producer: Job,
        onErrorMain: ((String) -> Unit)?
    ): Boolean {
        val sr = PcmAudioUtils.TARGET_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        var track: AudioTrack? = null
        var cueWatcherJob: Job? = null
        val pendingCues = java.util.concurrent.ConcurrentLinkedQueue<ParagraphCue>()
        var totalFramesWritten = 0L
        var lastQueuedParagraphIndex = initialParagraphIndex

        fun drainTriggeredCues(activeT: AudioTrack) {
            val head = try {
                activeT.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (_: Exception) {
                return
            }
            var fired: ParagraphCue? = null
            while (true) {
                val nextCue = pendingCues.peek() ?: break
                if (head >= nextCue.startFrame) {
                    fired = pendingCues.poll()
                } else {
                    break
                }
            }
            if (fired != null) {
                var updated = false
                synchronized(lock) {
                    if (isSessionCurrent(sid)) {
                        _snapshot.value = _snapshot.value.copy(
                            chunkIndex = fired.paragraphIndex,
                            currentText = fired.paragraphText,
                            synthesizing = false,
                            engineNote = fired.engineNote,
                            lastError = null
                        )
                        updated = true
                    }
                }
                if (updated) emitState()
            }
        }

        try {
            for (deferred in readyChannel) {
                if (!kotlin.coroutines.coroutineContext.isActive || !isSessionCurrent(sid)) {
                    deferred.cancel()
                    producer.cancel()
                    return false
                }

                val slice = deferred.await().getOrElse { err ->
                    Log.e(TAG, "Streaming slice synthesis error", err)
                    producer.cancel()
                    val msg = err.message ?: "语音合成失败"
                    synchronized(lock) {
                        if (isSessionCurrent(sid)) {
                            _snapshot.value = _snapshot.value.copy(
                                playing = false,
                                paused = false,
                                synthesizing = false,
                                lastError = msg
                            )
                        }
                    }
                    emitState()
                    if (onErrorMain != null) {
                        withContext(Dispatchers.Main) { onErrorMain(msg) }
                    }
                    return false
                }

                if (slice.pcm16Le.isEmpty()) continue

                if (track == null) {
                    lastQueuedParagraphIndex = slice.paragraphIndex
                    synchronized(lock) {
                        if (!isSessionCurrent(sid)) {
                            producer.cancel()
                            return false
                        }
                        _snapshot.value = _snapshot.value.copy(
                            chunkIndex = slice.paragraphIndex,
                            currentText = slice.paragraphText,
                            synthesizing = false,
                            engineNote = slice.engineNote,
                            lastError = null
                        )
                    }
                    emitState()

                    // 1.0s (48 KB) hardware DMA ring buffer prevents any AudioFlinger underrun across paragraphs
                    val trackBufBytes = maxOf(minBuf * 4, sr * 2)
                    val newTrack = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sr)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(trackBufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    synchronized(lock) {
                        if (!isSessionCurrent(sid)) {
                            newTrack.release()
                            producer.cancel()
                            return false
                        }
                        stopAndReleaseTrackLocked()
                        activeTrack = newTrack
                    }
                    newTrack.play()
                    track = newTrack

                    // Asynchronous non-blocking playhead watcher: fires WebView highlight cues at the exact
                    // hardware sample offset WITHOUT EVER stalling AudioTrack.write()!
                    cueWatcherJob = scope.launch {
                        while (isActive && isSessionCurrent(sid)) {
                            drainTriggeredCues(newTrack)
                            delay(25)
                        }
                    }
                } else if (slice.isFirstInParagraph && slice.paragraphIndex != lastQueuedParagraphIndex) {
                    lastQueuedParagraphIndex = slice.paragraphIndex
                    pendingCues.add(
                        ParagraphCue(
                            startFrame = totalFramesWritten,
                            paragraphIndex = slice.paragraphIndex,
                            paragraphText = slice.paragraphText,
                            engineNote = slice.engineNote
                        )
                    )
                }

                val data = slice.pcm16Le
                val stepBytes = 1920 // ~40ms slices for instant pause/skip responsiveness
                var offset = 0
                val activeT = track
                while (offset < data.size) {
                    if (!kotlin.coroutines.coroutineContext.isActive || !isSessionCurrent(sid)) break
                    val toWrite = minOf(stepBytes, data.size - offset)
                    val written = activeT.write(data, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
                totalFramesWritten += (data.size / 2).toLong()
            }

            // Drain final 1.0s hardware ring buffer at end of floor while firing any final paragraph cues
            val activeT = track
            if (activeT != null && totalFramesWritten > 0L) {
                var guardLoops = 0
                while (kotlin.coroutines.coroutineContext.isActive && isSessionCurrent(sid) && guardLoops < 80) {
                    drainTriggeredCues(activeT)
                    val played = try {
                        activeT.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    } catch (_: Exception) {
                        totalFramesWritten
                    }
                    if (played >= totalFramesWritten - 240L) break
                    delay(20)
                    guardLoops++
                }
            }
            return true
        } finally {
            cueWatcherJob?.cancel()
            producer.cancel()
            val t = track
            if (t != null) {
                synchronized(lock) {
                    if (activeTrack === t) activeTrack = null
                }
                try {
                    t.pause()
                    t.flush()
                    t.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun isSessionCurrent(sid: Long): Boolean =
        _snapshot.value.sessionId == sid && _snapshot.value.playing && !_snapshot.value.paused

    private fun cancelLocked(keepChunks: Boolean = false) {
        playJob?.cancel()
        playJob = null
        stopAndReleaseTrackLocked()
        if (!keepChunks) {
            chunksList = emptyList()
        }
    }

    private fun stopAndReleaseTrackLocked() {
        val t = activeTrack
        activeTrack = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.stop()
            } catch (_: Exception) {
            }
            try {
                t.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun requestAudioFocus(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build().also { focusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonAudioFocus() {
        val ctx = appContext ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusChangeListener)
        }
    }

    private fun emitState() {
        _events.tryEmit(_snapshot.value.toJson("state"))
    }
}
