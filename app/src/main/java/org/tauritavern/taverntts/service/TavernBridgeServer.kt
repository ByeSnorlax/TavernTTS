package org.tauritavern.taverntts.service

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.tauritavern.taverntts.BuildConfig
import org.tauritavern.taverntts.engine.AppPrefs
import org.tauritavern.taverntts.engine.DualEngineSynthesizer
import org.tauritavern.taverntts.engine.EdgeCloudEngine
import org.tauritavern.taverntts.engine.EngineKind
import org.tauritavern.taverntts.engine.KokoroLocalEngine
import org.tauritavern.taverntts.engine.PcmAudioUtils
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Collections

/**
 * Local loopback HTTP + WebSocket bridge (`127.0.0.1:8775`) for TauriTavern:
 * - Structured session start & control (`/api/session/start`, `/api/session/control`)
 * - Dynamic character-name sync (`/api/lexicon/characters`)
 * - Real-time bidirectional state push (`/ws`) so Bluetooth headset & lock-screen skips move WebView highlight!
 * - Legacy `/forward?text=...` WAV stream compatibility
 */
class TavernBridgeServer(
    private val context: Context,
    port: Int
) : NanoWSD("127.0.0.1", port) {

    companion object {
        private const val TAG = "TavernBridgeServer"

        /**
         * Reads exact [byteCount] raw bytes from [ins] and decodes explicitly as UTF-8,
         * bypassing NanoHTTPD 2.3.1's `ContentType.getEncoding()` fallback to `US-ASCII`
         * (which otherwise corrupts every non-ASCII Chinese byte into `\uFFFD` when a client
         * sends `Content-Type: application/json` without `; charset=UTF-8`).
         */
        internal fun readExactUtf8(ins: java.io.InputStream, byteCount: Int): String {
            if (byteCount <= 0) return ""
            val capped = byteCount.coerceAtMost(8 * 1024 * 1024)
            val buf = ByteArray(capped)
            var offset = 0
            while (offset < capped) {
                val n = ins.read(buf, offset, capped - offset)
                if (n <= 0) break
                offset += n
            }
            return String(buf, 0, offset, Charsets.UTF_8)
        }
    }

    private val wsClients = Collections.synchronizedSet(HashSet<BridgeSocket>())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var broadcastJob: Job? = null

    fun startBridge() {
        start(30_000, false)
        broadcastJob?.cancel()
        broadcastJob = scope.launch {
            PlaybackController.events.collect { payload ->
                broadcastJson(payload.toString())
            }
        }
        Log.i(TAG, "TavernBridgeServer listening on http://127.0.0.1:$listeningPort")
    }

    fun stopBridge() {
        broadcastJob?.cancel()
        synchronized(wsClients) {
            wsClients.toList().forEach {
                try { it.close(WebSocketFrame.CloseCode.NormalClosure, "shutdown", false) } catch (_: Exception) {}
            }
            wsClients.clear()
        }
        stop()
    }

    private fun broadcastJson(jsonStr: String) {
        val snapshot = synchronized(wsClients) { wsClients.toList() }
        snapshot.forEach { sock ->
            try {
                if (sock.isOpen) sock.send(jsonStr)
            } catch (_: Exception) {
                wsClients.remove(sock)
            }
        }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket = BridgeSocket(handshake)

    private inner class BridgeSocket(handshake: IHTTPSession) : WebSocket(handshake) {
        override fun onOpen() {
            wsClients.add(this)
            if (AppPrefs.current.engineKind == EngineKind.EDGE_CLOUD) {
                EdgeCloudEngine.prewarmConnectionsAsync(2, AppPrefs.current.edgeChromiumVersion)
            }
            try {
                send(PlaybackController.snapshot.value.toJson("state").toString())
            } catch (_: Exception) {
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            wsClients.remove(this)
        }

        override fun onMessage(message: WebSocketFrame) {
            val txt = message.textPayload ?: return
            if (txt == "ping") {
                try { send("{\"type\":\"pong\"}") } catch (_: Exception) {}
                return
            }
            try {
                val obj = JSONObject(txt)
                if (obj.optString("type") == "control") {
                    handleControlJson(obj)
                }
            } catch (_: Exception) {
            }
        }

        override fun onPong(pong: WebSocketFrame?) {}
        override fun onException(exception: IOException?) {
            wsClients.remove(this)
        }
    }

    override fun serveHttp(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""))
        }

        return try {
            when (session.uri) {
                "/", "/api/status" -> handleStatus()
                "/api/prewarm" -> handlePrewarm(readJsonBody(session))
                "/api/lexicon/characters" -> handleSyncCharacters(readJsonBody(session))
                "/api/session/start" -> handleSessionStart(readJsonBody(session))
                "/api/session/control" -> handleSessionControl(readJsonBody(session))
                "/forward" -> handleLegacyForward(session)
                else -> withCors(
                    newFixedLengthResponse(
                        Response.Status.NOT_FOUND,
                        "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"Not found: ${session.uri}\"}"
                    )
                )
            }
        } catch (e: Throwable) {
            Log.e(TAG, "HTTP handler error on ${session.uri}", e)
            val err = JSONObject().apply {
                put("ok", false)
                put("error", e.message ?: "Internal error")
            }
            withCors(
                newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "application/json; charset=utf-8",
                    err.toString()
                )
            )
        }
    }

    private fun handleStatus(): Response {
        val prefs = AppPrefs.current
        if (prefs.engineKind == EngineKind.EDGE_CLOUD) {
            EdgeCloudEngine.prewarmConnectionsAsync(2, prefs.edgeChromiumVersion)
        }
        if (prefs.engineKind == EngineKind.MULTITTS_LOCAL ||
            (prefs.cloudAutoFallbackLocal && prefs.offlineFallbackKind == org.tauritavern.taverntts.engine.OfflineFallbackKind.MULTITTS_XIAOXIAO)
        ) {
            org.tauritavern.taverntts.engine.LocalMultiTtsEngine.prewarmAsync(context, prefs)
        }
        val snap = PlaybackController.snapshot.value
        val modelReady = KokoroLocalEngine.isModelInstalled(context, prefs.activeModelFolder)
        val multiTtsReady = org.tauritavern.taverntts.engine.LocalMultiTtsEngine.isAnyExternalEngineAvailable(
            context,
            prefs.externalTtsPackage
        )
        val res = JSONObject().apply {
            put("ok", true)
            put("app", "TavernTTS")
            put("version", BuildConfig.VERSION_NAME)
            put("engine", prefs.engineKind.id)
            put("engineLabel", prefs.engineKind.label)
            put("activeModel", prefs.activeModelFolder)
            put("localModelReady", modelReady)
            put("multiTtsReady", multiTtsReady)
            put("offlineFallback", prefs.offlineFallbackKind.id)
            put("characterCount", prefs.characterNames.size)
            put("playback", snap.toJson("state"))
        }
        return jsonOk(res)
    }

    private fun handleSyncCharacters(body: JSONObject): Response {
        val names = extractStringList(body.optJSONArray("characters"))
        AppPrefs.mergeSyncedCharacters(names)
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("totalCharacters", AppPrefs.current.characterNames.size)
        })
    }

    private fun handlePrewarm(body: JSONObject): Response {
        val names = extractStringList(body.optJSONArray("characters"))
        if (names.isNotEmpty()) {
            AppPrefs.mergeSyncedCharacters(names)
        }
        val leadText = body.optString("leadText", "").trim()
        DualEngineSynthesizer.prewarmLeadTextAsync(context, leadText, AppPrefs.current)
        return jsonOk(JSONObject().put("ok", true))
    }

    private fun handleSessionStart(body: JSONObject): Response {
        val chunks = extractStringList(body.optJSONArray("chunks"))
        if (chunks.isEmpty()) {
            val single = body.optString("text", "").trim()
            if (single.isNotEmpty()) {
                return startWithChunks(listOf(single), body)
            }
            return jsonOk(JSONObject().put("ok", false).put("error", "chunks is empty"))
        }
        return startWithChunks(chunks, body)
    }

    private fun startWithChunks(chunks: List<String>, body: JSONObject): Response {
        val mesId = if (body.isNull("mesId")) null else body.optString("mesId", "").ifBlank { null }
        val speaker = body.optString("speaker", "")
        val startIndex = body.optInt("startIndex", 0)
        val speed = body.optDouble("speed", Double.NaN).takeIf { !it.isNaN() && it > 0.2 }?.toFloat()
        val chars = extractStringList(body.optJSONArray("characters"))

        PlaybackController.startSession(
            context = context,
            chunks = chunks,
            startIndex = startIndex,
            mesId = mesId,
            speakerTitle = speaker,
            characters = chars,
            speed = speed
        )
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("playback", PlaybackController.snapshot.value.toJson("state"))
        })
    }

    private fun handleSessionControl(body: JSONObject): Response {
        handleControlJson(body)
        return jsonOk(JSONObject().apply {
            put("ok", true)
            put("playback", PlaybackController.snapshot.value.toJson("state"))
        })
    }

    private fun handleControlJson(body: JSONObject) {
        when (body.optString("action")) {
            "pause" -> PlaybackController.pause()
            "resume" -> PlaybackController.resume()
            "toggle" -> PlaybackController.togglePlayPause()
            "stop" -> PlaybackController.stop(floorFinished = false)
            "next" -> PlaybackController.step(1)
            "prev" -> PlaybackController.step(-1)
            "seek" -> PlaybackController.seekTo(context, body.optInt("index", 0))
            "speed" -> {
                val spd = body.optDouble("speed", Double.NaN)
                if (!spd.isNaN() && spd > 0.2) {
                    PlaybackController.updateLiveSpeed(spd.toFloat())
                }
            }
        }
    }

    private fun handleLegacyForward(session: IHTTPSession): Response {
        val params = session.parameters
        val text = params["text"]?.firstOrNull()?.trim().orEmpty()
        if (text.isEmpty()) {
            return withCors(newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Missing text"))
        }
        val speedParam = params["speed"]?.firstOrNull()?.toFloatOrNull()
        val speedMult = if (speedParam != null) {
            // MultiTTS 0..100 scale (50 = 1.0x) or direct float multiplier
            if (speedParam > 8f) (0.5f + (speedParam / 50f) * 0.75f) else speedParam
        } else null

        val pcm = DualEngineSynthesizer.synthesizeParagraph(context, text, speedMult)
        val wav = PcmAudioUtils.wrapAsWav(pcm.pcm16Le, pcm.sampleRate)
        val resp = newFixedLengthResponse(
            Response.Status.OK,
            "audio/wav",
            ByteArrayInputStream(wav),
            wav.size.toLong()
        )
        return withCors(resp)
    }

    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val lenHeader = session.headers["content-length"] ?: session.headers["Content-Length"]
        val contentLen = lenHeader?.trim()?.toIntOrNull()
        if (contentLen != null) {
            if (contentLen <= 0) return JSONObject()
            val raw = readExactUtf8(session.inputStream, contentLen)
            return if (raw.isBlank()) JSONObject() else JSONObject(raw)
        }
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"].orEmpty()
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun extractStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun jsonOk(obj: JSONObject): Response =
        withCors(newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString()))

    private fun withCors(resp: Response): Response {
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        resp.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, Accept")
        resp.addHeader("Access-Control-Allow-Private-Network", "true")
        resp.addHeader("Cache-Control", "no-store")
        return resp
    }
}
