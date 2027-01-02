package org.tauritavern.taverntts.engine

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

data class PcmChunk(
    val pcm16Le: ByteArray,
    val sampleRate: Int = 24000
) {
    val durationMs: Long
        get() = if (sampleRate <= 0) 0L else (pcm16Le.size.toLong() * 500L) / sampleRate
}

object PcmAudioUtils {
    const val TARGET_SAMPLE_RATE = 24000

    fun floatToPcm16Le(samples: FloatArray, gain: Float = 1.0f): ByteArray {
        val out = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val g = gain.coerceIn(0.05f, 2.5f)
        for (s in samples) {
            var v = s * g
            // Soft knee limiter near +-0.98 to prevent harsh clipping
            if (v > 0.98f) v = 0.98f + (v - 0.98f) * 0.1f
            else if (v < -0.98f) v = -0.98f + (v + 0.98f) * 0.1f
            val clamped = (v.coerceIn(-1.0f, 1.0f) * 32767.0f).roundToInt()
            bb.putShort(clamped.toShort())
        }
        return out
    }

    fun applyGainToPcm16Le(pcm: ByteArray, gain: Float): ByteArray {
        if (gain in 0.99f..1.01f) return pcm
        val count = pcm.size / 2
        val inBb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(count * 2)
        val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val g = gain.coerceIn(0.05f, 2.5f)
        for (i in 0 until count) {
            val s = inBb.short.toInt()
            val scaled = (s * g).roundToInt().coerceIn(-32767, 32767)
            outBb.putShort(scaled.toShort())
        }
        return out
    }

