package org.tauritavern.taverntts.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile

data class KokoroVoiceItem(
    val sid: Int,
    val code: String,
    val displayName: String,
    val group: String
)

data class EdgeVoiceItem(
    val shortName: String,
    val displayName: String,
    val gender: String
)

object VoiceCatalog {
    /**
     * Azure Speech Studio paid-only voices that are NOT hosted on Microsoft's free Edge ReadAloud
     * endpoint (`speech.platform.bing.com` closes with WebSocket 1007). Any legacy saved config
     * referencing these IDs is automatically migrated to a verified ReadAloud voice.
     */
    val REMOVED_AZURE_ONLY_VOICES: Set<String> = setOf(
        "zh-CN-XiaohanNeural",
        "zh-CN-XiaomengNeural",
        "zh-CN-XiaomoNeural",
        "zh-CN-XiaorouNeural",
        "zh-CN-XiaochenNeural",
        "zh-CN-XiaoshuangNeural",
        "zh-CN-XiaoxuanNeural"
    )

    /**
     * 100% live-verified Microsoft Edge ReadAloud free voices (`voices/list`), all supporting
     * Simplified Chinese synthesis cleanly with distinct timbres.
     */
    val defaultEdgeVoices: List<EdgeVoiceItem> = listOf(
        EdgeVoiceItem("zh-CN-XiaoxiaoNeural", "晓晓 (温暖细腻 · 最有感情主力/双晓晓首选)", "女声"),
        EdgeVoiceItem("zh-CN-XiaoyiNeural", "晓伊 (清亮灵动 · 少女对白推荐)", "女声"),
        EdgeVoiceItem("zh-TW-HsiaoChenNeural", "晓臻 (温柔软糯 · 台湾国语女声·读简体极自然)", "女声"),
        EdgeVoiceItem("zh-TW-HsiaoYuNeural", "晓雨 (清澈甜美 · 台湾国语女声)", "女声"),
        EdgeVoiceItem("zh-CN-liaoning-XiaobeiNeural", "晓北 (爽朗幽默 · 东北特色女声)", "女声"),
        EdgeVoiceItem("zh-CN-shaanxi-XiaoniNeural", "晓妮 (明亮俏皮 · 陕西特色女声)", "女声"),
        EdgeVoiceItem("zh-CN-YunxiNeural", "云希 (阳光沉稳 · 青年男主首选)", "男声"),
        EdgeVoiceItem("zh-CN-YunjianNeural", "云健 (磁性低沉 · 成熟叙事男声)", "男声"),
        EdgeVoiceItem("zh-CN-YunyangNeural", "云扬 (温润专业 · 播音男声)", "男声"),
        EdgeVoiceItem("zh-CN-YunxiaNeural", "云夏 (少年清朗 · 少年感男声)", "男声"),
        EdgeVoiceItem("zh-TW-YunJheNeural", "云哲 (温润儒雅 · 台湾国语男声)", "男声"),
        EdgeVoiceItem("zh-HK-HiuMaanNeural", "晓曼 (粤语自然女声)", "粤语女"),
        EdgeVoiceItem("zh-HK-HiuGaaiNeural", "晓佳 (粤语清亮女声)", "粤语女"),
        EdgeVoiceItem("zh-HK-WanLungNeural", "云龙 (粤语沉稳男声)", "粤语男"),
        EdgeVoiceItem("en-US-AvaMultilingualNeural", "Ava (微软跨语种柔和女声 · 支持中英混读)", "多语女"),
        EdgeVoiceItem("en-US-EmmaMultilingualNeural", "Emma (微软跨语种温暖女声 · 支持中英混读)", "多语女")
    )

    private val _edgeVoicesFlow = MutableStateFlow(defaultEdgeVoices)
    val edgeVoicesFlow: StateFlow<List<EdgeVoiceItem>> = _edgeVoicesFlow.asStateFlow()

    val edgeVoices: List<EdgeVoiceItem>
        get() = _edgeVoicesFlow.value

    fun updateOnlineEdgeVoices(voices: List<EdgeVoiceItem>) {
        if (voices.isNotEmpty()) {
            _edgeVoicesFlow.value = voices
        }
    }

    fun sanitizeEdgeVoice(voice: String?, fallback: String): String {
        val v = voice?.trim().orEmpty()
        return if (v.isEmpty() || v in REMOVED_AZURE_ONLY_VOICES) fallback else v
    }

    fun shortEdgeLabel(shortName: String): String {
        val item = _edgeVoicesFlow.value.find { it.shortName == shortName }
            ?: defaultEdgeVoices.find { it.shortName == shortName }
        if (item != null) {
            return item.displayName.substringBefore(" (").trim()
        }
        return shortName
            .removePrefix("zh-CN-")
            .removePrefix("zh-TW-")
            .removePrefix("zh-HK-")
            .removeSuffix("Neural")
    }

