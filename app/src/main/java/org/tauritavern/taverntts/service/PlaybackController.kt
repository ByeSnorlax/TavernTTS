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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tauritavern.taverntts.engine.AppPrefs
import org.tauritavern.taverntts.engine.DualEngineSynthesizer
import org.tauritavern.taverntts.engine.PcmAudioUtils
import org.tauritavern.taverntts.engine.PcmChunk
import org.tauritavern.taverntts.engine.RoleVoiceConfig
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
     * (never rerouted by [org.tauritavern.taverntts.engine.DialogueSegmenter] and never silently
     * downgraded from Edge Cloud to local Kokoro).
     */
    fun previewRoleVoice(
        context: Context,
        roleConfig: RoleVoiceConfig,
        sampleText: String,
        roleTitle: String,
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
            val tasks = DualEngineSynthesizer.buildRolePreviewSubTasks(appCtx, clean, roleConfig, settings)
            val ok = streamTasksToAudioTrack(appCtx, sid, tasks, settings, onErrorMain)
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

            for (idx in startIdx until localChunks.size) {
                ensureActive()
                if (!isSessionCurrent(sid)) return@launch

                synchronized(lock) {
                    if (!isSessionCurrent(sid)) return@launch
                    _snapshot.value = _snapshot.value.copy(
                        chunkIndex = idx,
                        currentText = localChunks[idx],
                        synthesizing = true
                    )
                }
                emitState()

                val ok = streamParagraphToAudioTrack(context, sid, localChunks[idx], spd)
                if (!ok) return@launch

                ensureActive()
                if (!isSessionCurrent(sid)) return@launch
                delay(80)
            }

            if (isSessionCurrent(sid)) {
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
     * Producer-Consumer Sub-Clause Streaming:
     * Synthesizes clause 0 (~15 chars -> ~0.35s) and immediately opens & starts AudioTrack while
     * clauses 1..N synthesize concurrently into a buffered channel, cutting startup wait from ~10s to <0.6s!
     */
    private suspend fun streamParagraphToAudioTrack(
        context: Context,
        sid: Long,
        paragraph: String,
        spd: Float?
    ): Boolean {
        val settings = AppPrefs.current
        val tasks = DualEngineSynthesizer.buildSubTasks(context, paragraph, spd, settings)
        return streamTasksToAudioTrack(context, sid, tasks, settings, onErrorMain = null)
    }

    private suspend fun streamTasksToAudioTrack(
        context: Context,
        sid: Long,
        tasks: List<SynthesisSubTask>,
        settings: org.tauritavern.taverntts.engine.TtsSettings,
        onErrorMain: ((String) -> Unit)?
    ): Boolean = coroutineScope {
        if (tasks.isEmpty()) return@coroutineScope true

        val channel = Channel<Result<Pair<PcmChunk, Int>>>(capacity = 3)
        val producer = launch(Dispatchers.IO) {
            try {
                for (task in tasks) {
                    ensureActive()
                    if (!isSessionCurrent(sid)) break
                    val res = runCatching {
                        DualEngineSynthesizer.executeSubTask(context, task, settings) to task.pauseAfterMs
                    }
                    channel.send(res)
                    if (res.isFailure) break
                }
            } finally {
                channel.close()
            }
        }

        val sr = PcmAudioUtils.TARGET_SAMPLE_RATE
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        var track: AudioTrack? = null
        var totalFramesWritten = 0

        try {
            for (item in channel) {
                ensureActive()
                if (!isSessionCurrent(sid)) {
                    producer.cancel()
                    return@coroutineScope false
                }

                val (rawChunk, pauseAfterMs) = item.getOrElse { err ->
                    Log.e(TAG, "Streaming sub-clause synthesis error", err)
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
                    return@coroutineScope false
                }

                if (track == null) {
                    synchronized(lock) {
                        if (!isSessionCurrent(sid)) {
                            producer.cancel()
                            return@coroutineScope false
                        }
                        _snapshot.value = _snapshot.value.copy(
                            synthesizing = false,
                            engineNote = DualEngineSynthesizer.lastEngineUsedNote,
                            lastError = null
                        )
                    }
                    emitState()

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
                        .setBufferSizeInBytes(minBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    synchronized(lock) {
                        if (!isSessionCurrent(sid)) {
                            newTrack.release()
                            producer.cancel()
                            return@coroutineScope false
                        }
                        stopAndReleaseTrackLocked()
                        activeTrack = newTrack
                    }
                    newTrack.play()
                    track = newTrack
                }

                val normPcm = if (rawChunk.sampleRate == sr) rawChunk.pcm16Le
                else PcmAudioUtils.resampleMono16Le(rawChunk.pcm16Le, rawChunk.sampleRate, sr)
                val pad = PcmAudioUtils.silence16Le(pauseAfterMs, sr)
                val combined = normPcm + pad

                val stepBytes = 1920 // ~40ms slices for instant pause/skip responsiveness
                var offset = 0
                val activeT = track
                while (offset < combined.size) {
                    if (!kotlin.coroutines.coroutineContext.isActive || !isSessionCurrent(sid)) break
                    val toWrite = minOf(stepBytes, combined.size - offset)
                    val written = activeT.write(combined, offset, toWrite)
                    if (written <= 0) break
                    offset += written
                }
                totalFramesWritten += combined.size / 2
            }

            // Drain remaining hardware buffer at end of paragraph
            val activeT = track
            if (activeT != null && totalFramesWritten > 0) {
                var guardLoops = 0
                while (kotlin.coroutines.coroutineContext.isActive && isSessionCurrent(sid) && guardLoops < 45) {
                    val played = try { activeT.playbackHeadPosition } catch (_: Exception) { totalFramesWritten }
                    if (played >= totalFramesWritten - 240) break
                    delay(25)
                    guardLoops++
                }
            }
            return@coroutineScope true
        } finally {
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
