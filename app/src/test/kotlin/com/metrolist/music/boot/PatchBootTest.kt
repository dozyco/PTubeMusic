package com.metrolist.music.boot

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** 설치 없는 업데이트의 상태 파일(cur·good·bad·slot) — 차에서 고칠 수 없는 코드라 경계를 꼼꼼히 본다. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PatchBootTest {
    private lateinit var context: Context
    private lateinit var dir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dir = File(context.noBackupFilesDir, "ptube_patch")
        dir.deleteRecursively()
    }

    @After
    fun tearDown() {
        System.clearProperty("ptube.boot.running")
        System.clearProperty("ptube.boot.rejected")
        dir.walkBottomUp().forEach { it.setWritable(true) }
        dir.deleteRecursively()
    }

    @Test
    fun releasesCompareAsDecimals() {
        assertTrue(PatchBoot.compare("0.18", "0.171") > 0)
        assertTrue(PatchBoot.compare("0.1732", "0.173") > 0)
        assertEquals(0, PatchBoot.compare("0.173", "0.1730"))
        assertEquals(0, PatchBoot.compare("", "garbage")) // 번호가 아니면 0 = 개발 빌드
        assertTrue(PatchBoot.compare("0.1", "") > 0)
    }

    @Test
    fun dexFilesLoadInApkOrder() {
        assertEquals(1, PatchBoot.dexIndex("classes.dex"))
        assertEquals(2, PatchBoot.dexIndex("classes2.dex"))
        assertEquals(10, PatchBoot.dexIndex("classes10.dex"))
        assertEquals(0, PatchBoot.dexIndex("classes1.dex"))
        assertEquals(0, PatchBoot.dexIndex("other.dex"))
        val slot = stage("0.2", dexCount = 11)
        val path = PatchBoot.Slot.read(slot, "0.2")!!.dexPath(slot).split(File.pathSeparator).map { File(it).name }
        assertEquals((listOf("classes.dex") + (2..11).map { "classes$it.dex" }) + "javares.jar", path)
    }

    @Test
    fun activatedSlotBecomesPending() {
        stage("0.2")
        PatchBoot.activate(context, "0.2")
        assertEquals("0.2", PatchBoot.pendingRelease(context))
        PatchBoot.deactivate(context)
        assertEquals("", PatchBoot.pendingRelease(context))
    }

    @Test
    fun readingStateDoesNotCreateTheFolder() {
        assertEquals("", PatchBoot.pendingRelease(context))
        assertFalse(PatchBoot.isRejected(context, "0.2"))
        assertEquals("", PatchBoot.takeNotes(context))
        assertFalse(dir.exists())
    }

    @Test
    fun brokenSlotsAreRefused() {
        val slot = stage("0.2")
        File(slot, "dex/classes.dex").apply { setWritable(true) }.appendText("x") // 크기가 목록과 다르다
        assertNull(PatchBoot.Slot.read(slot, "0.2"))
        assertActivateFails("0.2")

        val writable = stage("0.3")
        File(writable, "patch.apk").setWritable(true) // Android 14+ 는 쓸 수 있는 dex 를 거부한다 — 목록도 그렇게 본다
        assertNull(PatchBoot.Slot.read(writable, "0.3"))

        val otherBoot = stage("0.4", boot = "0".repeat(64))
        assertNotNull(PatchBoot.Slot.read(otherBoot, "0.4"))
        assertActivateFails("0.4") // 설치본과 다른 부트 코드

        assertNull(PatchBoot.Slot.read(stage("0.5"), "0.6")) // 폴더 이름과 목록의 판이 다르다
    }

    @Test
    fun notNewerThanBaseIsRefused() {
        stage("0")
        assertActivateFails("0")
    }

    @Test
    fun rejectingTheRunningPatchFallsBackToGood() {
        stage("0.2")
        stage("0.3")
        PatchBoot.activate(context, "0.3")
        File(dir, "good").writeText("0.2")
        System.setProperty("ptube.boot.running", "0.3")
        PatchBoot.rejectRunning(context, "시험")
        assertEquals("0.2", PatchBoot.pendingRelease(context))
        assertTrue(PatchBoot.isRejected(context, "0.3"))
        assertFalse(PatchBoot.isRejected(context, "0.2"))
        assertTrue(PatchBoot.takeNotes(context).contains("0.2 로 돌아감"))
        PatchBoot.clearRejected(context)
        assertFalse(PatchBoot.isRejected(context, "0.3"))
    }

    @Test
    fun rejectingWithoutGoodFallsBackToBase() {
        stage("0.3")
        PatchBoot.activate(context, "0.3")
        File(dir, "good").writeText("0.3") // 돌아갈 곳이 거부되는 판 자신이면 설치본으로
        System.setProperty("ptube.boot.running", "0.3")
        PatchBoot.rejectRunning(context, "시험")
        assertEquals("", PatchBoot.pendingRelease(context))
        assertFalse(File(dir, "good").exists())
    }

    @Test
    fun pruneKeepsRunningPendingAndGood() {
        listOf("0.1", "0.2", "0.3", "0.4").forEach { stage(it) }
        PatchBoot.activate(context, "0.3")
        File(dir, "good").writeText("0.2")
        System.setProperty("ptube.boot.running", "0.1")
        PatchBoot.prune(context)
        assertEquals(listOf("slot-0.1", "slot-0.2", "slot-0.3"), dir.list()!!.filter { it.startsWith("slot-") }.sorted())
    }

    @Test
    fun restagingThePendingReleaseDropsItFirst() {
        stage("0.2")
        PatchBoot.activate(context, "0.2")
        PatchBoot.newSlotDir(context, "0.2") // 다시 받는 중에 끊겨도 반쯤 지운 폴더를 가리키지 않게
        assertEquals("", PatchBoot.pendingRelease(context))
    }

    @Test
    fun theRunningSlotCannotBeOverwritten() {
        System.setProperty("ptube.boot.running", "0.2")
        try {
            PatchBoot.newSlotDir(context, "0.2")
            fail("running slot was handed out")
        } catch (expected: IOException) {
        }
    }

    private fun assertActivateFails(release: String) {
        try {
            PatchBoot.activate(context, release)
            fail("activate($release) should have failed")
        } catch (expected: IOException) {
        }
    }

    /** 앱(PatchStager)이 하듯 빈 폴더에 파일을 두고 봉인한다 */
    private fun stage(
        release: String,
        dexCount: Int = 2,
        boot: String = PatchBoot.bootHash(),
    ): File {
        val slot = PatchBoot.newSlotDir(context, release)
        File(slot, "patch.apk").writeText("apk")
        File(slot, "javares.jar").writeText("jar")
        File(slot, "dex").mkdirs()
        for (i in 1..dexCount) File(slot, "dex/" + (if (i == 1) "classes.dex" else "classes$i.dex")).writeText("dex$i")
        PatchBoot.sealSlot(slot, release, boot)
        return slot
    }
}
