package com.metrolist.music.update

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PatchStagerTest {
    @Test
    fun parsesThePatchList() {
        val info =
            PatchStager.parseInfo(
                """{"format":1,"release":"0.174","boot":"ab","variant":"gmsDebug","omitted":[{"name":"lib/arm64-v8a/libx.so","size":10,"crc":4294967295}]}""",
            )!!
        assertEquals("0.174", info.release)
        assertEquals(listOf(PatchStager.OmittedEntry("lib/arm64-v8a/libx.so", 10, 4294967295L)), info.omitted)
        assertNull(PatchStager.parseInfo("""{"format":2,"release":"0.174","boot":"ab","omitted":[]}"""))
        assertNull(PatchStager.parseInfo("""{"format":1}"""))
        assertNull(PatchStager.parseInfo("not json"))
    }

    @Test
    fun omittedFilesMustMatchTheBase() {
        val omitted =
            listOf(
                PatchStager.OmittedEntry("lib/arm64-v8a/liba.so", 10, 1),
                PatchStager.OmittedEntry("lib/x86_64/liba.so", 11, 2),
                PatchStager.OmittedEntry("com/big/dict.bin", 99, 3),
            )
        val base = mapOf("lib/arm64-v8a/liba.so" to (10L to 1L), "com/big/dict.bin" to (99L to 3L))
        assertNull(PatchStager.omittedProblem(omitted, "arm64-v8a") { base[it] }) // 다른 ABI 는 이 차에서 안 쓰인다
        assertNotNull(PatchStager.omittedProblem(omitted, "x86_64") { base[it] })
        val changed = base + ("com/big/dict.bin" to (99L to 4L))
        assertTrue(PatchStager.omittedProblem(omitted, "arm64-v8a") { changed[it] }!!.contains("dict.bin"))
    }

    @Test
    fun libsAreMatchedPerAbiFolder() {
        assertTrue(PatchStager.isLibFor("lib/arm64-v8a/libx.so", "arm64-v8a"))
        assertTrue(!PatchStager.isLibFor("lib/arm64-v8a/sub/libx.so", "arm64-v8a"))
        assertTrue(!PatchStager.isLibFor("lib/x86_64/libx.so", "arm64-v8a"))
        assertTrue(!PatchStager.isLibFor("lib/arm64-v8a/notes.txt", "arm64-v8a"))
    }

    @Test
    fun patchAssetNamesFollowTheReleaseConvention() {
        val name = PatchStager.assetName("v0.174")
        assertTrue(name.startsWith("PTube.patch.v0.174.") && name.endsWith(".bin"))
        assertTrue(PatchStager.isPatchAssetName(name))
        assertTrue(!PatchStager.isPatchAssetName("PTubeMusic.test.v0.174.apk"))
    }

    @Test
    fun resourceTableTypeCounts() {
        val arsc = table(mapOf(1 to 5, 2 to 300, 0x11 to 1300))
        assertEquals(mapOf(1 to 5, 2 to 300, 0x11 to 1300), PatchStager.ResourceIds.typeCounts(arsc))
        assertEquals(emptyMap<Int, Int>(), PatchStager.ResourceIds.typeCounts(ByteArray(4)))
        assertEquals(emptyMap<Int, Int>(), PatchStager.ResourceIds.typeCounts(table(mapOf(1 to 5), packageId = 0x01)))
    }

    @Test
    fun manifestsMustMatch() {
        val base = pkg()
        assertNull(PatchStager.manifestDifference(pkg(), base))
        assertEquals("권한", PatchStager.manifestDifference(pkg(permissions = arrayOf("a", "b")), base))
        assertEquals("targetSdk 37", PatchStager.manifestDifference(pkg(targetSdk = 37), base))
        assertEquals("화면 목록", PatchStager.manifestDifference(pkg(activities = listOf("x.Main", "x.New")), base))
        val meta = pkg().apply { providers!![0].metaData = Bundle().apply { putString("androidx.startup.New", "androidx.startup") } }
        assertEquals("제공자 Init", PatchStager.manifestDifference(meta, base))
        val authority = pkg().apply { providers!![0].authority = "other" }
        assertEquals("제공자 주소", PatchStager.manifestDifference(authority, base))
    }

    private fun pkg(
        permissions: Array<String> = arrayOf("a"),
        targetSdk: Int = 36,
        activities: List<String> = listOf("x.Main"),
    ) = PackageInfo().apply {
        packageName = "x"
        requestedPermissions = permissions
        applicationInfo =
            ApplicationInfo().apply {
                targetSdkVersion = targetSdk
                className = "x.App"
                appComponentFactory = "x.Factory"
            }
        this.activities = activities.map { n -> ActivityInfo().apply { name = n } }.toTypedArray()
        providers = arrayOf(ProviderInfo().apply { name = "x.Init"; authority = "x.init" })
    }

    /** 최소한의 resources.arsc: 표 머리 + 패키지 + 종류마다 typeSpec */
    private fun table(
        counts: Map<Int, Int>,
        packageId: Int = 0x7f,
    ): ByteArray {
        val specs = counts.map { (id, count) -> ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0202).putShort(16).putInt(16).put(id.toByte()).put(0).putShort(1).putInt(count).array() }
        val packageHeader = 288
        val packageSize = packageHeader + specs.sumOf { it.size }
        val b = ByteBuffer.allocate(12 + packageSize).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0x0002).putShort(12).putInt(12 + packageSize).putInt(1)
        b.putShort(0x0200).putShort(packageHeader.toShort()).putInt(packageSize).putInt(packageId)
        b.position(12 + packageHeader)
        specs.forEach { b.put(it) }
        return b.array()
    }
}
