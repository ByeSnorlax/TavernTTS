package org.tauritavern.taverntts.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Free, zero-API-key Microsoft Edge ReadAloud Neural TTS client (`zh-CN-XiaoxiaoNeural`, etc.)
 * using the exact v2 `Sec-MS-GEC` handshake and hardware `MediaCodec` MP3 -> 24kHz PCM decoding.
 */
object EdgeCloudEngine {
    private const val TAG = "EdgeCloudEngine"
    private const val BASE_HOST = "speech.platform.bing.com/consumer/speech/synthesize/readaloud"
    private val SHORT_VOICE_RE = Regex("""^([a-z]{2,}(?:-[A-Z][a-z]{3})?)-([A-Z]{2,})-(.+Neural)$""")

    class EdgeVoiceUnsupportedException(message: String) : IllegalArgumentException(message)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Exact Kotlin port of `rany2/edge-tts` `TTSConfig` voice normalization:
     * - `zh-CN-XiaoxiaoNeural` -> `Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)`
     * - `zh-CN-liaoning-XiaobeiNeural` -> `Microsoft Server Speech Text to Speech Voice (zh-CN-liaoning, XiaobeiNeural)`
     */
    fun formatCanonicalVoiceName(voice: String): String {
        val trimmed = voice.trim()
        val m = SHORT_VOICE_RE.matchEntire(trimmed) ?: return trimmed
        val lang = m.groupValues[1]
        var region = m.groupValues[2]
        var name = m.groupValues[3]
        val dashIdx = name.indexOf('-')
        if (dashIdx >= 0) {
            region = "$region-${name.substring(0, dashIdx)}"
            name = name.substring(dashIdx + 1)
        }
        return "Microsoft Server Speech Text to Speech Voice ($lang-$region, $name)"
    }

    fun synthesize(
        context: Context,
        text: String,
        voiceName: String,
        speedMultiplier: Float,
        volumeGain: Float,
        pitchHz: Int = 0,
        chromiumVersion: String = AppPrefs.current.edgeChromiumVersion
    ): PcmChunk {
        val cleanText = text.filter { ch ->
            val code = ch.code
            code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20
        }.trim()
        if (cleanText.isEmpty()) return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)

        val safeVoice = VoiceCatalog.sanitizeEdgeVoice(voiceName, "zh-CN-XiaoxiaoNeural")

        val mp3Bytes = try {
            fetchMp3WithRetry(cleanText, safeVoice, speedMultiplier, pitchHz, chromiumVersion)
        } catch (firstErr: HandshakeHttpException) {
            if (firstErr.code == 403 && !firstErr.serverDate.isNullOrBlank()) {
                Log.w(TAG, "Edge 403 received, adjusting clock skew from Date=${firstErr.serverDate} and retrying...")
                EdgeDrm.adjustClockSkewFromDateHeader(firstErr.serverDate)
                fetchMp3WithRetry(cleanText, safeVoice, speedMultiplier, pitchHz, chromiumVersion)
            } else {
                throw firstErr
            }
        }

