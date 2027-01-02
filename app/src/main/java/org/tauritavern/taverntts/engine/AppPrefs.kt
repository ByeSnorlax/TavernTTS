package org.tauritavern.taverntts.engine

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class EngineKind(val id: String, val label: String) {
    EDGE_CLOUD("edge", "免费云端满血晓晓 (Edge)"),
    MULTITTS_LOCAL("multitts", "本地离线晓晓 (直连手机 MultiTTS)"),
    CUSTOM_VITS("custom_vits", "🎤 私人定制声线 (自训练 ONNX 语音包)"),
    KOKORO_LOCAL("kokoro", "本地离线 Kokoro v1.1-zh");

    companion object {
        fun fromId(id: String?): EngineKind =
            entries.find { it.id == id } ?: EDGE_CLOUD
    }
}

enum class OfflineFallbackKind(val id: String, val label: String) {
    MULTITTS_XIAOXIAO("multitts", "原本的本地晓晓 (MultiTTS)"),
    CUSTOM_VITS("custom_vits", "私人自训练声线"),
    KOKORO_LOCAL("kokoro", "本地 Kokoro v1.1");

    companion object {
        fun fromId(id: String?): OfflineFallbackKind =
            entries.find { it.id == id } ?: MULTITTS_XIAOXIAO
    }
}

data class RoleVoiceConfig(
    val kokoroSid: Int,
    val edgeVoice: String,
    val baseSpeed: Float = 1.0f,
    val baseVolume: Float = 1.0f,
    val edgePitchHz: Int = 0
)

data class TtsSettings(
    val engineKind: EngineKind = EngineKind.EDGE_CLOUD,
    val cloudAutoFallbackLocal: Boolean = true,
    val offlineFallbackKind: OfflineFallbackKind = OfflineFallbackKind.MULTITTS_XIAOXIAO,
    val externalTtsPackage: String = "",
    val multiTtsSpeedFactor: Float = 1.0f,
    val activeCustomVoiceFolder: String = "",
    val customVoiceDialogueOnly: Boolean = false,
    val activeModelFolder: String = "kokoro-multi-lang-v1_1",
    val globalSpeed: Float = 1.2f,
    val splitDialogue: Boolean = true,
    val unwrapEmphasisQuotes: Boolean = true,
    val enableBuiltinPolyphones: Boolean = true,
    val narrator: RoleVoiceConfig = RoleVoiceConfig(
        kokoroSid = 3, // zf_001
        edgeVoice = "zh-CN-XiaoxiaoNeural",
        baseSpeed = 1.0f,
        baseVolume = 1.0f,
        edgePitchHz = 0
    ),
    val dialogue: RoleVoiceConfig = RoleVoiceConfig(
        kokoroSid = 14, // zf_021
        edgeVoice = "zh-CN-XiaoyiNeural",
        baseSpeed = 1.0f,
        baseVolume = 1.05f,
        edgePitchHz = 2
    ),
    val roleMap: Map<String, RoleVoiceConfig> = emptyMap(),
    val characterNames: List<String> = emptyList(),
    val customPronunciations: String = "",
    val edgeChromiumVersion: String = "143.0.3650.75",
    val bridgePort: Int = 8775,
    val numThreads: Int = 4
)

object AppPrefs {
    private const val PREF_NAME = "taverntts_prefs_v1"
    private lateinit var prefs: SharedPreferences

