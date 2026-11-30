package com.metrolist.music.utils.ejs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EjsResultCheckTest {
    // ejs 공식 시험 벡터(player 74edf1a3)의 입력·출력
    private val nInput = "IlLiA21ny7gqA2m4p37"
    private val sigInput =
        "NJAJEij0EwRgIhAI0KExTgjfPk-MPM9MAdzyyPRt=BM8-XO5tm5hlMCSVpAiEAv7eP3CURqZNSPow8BXXAoazVoXgeMP7gH9BdylHCwgw=gwzz"

    @Test
    fun `n answers must look like a transformed n`() {
        assertTrue(EjsDecoder.isPlausibleN(nInput, "9nRTxrbM1f0yHg"))
        assertFalse(EjsDecoder.isPlausibleN(nInput, nInput))
        assertFalse(EjsDecoder.isPlausibleN(nInput, ""))
        assertFalse(EjsDecoder.isPlausibleN(nInput, "short"))
        assertFalse(EjsDecoder.isPlausibleN(nInput, "has space inside"))
        assertFalse(EjsDecoder.isPlausibleN(nInput, "enhanced_except_AAAAA_$nInput"))
    }

    @Test
    fun `signature answers must be a shuffled subset of the input`() {
        // 서명 함수는 뒤집기·자르기·자리 바꾸기만 한다
        val shuffled = sigInput.reversed().drop(3)
        assertTrue(EjsDecoder.isPlausibleSig(sigInput, shuffled))
        assertFalse(EjsDecoder.isPlausibleSig(sigInput, sigInput))
        assertFalse(EjsDecoder.isPlausibleSig(sigInput, sigInput.drop(20)))
        assertFalse(EjsDecoder.isPlausibleSig(sigInput, sigInput.reversed() + "A"))
        assertFalse(EjsDecoder.isPlausibleSig(sigInput, shuffled.replaceFirst('N', '#')))
        assertFalse(EjsDecoder.isPlausibleSig(sigInput, ""))
    }
}
