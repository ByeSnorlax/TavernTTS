package org.tauritavern.taverntts.engine

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class ExternalTtsEngineInfo(
    val packageName: String,
    val label: String,
    val isMultiTts: Boolean
)

/**
 * Direct Android IBinder `TextToSpeech.synthesizeToFile` bridge to the user's installed
 * **MultiTTS (`org.nobody.multitts`)** offline Microsoft Narrator Xiaoxiao engine!
 *
 * Advantages over using MultiTTS directly via WebView `speechSynthesis` or HTTP 8774:
 * 1. Works WITHOUT enabling MultiTTS's 8774 HTTP forward server and EVEN WHEN the phone's system
 *    default TTS is set to `TavernTTS`;
 * 2. Automatically wakes and binds `org.nobody.multitts` from foreground `TavernPlaybackService`
 *    so ColorOS 17 never freezes MultiTTS while the screen is locked;
 * 3. Preserves MultiTTS's Narrator vs Dialogue dual-Xiaoxiao routing (`“...”` wrapping for
 *    dialogue segments, unquoted for narrator segments);
 * 4. Streams decoded WAV -> 24kHz PCM through TavernTTS v1.0.7's outer-dead-silence trimmer and
 *    single-AudioTrack cross-paragraph lookahead pipeline for seamless zero-gap transitions!
 */
object LocalMultiTtsEngine {
    private const val TAG = "LocalMultiTtsEngine"
    const val DEFAULT_MULTITTS_PKG = "org.nobody.multitts"

    private val bindLock = Any()
    private val synthLock = Any()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var boundPackage: String = ""

    private class UtteranceWaiter {
        val latch = CountDownLatch(1)
        @Volatile var success = false
        @Volatile var errorMessage: String? = null

        fun completeOk() {
            success = true
            latch.countDown()
        }

        fun completeErr(msg: String) {
            errorMessage = msg
            latch.countDown()
        }
    }

    private val activeWaiters = ConcurrentHashMap<String, UtteranceWaiter>()

    /**
     * Wraps [SegmentRole.DIALOGUE] and [SegmentRole.CHARACTER] segments in Chinese smart quotes
     * `“...”` so MultiTTS's built-in「合成对话」automatically speaks dialogue with the user's
     * Dialogue Xiaoxiao and narrator with Narrator Xiaoxiao!
     */
    fun formatTextForMultiTtsRole(rawClause: String, role: SegmentRole): String {
        val clean = rawClause.trim().trim('“', '”', '"', '「', '」', '『', '』')
        if (clean.isEmpty()) return ""
        return when (role) {
            SegmentRole.DIALOGUE, SegmentRole.CHARACTER -> "“$clean”"
            SegmentRole.NARRATOR -> clean
        }
    }