    private val _state = MutableStateFlow(TtsSettings())
    val state: StateFlow<TtsSettings> = _state.asStateFlow()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        _state.value = load()
    }

    val current: TtsSettings
        get() = _state.value

    @Synchronized
    fun update(transform: (TtsSettings) -> TtsSettings) {
        val next = transform(_state.value)
        save(next)
        _state.value = next
    }

    @Synchronized
    fun mergeSyncedCharacters(names: Collection<String>) {
        val cleaned = names.map { it.trim() }
            .filter { it.length in 2..12 && it.any { ch -> ch in '\u4e00'..'\u9fff' } }
        if (cleaned.isEmpty()) return
        val existing = _state.value.characterNames.toMutableSet()
        val before = existing.size
        existing.addAll(cleaned)
        if (existing.size != before) {
            update { it.copy(characterNames = existing.sortedByDescending { n -> n.length }) }
        }
    }

    private fun load(): TtsSettings {
        if (!::prefs.isInitialized) return TtsSettings()
        val raw = prefs.getString("json", null) ?: return TtsSettings()
        return try {
            val o = JSONObject(raw)
            val rolesObj = o.optJSONObject("roleMap") ?: JSONObject()
            val roleMap = mutableMapOf<String, RoleVoiceConfig>()
            rolesObj.keys().forEach { k ->
                rolesObj.optJSONObject(k)?.let { ro ->
                    roleMap[k] = parseRoleConfig(ro, 3, "zh-CN-XiaoyiNeural")
                }
            }
            val charsArr = o.optJSONArray("characterNames") ?: JSONArray()
            val chars = mutableListOf<String>()
            for (i in 0 until charsArr.length()) {
                val s = charsArr.optString(i).trim()
                if (s.isNotEmpty()) chars.add(s)
            }
            TtsSettings(
                engineKind = EngineKind.fromId(o.optString("engineKind", "edge")),
                cloudAutoFallbackLocal = o.optBoolean("cloudAutoFallbackLocal", true),
                offlineFallbackKind = OfflineFallbackKind.fromId(o.optString("offlineFallbackKind", "multitts")),
                externalTtsPackage = o.optString("externalTtsPackage", "").trim(),
                multiTtsSpeedFactor = o.optDouble("multiTtsSpeedFactor", 1.0).toFloat().coerceIn(0.4f, 4.0f),
                activeCustomVoiceFolder = o.optString("activeCustomVoiceFolder", "").trim(),
                customVoiceDialogueOnly = o.optBoolean("customVoiceDialogueOnly", false),
                activeModelFolder = o.optString("activeModelFolder", "kokoro-multi-lang-v1_1"),
                globalSpeed = o.optDouble("globalSpeed", 1.2).toFloat().coerceIn(0.4f, 4.0f),
                splitDialogue = o.optBoolean("splitDialogue", true),
                unwrapEmphasisQuotes = o.optBoolean("unwrapEmphasisQuotes", true),
                enableBuiltinPolyphones = o.optBoolean("enableBuiltinPolyphones", true),
                narrator = parseRoleConfig(o.optJSONObject("narrator"), 3, "zh-CN-XiaoxiaoNeural"),
                dialogue = parseRoleConfig(o.optJSONObject("dialogue"), 14, "zh-CN-XiaoyiNeural"),
                roleMap = roleMap,
                characterNames = chars,
                customPronunciations = o.optString("customPronunciations", ""),
                edgeChromiumVersion = o.optString("edgeChromiumVersion", "143.0.3650.75")
                    .ifBlank { "143.0.3650.75" },
                bridgePort = o.optInt("bridgePort", 8775).coerceIn(1024, 65535),
                numThreads = o.optInt("numThreads", 4).coerceIn(1, 8)
            )
        } catch (_: Exception) {
            TtsSettings()
        }
    }

    private fun parseRoleConfig(o: JSONObject?, defSid: Int, defEdge: String): RoleVoiceConfig {
        if (o == null) return RoleVoiceConfig(defSid, defEdge)
        return RoleVoiceConfig(
            kokoroSid = o.optInt("kokoroSid", defSid).coerceAtLeast(0),
            edgeVoice = VoiceCatalog.sanitizeEdgeVoice(o.optString("edgeVoice", defEdge), defEdge),
            baseSpeed = o.optDouble("baseSpeed", 1.0).toFloat().coerceIn(0.5f, 2.0f),
            baseVolume = o.optDouble("baseVolume", 1.0).toFloat().coerceIn(0.2f, 2.0f),
            edgePitchHz = o.optInt("edgePitchHz", 0).coerceIn(-50, 50)
        )
    }

    private fun roleToJson(r: RoleVoiceConfig): JSONObject = JSONObject().apply {
        put("kokoroSid", r.kokoroSid)
        put("edgeVoice", r.edgeVoice)
        put("baseSpeed", r.baseSpeed.toDouble())
        put("baseVolume", r.baseVolume.toDouble())
        put("edgePitchHz", r.edgePitchHz)
    }

    private fun save(s: TtsSettings) {
        if (!::prefs.isInitialized) return
        val o = JSONObject().apply {
            put("engineKind", s.engineKind.id)
            put("cloudAutoFallbackLocal", s.cloudAutoFallbackLocal)
            put("offlineFallbackKind", s.offlineFallbackKind.id)
            put("externalTtsPackage", s.externalTtsPackage)
            put("multiTtsSpeedFactor", s.multiTtsSpeedFactor.toDouble())
            put("activeCustomVoiceFolder", s.activeCustomVoiceFolder)
            put("customVoiceDialogueOnly", s.customVoiceDialogueOnly)
            put("activeModelFolder", s.activeModelFolder)
            put("globalSpeed", s.globalSpeed.toDouble())
            put("splitDialogue", s.splitDialogue)
            put("unwrapEmphasisQuotes", s.unwrapEmphasisQuotes)
            put("enableBuiltinPolyphones", s.enableBuiltinPolyphones)
            put("narrator", roleToJson(s.narrator))
            put("dialogue", roleToJson(s.dialogue))
            val rolesObj = JSONObject()
            s.roleMap.forEach { (k, v) -> rolesObj.put(k, roleToJson(v)) }
            put("roleMap", rolesObj)
            val charsArr = JSONArray()
            s.characterNames.forEach { charsArr.put(it) }
            put("characterNames", charsArr)
            put("customPronunciations", s.customPronunciations)
            put("edgeChromiumVersion", s.edgeChromiumVersion)
            put("bridgePort", s.bridgePort)
            put("numThreads", s.numThreads)
        }
        prefs.edit().putString("json", o.toString()).apply()
    }
}