    fun resampleMono16Le(pcm: ByteArray, srcRate: Int, dstRate: Int): ByteArray {
        if (srcRate <= 0 || dstRate <= 0 || srcRate == dstRate || pcm.size < 4) return pcm
        val inCount = pcm.size / 2
        val inBb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val inSamples = ShortArray(inCount) { inBb.short }
        val outCount = ((inCount.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ByteArray(outCount * 2)
        val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outCount) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, inCount - 1)
            val next = (idx + 1).coerceAtMost(inCount - 1)
            val frac = pos - idx
            val interp = (inSamples[idx] * (1.0 - frac) + inSamples[next] * frac).roundToInt()
            outBb.putShort(interp.coerceIn(-32768, 32767).toShort())
        }
        return out
    }

    fun downmixStereoToMono16Le(stereoPcm: ByteArray): ByteArray {
        val frames = stereoPcm.size / 4
        val inBb = ByteBuffer.wrap(stereoPcm).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(frames * 2)
        val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val l = inBb.short.toInt()
            val r = inBb.short.toInt()
            outBb.putShort(((l + r) / 2).toShort())
        }
        return out
    }

    fun silence16Le(durationMs: Int, sampleRate: Int = TARGET_SAMPLE_RATE): ByteArray {
        val samples = ((sampleRate.toLong() * durationMs.coerceAtLeast(0)) / 1000L).toInt()
        return ByteArray(samples * 2)
    }

    /**
     * Strips dead encoder/turn zero-padding at the very head and tail of a 16-bit LE mono PCM
     * slice (`abs(sample) <= thresholdAbs`, default -47.4 dBFS) while keeping a natural onset/release
     * safety margin ([keepLeadMs], [keepTailMs]) and never touching any interior speech sample.
     *
     * Eliminates the ~400-500ms variable MP3 head+tail dead padding from Edge turns so inter-turn
     * and inter-paragraph transitions sound indistinguishable from intra-paragraph sentences.
     */
    fun trimOuterDeadSilence16Le(
        pcm: ByteArray,
        sampleRate: Int = TARGET_SAMPLE_RATE,
        thresholdAbs: Int = 140,
        keepLeadMs: Int = 10,
        keepTailMs: Int = 18
    ): ByteArray {
        val totalSamples = pcm.size / 2
        if (totalSamples < 8 || sampleRate <= 0) return pcm

        fun sampleAt(idx: Int): Int {
            val lo = pcm[idx * 2].toInt() and 0xFF
            val hi = pcm[idx * 2 + 1].toInt()
            return (hi shl 8) or lo
        }

        var firstActive = -1
        for (i in 0 until totalSamples) {
            if (kotlin.math.abs(sampleAt(i)) > thresholdAbs) {
                firstActive = i
                break
            }
        }
        if (firstActive < 0) return ByteArray(0)

        var lastActive = firstActive
        for (i in (totalSamples - 1) downTo firstActive) {
            if (kotlin.math.abs(sampleAt(i)) > thresholdAbs) {
                lastActive = i
                break
            }
        }

        val leadSamples = ((sampleRate.toLong() * keepLeadMs.coerceAtLeast(0)) / 1000L).toInt()
        val tailSamples = ((sampleRate.toLong() * keepTailMs.coerceAtLeast(0)) / 1000L).toInt()
        val startSample = (firstActive - leadSamples).coerceAtLeast(0)
        val endSampleExclusive = (lastActive + 1 + tailSamples).coerceAtMost(totalSamples)

        if (startSample == 0 && endSampleExclusive == totalSamples) return pcm

        val out = pcm.copyOfRange(startSample * 2, endSampleExclusive * 2)
        val outSamples = endSampleExclusive - startSample

        // Micro-fade outer silent margin edges (strictly outside firstActive..lastActive) to prevent DC click
        val activeStartInOut = firstActive - startSample
        if (startSample > 0 && activeStartInOut > 4) {
            val fadeInLen = minOf(activeStartInOut, (sampleRate * 4) / 1000).coerceAtLeast(1)
            for (i in 0 until fadeInLen) {
                val s = ((out[i * 2 + 1].toInt() shl 8) or (out[i * 2].toInt() and 0xFF))
                val scaled = ((s * i) / fadeInLen).toShort()
                out[i * 2] = (scaled.toInt() and 0xFF).toByte()
                out[i * 2 + 1] = ((scaled.toInt() shr 8) and 0xFF).toByte()
            }
        }
        val activeEndInOut = (lastActive - startSample) + 1
        val silentTailInOut = outSamples - activeEndInOut
        if (endSampleExclusive < totalSamples && silentTailInOut > 4) {
            val fadeOutLen = minOf(silentTailInOut, (sampleRate * 6) / 1000).coerceAtLeast(1)
            val fadeStart = outSamples - fadeOutLen
            for (i in 0 until fadeOutLen) {
                val idx = fadeStart + i
                val s = ((out[idx * 2 + 1].toInt() shl 8) or (out[idx * 2].toInt() and 0xFF))
                val remain = fadeOutLen - 1 - i
                val scaled = ((s * remain) / fadeOutLen).toShort()
                out[idx * 2] = (scaled.toInt() and 0xFF).toByte()
                out[idx * 2 + 1] = ((scaled.toInt() shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    fun concatPcmChunks(chunks: List<PcmChunk>, gapMs: Int = 90): PcmChunk {
        if (chunks.isEmpty()) return PcmChunk(ByteArray(0), TARGET_SAMPLE_RATE)
        if (chunks.size == 1) return chunks[0]
        val rate = chunks[0].sampleRate.takeIf { it > 0 } ?: TARGET_SAMPLE_RATE
        val gap = silence16Le(gapMs, rate)
        val bos = ByteArrayOutputStream()
        chunks.forEachIndexed { index, chunk ->
            val norm = if (chunk.sampleRate == rate) chunk.pcm16Le
            else resampleMono16Le(chunk.pcm16Le, chunk.sampleRate, rate)
            if (norm.isNotEmpty()) {
                if (index > 0 && gap.isNotEmpty()) bos.write(gap)
                bos.write(norm)
            }
        }
        return PcmChunk(bos.toByteArray(), rate)
    }

    fun wrapAsWav(pcm16Le: ByteArray, sampleRate: Int = TARGET_SAMPLE_RATE): ByteArray {
        val totalDataLen = pcm16Le.size + 36
        val byteRate = sampleRate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // AudioFormat = 1 (PCM)
            putShort(1) // NumChannels = 1 (Mono)
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // BlockAlign
            putShort(16) // BitsPerSample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcm16Le.size)
        }.array()
        return header + pcm16Le
    }

    /**
     * Parses a RIFF WAVE byte array (such as produced by Android `TextToSpeech.synthesizeToFile`
     * from MultiTTS offline Xiaoxiao) into a mono 16-bit LE [PcmChunk] with its true sample rate.
     */
    fun parseWavToPcm16Le(wavBytes: ByteArray): PcmChunk {
        if (wavBytes.size < 44) {
            throw IllegalArgumentException("WAV 数据过短 (${wavBytes.size} bytes)")
        }
        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE") {
            throw IllegalArgumentException("无效的 RIFF WAVE 音频头")
        }

        var audioFormat = 1
        var channels = 1
        var sampleRate = TARGET_SAMPLE_RATE
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var cursor = 12
        while (cursor + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, cursor, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(cursor + 4)
            val payloadStart = cursor + 8
            if (chunkId == "fmt " && chunkSize >= 16 && payloadStart + 16 <= wavBytes.size) {
                audioFormat = bb.getShort(payloadStart).toInt() and 0xFFFF
                channels = (bb.getShort(payloadStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(payloadStart + 4).takeIf { it in 4000..192000 } ?: TARGET_SAMPLE_RATE
                bitsPerSample = (bb.getShort(payloadStart + 14).toInt() and 0xFFFF).takeIf { it > 0 } ?: 16
            } else if (chunkId == "data") {
                dataOffset = payloadStart
                val maxAvail = wavBytes.size - payloadStart
                dataSize = if (chunkSize <= 0 || chunkSize > maxAvail) maxAvail else chunkSize
                break
            }
            if (chunkSize < 0) break
            val padded = chunkSize + (chunkSize and 1)
            val next = payloadStart + padded
            if (next <= cursor) break
            cursor = next
        }

        if (dataOffset < 0 || dataSize <= 0) {
            throw IllegalArgumentException("WAV 文件中未包含有效音频数据块")
        }

        var pcm16: ByteArray = when {
            audioFormat == 3 && bitsPerSample == 32 -> {
                val floatCount = dataSize / 4
                val floats = FloatArray(floatCount) { i -> bb.getFloat(dataOffset + i * 4) }
                floatToPcm16Le(floats, 1.0f)
            }
            audioFormat == 1 && bitsPerSample == 8 -> {
                val out = ByteArray(dataSize * 2)
                val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until dataSize) {
                    val u8 = wavBytes[dataOffset + i].toInt() and 0xFF
                    outBb.putShort(((u8 - 128) shl 8).toShort())
                }
                out
            }
            else -> {
                val evenLen = (dataSize / 2) * 2
                wavBytes.copyOfRange(dataOffset, dataOffset + evenLen)
            }
        }

        if (channels == 2) {
            pcm16 = downmixStereoToMono16Le(pcm16)
        } else if (channels > 2) {
            val frameBytes = channels * 2
            val frames = pcm16.size / frameBytes
            val mono = ByteArray(frames * 2)
            for (f in 0 until frames) {
                mono[f * 2] = pcm16[f * frameBytes]
                mono[f * 2 + 1] = pcm16[f * frameBytes + 1]
            }
            pcm16 = mono
        }

        return PcmChunk(pcm16, sampleRate)
    }
}
