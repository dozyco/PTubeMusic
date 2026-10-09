package com.metrolist.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class NavGainModelTest {
    private val on = NavCompConfig(enabled = true, depthDb = 10, attackDelayMs = 0, attackMs = 40, holdMs = 450, releaseMs = 800)

    private fun model(cfg: NavCompConfig = on, t: Long = 0L) = NavGainModel().apply { configure(cfg, t, initial = true) }

    private fun gain(db: Float) = 10f.pow(db / 20f)

    /** 컨트롤러처럼 nextWakeAt 마다 evaluate 를 부른다(감시 시간 초과 처리 포함). */
    private fun NavGainModel.advance(from: Long, to: Long) {
        var t = from
        while (true) {
            val next = nextWakeAt(t) ?: return
            if (next > to) return
            t = next
            evaluate(t)
        }
    }

    @Test
    fun `disabled or zero depth keeps unity gain`() {
        val off = model(on.copy(enabled = false))
        off.setNavActive(true, 1_000)
        assertEquals(1f, gain(off.dbAt(1_000)), 0f)
        assertEquals(1f, gain(off.dbAt(5_000)), 0f)
        assertFalse(off.boosting)

        val zero = model(on.copy(depthDb = 0))
        assertEquals(1f, gain(zero.dbAt(0)), 0f)
        zero.setNavActive(true, 1_000)
        assertFalse(zero.boosting)
        assertEquals(1f, gain(zero.dbAt(2_000)), 0f)
    }

    @Test
    fun `initial configure snaps to rest without glide`() {
        val m = model()
        assertEquals(-10f, m.dbAt(0), 1e-4f)
        assertNull(m.nextWakeAt(0))
    }

    @Test
    fun `enable glides to rest in 500 ms`() {
        val m = model(on.copy(enabled = false))
        m.configure(on, 1_000, initial = false)
        assertEquals(0f, m.dbAt(1_000), 1e-4f)
        assertEquals(-5f, m.dbAt(1_250), 1e-4f)
        assertEquals(-10f, m.dbAt(1_500), 1e-4f)
    }

    @Test
    fun `single signal rises fast, holds, then releases`() {
        val m = model()
        m.setNavActive(true, 1_000)
        assertTrue(m.boosting)
        assertEquals(-5f, m.dbAt(1_020), 1e-4f)
        assertEquals(0f, m.dbAt(1_040), 1e-4f)
        m.setNavActive(false, 2_800)
        for (t in 2_800L..3_250L step 10) assertEquals("hold at $t", 0f, m.dbAt(t), 1e-4f)
        assertEquals(-5f, m.dbAt(3_250 + 400), 1e-4f)
        assertEquals(-10f, m.dbAt(3_250 + 800), 1e-4f)
        assertNull(m.nextWakeAt(3_250 + 800))
    }

    @Test
    fun `tmap beep train stays up through short gaps`() {
        val m = model()
        val gaps = listOf(200L, 200L, 620L, 200L, 1_180L)
        val edges = ArrayList<Pair<Long, Boolean>>()
        var t = 1_000L
        repeat(6) { i ->
            edges += t to true
            t += 1_800
            edges += t to false
            if (i < gaps.size) t += gaps[i]
        }
        val end = t + 2_000
        val gapMin = HashMap<Int, Float>()
        var edgeIndex = 0
        for (now in 0L..end step 5) {
            while (edgeIndex < edges.size && edges[edgeIndex].first <= now) {
                m.setNavActive(edges[edgeIndex].second, edges[edgeIndex].first)
                edgeIndex++
            }
            m.evaluate(now)
            val db = m.dbAt(now)
            assertTrue("never above 0 dB at $now", db <= 0f)
            assertTrue("never below -H at $now", db >= -10f - 1e-4f)
            // 각 틈(신호 끝 ~ 다음 신호 시작)의 최저값
            for (g in gaps.indices) {
                val gapStart = edges[g * 2 + 1].first
                val gapEnd = edges[g * 2 + 2].first
                if (now in gapStart until gapEnd) gapMin[g] = minOf(gapMin[g] ?: 0f, db)
            }
        }
        assertTrue("200 ms gaps stay up: $gapMin", gapMin[0]!! >= -0.01f && gapMin[1]!! >= -0.01f && gapMin[3]!! >= -0.01f)
        assertTrue("620 ms gap dips at most 2.2 dB: ${gapMin[2]}", gapMin[2]!! >= -2.2f)
        assertTrue("1180 ms gap dips partly: ${gapMin[4]}", gapMin[4]!! < -2.2f && gapMin[4]!! > -10f)
    }

    @Test
    fun `re-rise from minus 5 dB takes 20 ms`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        val halfway = 3_250L + 400
        assertEquals(-5f, m.dbAt(halfway), 1e-4f)
        m.setNavActive(true, halfway)
        assertEquals(-2.5f, m.dbAt(halfway + 10), 1e-4f)
        assertEquals(0f, m.dbAt(halfway + 20), 1e-4f)
    }

    @Test
    fun `rise during hold stays at 0 dB`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.setNavActive(true, 3_000)
        for (t in 2_800L..3_100L step 5) assertEquals(0f, m.dbAt(t), 1e-4f)
    }

    @Test
    fun `attack delay keeps rest level for the delay`() {
        val m = model(on.copy(attackDelayMs = 100))
        m.setNavActive(true, 1_000)
        assertEquals(-10f, m.dbAt(1_050), 1e-4f)
        assertEquals(-10f, m.dbAt(1_100), 1e-4f)
        assertEquals(0f, m.dbAt(1_140), 1e-4f)
        assertEquals(1_100L, m.nextWakeAt(1_000))
    }

    @Test
    fun `watchdog releases after 30 s and stays latched until a real fall`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.advance(1_000, 30_999)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(30_999), 1e-4f)
        m.advance(30_999, 36_000)
        assertFalse(m.boosting)
        assertTrue(m.latched)
        assertEquals(0f, m.dbAt(31_000), 1e-4f)
        assertEquals(-5f, m.dbAt(31_400), 1e-4f)
        assertEquals(-10f, m.dbAt(31_800), 1e-4f)
        // 아직 내비 소리가 이어지면 계속 내린 채로 둔다
        m.evaluate(35_000)
        assertFalse(m.boosting)
        m.setNavActive(false, 36_000)
        assertFalse(m.latched)
        m.setNavActive(true, 37_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(37_040), 1e-4f)
    }

    @Test
    fun `car sound yields within 50 ms and rises again when it ends`() {
        val m = model()
        m.setNavActive(true, 1_000)
        assertEquals(0f, m.dbAt(1_100), 1e-4f)
        m.setCarSound(true, 2_000)
        assertFalse(m.boosting)
        assertEquals(-10f, m.dbAt(2_050), 1e-4f)
        m.setCarSound(false, 3_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(3_040), 1e-4f)
    }

    @Test
    fun `bypass drops within 50 ms and ignores edges`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setBypass(true, 2_000)
        assertEquals(-10f, m.dbAt(2_050), 1e-4f)
        m.setNavActive(false, 2_500)
        m.setNavActive(true, 2_600)
        assertFalse(m.boosting)
        assertEquals(-10f, m.dbAt(2_700), 1e-4f)
        m.setBypass(false, 3_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(3_040), 1e-4f)
    }

    @Test
    fun `disable glides to unity over 2000 ms`() {
        val m = model()
        m.configure(on.copy(enabled = false), 1_000, initial = false)
        assertEquals(-10f, m.dbAt(1_000), 1e-4f)
        assertEquals(-5f, m.dbAt(2_000), 1e-4f)
        assertEquals(0f, m.dbAt(3_000), 1e-4f)
    }

    @Test
    fun `disable while boosting stays at unity`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.configure(on.copy(enabled = false), 1_500, initial = false)
        assertFalse(m.boosting)
        for (t in 1_500L..4_000L step 50) assertEquals(0f, m.dbAt(t), 1e-4f)
    }

    @Test
    fun `depth change at rest glides in 500 ms`() {
        val m = model()
        m.configure(on.copy(depthDb = 12), 5_000, initial = false)
        assertEquals(-11f, m.dbAt(5_250), 1e-4f)
        assertEquals(-12f, m.dbAt(5_500), 1e-4f)
    }

    @Test
    fun `timing change during hold does not cut the hold`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.configure(on.copy(holdMs = 600), 3_000, initial = false)
        assertEquals(0f, m.dbAt(3_200), 1e-4f)
        assertEquals(-10f, m.dbAt(3_250 + 800), 1e-4f)
    }

    @Test
    fun `surround off gate blocks boosting but keeps the rest level`() {
        val m = model()
        m.setBoostAllowed(false, 500)
        assertEquals(-10f, m.dbAt(500), 1e-4f)
        assertNull(m.nextWakeAt(500))
        m.setNavActive(true, 1_000)
        assertFalse(m.boosting)
        assertEquals(-10f, m.dbAt(1_100), 1e-4f)
        // 다시 허용하면 이어지는 내비 소리에 바로 올라간다
        m.setBoostAllowed(true, 2_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(2_040), 1e-4f)
        // 올라가 있는 중에 막으면 유지 없이 되돌린다
        m.setBoostAllowed(false, 3_000)
        assertFalse(m.boosting)
        assertEquals(-5f, m.dbAt(3_400), 1e-4f)
        assertEquals(-10f, m.dbAt(3_800), 1e-4f)
    }

    @Test
    fun `zero attack and release still reach their targets`() {
        val m = model(on.copy(attackMs = 0, releaseMs = 0))
        m.setNavActive(true, 1_000)
        assertEquals(0f, m.dbAt(1_000), 1e-4f)
        m.setNavActive(false, 2_000)
        assertEquals(2_450L, m.nextWakeAt(2_000))
        assertEquals(0f, m.dbAt(2_449), 1e-4f)
        assertEquals(-10f, m.dbAt(2_450), 1e-4f)
        assertNull(m.nextWakeAt(2_450))
    }

    @Test
    fun `wake times follow ramps and land on segment ends`() {
        val m = model()
        m.setNavActive(true, 1_000)
        assertEquals(1_020L, m.nextWakeAt(1_000))
        assertEquals(1_040L, m.nextWakeAt(1_030))
        // 올라가 있는 동안은 감시 시간 초과 시각에 깨운다
        assertEquals(31_000L, m.nextWakeAt(1_040))
    }

    @Test
    fun `car sound during hold cuts straight to rest`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.setCarSound(true, 2_900)
        val mid = m.dbAt(2_925)
        assertTrue("fast fall in progress: $mid", mid > -10f && mid < 0f)
        assertEquals(-10f, m.dbAt(2_950), 1e-4f)
        assertNull(m.nextWakeAt(2_950))
    }

    @Test
    fun `car sound during release cuts straight to rest`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.setCarSound(true, 3_650)
        assertEquals(-5f, m.dbAt(3_650), 1e-4f)
        assertEquals(-10f, m.dbAt(3_675), 1e-4f)
        assertEquals(-10f, m.dbAt(3_700), 1e-4f)
    }

    @Test
    fun `bypass during hold and release cuts straight to rest`() {
        val hold = model()
        hold.setNavActive(true, 1_000)
        hold.setNavActive(false, 2_800)
        hold.setBypass(true, 2_900)
        assertEquals(-10f, hold.dbAt(2_950), 1e-4f)

        val release = model()
        release.setNavActive(true, 1_000)
        release.setNavActive(false, 2_800)
        release.setBypass(true, 3_650)
        assertEquals(-5f, release.dbAt(3_650), 1e-4f)
        assertEquals(-10f, release.dbAt(3_675), 1e-4f)
    }

    @Test
    fun `car sound at rest changes nothing`() {
        val m = model()
        val start = m.segmentStart
        m.setCarSound(true, 5_000)
        assertEquals(start, m.segmentStart)
        assertEquals(-10f, m.dbAt(5_000), 1e-4f)
        assertEquals(-10f, m.dbAt(6_000), 1e-4f)
        assertNull(m.nextWakeAt(5_000))
    }

    @Test
    fun `car sound during disable glide never jumps`() {
        val m = model()
        m.configure(on.copy(enabled = false), 1_000, initial = false)
        m.setCarSound(true, 2_000)
        assertEquals(-5f, m.dbAt(2_000), 1e-4f)
        assertEquals(-2.5f, m.dbAt(2_500), 1e-4f)
        assertEquals(0f, m.dbAt(3_000), 1e-4f)
    }

    @Test
    fun `after a yield car sound end waits for the next nav edge`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.setCarSound(true, 2_900)
        m.setCarSound(false, 3_000)
        assertFalse(m.boosting)
        assertEquals(-10f, m.dbAt(3_000), 1e-4f)
        assertNull(m.nextWakeAt(3_000))
        m.setNavActive(true, 4_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(4_040), 1e-4f)
    }

    @Test
    fun `late nav-off after the watchdog deadline does not latch the next prompt`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.advance(1_000, 30_999) // 감시 틱(31_000)이 아직 돌지 않은 상태
        assertTrue(m.boosting)
        m.setNavActive(false, 31_005)
        assertFalse(m.boosting)
        assertFalse(m.latched)
        m.setNavActive(true, 40_000)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(40_040), 1e-4f)
    }

    @Test
    fun `depth drop to zero during attack delay releases at normal speed`() {
        val cfg = on.copy(attackDelayMs = 300)
        val m = model(cfg)
        m.setNavActive(true, 1_000)
        m.configure(cfg.copy(depthDb = 0), 1_100, initial = false)
        assertFalse(m.boosting)
        assertEquals(-10f, m.dbAt(1_100 + 450), 1e-4f)
        assertEquals(0f, m.dbAt(1_100 + 450 + 800), 1e-4f)
        assertNull(m.nextWakeAt(1_100 + 450 + 800))
    }

    @Test
    fun `depth drop to zero mid attack ends within hold plus release`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.configure(on.copy(depthDb = 0), 1_020, initial = false)
        assertFalse(m.boosting)
        assertTrue(m.segmentEnded(1_020 + 450 + 800))
        assertEquals(0f, m.dbAt(1_020 + 450 + 800), 1e-4f)
    }

    @Test
    fun `large depth drop then a rise during the glide still takes the attack time`() {
        val m = model(on.copy(depthDb = 20))
        m.configure(on.copy(depthDb = 1), 5_000, initial = false)
        m.setNavActive(true, 5_100)
        assertTrue(m.boosting)
        assertEquals(0f, m.dbAt(5_100 + 40), 1e-4f)
    }

    @Test
    fun `depth change during hold keeps the hold and releases to the new rest`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800)
        m.configure(on.copy(depthDb = 12), 2_900, initial = false)
        assertEquals(0f, m.dbAt(3_200), 1e-4f)
        assertEquals(-6f, m.dbAt(3_250 + 400), 1e-4f)
        assertEquals(-12f, m.dbAt(3_250 + 800), 1e-4f)
    }

    @Test
    fun `depth change during release retargets at release speed`() {
        val m = model()
        m.setNavActive(true, 1_000)
        m.setNavActive(false, 2_800) // 3_250 까지 유지, 4_050 에 -10
        m.configure(on.copy(depthDb = 12), 3_650, initial = false) // -5 dB 지점
        assertEquals(-5f, m.dbAt(3_650), 1e-4f)
        assertEquals(-12f, m.dbAt(3_650 + 467), 1e-3f) // 800*7/12 ≈ 466.7 ms
    }

    @Test
    fun `config is clamped to slider ranges`() {
        val cfg = NavCompConfig(enabled = true, depthDb = 40, attackDelayMs = -5, attackMs = 900, holdMs = 10, releaseMs = 9_999).coerced()
        assertEquals(20, cfg.depthDb)
        assertEquals(0, cfg.attackDelayMs)
        assertEquals(300, cfg.attackMs)
        assertEquals(100, cfg.holdMs)
        assertEquals(3_000, cfg.releaseMs)
    }
}
