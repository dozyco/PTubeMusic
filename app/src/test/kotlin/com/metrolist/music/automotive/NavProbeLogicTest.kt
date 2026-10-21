package com.metrolist.music.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavProbeLogicTest {
    @Test
    fun `silent schedule is one long signal then rest`() {
        val plan = NavProbe.schedule(NavProbe.Kind.SILENT)
        assertEquals(listOf(2_500L), plan.signalMs)
        assertEquals(listOf(3_500L), plan.gapAfterMs)
        assertEquals(3_500L, plan.restMs)
    }

    @Test
    fun `beep schedule copies the tmap speed camera train`() {
        val plan = NavProbe.schedule(NavProbe.Kind.BEEPS)
        assertEquals(List(6) { 1_800L }, plan.signalMs)
        assertEquals(listOf(200L, 200L, 620L, 200L, 1_180L, 5_000L), plan.gapAfterMs)
        assertEquals(plan.signalMs.size, plan.gapAfterMs.size)
        assertEquals(5_000L, plan.restMs)
    }

    @Test
    fun `foreign nav truth table`() {
        // 우리 신호가 나는 중: 우리 것 1개까지는 정상
        assertFalse(NavProbe.foreignNav(navCount = 0, ownPlaying = true, msSinceOwnStop = 0))
        assertFalse(NavProbe.foreignNav(navCount = 1, ownPlaying = true, msSinceOwnStop = 0))
        assertTrue(NavProbe.foreignNav(navCount = 2, ownPlaying = true, msSinceOwnStop = 0))
        // 정지 직후에는 우리 트랙이 목록에 남아 있을 수 있어 판단하지 않는다
        assertFalse(NavProbe.foreignNav(navCount = 1, ownPlaying = false, msSinceOwnStop = 100))
        assertFalse(NavProbe.foreignNav(navCount = 2, ownPlaying = false, msSinceOwnStop = 399))
        // 400 ms 뒤부터는 하나라도 있으면 다른 앱 소리
        assertTrue(NavProbe.foreignNav(navCount = 1, ownPlaying = false, msSinceOwnStop = 400))
        assertFalse(NavProbe.foreignNav(navCount = 0, ownPlaying = false, msSinceOwnStop = 400))
        assertFalse(NavProbe.foreignNav(navCount = 0, ownPlaying = false, msSinceOwnStop = 5_000))
    }
}
