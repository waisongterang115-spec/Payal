package com.payal.assistant

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Microsoft Edge-TTS Sec-MS-GEC v2 token generator (matches edge-tts >= 7.3.1).
 * Fixes HTTP 403 Forbidden on Edge ReadAloud WebSocket handshakes.
 */
object EdgeGecV2 {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
    const val CHROMIUM_MAJOR = "143"

    private const val MASK = 0xFFFFFFFFL
    private const val WIN_EPOCH = 11644473600L

    private val SHA_INIT = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )
    private val SHA_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )
    private val SHA_SCHED = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )
    private val ROUND_K = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )
    private val BLOCK_K = ROUND_K.copyOf().apply { this[14] = 0xC9DC06A7L }
    private val CS_COEFF = arrayOf(
        longArrayOf(0xE82E91B1L, 0xB32700D0L), longArrayOf(0x44DE24C6L, 0x88DFF51DL),
        longArrayOf(0x3BEB65BCL, 0x29514038L), longArrayOf(0xC89C5933L, 0xB328CBDFL),
        longArrayOf(0x8D1EC211L, 0xD405B4D5L), longArrayOf(0x314EF5D5L, 0x26E55F3CL),
        longArrayOf(0xE92491B1L, 0x607801C6L), longArrayOf(0xF0A5B9D5L, 0x82B2C1FBL),
        longArrayOf(0x06064CF3L, 0xFA51A3DAL), longArrayOf(0xDA79FA60L, 0x207CC464L),
        longArrayOf(0xBED20560L, 0x3C3C74F3L), longArrayOf(0x89F9C9F8L, 0xD2D14B61L),
        longArrayOf(0x35FA38C6L, 0xBB04A2C1L), longArrayOf(0xCB49E3C6L, 0xC5626167L)
    )

    private fun rotr(x: Long, n: Int): Long = ((x ushr n) or (x shl (32 - n))) and MASK
    private fun rol16(v: Long): Long = (((v and MASK) shl 16) or ((v and MASK) ushr 16)) and MASK
    private fun s0(v: Long): Long = rotr(v, 7) xor rotr(v, 18) xor (v ushr 3)
    private fun s1(v: Long): Long = rotr(v, 17) xor rotr(v, 19) xor (v ushr 10)

    private fun shaRounds(st: LongArray, words: LongArray, first: Int): LongArray {
        var a = st[0]; var b = st[1]; var c = st[2]; var d = st[3]
        var e = st[4]; var f = st[5]; var g = st[6]; var h = st[7]
        val ks = if (first == 14) BLOCK_K else ROUND_K
        for (i in first until 64) {
            val sig1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = (h + sig1 + ch + ks[i] + words[i]) and MASK
            val sig0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = (sig0 + maj) and MASK
            h = g; g = f; f = e; e = (d + t1) and MASK
            d = c; c = b; b = a; a = (t1 + t2) and MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(words: LongArray, start: Int) {
        for (i in start until 64) {
            words[i] = (s1(words[i - 2]) + words[i - 7] + s0(words[i - 15]) + words[i - 16]) and MASK
        }
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it) }
    }

    fun generateSecMsGecV2(unixSeconds: Long = System.currentTimeMillis() / 1000L): String {
        var ticks = unixSeconds + WIN_EPOCH
        ticks -= (ticks % 300L)
        val winTicks = ticks * 10_000_000L
        val data = "$winTicks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)

        val initWords = LongArray(64)
        initWords[14] = ((data[0].toLong() and 0xFFL) shl 16) or ((data[1].toLong() and 0xFFL) shl 8) or (data[2].toLong() and 0xFFL)
        initWords[15] = ((data[3].toLong() and 0xFFL) shl 24) or ((data[4].toLong() and 0xFFL) shl 16) or
            ((data[5].toLong() and 0xFFL) shl 8) or (data[6].toLong() and 0xFFL)
        for (i in 16 until 30) {
            var v = SHA_SCHED[i - 16]
            v += if (i == 16) (s1(initWords[i - 2]) xor 0x000B92C0L) else s1(initWords[i - 2])
            v += initWords[i - 7]
            v += if (i == 29) (s0(initWords[i - 15]) xor 0x059C0B80L) else s0(initWords[i - 15])
            initWords[i] = v and MASK
        }
        initWords[30] = (s1(initWords[28]) + initWords[23] + s0(initWords[15]) + initWords[14] + 0xC9DC06A7L - ROUND_K[14]) and MASK
        expandSchedule(initWords, 31)
        val wk = shaRounds(SHA_STATE, initWords, 14)
        val st = LongArray(8) { i -> (SHA_INIT[i] + wk[i]) and MASK }

        val length = 57 + data.size
        val rem = data.copyOfRange(7, data.size)
        val zeroPadLen = Math.floorMod(55 - length, 64)
        val padded = ByteArray(rem.size + 1 + zeroPadLen + 8)
        System.arraycopy(rem, 0, padded, 0, rem.size)
        padded[rem.size] = 0x80.toByte()
        ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(length.toLong() * 8L)

        var off = 0
        while (off < padded.size) {
            val bw = LongArray(64)
            val bb = ByteBuffer.wrap(padded, off, 64).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 16) bw[i] = bb.int.toLong() and MASK
            expandSchedule(bw, 16)
            val bk = shaRounds(st, bw, 0)
            for (i in 0 until 8) st[i] = (st[i] + bk[i]) and MASK
            off += 64
        }

        val digestBytes = ByteArray(32)
        val digBuf = ByteBuffer.wrap(digestBytes).order(ByteOrder.BIG_ENDIAN)
        for (x in st) digBuf.putInt(x.toInt())

        val leBuf = ByteBuffer.wrap(digestBytes).order(ByteOrder.LITTLE_ENDIAN)
        val ka = (leBuf.int.toLong() and MASK) or 1L
        val kb = (leBuf.int.toLong() and MASK) or 1L
        val fa = (ka * 0x82893933L) and MASK
        val fb = (kb * 0x82893933L) and MASK

        val rawLe = ByteArray(1 + data.size)
        System.arraycopy(data, 0, rawLe, 1, data.size)
        val padLeLen = (4 - (rawLe.size % 4)) % 4
        var leWordCount = (rawLe.size + padLeLen) / 4
        if (leWordCount % 2 != 0) leWordCount++
        val paddedLe = ByteArray(leWordCount * 4)
        System.arraycopy(rawLe, 0, paddedLe, 0, rawLe.size)

        val totalTerms = CS_COEFF.size + leWordCount
        val terms = LongArray(totalTerms)
        val offs = LongArray(totalTerms)
        for (i in CS_COEFF.indices) {
            terms[i] = (CS_COEFF[i][0] * if (i % 2 == 0) fa else fb) and MASK
            offs[i] = CS_COEFF[i][1]
        }
        val leWordsBuf = ByteBuffer.wrap(paddedLe).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until leWordCount) {
            val wd = leWordsBuf.int.toLong() and MASK
            var tm = (wd * if (i % 2 == 0) ka else kb) and MASK
            var of = (rol16(wd) * if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL) and MASK
            if (i == 0) {
                tm = (tm + 0xF2F90B1AL * fa) and MASK
                of = (of + 0x0B1A0000L) and MASK
            }
            terms[CS_COEFF.size + i] = tm
            offs[CS_COEFF.size + i] = of
        }

        var swapAcc = 0L
        var swapLast = 0L
        var cstate = 0L
        var acc = 0L
        var i = 0
        while (i < totalTerms) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16((offs[i] + x) and MASK)
            var q = (t * 0x76F50F34L) and MASK
            swapAcc = (swapAcc + rol16(q) * 0xC3EFEA97L + q) and MASK
            t = rol16((offs[i + 1] + y) and MASK)
            q = (t * 0x1881CE3CL) and MASK
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and MASK
            swapAcc = (swapAcc + swapLast) and MASK

            cstate = (cstate * ka + x) and MASK
            cstate = (rol16(cstate) * 0xCF98B111L) and MASK
            cstate = (rol16(cstate) * 0x87085B9FL) and MASK
            cstate = (rol16(cstate) * 0x12CEB96DL) and MASK
            cstate = (rol16(cstate) * 0x257E1D83L) and MASK
            acc = (acc + cstate) and MASK

            t = (cstate * kb + y) and MASK
            t = (rol16(t) * 0xA27416F5L) and MASK
            t = (rol16(t) * 0xD38396FFL) and MASK
            cstate = (rol16((rol16(t) * 0x7C932B89L) and MASK) * 0xBFA49F69L) and MASK
            acc = (acc + cstate) and MASK
            i += 2
        }

        val csOut = ByteArray(8)
        ByteBuffer.wrap(csOut).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(((swapLast xor cstate) and MASK).toInt())
            .putInt(((swapAcc xor acc) and MASK).toInt())
        val csHex = csOut.joinToString("") { "%02X".format(it) }
        val shaHex = digestBytes.joinToString("") { "%02X".format(it) }
        return "$csHex-$shaHex"
    }
}
