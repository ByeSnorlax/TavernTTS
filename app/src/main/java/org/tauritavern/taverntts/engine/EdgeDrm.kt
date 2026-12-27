package org.tauritavern.taverntts.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Exact bit-for-bit Kotlin port of `rany2/edge-tts` v2 `Sec-MS-GEC` generator (`drm.py`),
 * including CS64 + custom-IV SHA-256 token digest and RFC2616 server clock-skew auto-correction.
 */
object EdgeDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val WIN_EPOCH = 11644473600.0
    private const val U32_MASK = 0xFFFFFFFFuL

    @Volatile
    var clockSkewSeconds: Double = 0.0

    private val SHA256_INITIAL = uintArrayOf(
        0x6A09E667u, 0xBB67AE85u, 0x3C6EF372u, 0xA54FF53Au,
        0x510E527Fu, 0x9B05688Cu, 0x1F83D9ABu, 0x5BE0CD19u
    )
    private val SHA256_STATE = uintArrayOf(
        0xFD9FBEA2u, 0x91243CE7u, 0xBE499094u, 0xCD2E1E0Au,
        0x6C006F49u, 0x04BD35ABu, 0xFEB0A7E4u, 0x03EFFBD2u
    )
    private val SHA256_SCHEDULE = uintArrayOf(
        0xEB24BF9Eu, 0x1558691Fu, 0xA0C09EE2u, 0x0CFA32BAu,
        0xA622EE8Cu, 0xD1DD9491u, 0xC0DD25A0u, 0xF9E70AB6u,
        0xF0C31573u, 0x7058CE4Eu, 0x7188E606u, 0x00E5AB33u,
        0xD258B060u, 0x72766564u
    )
    private val SHA256_ROUND_CONSTANTS = uintArrayOf(
        0x428A2F98u, 0x71374491u, 0xB5C0FBCFu, 0xE9B5DBA5u,
        0x3956C25Bu, 0x59F111F1u, 0x923F82A4u, 0xAB1C5ED5u,
        0xD807AA98u, 0x12835B01u, 0x243185BEu, 0x550C7DC3u,
        0x72BE5D74u, 0x80DEB1FEu, 0x9BDC06A7u, 0xC19BF174u,
        0xE49B69C1u, 0xEFBE4786u, 0x0FC19DC6u, 0x240CA1CCu,
        0x2DE92C6Fu, 0x4A7484AAu, 0x5CB0A9DCu, 0x76F988DAu,
        0x983E5152u, 0xA831C66Du, 0xB00327C8u, 0xBF597FC7u,
        0xC6E00BF3u, 0xD5A79147u, 0x06CA6351u, 0x14292967u,
        0x27B70A85u, 0x2E1B2138u, 0x4D2C6DFCu, 0x53380D13u,
        0x650A7354u, 0x766A0ABBu, 0x81C2C92Eu, 0x92722C85u,
        0xA2BFE8A1u, 0xA81A664Bu, 0xC24B8B70u, 0xC76C51A3u,
        0xD192E819u, 0xD6990624u, 0xF40E3585u, 0x106AA070u,
        0x19A4C116u, 0x1E376C08u, 0x2748774Cu, 0x34B0BCB5u,
        0x391C0CB3u, 0x4ED8AA4Au, 0x5B9CCA4Fu, 0x682E6FF3u,
        0x748F82EEu, 0x78A5636Fu, 0x84C87814u, 0x8CC70208u,
        0x90BEFFFAu, 0xA4506CEBu, 0xBEF9A3F7u, 0xC67178F2u
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7u
    private val SHA256_BLOCK_CONSTANTS = UIntArray(64) { i ->
        if (i == 14) SHA256_ADJUSTMENT else SHA256_ROUND_CONSTANTS[i]
    }
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80u
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0u

    private val CS64_COEFFS = arrayOf(
        0xE82E91B1u to 0xB32700D0u,
        0x44DE24C6u to 0x88DFF51Du,
        0x3BEB65BCu to 0x29514038u,
        0xC89C5933u to 0xB328CBDFu,
        0x8D1EC211u to 0xD405B4D5u,
        0x314EF5D5u to 0x26E55F3Cu,
        0xE92491B1u to 0x607801C6u,
        0xF0A5B9D5u to 0x82B2C1FBu,
        0x06064CF3u to 0xFA51A3DAu,
        0xDA79FA60u to 0x207CC464u,
        0xBED20560u to 0x3C3C74F3u,
        0x89F9C9F8u to 0xD2D14B61u,
        0x35FA38C6u to 0xBB04A2C1u,
        0xCB49E3C6u to 0xC5626167u
    )
    private const val CS64_FACTOR = 0x82893933uL
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AuL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000uL

    private fun rotr(x: UInt, n: Int): UInt = (x shr n) or (x shl (32 - n))
    private fun rol16(v: ULong): ULong {
        val x = v and U32_MASK
        return ((x shl 16) or (x shr 16)) and U32_MASK
    }

    private fun sigma0(v: UInt): UInt = rotr(v, 7) xor rotr(v, 18) xor (v shr 3)
    private fun sigma1(v: UInt): UInt = rotr(v, 17) xor rotr(v, 19) xor (v shr 10)

    private fun sha256Rounds(state: UIntArray, words: UIntArray, firstRound: Int = 0): UIntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS
        for (idx in firstRound until 64) {
            val bigSigma1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = h + bigSigma1 + ch + constants[idx] + words[idx]
            val bigSigma0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = bigSigma0 + maj
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        return uintArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(words: UIntArray, firstWord: Int = 16) {
        for (idx in firstWord until 64) {
            val s1 = sigma1(words[idx - 2])
            val s0 = sigma0(words[idx - 15])
            words[idx] = s1 + words[idx - 7] + s0 + words[idx - 16]
        }
    }

    private fun sha256Init(prefix7: ByteArray): UIntArray {
        val words = UIntArray(64)
        words[14] = (((prefix7[0].toInt() and 0xFF) shl 16) or
            ((prefix7[1].toInt() and 0xFF) shl 8) or
            (prefix7[2].toInt() and 0xFF)).toUInt()
        words[15] = (((prefix7[3].toInt() and 0xFF) shl 24) or
            ((prefix7[4].toInt() and 0xFF) shl 16) or
            ((prefix7[5].toInt() and 0xFF) shl 8) or
            (prefix7[6].toInt() and 0xFF)).toUInt()

        for (idx in 16 until 30) {
            var v = SHA256_SCHEDULE[idx - 16]
            if (idx - 2 >= 14) {
                v += if (idx == 16) (sigma1(words[idx - 2]) xor SHA256_SIGMA1_ADJUSTMENT)
                else sigma1(words[idx - 2])
            }
            if (idx - 7 >= 14) {
                v += words[idx - 7]
            }
            if (idx - 15 >= 14) {
                v += if (idx == 29) (sigma0(words[idx - 15]) xor SHA256_SIGMA0_ADJUSTMENT)
                else sigma0(words[idx - 15])
            }
            words[idx] = v
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return UIntArray(8) { i -> SHA256_INITIAL[i] + working[i] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least 7 bytes" }
        val totalLen = 57 + data.size
        val tail = data.copyOfRange(7, data.size)
        val padZeros = ((55 - totalLen) % 64 + 64) % 64
        val padded = ByteArray(tail.size + 1 + padZeros + 8)
        System.arraycopy(tail, 0, padded, 0, tail.size)
        padded[tail.size] = 0x80.toByte()
        ByteBuffer.wrap(padded, padded.size - 8, 8)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(totalLen.toLong() * 8L)

        var state = sha256Init(data.copyOfRange(0, 7))
        var offset = 0
        while (offset < padded.size) {
            val words = UIntArray(64)
            val bb = ByteBuffer.wrap(padded, offset, 64).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 16) {
                words[i] = bb.int.toUInt()
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = UIntArray(8) { i -> state[i] + working[i] }
            offset += 64
        }
        val out = ByteArray(32)
        val outBb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        for (i in 0 until 8) outBb.putInt(state[i].toInt())
        return out
    }

    private fun wordsLe4Even(data: ByteArray): List<ULong> {
        if (data.isEmpty()) return emptyList()
        val rem = data.size % 4
        val padLen = if (rem == 0) 0 else (4 - rem)
        val padded = data.copyOf(data.size + padLen)
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        val list = ArrayList<ULong>(padded.size / 4 + 1)
        while (bb.hasRemaining()) {
            list.add(bb.int.toUInt().toULong())
        }
        if (list.size % 2 != 0) list.add(0uL)
        return list
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<UInt, UInt> {
        val bb = ByteBuffer.wrap(digest, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (bb.int.toUInt() or 1u).toULong()
        val keyB = (bb.int.toUInt() or 1u).toULong()
        val factor0 = (keyA * CS64_FACTOR) and U32_MASK
        val factor1 = (keyB * CS64_FACTOR) and U32_MASK

        val terms = ArrayList<ULong>(32)
        val offsets = ArrayList<ULong>(32)
        CS64_COEFFS.forEachIndexed { idx, (coeff, off) ->
            val f = if (idx % 2 == 0) factor0 else factor1
            terms.add((coeff.toULong() * f) and U32_MASK)
            offsets.add(off.toULong())
        }

        val prefixed = ByteArray(1 + data.size)
        System.arraycopy(data, 0, prefixed, 1, data.size)
        wordsLe4Even(prefixed).forEachIndexed { idx, word ->
            var term = word * (if (idx % 2 == 0) keyA else keyB)
            var off = rol16(word) * (if (idx % 2 == 0) 0xEF0569FBuL else 0xC31713DBuL)
            if (idx == 0) {
                term += CS64_ADJUSTMENT0 * factor0
                off += CS64_ADJUSTMENT1
            }
            terms.add(term and U32_MASK)
            offsets.add(off and U32_MASK)
        }

        var swapAcc = 0uL
        var swapLast = 0uL
        var state = 0uL
        var acc = 0uL

        var idx = 0
        while (idx < terms.size) {
            val x = terms[idx]
            val y = terms[idx + 1]
            var t = rol16((offsets[idx] + x) and U32_MASK)
            var q = (t * 0x76F50F34uL) and U32_MASK
            swapAcc += (rol16(q) * 0xC3EFEA97uL + q) and U32_MASK

            t = rol16((offsets[idx + 1] + y) and U32_MASK)
            q = (t * 0x1881CE3CuL) and U32_MASK
            swapLast = (rol16(q) * 0x35BD1EC9uL + q) and U32_MASK
            swapAcc = (swapAcc + swapLast) and U32_MASK

            state = (state * keyA + x) and U32_MASK
            state = (rol16(state) * 0xCF98B111uL) and U32_MASK
            state = (rol16(state) * 0x87085B9FuL) and U32_MASK
            state = (rol16(state) * 0x12CEB96DuL) and U32_MASK
            state = (rol16(state) * 0x257E1D83uL) and U32_MASK
            acc += state

            t = (state * keyB + y) and U32_MASK
            t = (rol16(t) * 0xA27416F5uL) and U32_MASK
            t = (rol16(t) * 0xD38396FFuL) and U32_MASK
            state = (rol16((rol16(t) * 0x7C932B89uL) and U32_MASK) * 0xBFA49F69uL) and U32_MASK
            acc = (acc + state) and U32_MASK
            idx += 2
        }
        val w0 = (swapLast xor state).toUInt()
        val w1 = (swapAcc xor acc).toUInt()
        return w0 to w1
    }

    fun generateSecMsGecV2(unixTimestampSeconds: Double? = null): String {
        val rawTicks = (unixTimestampSeconds ?: (System.currentTimeMillis() / 1000.0 + clockSkewSeconds)) + WIN_EPOCH
        val roundedSec = (floor(rawTicks).toLong() / 300L) * 300L
        val fileTime100Ns = roundedSec * 10_000_000L
        val strToHash = "$fileTime100Ns$TRUSTED_CLIENT_TOKEN"
        val ascii = strToHash.toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(ascii)
        val (w0, w1) = cs64Digest(ascii, digest)
        val csBytes = ByteArray(8)
        ByteBuffer.wrap(csBytes).order(ByteOrder.LITTLE_ENDIAN).putInt(w0.toInt()).putInt(w1.toInt())
        return "${csBytes.toHexUpper()}-${digest.toHexUpper()}"
    }

    fun adjustClockSkewFromDateHeader(serverDateHeader: String?) {
        if (serverDateHeader.isNullOrBlank()) return
        try {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = fmt.parse(serverDateHeader) ?: return
            val serverSec = parsed.time / 1000.0
            val clientSec = System.currentTimeMillis() / 1000.0 + clockSkewSeconds
            clockSkewSeconds += (serverSec - clientSec)
        } catch (_: Exception) {
        }
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.toHexUpper()
    }

    fun edgeJsDateString(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return "${fmt.format(Date())} GMT+0000 (Coordinated Universal Time)"
    }

    private fun ByteArray.toHexUpper(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789ABCDEF"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
