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

    @Test
    fun `calibration keeps counting every nav player`() {
        // 맞추기(실험 아님)는 표식과 무관하게 예전 개수 규칙 그대로
        val two = NavProbe.NavPlayers(all = 2, marked = 2)
        assertTrue(NavProbe.foreignNav(two, ownPlaying = true, msSinceOwnStop = 0, markedAreOurs = false))
        assertFalse(NavProbe.foreignNav(NavProbe.NavPlayers(1, 1), ownPlaying = true, msSinceOwnStop = 0, markedAreOurs = false))
        assertTrue(NavProbe.foreignNav(NavProbe.NavPlayers(1, 1), ownPlaying = false, msSinceOwnStop = Long.MAX_VALUE, markedAreOurs = false))
    }

    @Test
    fun `experiment test tolerates our keeper track and nav channel music`() {
        // 시험 신호 + 상시 신호 + 내비 채널 음악 = 모두 우리 표식 → 티맵 아님
        assertFalse(NavProbe.foreignNav(NavProbe.NavPlayers(all = 3, marked = 3), ownPlaying = true, msSinceOwnStop = 0, markedAreOurs = true))
        // 시작 전: 상시 신호만 있어도 시작할 수 있다
        assertFalse(NavProbe.foreignNav(NavProbe.NavPlayers(all = 1, marked = 1), ownPlaying = false, msSinceOwnStop = Long.MAX_VALUE, markedAreOurs = true))
        // 표식 없는 내비 소리(티맵)는 언제든 바로 잡는다 — 정지 직후 400 ms 유예도 없다
        assertTrue(NavProbe.foreignNav(NavProbe.NavPlayers(all = 3, marked = 2), ownPlaying = true, msSinceOwnStop = 0, markedAreOurs = true))
        assertTrue(NavProbe.foreignNav(NavProbe.NavPlayers(all = 2, marked = 1), ownPlaying = false, msSinceOwnStop = 100, markedAreOurs = true))
        assertFalse(NavProbe.foreignNav(NavProbe.NavPlayers(all = 0, marked = 0), ownPlaying = false, msSinceOwnStop = 100, markedAreOurs = true))
    }
}
