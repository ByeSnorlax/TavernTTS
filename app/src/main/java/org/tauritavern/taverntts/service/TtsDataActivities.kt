package org.tauritavern.taverntts.service

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech

/**
 * Required by Android's System TTS settings panel (`ACTION_CHECK_TTS_DATA` and `ACTION_GET_SAMPLE_TEXT`)
 * so ColorOS / Android Settings lets the user select TavernTTS as the preferred engine and tap "试听".
 */
class CheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val resultIntent = Intent().apply {
            putStringArrayListExtra(
                TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES,
                arrayListOf("zho-CHN", "zh-CN", "eng-USA", "en-US")
            )
            putStringArrayListExtra(
                TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES,
                arrayListOf()
            )
        }
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, resultIntent)
        finish()
    }
}

class GetSampleTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val resultIntent = Intent().apply {
            putExtra(
                TextToSpeech.Engine.EXTRA_SAMPLE_TEXT,
                "TavernTTS 本地语音引擎已就绪。“旁白与对话现在支持独立音色和独立语速对齐了。”"
            )
        }
        setResult(RESULT_OK, resultIntent)
        finish()
    }
}
