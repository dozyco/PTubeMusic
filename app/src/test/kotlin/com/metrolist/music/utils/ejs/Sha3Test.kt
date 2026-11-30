package com.metrolist.music.utils.ejs

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class Sha3Test {
    @Test
    fun `matches FIPS 202 and hashlib reference values`() {
        assertEquals(
            "a69f73cca23a9ac5c8b567dc185a756e97c982164fe25859e0d1dcc1475c80a615b2123af1f5f94c11e3e9402c3ac558f500199d95b6d3e301758586281dcd26",
            Sha3.sha3_512Hex(ByteArray(0)),
        )
        assertEquals(
            "b751850b1a57168a5693cd924b6b096e08f621827444f70d884f5d0240d2712e10e116e9192af3c91a7ec57647e3934057340b4cf408d5a56592f8274eec53f0",
            Sha3.sha3_512Hex("abc".toByteArray()),
        )
        // 블록(72바이트)을 여러 번 넘는 입력
        assertEquals(
            "eae6c85c6904f11075de9f9d5e1064371d000510fa3d2d79d40cf9be34892fb01859d0a0234e138bcb0ad5c84f6c0dca226a414b0c9a2897cb695f5185fe36ec",
            Sha3.sha3_512Hex(ByteArray(200) { 'a'.code.toByte() }),
        )
        assertEquals(
            "ad3a11a3430f0fac234a6c15bff0cb609b3d6fde0eac5873893e2775d15cf47d6791b4db907361c53719da248a7662f759b3f6c7ffb4fe69492a9449728cdad7",
            Sha3.sha3_512Hex(ByteArray(768) { (it % 256).toByte() }),
        )
    }

    @Test
    fun `bundled EJS scripts match the hashes yt-dlp pins`() {
        val dir = File("src/main/assets/ejs/${EjsScriptStore.BUNDLED_VERSION}")
        assertEquals(EjsScriptStore.BUNDLED_LIB_SHA3, Sha3.sha3_512Hex(File(dir, EjsScriptStore.LIB_FILE).readBytes()))
        assertEquals(EjsScriptStore.BUNDLED_CORE_SHA3, Sha3.sha3_512Hex(File(dir, EjsScriptStore.CORE_FILE).readBytes()))
    }
}
