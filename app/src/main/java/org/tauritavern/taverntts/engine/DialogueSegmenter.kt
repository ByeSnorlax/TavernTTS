package org.tauritavern.taverntts.engine

enum class SegmentRole {
    NARRATOR,
    DIALOGUE,
    CHARACTER
}

data class VoiceSegment(
    val text: String,
    val role: SegmentRole,
    val speakerName: String = ""
)

object DialogueSegmenter {
    private val QUOTE_RE = Regex("""“([^”\n]*)”|「([^」\n]*)」|『([^』\n]*)』|"([^"\n]+)"""")
    private val SPEAKER_TAG_RE = Regex("""^<<([^<>\n]{1,24})>>([\s\S]*)$""")
    private val GAL_PREFIX_RE = Regex("""\[([^\[\]\n]{1,16})\](?:\[[^\[\]\n]{0,16}\]){0,2}\s*$""")

    private val EMPHASIS_INNER_RE = Regex("""^[\u4e00-\u9fff]{1,4}$""")
    private val SPEECH_CUE_BEFORE_RE = Regex(
        """(?:说|道|问|答|喊|叫|笑|叹|喃|喝|吼|骂|念|讲|吟|唱|嘱|吩咐|开口|低声|轻声|冷声|沉声|柔声|厉声|哑声|低语|耳语|嘟囔|嘀咕|咆哮|怒吼|质问|反问|追问|回答|回应|回复|吐出|挤出|蹦出|一句|一声|一字|两字|三字|四字|个字)$"""
    )
    private val EMPHASIS_MARKER_BEFORE_RE = Regex(
        """(?:所谓的|所谓|名为|叫做|称为|称作|近乎|某种|一种|几分|一丝|半点|那种|这种|按下|点开|点击|弹出|写着|印着|刻着|标着|挂着|贴着)$"""
    )
    private val READABLE_RE = Regex("""[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7afa-zA-Z0-9]""")

    fun isMidSentenceEmphasisQuote(fullLine: String, qStart: Int, qEnd: Int, inner: String): Boolean {
        if (!EMPHASIS_INNER_RE.matches(inner)) return false
        if (qStart <= 0) return false
        val prevChar = fullLine[qStart - 1]
        if (prevChar !in '\u4e00'..'\u9fff') return false
        val prefix = fullLine.substring(maxOf(0, qStart - 6), qStart)
        if (SPEECH_CUE_BEFORE_RE.containsMatchIn(prefix)) return false
        val nextChar = if (qEnd < fullLine.length) fullLine[qEnd] else '\u0000'
        if (nextChar in '\u4e00'..'\u9fff') return true
        return EMPHASIS_MARKER_BEFORE_RE.containsMatchIn(prefix)
    }

    fun segment(
        paragraph: String,
        splitDialogue: Boolean,
        unwrapEmphasisQuotes: Boolean
    ): List<VoiceSegment> {
        val cleaned = paragraph
            .replace("\r\n", "\n")
            .replace(Regex("""[\u200B-\u200D\u2060\uFEFF\u00AD]"""), "")
            .trim()
        if (cleaned.isEmpty() || !READABLE_RE.containsMatchIn(cleaned)) return emptyList()

        if (!splitDialogue) {
            val plain = cleaned.replace(Regex("""<<[^<>\n]{1,24}>>"""), "")
            return if (READABLE_RE.containsMatchIn(plain)) {
                listOf(VoiceSegment(plain, SegmentRole.NARRATOR))
            } else emptyList()
        }

        val rawSegments = mutableListOf<VoiceSegment>()
        var cursor = 0

        for (m in QUOTE_RE.findAll(cleaned)) {
            var before = cleaned.substring(cursor, m.range.first)
            var galSpeaker = ""
            val gm = GAL_PREFIX_RE.find(before)
            if (gm != null) {
                galSpeaker = gm.groupValues[1].trim()
                before = before.substring(0, gm.range.first)
            }

            val fullQuote = m.value
            val innerRaw = fullQuote.substring(1, fullQuote.length - 1).trim()
            val qStart = m.range.first
            val qEnd = m.range.last + 1

            val tagMatch = SPEAKER_TAG_RE.find(innerRaw)
            val taggedSpeaker = tagMatch?.groupValues?.get(1)?.trim().orEmpty()
            val dialogueBody = (tagMatch?.groupValues?.get(2) ?: innerRaw).trim()

            val isEmphasis = unwrapEmphasisQuotes &&
                taggedSpeaker.isEmpty() &&
                galSpeaker.isEmpty() &&
                isMidSentenceEmphasisQuote(cleaned, qStart, qEnd, dialogueBody)

            if (isEmphasis) {
                appendMergedNarrator(rawSegments, before + dialogueBody)
            } else {
                appendMergedNarrator(rawSegments, before)
                if (READABLE_RE.containsMatchIn(dialogueBody)) {
                    val who = taggedSpeaker.ifEmpty { galSpeaker }
                    if (who.isNotEmpty()) {
                        rawSegments.add(VoiceSegment(dialogueBody, SegmentRole.CHARACTER, who))
                    } else {
                        rawSegments.add(VoiceSegment(dialogueBody, SegmentRole.DIALOGUE))
                    }
                }
            }
            cursor = qEnd
        }

        if (cursor < cleaned.length) {
            appendMergedNarrator(rawSegments, cleaned.substring(cursor))
        }

        return rawSegments.mapNotNull { seg ->
            val t = seg.text.trim()
            if (t.isNotEmpty() && READABLE_RE.containsMatchIn(t)) seg.copy(text = t) else null
        }
    }

    private fun appendMergedNarrator(list: MutableList<VoiceSegment>, text: String) {
        if (text.isBlank()) return
        val last = list.lastOrNull()
        if (last != null && last.role == SegmentRole.NARRATOR) {
            list[list.lastIndex] = last.copy(text = last.text + text)
        } else {
            list.add(VoiceSegment(text, SegmentRole.NARRATOR))
        }
    }
}
