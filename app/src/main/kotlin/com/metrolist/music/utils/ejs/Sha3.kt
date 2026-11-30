/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

/**
 * SHA3-512 (FIPS 202). yt-dlp 가 EJS 해법 스크립트를 SHA3-512 로 고정해 두는데 안드로이드 MessageDigest 에는
 * SHA3 가 없어서 직접 계산한다. 스크립트는 수백 KB 라 이 구현으로 충분히 빠르다.
 */
internal object Sha3 {
    private const val RATE_BYTES = 72 // 1600 - 2 * 512 비트
    private const val OUTPUT_BYTES = 64

    private val ROUND_CONSTANTS =
        longArrayOf(
            0x0000000000000001uL.toLong(), 0x0000000000008082uL.toLong(), 0x800000000000808AuL.toLong(),
            0x8000000080008000uL.toLong(), 0x000000000000808BuL.toLong(), 0x0000000080000001uL.toLong(),
            0x8000000080008081uL.toLong(), 0x8000000000008009uL.toLong(), 0x000000000000008AuL.toLong(),
            0x0000000000000088uL.toLong(), 0x0000000080008009uL.toLong(), 0x000000008000000AuL.toLong(),
            0x000000008000808BuL.toLong(), 0x800000000000008BuL.toLong(), 0x8000000000008089uL.toLong(),
            0x8000000000008003uL.toLong(), 0x8000000000008002uL.toLong(), 0x8000000000000080uL.toLong(),
            0x000000000000800AuL.toLong(), 0x800000008000000AuL.toLong(), 0x8000000080008081uL.toLong(),
            0x8000000000008080uL.toLong(), 0x0000000080000001uL.toLong(), 0x8000000080008008uL.toLong(),
        )

    // 레인 (x, y) 의 회전 수. 인덱스 = x + 5 * y
    private val ROTATIONS =
        intArrayOf(
            0, 1, 62, 28, 27,
            36, 44, 6, 55, 20,
            3, 10, 43, 25, 39,
            41, 45, 15, 21, 8,
            18, 2, 61, 56, 14,
        )

    fun sha3_512Hex(data: ByteArray): String = sha3_512(data).joinToString("") { "%02x".format(it) }

    fun sha3_512(data: ByteArray): ByteArray {
        val state = LongArray(25)
        var offset = 0
        while (data.size - offset >= RATE_BYTES) {
            absorb(state, data, offset)
            keccakF(state)
            offset += RATE_BYTES
        }
        val last = ByteArray(RATE_BYTES)
        System.arraycopy(data, offset, last, 0, data.size - offset)
        last[data.size - offset] = 0x06
        last[RATE_BYTES - 1] = (last[RATE_BYTES - 1].toInt() or 0x80).toByte()
        absorb(state, last, 0)
        keccakF(state)

        val out = ByteArray(OUTPUT_BYTES)
        for (i in 0 until OUTPUT_BYTES) {
            out[i] = (state[i / 8] ushr (8 * (i % 8))).toByte()
        }
        return out
    }

    private fun absorb(
        state: LongArray,
        block: ByteArray,
        offset: Int,
    ) {
        for (lane in 0 until RATE_BYTES / 8) {
            var value = 0L
            for (b in 0 until 8) {
                value = value or ((block[offset + lane * 8 + b].toLong() and 0xFF) shl (8 * b))
            }
            state[lane] = state[lane] xor value
        }
    }

    private fun keccakF(a: LongArray) {
        val c = LongArray(5)
        val b = LongArray(25)
        for (round in 0 until 24) {
            for (x in 0 until 5) c[x] = a[x] xor a[x + 5] xor a[x + 10] xor a[x + 15] xor a[x + 20]
            for (x in 0 until 5) {
                val d = c[(x + 4) % 5] xor java.lang.Long.rotateLeft(c[(x + 1) % 5], 1)
                for (y in 0 until 5) a[x + 5 * y] = a[x + 5 * y] xor d
            }
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    b[y + 5 * ((2 * x + 3 * y) % 5)] = java.lang.Long.rotateLeft(a[x + 5 * y], ROTATIONS[x + 5 * y])
                }
            }
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    a[x + 5 * y] = b[x + 5 * y] xor (b[(x + 1) % 5 + 5 * y].inv() and b[(x + 2) % 5 + 5 * y])
                }
            }
            a[0] = a[0] xor ROUND_CONSTANTS[round]
        }
    }
}
