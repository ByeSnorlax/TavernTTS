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
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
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
import org.json.JSONObject
import org.tauritavern.taverntts.engine.AppPrefs
import org.tauritavern.taverntts.engine.DualEngineSynthesizer
import org.tauritavern.taverntts.engine.PcmChunk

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
            var nextPreload: Deferred<Result<PcmChunk>>? = null
            var nextPreloadIndex = -1

            try {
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

                    // Obtain current paragraph PCM (either from 1-ahead preload or fresh synthesis)
                    val curResult: Result<PcmChunk> = if (nextPreload != null && nextPreloadIndex == idx) {
                        nextPreload.await()
                    } else {
                        runCatching {
                            DualEngineSynthesizer.synthesizeParagraph(context, localChunks[idx], spd)
                        }
                    }

                    ensureActive()
                    if (!isSessionCurrent(sid)) return@launch

                    val pcm = curResult.getOrElse { err ->
                        Log.e(TAG, "Synthesis error on chunk $idx", err)
                        synchronized(lock) {
                            if (isSessionCurrent(sid)) {
                                _snapshot.value = _snapshot.value.copy(
                                    playing = false,
                                    paused = false,
                                    synthesizing = false,
                                    lastError = err.message ?: "语音合成失败"
                                )
                            }
                        }
                        emitState()
                        return@launch
                    }

                    synchronized(lock) {
                        if (!isSessionCurrent(sid)) return@launch
                        _snapshot.value = _snapshot.value.copy(
                            synthesizing = false,
                            engineNote = DualEngineSynthesizer.lastEngineUsedNote,
                            lastError = null
                        )
                    }
                    emitState()

                    // Kick off 1-ahead background synthesis WHILE current AudioTrack plays!
                    if (idx + 1 < localChunks.size) {
                        nextPreloadIndex = idx + 1
                        val nextText = localChunks[idx + 1]
                        nextPreload = async(Dispatchers.IO) {
                            runCatching {
                                DualEngineSynthesizer.synthesizeParagraph(context, nextText, spd)
                            }
                        }
                    } else {
                        nextPreload = null
                        nextPreloadIndex = -1
                    }

                    if (pcm.pcm16Le.isNotEmpty()) {
                        playPcmBlocking(sid, pcm)
                    }
                    ensureActive()
                    if (!isSessionCurrent(sid)) return@launch

                    // Brief 110ms natural paragraph breath gap
                    delay(110)
                }

                if (isSessionCurrent(sid)) {
                    stop(floorFinished = true)
                }
            } finally {
                nextPreload?.cancel()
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

    private suspend fun playPcmBlocking(sid: Long, chunk: PcmChunk) {
        val sr = chunk.sampleRate.takeIf { it > 0 } ?: 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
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
                track.release()
                return
            }
            stopAndReleaseTrackLocked()
            activeTrack = track
        }

        try {
            track.play()
            val data = chunk.pcm16Le
            val stepBytes = 1920 // ~40ms at 24kHz 16-bit mono -> ultra-responsive pause/skip!
            var offset = 0
            while (offset < data.size) {
                if (!kotlin.coroutines.coroutineContext.isActive || !isSessionCurrent(sid)) break
                val toWrite = minOf(stepBytes, data.size - offset)
                val written = track.write(data, offset, toWrite)
                if (written <= 0) break
                offset += written
            }
            // Wait for remaining hardware buffer frames to finish playing out
            val totalFrames = data.size / 2
            var guardLoops = 0
            while (kotlin.coroutines.coroutineContext.isActive && isSessionCurrent(sid) && guardLoops < 40) {
                val played = try { track.playbackHeadPosition } catch (_: Exception) { totalFrames }
                if (played >= totalFrames - 240) break
                delay(25)
                guardLoops++
            }
        } finally {
            synchronized(lock) {
                if (activeTrack === track) {
                    activeTrack = null
                }
            }
            try {
                track.pause()
                track.flush()
                track.release()
            } catch (_: Exception) {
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