    // Exact default 103-speaker table of kokoro-multi-lang-v1_1 (sid 0..102)
    private val defaultV11Codes: List<String> = listOf(
        "af_maple", "af_sol", "bf_vale",
        "zf_001", "zf_002", "zf_003", "zf_004", "zf_005", "zf_006", "zf_007", "zf_008",
        "zf_017", "zf_018", "zf_019", "zf_021", "zf_022", "zf_023", "zf_024", "zf_026",
        "zf_027", "zf_028", "zf_032", "zf_036", "zf_038", "zf_039", "zf_040", "zf_042",
        "zf_043", "zf_044", "zf_046", "zf_047", "zf_048", "zf_049", "zf_051", "zf_059",
        "zf_060", "zf_067", "zf_070", "zf_071", "zf_072", "zf_073", "zf_074", "zf_075",
        "zf_076", "zf_077", "zf_078", "zf_079", "zf_083", "zf_084", "zf_085", "zf_086",
        "zf_087", "zf_088", "zf_090", "zf_092", "zf_093", "zf_094", "zf_099",
        "zm_009", "zm_010", "zm_011", "zm_012", "zm_013", "zm_014", "zm_015", "zm_016",
        "zm_020", "zm_025", "zm_029", "zm_030", "zm_031", "zm_033", "zm_034", "zm_035",
        "zm_037", "zm_041", "zm_045", "zm_050", "zm_052", "zm_053", "zm_054", "zm_055",
        "zm_056", "zm_057", "zm_058", "zm_061", "zm_062", "zm_063", "zm_064", "zm_065",
        "zm_066", "zm_068", "zm_069", "zm_080", "zm_081", "zm_082", "zm_089", "zm_091",
        "zm_095", "zm_096", "zm_097", "zm_098", "zm_100"
    )

    fun defaultKokoroVoices(): List<KokoroVoiceItem> =
        defaultV11Codes.mapIndexed { idx, code -> toVoiceItem(idx, code) }

    /**
     * Reads embedded ONNX `id2speaker` metadata (e.g. `0->af_maple,1->af_sol,...`) from the tail/head
     * of `model.onnx` or `model.int8.onnx` if present, supporting both Kokoro v1.1 (103 voices)
     * and Kokoro v1.0 (53 voices including zf_xiaoxiao / zf_xiaoyi).
     */
    fun loadKokoroVoicesFromModelDir(modelDir: File?): List<KokoroVoiceItem> {
        if (modelDir == null || !modelDir.isDirectory) return defaultKokoroVoices()
        val onnx = File(modelDir, "model.onnx").takeIf { it.isFile }
            ?: File(modelDir, "model.int8.onnx").takeIf { it.isFile }
            ?: return defaultKokoroVoices()
        return try {
            val parsed = extractId2SpeakerFromOnnx(onnx)
            if (parsed.isNotEmpty()) {
                parsed.entries.sortedBy { it.key }.map { (sid, code) -> toVoiceItem(sid, code) }
            } else {
                defaultKokoroVoices()
            }
        } catch (_: Exception) {
            defaultKokoroVoices()
        }
    }

    private fun extractId2SpeakerFromOnnx(file: File): Map<Int, String> {
        val len = file.length()
        val window = 262_144L
        val chunks = mutableListOf<String>()
        RandomAccessFile(file, "r").use { raf ->
            val headBytes = ByteArray(minOf(len, window).toInt())
            raf.readFully(headBytes)
            chunks.add(String(headBytes, Charsets.ISO_8859_1))
            if (len > window) {
                raf.seek(maxOf(0L, len - window))
                val tailBytes = ByteArray(minOf(len, window).toInt())
                raf.readFully(tailBytes)
                chunks.add(String(tailBytes, Charsets.ISO_8859_1))
            }
        }
        val rx = Regex("""0->[a-z]{2}_[a-z0-9_]+(?:,\d+->[a-z]{2}_[a-z0-9_]+){5,}""")
        for (c in chunks) {
            val m = rx.find(c) ?: continue
            val out = mutableMapOf<Int, String>()
            m.value.split(',').forEach { pair ->
                val parts = pair.split("->")
                if (parts.size == 2) {
                    val id = parts[0].toIntOrNull()
                    if (id != null) out[id] = parts[1]
                }
            }
            if (out.size >= 10) return out
        }
        return emptyMap()
    }

    private fun toVoiceItem(sid: Int, code: String): KokoroVoiceItem {
        val (group, label) = when {
            code.startsWith("zf_") -> {
                val suffix = code.removePrefix("zf_")
                val note = when (code) {
                    "zf_001" -> " · 温润自然旁白推荐"
                    "zf_002" -> " · 柔和叙事"
                    "zf_017" -> " · 成熟知性"
                    "zf_021" -> " · 清亮少女对白推荐"
                    "zf_028" -> " · 甜美轻快"
                    "zf_038" -> " · 沉静冷感"
                    "zf_xiaoxiao" -> " · 晓晓风女声"
                    "zf_xiaoyi" -> " · 晓伊风女声"
                    else -> ""
                }
                "中文女声" to "中文女声 $suffix (#$sid$note)"
            }
            code.startsWith("zm_") -> {
                val suffix = code.removePrefix("zm_")
                val note = when (code) {
                    "zm_009" -> " · 沉稳青年推荐"
                    "zm_010" -> " · 温润男声"
                    "zm_025" -> " · 低沉磁性"
                    "zm_yunxi" -> " · 云希风男声"
                    else -> ""
                }
                "中文男声" to "中文男声 $suffix (#$sid$note)"
            }
            code.startsWith("af_") -> "英文女声" to "美式女声 ${code.removePrefix("af_")} (#$sid)"
            code.startsWith("bf_") -> "英文女声" to "英式女声 ${code.removePrefix("bf_")} (#$sid)"
            code.startsWith("am_") -> "英文男声" to "美式男声 ${code.removePrefix("am_")} (#$sid)"
            code.startsWith("bm_") -> "英文男声" to "英式男声 ${code.removePrefix("bm_")} (#$sid)"
            else -> "其他音色" to "$code (#$sid)"
        }
        return KokoroVoiceItem(sid = sid, code = code, displayName = label, group = group)
    }
}
