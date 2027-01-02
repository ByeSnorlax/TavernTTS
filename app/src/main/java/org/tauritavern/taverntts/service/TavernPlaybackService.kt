package org.tauritavern.taverntts.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.tauritavern.taverntts.MainActivity
import org.tauritavern.taverntts.engine.AppPrefs

class TavernPlaybackService : Service() {

    companion object {
        private const val TAG = "TavernPlaybackService"
        private const val CHANNEL_ID = "taverntts_playback_channel"
        private const val NOTIF_ID = 8775

        const val ACTION_START_BRIDGE = "org.tauritavern.taverntts.action.START_BRIDGE"
        const val ACTION_PLAY_PAUSE = "org.tauritavern.taverntts.action.PLAY_PAUSE"
        const val ACTION_PREV = "org.tauritavern.taverntts.action.PREV"
        const val ACTION_NEXT = "org.tauritavern.taverntts.action.NEXT"
        const val ACTION_STOP_PLAYBACK = "org.tauritavern.taverntts.action.STOP_PLAYBACK"
        const val ACTION_SHUTDOWN_SERVICE = "org.tauritavern.taverntts.action.SHUTDOWN_SERVICE"

        private val _running = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _running.asStateFlow()

        fun ensureRunning(context: Context) {
            val intent = Intent(context, TavernPlaybackService::class.java).apply {
                action = ACTION_START_BRIDGE
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Throwable) {
                Log.w(TAG, "startForegroundService warning: ${e.message}")
            }
        }

        fun stopService(context: Context) {
            PlaybackController.stop()
            context.stopService(Intent(context, TavernPlaybackService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSessionCompat? = null
    private var bridgeServer: TavernBridgeServer? = null
    private var activePort: Int = -1
    private var headsetTapCount = 0
    private var headsetTapJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        AppPrefs.init(this)
        PlaybackController.init(this)
        createNotificationChannel()
        initMediaSession()

        val initialNotif = buildNotification(PlaybackController.snapshot.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }
        _running.value = true

        startOrRestartBridgeServer(AppPrefs.current.bridgePort)
        val curPrefs = AppPrefs.current
        if (curPrefs.engineKind == org.tauritavern.taverntts.engine.EngineKind.KOKORO_LOCAL ||
            (curPrefs.cloudAutoFallbackLocal && curPrefs.offlineFallbackKind == org.tauritavern.taverntts.engine.OfflineFallbackKind.KOKORO_LOCAL)
        ) {
            org.tauritavern.taverntts.engine.KokoroLocalEngine.prewarmAsync(applicationContext)
        }
        if (curPrefs.engineKind == org.tauritavern.taverntts.engine.EngineKind.CUSTOM_VITS ||
            (curPrefs.cloudAutoFallbackLocal && curPrefs.offlineFallbackKind == org.tauritavern.taverntts.engine.OfflineFallbackKind.CUSTOM_VITS)
        ) {
            org.tauritavern.taverntts.engine.CustomVitsLocalEngine.prewarmAsync(applicationContext)
        }
        if (curPrefs.engineKind == org.tauritavern.taverntts.engine.EngineKind.MULTITTS_LOCAL ||
            (curPrefs.cloudAutoFallbackLocal && curPrefs.offlineFallbackKind == org.tauritavern.taverntts.engine.OfflineFallbackKind.MULTITTS_XIAOXIAO)
        ) {
            org.tauritavern.taverntts.engine.LocalMultiTtsEngine.prewarmAsync(applicationContext, curPrefs)
        }
        if (curPrefs.engineKind == org.tauritavern.taverntts.engine.EngineKind.EDGE_CLOUD) {
            org.tauritavern.taverntts.engine.EdgeCloudEngine.prewarmConnectionsAsync(
                2,
                curPrefs.edgeChromiumVersion
            )
        }

        scope.launch {
            PlaybackController.snapshot.collect { snap ->
                updateMediaSessionAndNotification(snap)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MediaButtonReceiver.handleIntent(mediaSession, intent)
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> PlaybackController.togglePlayPause()
            ACTION_PREV -> PlaybackController.step(-1)
            ACTION_NEXT -> PlaybackController.step(1)
            ACTION_STOP_PLAYBACK -> PlaybackController.stop()
            ACTION_SHUTDOWN_SERVICE -> {
                PlaybackController.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> startOrRestartBridgeServer(AppPrefs.current.bridgePort)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _running.value = false
        try { bridgeServer?.stopBridge() } catch (_: Exception) {}
        bridgeServer = null
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        scope.cancel()
        super.onDestroy()
    }

    private fun startOrRestartBridgeServer(port: Int) {
        if (bridgeServer != null && bridgeServer?.isAlive == true && activePort == port) return
        try { bridgeServer?.stopBridge() } catch (_: Exception) {}
        try {
            bridgeServer = TavernBridgeServer(applicationContext, port).also { it.startBridge() }
            activePort = port
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to bind TavernBridgeServer on 127.0.0.1:$port", e)
        }
    }

    private fun initMediaSession() {
        val session = MediaSessionCompat(this, "TavernTTSMediaSession").apply {
            isActive = true
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    val s = PlaybackController.snapshot.value
                    if (s.playing && s.paused) PlaybackController.resume()
                }

                override fun onPause() {
                    PlaybackController.pause()
                }

                override fun onStop() {
                    PlaybackController.stop()
                }

                override fun onSkipToNext() {
                    PlaybackController.step(1)
                }

                override fun onSkipToPrevious() {
                    PlaybackController.step(-1)
                }

                override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                    val ke: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (ke != null && ke.action == KeyEvent.ACTION_DOWN) {
                        when (ke.keyCode) {
                            KeyEvent.KEYCODE_HEADSETHOOK -> {
                                handleMultiTapHeadsetHook()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                PlaybackController.togglePlayPause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                if (PlaybackController.snapshot.value.paused) PlaybackController.resume()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                PlaybackController.pause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                PlaybackController.step(1)
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                PlaybackController.step(-1)
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
            })
        }
        mediaSession = session
    }

    private fun handleMultiTapHeadsetHook() {
        headsetTapCount++
        headsetTapJob?.cancel()
        headsetTapJob = scope.launch {
            delay(320)
            val taps = headsetTapCount
            headsetTapCount = 0
            when (taps) {
                1 -> PlaybackController.togglePlayPause()
                2 -> PlaybackController.step(1)
                else -> PlaybackController.step(-1)
            }
        }
    }

    private fun updateMediaSessionAndNotification(snap: PlaybackSnapshot) {
        val ms = mediaSession ?: return
        val pbState = when {
            !snap.playing -> PlaybackStateCompat.STATE_STOPPED
            snap.paused -> PlaybackStateCompat.STATE_PAUSED
            snap.synthesizing -> PlaybackStateCompat.STATE_BUFFERING
            else -> PlaybackStateCompat.STATE_PLAYING
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS

        ms.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(pbState, snap.chunkIndex.toLong() * 1000L, snap.speed, SystemClock.elapsedRealtime())
                .build()
        )

        val progressSubtitle = if (snap.playing && snap.totalChunks > 0) {
            "段 ${snap.chunkIndex + 1}/${snap.totalChunks} · ${snap.engineNote}"
        } else {
            "桥接就绪 (127.0.0.1:${AppPrefs.current.bridgePort}) · ${AppPrefs.current.engineKind.label}"
        }
        ms.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, snap.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, progressSubtitle)
                .putString(
                    MediaMetadataCompat.METADATA_KEY_ALBUM,
                    snap.currentText.take(64).ifBlank { "等待酒馆或阅读推送朗读" }
                )
                .build()
        )

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIF_ID, buildNotification(snap))
    }

    private fun buildNotification(snap: PlaybackSnapshot): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun servicePi(reqCode: Int, act: String): PendingIntent =
            PendingIntent.getService(
                this,
                reqCode,
                Intent(this, TavernPlaybackService::class.java).setAction(act),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        val contentTitle = if (snap.playing && snap.totalChunks > 0) {
            "${snap.title} (${snap.chunkIndex + 1}/${snap.totalChunks})"
        } else {
            "TavernTTS 本地语音桥接已就绪"
        }
        val contentBody = if (snap.playing) {
            snap.currentText.take(72).ifBlank { snap.engineNote }
        } else {
            "127.0.0.1:${AppPrefs.current.bridgePort} · ${AppPrefs.current.engineKind.label}"
        }

        val playPauseIcon = if (snap.playing && !snap.paused) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseTitle = if (snap.playing && !snap.paused) "暂停" else "播放"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(contentTitle)
            .setContentText(contentBody)
            .setContentIntent(openAppIntent)
            .setOngoing(snap.playing && !snap.paused)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "上一段", servicePi(1, ACTION_PREV))
            .addAction(playPauseIcon, playPauseTitle, servicePi(2, ACTION_PLAY_PAUSE))
            .addAction(android.R.drawable.ic_media_next, "下一段", servicePi(3, ACTION_NEXT))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", servicePi(4, ACTION_STOP_PLAYBACK))
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TavernTTS 朗读播控",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "用于锁屏/通知栏语音控制与蓝牙耳机按键监听"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