    fun discoverExternalEngines(context: Context): List<ExternalTtsEngineInfo> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val services = try {
            pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        } catch (_: Throwable) {
            emptyList()
        }
        val map = LinkedHashMap<String, ExternalTtsEngineInfo>()
        for (ri in services) {
            val si = ri.serviceInfo ?: continue
            val pkg = si.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == selfPkg) continue
            if (map.containsKey(pkg)) continue
            val appLabel = try {
                si.applicationInfo?.loadLabel(pm)?.toString()?.trim()
            } catch (_: Throwable) {
                null
            }
            val svcLabel = try {
                ri.loadLabel(pm)?.toString()?.trim()
            } catch (_: Throwable) {
                null
            }
            val label = appLabel?.takeIf { it.isNotEmpty() }
                ?: svcLabel?.takeIf { it.isNotEmpty() }
                ?: pkg
            val isMtts = pkg == DEFAULT_MULTITTS_PKG ||
                pkg.contains("multitts", ignoreCase = true) ||
                label.contains("MultiTTS", ignoreCase = true)
            map[pkg] = ExternalTtsEngineInfo(pkg, label, isMtts)
        }
        return map.values.sortedWith(
            compareByDescending<ExternalTtsEngineInfo> { it.packageName == DEFAULT_MULTITTS_PKG }
                .thenByDescending { it.isMultiTts }
                .thenBy { it.label }
        )
    }

    fun resolveTargetEngine(
        context: Context,
        preferredPackage: String = AppPrefs.current.externalTtsPackage
    ): ExternalTtsEngineInfo? {
        val list = discoverExternalEngines(context)
        val pref = preferredPackage.trim()
        if (pref.isNotEmpty() && pref != context.packageName) {
            list.find { it.packageName == pref }?.let { return it }
        }
        return list.find { it.packageName == DEFAULT_MULTITTS_PKG }
            ?: list.find { it.isMultiTts }
            ?: list.firstOrNull()
    }

    fun isMultiTtsInstalled(context: Context): Boolean =
        discoverExternalEngines(context).any { it.isMultiTts }

    fun isAnyExternalEngineAvailable(
        context: Context,
        preferredPackage: String = AppPrefs.current.externalTtsPackage
    ): Boolean = resolveTargetEngine(context, preferredPackage) != null

    fun synthesize(
        context: Context,
        text: String,
        role: SegmentRole,
        speedMultiplier: Float,
        volumeGain: Float,
        settings: TtsSettings = AppPrefs.current
    ): PcmChunk {
        val formatted = formatTextForMultiTtsRole(text, role)
        if (formatted.isEmpty()) return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)

        val targetInfo = resolveTargetEngine(context, settings.externalTtsPackage)
            ?: throw IllegalStateException("未在手机上检测到 MultiTTS 应用，请确认已安装 MultiTTS")

        val effectiveRate = (speedMultiplier * settings.multiTtsSpeedFactor).coerceIn(0.3f, 6.0f)

        synchronized(synthLock) {
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                try {
                    val engine = ensureBound(context.applicationContext, targetInfo.packageName, forceRebind = (attempt > 0))
                    return synthesizeOnceWithEngine(context.applicationContext, engine, formatted, effectiveRate, volumeGain)
                } catch (t: Throwable) {
                    Log.w(TAG, "LocalMultiTtsEngine attempt ${attempt + 1} failed: ${t.message}")
                    lastErr = t
                    if (attempt == 0) {
                        release()
                    }
                }
            }
            throw IllegalStateException(
                "调用本机 ${targetInfo.label} (本地晓晓) 失败：${lastErr?.message ?: "未知错误"}。请确认 MultiTTS 内已选好旁白与对话发音人，并允许其后台/关联启动。"
            )
        }
    }

    private fun ensureBound(appContext: Context, targetPkg: String, forceRebind: Boolean = false): TextToSpeech {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "LocalMultiTtsEngine.ensureBound must not be called on Main thread"
        }
        synchronized(bindLock) {
            val existing = tts
            if (!forceRebind && existing != null && boundPackage == targetPkg) {
                return existing
            }
            releaseLocked()

            val initLatch = CountDownLatch(1)
            val initStatusRef = AtomicInteger(TextToSpeech.ERROR)
            val createdRef = AtomicReference<TextToSpeech?>(null)

            Handler(Looper.getMainLooper()).post {
                try {
                    val created = TextToSpeech(
                        appContext,
                        { status ->
                            initStatusRef.set(status)
                            initLatch.countDown()
                        },
                        targetPkg
                    )
                    createdRef.set(created)
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed constructing TextToSpeech for $targetPkg", e)
                    initLatch.countDown()
                }
            }

            val completed = initLatch.await(8, TimeUnit.SECONDS)
            val inst = createdRef.get()
            val initStatus = initStatusRef.get()
            if (!completed || inst == null || initStatus != TextToSpeech.SUCCESS) {
                try { inst?.shutdown() } catch (_: Throwable) {}
                throw IllegalStateException("绑定本机 TTS ($targetPkg) 超时或被系统拦截关联启动 (status=$initStatus)")
            }

            try {
                inst.language = Locale.SIMPLIFIED_CHINESE
            } catch (_: Throwable) {
            }

            inst.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    if (utteranceId != null) {
                        activeWaiters.remove(utteranceId)?.completeOk()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId != null) {
                        activeWaiters.remove(utteranceId)?.completeErr("引擎返回合成错误")
                    }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId != null) {
                        activeWaiters.remove(utteranceId)?.completeErr("引擎返回错误码 $errorCode")
                    }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (utteranceId != null) {
                        activeWaiters.remove(utteranceId)?.completeErr("合成被中断")
                    }
                }
            })

            tts = inst
            boundPackage = targetPkg
            Log.i(TAG, "Successfully bound external offline TTS engine: $targetPkg")
            return inst
        }
    }

    private fun synthesizeOnceWithEngine(
        appContext: Context,
        engine: TextToSpeech,
        formattedText: String,
        effectiveRate: Float,
        volumeGain: Float
    ): PcmChunk {
        val wavFile = File.createTempFile("mtts_offline_", ".wav", appContext.cacheDir)
        val uttId = "mtts_" + UUID.randomUUID().toString().replace("-", "")
        val waiter = UtteranceWaiter()
        activeWaiters[uttId] = waiter

        try {
            engine.setPitch(1.0f)
            engine.setSpeechRate(effectiveRate)
            val params = Bundle()
            val rc = engine.synthesizeToFile(formattedText, params, wavFile, uttId)
            if (rc != TextToSpeech.SUCCESS) {
                activeWaiters.remove(uttId)
                throw IllegalStateException("synthesizeToFile 返回失败 (rc=$rc)")
            }

            val finished = waiter.latch.await(15, TimeUnit.SECONDS)
            if (!finished) {
                activeWaiters.remove(uttId)
                try { engine.stop() } catch (_: Throwable) {}
                throw IllegalStateException("本地晓晓合成超时 (>15s)")
            }
            if (!waiter.success) {
                throw IllegalStateException(waiter.errorMessage ?: "合成未完成")
            }

            val wavBytes = wavFile.takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
            if (wavBytes.size <= 44) {
                throw IllegalStateException("本地 MultiTTS 返回了空音频 (请检查 MultiTTS 内旁白与对话发音人是否均已指定)")
            }

            val decoded = PcmAudioUtils.parseWavToPcm16Le(wavBytes)
            val gained = PcmAudioUtils.applyGainToPcm16Le(decoded.pcm16Le, volumeGain)
            return PcmChunk(gained, decoded.sampleRate)
        } finally {
            activeWaiters.remove(uttId)
            try { wavFile.delete() } catch (_: Throwable) {}
        }
    }

    fun prewarmAsync(context: Context, settings: TtsSettings = AppPrefs.current) {
        val appCtx = context.applicationContext
        Thread {
            try {
                val target = resolveTargetEngine(appCtx, settings.externalTtsPackage) ?: return@Thread
                ensureBound(appCtx, target.packageName, forceRebind = false)
            } catch (_: Throwable) {
            }
        }.apply {
            name = "MultiTtsPrewarmThread"
            isDaemon = true
            start()
        }
    }

    fun release() {
        synchronized(bindLock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        activeWaiters.values.forEach { it.completeErr("引擎重置") }
        activeWaiters.clear()
        val old = tts
        tts = null
        boundPackage = ""
        if (old != null) {
            Handler(Looper.getMainLooper()).post {
                try { old.stop() } catch (_: Throwable) {}
                try { old.shutdown() } catch (_: Throwable) {}
            }
        }
    }
}
