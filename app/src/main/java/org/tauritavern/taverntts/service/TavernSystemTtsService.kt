package org.tauritavern.taverntts.service

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.util.Log
import org.tauritavern.taverntts.engine.AppPrefs
import org.tauritavern.taverntts.engine.DualEngineSynthesizer
import java.util.Locale

/**
 * Standard Android System `TextToSpeechService` implementation so TavernTTS can be selected as
 * the phone's system default TTS engine (works natively with Legado 《阅读》, TalkBack, and
 * TauriTavern's Mode 2 `speechSynthesis`!).
 */
class TavernSystemTtsService : TextToSpeechService() {

    companion object {
        private const val TAG = "TavernSystemTtsService"
    }

    @Volatile
    private var stopRequested = false

    override fun onCreate() {
        AppPrefs.init(this)
        super.onCreate()
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val l = (lang ?: "").lowercase(Locale.ROOT)
        return when {
            l.startsWith("zh") || l.startsWith("cmn") || l == "zho" -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            l.startsWith("en") -> TextToSpeech.LANG_COUNTRY_AVAILABLE
            l.isEmpty() -> TextToSpeech.LANG_AVAILABLE
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onGetLanguage(): Array<String> = arrayOf("zho", "CHN", "")

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        onIsLanguageAvailable(lang, country, variant)

    override fun onStop() {
        stopRequested = true
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        val text = request.charSequenceText?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            callback.start(24000, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        stopRequested = false
        try {
            val prefs = AppPrefs.current
            // Android speechRate default is 100 (= 1.0x). Combine caller rate with user's configured globalSpeed.
            val reqScale = (request.speechRate.takeIf { it > 0 } ?: 100) / 100f
            val effectiveSpeed = (prefs.globalSpeed * reqScale).coerceIn(0.4f, 3.8f)

            val chunk = DualEngineSynthesizer.synthesizeParagraph(
                context = applicationContext,
                paragraph = text,
                speedOverride = effectiveSpeed,
                settings = prefs
            )
            if (stopRequested) {
                callback.done()
                return
            }

            val sr = chunk.sampleRate.takeIf { it > 0 } ?: 24000
            callback.start(sr, AudioFormat.ENCODING_PCM_16BIT, 1)
            val data = chunk.pcm16Le
            val maxBuf = callback.maxBufferSize.coerceAtLeast(1024)
            // Keep 2-byte PCM16 sample alignment
            val frameStep = (maxBuf / 2) * 2
            var offset = 0
            while (offset < data.size && !stopRequested) {
                val len = minOf(frameStep, data.size - offset)
                val rc = callback.audioAvailable(data, offset, len)
                if (rc == TextToSpeech.ERROR) break
                offset += len
            }
            callback.done()
        } catch (e: Throwable) {
            Log.e(TAG, "System TTS synthesis error", e)
            callback.error()
        }
    }
}