        if (mp3Bytes.isEmpty()) {
            throw IllegalStateException("Edge 云端未返回音频数据")
        }
        val decoded = decodeMp3ToPcm16(context, mp3Bytes)
        val gained = PcmAudioUtils.applyGainToPcm16Le(decoded.pcm16Le, volumeGain)
        return PcmChunk(gained, decoded.sampleRate)
    }

    /**
     * Fetches the live official Microsoft Edge ReadAloud `/voices/list` catalog and updates [VoiceCatalog].
     */
    fun refreshOfficialVoices(
        chromiumVersion: String = AppPrefs.current.edgeChromiumVersion
    ): List<EdgeVoiceItem> {
        val rawJson = try {
            fetchVoiceListJson(chromiumVersion)
        } catch (e: HandshakeHttpException) {
            if (e.code == 403 && !e.serverDate.isNullOrBlank()) {
                EdgeDrm.adjustClockSkewFromDateHeader(e.serverDate)
                fetchVoiceListJson(chromiumVersion)
            } else {
                throw e
            }
        }

        val knownMap = VoiceCatalog.defaultEdgeVoices.associateBy { it.shortName }
        val arr = JSONArray(rawJson)
        val discovered = ArrayList<EdgeVoiceItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val shortName = obj.optString("ShortName", "").trim()
            val locale = obj.optString("Locale", "").trim()
            val genderRaw = obj.optString("Gender", "").trim()
            if (shortName.isEmpty()) continue

            val isChinese = locale.startsWith("zh-", ignoreCase = true)
            val isUsMultilingual = locale.equals("en-US", ignoreCase = true) &&
                shortName.endsWith("MultilingualNeural", ignoreCase = true)
            if (!isChinese && !isUsMultilingual) continue

            val preset = knownMap[shortName]
            if (preset != null) {
                discovered.add(preset)
            } else {
                val genderLabel = when {
                    locale.startsWith("zh-HK", ignoreCase = true) && genderRaw.equals("Female", true) -> "粤语女"
                    locale.startsWith("zh-HK", ignoreCase = true) -> "粤语男"
                    isUsMultilingual && genderRaw.equals("Female", true) -> "多语女"
                    isUsMultilingual -> "多语男"
                    genderRaw.equals("Female", true) -> "女声"
                    else -> "男声"
                }
                val cleanId = shortName
                    .removePrefix("$locale-")
                    .removeSuffix("Neural")
                discovered.add(
                    EdgeVoiceItem(
                        shortName = shortName,
                        displayName = "$cleanId ($locale · 微软官方在线)",
                        gender = genderLabel
                    )
                )
            }
        }

        // Sort so Mainland zh-CN Female -> zh-TW Female -> Male -> Cantonese -> Multilingual
        val priorityOrder = VoiceCatalog.defaultEdgeVoices.mapIndexed { idx, it -> it.shortName to idx }.toMap()
        val sorted = discovered.distinctBy { it.shortName }.sortedWith(
            compareBy<EdgeVoiceItem> { priorityOrder[it.shortName] ?: (1000 + if (it.shortName.startsWith("zh-")) 0 else 500) }
                .thenBy { it.shortName }
        )
        if (sorted.isNotEmpty()) {
            VoiceCatalog.updateOnlineEdgeVoices(sorted)
        }
        return sorted
    }

    private fun fetchVoiceListJson(chromiumVersion: String): String {
        val ver = chromiumVersion.trim().ifEmpty { "143.0.3650.75" }
        val major = ver.substringBefore('.').ifEmpty { "143" }
        val gec = EdgeDrm.generateSecMsGecV2()
        val url = "https://$BASE_HOST/voices/list?trustedclienttoken=${EdgeDrm.TRUSTED_CLIENT_TOKEN}" +
            "&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=2-$ver"

        val req = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36 Edg/$major.0.0.0"
            )
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Sec-CH-UA", "\" Not;A Brand\";v=\"99\", \"Microsoft Edge\";v=\"$major\", \"Chromium\";v=\"$major\"")
            .header("Sec-CH-UA-Mobile", "?0")
            .header("Sec-Fetch-Site", "none")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("Cookie", "muid=${EdgeDrm.generateMuid()};")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw HandshakeHttpException(
                    code = resp.code,
                    serverDate = resp.header("Date"),
                    message = "获取微软音色列表失败 (HTTP ${resp.code})"
                )
            }
            return resp.body?.string().orEmpty()
        }
    }

    private fun fetchMp3WithRetry(
        text: String,
        voiceName: String,
        speedMultiplier: Float,
        pitchHz: Int,
        chromiumVersion: String
    ): ByteArray {
        try {
            return fetchMp3ViaWebSocket(text, voiceName, speedMultiplier, pitchHz, chromiumVersion)
        } catch (e: EdgeVoiceUnsupportedException) {
            throw e
        } catch (e: HandshakeHttpException) {
            throw e
        } catch (transient: Throwable) {
            Log.w(TAG, "Edge first attempt failed (${transient.message}), retrying once...")
            return fetchMp3ViaWebSocket(text, voiceName, speedMultiplier, pitchHz, chromiumVersion)
        }
    }

    private class HandshakeHttpException(
        val code: Int,
        val serverDate: String?,
        message: String
    ) : RuntimeException(message)

    private fun fetchMp3ViaWebSocket(
        text: String,
        voiceName: String,
        speedMultiplier: Float,
        pitchHz: Int,
        chromiumVersion: String
    ): ByteArray {
        val ver = chromiumVersion.trim().ifEmpty { "143.0.3650.75" }
        val major = ver.substringBefore('.').ifEmpty { "143" }
        val connId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = EdgeDrm.generateSecMsGecV2()
        val url = "wss://$BASE_HOST/edge/v1?TrustedClientToken=${EdgeDrm.TRUSTED_CLIENT_TOKEN}" +
            "&ConnectionId=$connId&Sec-MS-GEC=$secMsGec&Sec-MS-GEC-Version=2-$ver"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36 Edg/$major.0.0.0"
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${EdgeDrm.generateMuid()};")
            .build()

        val ratePct = ((speedMultiplier.coerceIn(0.4f, 3.0f) - 1.0f) * 100f).roundToInt()
        val rateStr = if (ratePct >= 0) "+$ratePct%" else "$ratePct%"
        val pitchStr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"
        val canonicalVoice = formatCanonicalVoiceName(voiceName)
        val escaped = escapeXml(text)
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$canonicalVoice'>" +
            "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escaped</prosody>" +
            "</voice></speak>"

        val mp3Buffer = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        var turnEnded = false
        var remoteCloseCode: Int? = null
        var remoteCloseReason: String? = null

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = EdgeDrm.edgeJsDateString()
                val cfgFrame = "X-Timestamp:$ts\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                    "{\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
                    "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
                webSocket.send(cfgFrame)

                val reqId = UUID.randomUUID().toString().replace("-", "")
                val ssmlFrame = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${ts}Z\r\n" +
                    "Path:ssml\r\n\r\n$ssml"
                webSocket.send(ssmlFrame)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    turnEnded = true
                    webSocket.close(1000, "done")
                    latch.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val payloadStart = 2 + headerLen
                if (payloadStart <= arr.size) {
                    val headerText = String(arr, 2, headerLen, Charsets.ISO_8859_1)
                    if (headerText.contains("Path:audio") && payloadStart < arr.size) {
                        synchronized(mp3Buffer) {
                            mp3Buffer.write(arr, payloadStart, arr.size - payloadStart)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!turnEnded) {
                    remoteCloseCode = code
                    remoteCloseReason = reason
                }
                webSocket.close(code, reason)
                latch.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failure = if (response != null) {
                    HandshakeHttpException(
                        code = response.code,
                        serverDate = response.header("Date"),
                        message = "Edge 云端连接 HTTP ${response.code}: ${t.message}"
                    )
                } else {
                    t
                }
                latch.countDown()
            }
        })

        val finished = latch.await(25, TimeUnit.SECONDS)
        if (!finished) {
            ws.cancel()
            throw RuntimeException("Edge 云端语音合成超时 (>25s)")
        }
        failure?.let { throw it }

        val audioBytes = synchronized(mp3Buffer) { mp3Buffer.toByteArray() }
        if (audioBytes.isEmpty()) {
            if (remoteCloseCode == 1007) {
                throw EdgeVoiceUnsupportedException(
                    "微软免费 Edge 接口暂不支持音色「$voiceName」(1007 ${remoteCloseReason.orEmpty()})，请切换其他音色"
                )
            }
            throw IllegalStateException(
                "Edge 云端连接已关闭但未返回音频 (code=${remoteCloseCode ?: "none"})"
            )
        }
        return audioBytes
    }

    private fun decodeMp3ToPcm16(context: Context, mp3Bytes: ByteArray): PcmChunk {
        val tmp = File.createTempFile("edge_chunk_", ".mp3", context.cacheDir)
        try {
            tmp.writeBytes(mp3Bytes)
            val extractor = MediaExtractor()
            extractor.setDataSource(tmp.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                extractor.release()
                throw IllegalStateException("无法解析 Edge MP3 音频轨道")
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 24000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            val pcmOut = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false

            while (!outputEos) {
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(inBuf, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val pts = extractor.sampleTime
                            codec.queueInputBuffer(inIdx, 0, read, pts, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            codec.stop()
            codec.release()
            extractor.release()

            var mono = pcmOut.toByteArray()
            if (channels == 2) {
                mono = PcmAudioUtils.downmixStereoToMono16Le(mono)
            }
            if (sampleRate != PcmAudioUtils.TARGET_SAMPLE_RATE) {
                mono = PcmAudioUtils.resampleMono16Le(mono, sampleRate, PcmAudioUtils.TARGET_SAMPLE_RATE)
                sampleRate = PcmAudioUtils.TARGET_SAMPLE_RATE
            }
            return PcmChunk(mono, sampleRate)
        } finally {
            try { tmp.delete() } catch (_: Exception) {}
        }
    }

    private fun escapeXml(s: String): String = buildString(s.length + 16) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
