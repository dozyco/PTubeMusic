package com.metrolist.music.automotive

import com.metrolist.music.automotive.OwnPlayerClassifier.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OwnPlayerClassifierTest {
    private val nav = OwnPlayerClassifier.NAV_USAGE
    private val assistant = "USAGE_ASSISTANT"

    @Test
    fun `unmarked players are never ours`() {
        val c = OwnPlayerClassifier()
        c.announce(Kind.KEEPER, on = true, now = 0)
        c.musicUsage = nav
        assertNull(c.classify(nav, marked = false, claimed = emptyMap(), now = 10))
    }

    @Test
    fun `marked nav player is foreign when nothing of ours is on`() {
        val c = OwnPlayerClassifier()
        assertNull(c.classify(nav, marked = true, claimed = emptyMap(), now = 0))
    }

    @Test
    fun `keeper track is ours and a second marked nav player is tmap`() {
        val c = OwnPlayerClassifier()
        c.announce(Kind.KEEPER, on = true, now = 0)
        assertEquals(Kind.KEEPER, c.classify(nav, marked = true, claimed = emptyMap(), now = 20))
        assertNull(c.classify(nav, marked = true, claimed = mapOf(Kind.KEEPER to 1), now = 5_000))
    }

    @Test
    fun `keeper restarted later is still claimed without a fresh announcement in time`() {
        val c = OwnPlayerClassifier(pendingTtlMs = 2_000)
        c.announce(Kind.KEEPER, on = true, now = 0)
        // 알림이 만료된 뒤에 나타나도 켜져 있는 개수 안이면 우리 것
        assertEquals(Kind.KEEPER, c.classify(nav, marked = true, claimed = emptyMap(), now = 3_000))
        c.announce(Kind.KEEPER, on = false, now = 4_000)
        assertNull(c.classify(nav, marked = true, claimed = emptyMap(), now = 4_100))
    }

    @Test
    fun `probe and keeper together each claim one`() {
        val c = OwnPlayerClassifier()
        c.announce(Kind.KEEPER, on = true, now = 0)
        assertEquals(Kind.KEEPER, c.classify(nav, marked = true, claimed = emptyMap(), now = 10))
        c.announce(Kind.PROBE, on = true, now = 60_000)
        assertEquals(Kind.PROBE, c.classify(nav, marked = true, claimed = mapOf(Kind.KEEPER to 1), now = 60_020))
        // 셋째는 티맵
        assertNull(c.classify(nav, marked = true, claimed = mapOf(Kind.KEEPER to 1, Kind.PROBE to 1), now = 60_100))
        // 신호 사이(맞추기 신호 꺼짐)에 나타난 표식 붙은 내비 소리도 티맵
        c.announce(Kind.PROBE, on = false, now = 61_800)
        assertNull(c.classify(nav, marked = true, claimed = mapOf(Kind.KEEPER to 1), now = 62_000))
    }

    @Test
    fun `music on the nav channel is ours up to two tracks`() {
        val c = OwnPlayerClassifier()
        c.musicUsage = nav
        assertEquals(Kind.MUSIC, c.classify(nav, marked = true, claimed = emptyMap(), now = 0))
        // 크로스페이드로 둘째 트랙
        assertEquals(Kind.MUSIC, c.classify(nav, marked = true, claimed = mapOf(Kind.MUSIC to 1), now = 100))
        assertNull(c.classify(nav, marked = true, claimed = mapOf(Kind.MUSIC to 2), now = 200))
    }

    @Test
    fun `announced keeper wins over music on the same nav channel`() {
        val c = OwnPlayerClassifier()
        c.musicUsage = nav
        // 음악 트랙이 먼저 나타남(알림 없음) → 음악
        assertEquals(Kind.MUSIC, c.classify(nav, marked = true, claimed = emptyMap(), now = 0))
        // 상시 신호가 알리고 바로 나타남 → 상시 신호
        c.announce(Kind.KEEPER, on = true, now = 300)
        assertEquals(Kind.KEEPER, c.classify(nav, marked = true, claimed = mapOf(Kind.MUSIC to 1), now = 320))
        // 다음 곡의 새 음악 트랙 → 음악
        assertEquals(Kind.MUSIC, c.classify(nav, marked = true, claimed = mapOf(Kind.MUSIC to 1, Kind.KEEPER to 1), now = 90_000))
    }

    @Test
    fun `music on the assistant channel is ours, keeper stays nav only`() {
        val c = OwnPlayerClassifier()
        c.musicUsage = assistant
        c.announce(Kind.KEEPER, on = true, now = 0)
        assertEquals(Kind.MUSIC, c.classify(assistant, marked = true, claimed = emptyMap(), now = 10))
        assertEquals(Kind.KEEPER, c.classify(nav, marked = true, claimed = mapOf(Kind.MUSIC to 1), now = 20))
        // 미디어로 돌리면 표식 붙은 음성 채널 소리는 남의 것
        c.musicUsage = null
        assertNull(c.classify(assistant, marked = true, claimed = emptyMap(), now = 30))
    }
}
