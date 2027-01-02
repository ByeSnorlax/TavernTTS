package org.tauritavern.taverntts.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * High-speed, zero-API-key Microsoft Edge ReadAloud Neural TTS client featuring:
 * 1. Persistent Multi-Turn Reusable + Pre-Warmed WebSocket Pool (0ms TLS/WS handshake on tap & between sentences);
 * 2. In-flight request deduplication + 12-clause LRU RAM MP3 cache (joins `/api/prewarm` head-start seamlessly);
 * 3. Pure in-memory [MediaDataSource] -> hardware [MediaCodec] MP3 decoding (zero flash disk temp-file I/O).
 */
object EdgeCloudEngine {
    private const val TAG = "EdgeCloudEngine"
    private const val BASE_HOST = "speech.platform.bing.com/consumer/speech/synthesize/readaloud"
    private const val MAX_POOL_SIZE = 2
    private const val MAX_IDLE_MS = 26_000L
    private const val MAX_CONN_LIFETIME_MS = 120_000L
    private const val OFFLINE_CIRCUIT_COOLDOWN_MS = 12_000L

    private val SHORT_VOICE_RE = Regex("""^([a-z]{2,}(?:-[A-Z][a-z]{3})?)-([A-Z]{2,})-(.+Neural)$""")

    class EdgeVoiceUnsupportedException(message: String) : IllegalArgumentException(message)
    class EdgeNetworkOfflineException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    @Volatile
    private var offlineCircuitUntilMs: Long = 0L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private val prewarmExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "EdgePrewarmWorker").apply { isDaemon = true }
    }

    private val poolLock = Any()
    private val idlePool = ArrayDeque<EdgePooledConnection>()
    private var prewarmingCount = 0

    // In-flight deduplication + tiny 12-entry LRU cache of raw MP3 bytes
    private val inFlightMp3 = ConcurrentHashMap<String, CompletableFuture<ByteArray>>()
    private val mp3CacheLock = Any()
    private val mp3LruCache = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > 12
    }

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

    /**
     * Pre-opens up to [targetCount] warm TLS WebSockets in the background so the user's next tap
     * skips the ~800ms DNS + TCP + TLS + HTTP 101 handshake completely.
     */
    fun prewarmConnectionsAsync(
        targetCount: Int = MAX_POOL_SIZE,
        chromiumVersion: String = AppPrefs.current.edgeChromiumVersion
    ) {
        val ver = chromiumVersion.trim().ifEmpty { "143.0.3650.75" }
        val needed: Int
        synchronized(poolLock) {
            pruneExpiredLocked()
            val desired = targetCount.coerceIn(1, MAX_POOL_SIZE)
            needed = (desired - (idlePool.size + prewarmingCount)).coerceAtLeast(0)
            if (needed <= 0) return
            prewarmingCount += needed
        }
        repeat(needed) {
            prewarmExecutor.execute {
                var created: EdgePooledConnection? = null
                try {
                    created = openNewConnectionWithSkewRetry(ver)
                } catch (e: Throwable) {
                    Log.d(TAG, "Background Edge socket prewarm skipped: ${e.message}")
                } finally {
                    synchronized(poolLock) {
                        prewarmingCount = (prewarmingCount - 1).coerceAtLeast(0)
                        if (created != null && created.isUsable(ver)) {
                            offlineCircuitUntilMs = 0L
                            if (idlePool.size < MAX_POOL_SIZE) {
                                idlePool.addLast(created)
                            } else {
                                created.closeQuietly()
                            }
                        } else {
                            created?.closeQuietly()
                        }
                    }
                }
            }
        }
    }

    /**
     * Pre-synthesizes a short lead-in clause into the in-memory MP3 LRU cache (or joins an active
     * in-flight synthesis) without blocking the caller or tying to PlaybackController's job scope.
     */
    fun prewarmMp3ClauseAsync(
        text: String,
        voiceName: String,
        speedMultiplier: Float,
        pitchHz: Int = 0,
        chromiumVersion: String = AppPrefs.current.edgeChromiumVersion
    ) {
        val cleanText = sanitizeText(text)
        if (cleanText.isEmpty()) return
        val safeVoice = VoiceCatalog.sanitizeEdgeVoice(voiceName, "zh-CN-XiaoxiaoNeural")
        val ver = chromiumVersion.trim().ifEmpty { "143.0.3650.75" }
        prewarmConnectionsAsync(MAX_POOL_SIZE, ver)
        prewarmExecutor.execute {
            try {
                getOrFetchMp3Bytes(cleanText, safeVoice, speedMultiplier, pitchHz, ver)
            } catch (_: Throwable) {
            }
        }
    }

    fun isNetworkLikelyAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    fun clearOfflineCircuit() {
        offlineCircuitUntilMs = 0L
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
        val cleanText = sanitizeText(text)
        if (cleanText.isEmpty()) return PcmChunk(ByteArray(0), PcmAudioUtils.TARGET_SAMPLE_RATE)

        if (!isNetworkLikelyAvailable(context)) {
            throw EdgeNetworkOfflineException("手机当前无网络连接")
        }
        val now = System.currentTimeMillis()
        if (now < offlineCircuitUntilMs) {
            // Trigger background probe to lift circuit breaker automatically once internet recovers
            prewarmConnectionsAsync(1, chromiumVersion)
            throw EdgeNetworkOfflineException("云端网络暂不可达 (离线冷却保护中)")
        }

        val safeVoice = VoiceCatalog.sanitizeEdgeVoice(voiceName, "zh-CN-XiaoxiaoNeural")
        val ver = chromiumVersion.trim().ifEmpty { "143.0.3650.75" }

        val mp3Bytes = getOrFetchMp3Bytes(cleanText, safeVoice, speedMultiplier, pitchHz, ver)
        if (mp3Bytes.isEmpty()) {
            throw IllegalStateException("Edge 云端未返回音频数据")
        }
        val decoded = decodeMp3InMemoryToPcm16(context, mp3Bytes)
        val gained = PcmAudioUtils.applyGainToPcm16Le(decoded.pcm16Le, volumeGain)
        return PcmChunk(gained, decoded.sampleRate)
    }

    private fun sanitizeText(text: String): String =
        text.filter { ch ->
            val code = ch.code
            code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20
        }.trim()

    private fun getOrFetchMp3Bytes(
        cleanText: String,
        safeVoice: String,
        speedMultiplier: Float,
        pitchHz: Int,
        ver: String
    ): ByteArray {
        val ratePct = ((speedMultiplier.coerceIn(0.4f, 3.0f) - 1.0f) * 100f).roundToInt()
        val cacheable = cleanText.length <= 120
        val key = "$safeVoice|$ratePct|$pitchHz|$cleanText"

        if (cacheable) {
            synchronized(mp3CacheLock) {
                mp3LruCache[key]?.let { return it }
            }
            inFlightMp3[key]?.let { existing ->
                try {
                    return existing.get(25, TimeUnit.SECONDS)
                } catch (_: Throwable) {
                    // Fall through to normal fetch if previous flight failed
                }
            }
        }

        val myFuture = CompletableFuture<ByteArray>()
        if (cacheable) {
            val prev = inFlightMp3.putIfAbsent(key, myFuture)
            if (prev != null) {
                try {
                    return prev.get(25, TimeUnit.SECONDS)
                } catch (_: Throwable) {
                }
            }
        }

        try {
            val bytes = fetchMp3WithPoolAndRetry(cleanText, safeVoice, ratePct, pitchHz, ver)
            if (cacheable && bytes.isNotEmpty()) {
                synchronized(mp3CacheLock) {
                    mp3LruCache[key] = bytes
                }
            }
            myFuture.complete(bytes)
            return bytes
        } catch (t: Throwable) {
            myFuture.completeExceptionally(t)
            throw t
        } finally {
            if (cacheable) {
                inFlightMp3.remove(key, myFuture)
            }
        }
    }

    private fun fetchMp3WithPoolAndRetry(
        text: String,
        safeVoice: String,
        ratePct: Int,
        pitchHz: Int,
        ver: String
    ): ByteArray {
        val warmConn = pollWarmConnection(ver)
        if (warmConn != null) {
            try {
                val bytes = warmConn.executeSsmlTurn(text, safeVoice, ratePct, pitchHz)
                returnConnectionToPool(warmConn, ver)
                return bytes
            } catch (unsupported: EdgeVoiceUnsupportedException) {
                warmConn.closeQuietly()
                throw unsupported
            } catch (warmErr: Throwable) {
                Log.d(TAG, "Warm Edge socket turn ended (${warmErr.message}), retrying on fresh socket...")
                warmConn.closeQuietly()
            }
        }

        // Fresh connection path: fail fast on network unreachable so offline fallback kicks in immediately
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            val fresh = try {
                openNewConnectionWithSkewRetry(ver)
            } catch (e: Throwable) {
                lastErr = e
                val isNetTimeoutOrDns = e is java.net.UnknownHostException ||
                    e is java.net.ConnectException ||
                    e is java.net.SocketTimeoutException ||
                    (e.message?.contains("握手超时") == true)
                if (isNetTimeoutOrDns) {
                    offlineCircuitUntilMs = System.currentTimeMillis() + OFFLINE_CIRCUIT_COOLDOWN_MS
                    throw EdgeNetworkOfflineException("Edge 云端网络不可达: ${e.message}", e)
                }
                if (attempt == 0) continue else throw e
            }
            try {
                val bytes = fresh.executeSsmlTurn(text, safeVoice, ratePct, pitchHz)
                offlineCircuitUntilMs = 0L
                returnConnectionToPool(fresh, ver)
                // Keep 2 sockets warm for parallel prefetch
                prewarmConnectionsAsync(MAX_POOL_SIZE, ver)
                return bytes
            } catch (unsupported: EdgeVoiceUnsupportedException) {
                fresh.closeQuietly()
                throw unsupported
            } catch (t: Throwable) {
                fresh.closeQuietly()
                lastErr = t
                if (attempt == 1) throw t
            }
        }
        throw lastErr ?: IllegalStateException("Edge 云端语音合成失败")
    }

    private fun pollWarmConnection(ver: String): EdgePooledConnection? {
        synchronized(poolLock) {
            pruneExpiredLocked()
            while (idlePool.isNotEmpty()) {
                val c = idlePool.removeFirst()
                if (c.isUsable(ver)) return c
                c.closeQuietly()
            }
        }
        return null
    }

    private fun returnConnectionToPool(conn: EdgePooledConnection, ver: String) {
        synchronized(poolLock) {
            pruneExpiredLocked()
            if (conn.isUsable(ver) && idlePool.size < MAX_POOL_SIZE) {
                idlePool.addLast(conn)
            } else {
                conn.closeQuietly()
            }
        }
    }

    private fun pruneExpiredLocked() {
        val it = idlePool.iterator()
        while (it.hasNext()) {
            val c = it.next()
            if (!c.isAliveWindow()) {
                it.remove()
                c.closeQuietly()
            }
        }
    }

    private fun openNewConnectionWithSkewRetry(ver: String): EdgePooledConnection {
        return try {
            EdgePooledConnection(ver).also { it.awaitOpen() }
        } catch (firstErr: HandshakeHttpException) {
            if (firstErr.code == 403 && !firstErr.serverDate.isNullOrBlank()) {
                Log.w(TAG, "Edge 403 received, adjusting clock skew from Date=${firstErr.serverDate}")
                EdgeDrm.adjustClockSkewFromDateHeader(firstErr.serverDate)
                EdgePooledConnection(ver).also { it.awaitOpen() }
            } else {
                throw firstErr
            }
        }
    }

    private class HandshakeHttpException(
        val code: Int,
        val serverDate: String?,
        message: String
    ) : RuntimeException(message)

    private class TurnCollector(val requestId: String) {
        val mp3Buffer = ByteArrayOutputStream(24_576)
        val latch = CountDownLatch(1)
        @Volatile var turnEnded = false
        @Volatile var failure: Throwable? = null
        @Volatile var remoteCloseCode: Int? = null
        @Volatile var remoteCloseReason: String? = null
    }

    /**
     * Persistent single-owner pooled WebSocket connection that sends `Path:speech.config` once on
     * open and executes multiple sequential `Path:ssml` turns without re-handshaking TLS/WebSocket.
     */
    private class EdgePooledConnection(val ver: String) {
        private val createdAtMs = System.currentTimeMillis()
        @Volatile var lastUsedMs = createdAtMs
        @Volatile var openReady = false
        @Volatile var dead = false
        @Volatile private var handshakeFailure: Throwable? = null
        @Volatile private var activeTurn: TurnCollector? = null
        private val openLatch = CountDownLatch(1)
        private val ws: WebSocket

        init {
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

            ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val ts = EdgeDrm.edgeJsDateString()
                    val cfgFrame = "X-Timestamp:$ts\r\n" +
                        "Content-Type:application/json; charset=utf-8\r\n" +
                        "Path:speech.config\r\n\r\n" +
                        "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                        "{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                        "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
                    val ok = webSocket.send(cfgFrame)
                    if (!ok) {
                        dead = true
                        handshakeFailure = IllegalStateException("Edge speech.config 发送失败")
                    } else {
                        openReady = true
                        lastUsedMs = System.currentTimeMillis()
                    }
                    openLatch.countDown()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val turn = activeTurn ?: return
                    if (text.contains("Path:turn.end")) {
                        if (!text.contains("X-RequestId:", ignoreCase = true) ||
                            text.contains(turn.requestId, ignoreCase = true)
                        ) {
                            turn.turnEnded = true
                            activeTurn = null
                            lastUsedMs = System.currentTimeMillis()
                            turn.latch.countDown()
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val turn = activeTurn ?: return
                    val arr = bytes.toByteArray()
                    if (arr.size < 2) return
                    val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                    val payloadStart = 2 + headerLen
                    if (payloadStart < arr.size) {
                        val headerText = String(arr, 2, headerLen, Charsets.ISO_8859_1)
                        if (headerText.contains("Path:audio") &&
                            (!headerText.contains("X-RequestId:", ignoreCase = true) ||
                                headerText.contains(turn.requestId, ignoreCase = true))
                        ) {
                            synchronized(turn.mp3Buffer) {
                                turn.mp3Buffer.write(arr, payloadStart, arr.size - payloadStart)
                            }
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    dead = true
                    val turn = activeTurn
                    if (turn != null && !turn.turnEnded) {
                        turn.remoteCloseCode = code
                        turn.remoteCloseReason = reason
                        activeTurn = null
                        turn.latch.countDown()
                    }
                    try { webSocket.close(code, reason) } catch (_: Exception) {}
                    openLatch.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    dead = true
                    val turn = activeTurn
                    if (turn != null) {
                        if (turn.remoteCloseCode == null) turn.remoteCloseCode = code
                        activeTurn = null
                        turn.latch.countDown()
                    }
                    openLatch.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    dead = true
                    val wrapped = if (response != null) {
                        HandshakeHttpException(
                            code = response.code,
                            serverDate = response.header("Date"),
                            message = "Edge 云端连接 HTTP ${response.code}: ${t.message}"
                        )
                    } else {
                        t
                    }
                    if (!openReady) {
                        handshakeFailure = wrapped
                    }
                    val turn = activeTurn
                    if (turn != null) {
                        turn.failure = wrapped
                        activeTurn = null
                        turn.latch.countDown()
                    }
                    openLatch.countDown()
                }
            })
        }

        fun awaitOpen() {
            val ok = openLatch.await(4500, TimeUnit.MILLISECONDS)
            if (!ok) {
                closeQuietly()
                throw RuntimeException("Edge 云端握手超时 (>4.5s)")
            }
            handshakeFailure?.let {
                closeQuietly()
                throw it
            }
            if (!openReady || dead) {
                closeQuietly()
                throw IllegalStateException("Edge 云端连接未能就绪")
            }
        }

        fun isAliveWindow(): Boolean {
            val now = System.currentTimeMillis()
            return openReady && !dead &&
                (now - lastUsedMs) < MAX_IDLE_MS &&
                (now - createdAtMs) < MAX_CONN_LIFETIME_MS
        }

        fun isUsable(expectedVer: String): Boolean =
            ver == expectedVer && activeTurn == null && isAliveWindow()

        fun executeSsmlTurn(
            text: String,
            voiceName: String,
            ratePct: Int,
            pitchHz: Int
        ): ByteArray {
            if (dead || !openReady) throw IllegalStateException("Edge WebSocket 已断开")
            val rateStr = if (ratePct >= 0) "+$ratePct%" else "$ratePct%"
            val pitchStr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"
            val canonicalVoice = formatCanonicalVoiceName(voiceName)
            val escaped = escapeXml(text)
            val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$canonicalVoice'>" +
                "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escaped</prosody>" +
                "</voice></speak>"

            val reqId = UUID.randomUUID().toString().replace("-", "")
            val ts = EdgeDrm.edgeJsDateString()
            val ssmlFrame = "X-RequestId:$reqId\r\n" +
                "Content-Type:application/ssml+xml\r\n" +
                "X-Timestamp:${ts}Z\r\n" +
                "Path:ssml\r\n\r\n$ssml"

            val collector = TurnCollector(reqId)
            activeTurn = collector
            if (!ws.send(ssmlFrame)) {
                activeTurn = null
                closeQuietly()
                throw IllegalStateException("Edge WebSocket 发送失败")
            }

            val finished = collector.latch.await(20, TimeUnit.SECONDS)
            if (!finished) {
                activeTurn = null
                closeQuietly()
                throw RuntimeException("Edge 云端语音合成超时 (>20s)")
            }
            collector.failure?.let {
                closeQuietly()
                throw it
            }

            val audioBytes = synchronized(collector.mp3Buffer) { collector.mp3Buffer.toByteArray() }
            if (audioBytes.isEmpty() || !collector.turnEnded) {
                val code = collector.remoteCloseCode
                val reason = collector.remoteCloseReason.orEmpty()
                closeQuietly()
                if (code == 1007) {
                    throw EdgeVoiceUnsupportedException(
                        "微软免费 Edge 接口暂不支持音色「$voiceName」(1007 $reason)，请切换其他音色"
                    )
                }
                throw IllegalStateException("Edge 云端连接中断 (code=${code ?: "none"}, bytes=${audioBytes.size})")
            }
            lastUsedMs = System.currentTimeMillis()
            return audioBytes
        }

        fun closeQuietly() {
            dead = true
            activeTurn = null
            try { ws.cancel() } catch (_: Exception) {}
        }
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

    /**
     * Pure in-memory MP3 -> 24kHz PCM16LE hardware decode via [MediaDataSource] (API 23+),
     * avoiding flash storage temp files completely.
     */
    private fun decodeMp3InMemoryToPcm16(@Suppress("UNUSED_PARAMETER") context: Context, mp3Bytes: ByteArray): PcmChunk {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position >= mp3Bytes.size || position < 0L) return -1
                    val avail = (mp3Bytes.size - position.toInt()).coerceAtMost(size)
                    if (avail <= 0) return -1
                    System.arraycopy(mp3Bytes, position.toInt(), buffer, offset, avail)
                    return avail
                }

                override fun getSize(): Long = mp3Bytes.size.toLong()
                override fun close() {}
            })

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
                throw IllegalStateException("无法解析 Edge MP3 音频轨道")
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 24000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            val pcmOut = ByteArrayOutputStream(mp3Bytes.size * 8)
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false

            while (!outputEos) {
                if (!inputEos) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = c.getInputBuffer(inIdx)!!
                        val read = extractor.readSampleData(inBuf, 0)
                        if (read < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            val pts = extractor.sampleTime
                            c.queueInputBuffer(inIdx, 0, read, pts, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outBuf = c.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = c.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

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
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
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
