package com.metrolist.music.automotive

import com.metrolist.music.automotive.SurroundAnalysis.LiveEvent
import com.metrolist.music.automotive.SurroundAnalysis.Marker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurroundAnalysisTest {
    private val markers =
        listOf(
            Marker(tMs = 20_000, surroundOn = false),
            Marker(tMs = 60_000, surroundOn = true),
            Marker(tMs = 100_000, surroundOn = false),
            Marker(tMs = 140_000, surroundOn = true),
        )

    @Test
    fun `no markers cannot decide`() {
        val lines = SurroundAnalysis.analyze(emptyMap(), null, listOf(LiveEvent(1_000, "system:x", "1")), emptyList())
        assertTrue(lines.first(), lines.first().contains("표시가 없어 판단할 수 없음"))
    }

    @Test
    fun `no changes means no candidate`() {
        val lines = SurroundAnalysis.analyze(mapOf("system:x" to "1"), mapOf("system:x" to "1"), emptyList(), markers)
        assertTrue(lines.first(), lines.first().contains("후보 없음"))
        assertTrue(lines.any { it.startsWith("처음↔끝 차이 0개") })
    }

    @Test
    fun `value that flips with every marker is a consistent candidate`() {
        val events =
            markers.map { LiveEvent(tMs = it.tMs - 6_000, key = "prop:SURROUND@0x0", value = if (it.surroundOn) "1" else "0") } +
                // 표시와 무관하게 계속 바뀌는 값
                (0 until 20).map { LiveEvent(tMs = 30_000L + it * 3_000, key = "audio:음악 볼륨", value = "$it/40") }
        val lines = SurroundAnalysis.analyze(mapOf("prop:SURROUND@0x0" to "1"), mapOf("prop:SURROUND@0x0" to "1"), events, markers)
        assertEquals("결론: 서라운드와 같이 바뀐 값 후보: 1개", lines.first())
        val candidate = lines[1]
        assertTrue(candidate, candidate.contains("prop:SURROUND@0x0") && candidate.contains("켬=1 / 끔=0"))
        assertFalse(lines.take(3).any { it.contains("후보 audio:음악 볼륨") })
        // 표시 6초 전의 변화는 창 안에 들지만 ±3초(*) 표시는 없다
        assertTrue(lines.any { it.contains("#1 +20초 끔") && it.contains("prop:SURROUND@0x0=0(-6.0초)") && !it.contains("-6.0초)*") })
    }

    @Test
    fun `one change between overlapping windows counts for the nearest marker only`() {
        val close =
            listOf(
                Marker(tMs = 20_000, surroundOn = false),
                Marker(tMs = 30_000, surroundOn = true),
                Marker(tMs = 40_000, surroundOn = false),
                Marker(tMs = 50_000, surroundOn = true),
            )
        val lines = SurroundAnalysis.analyze(emptyMap(), null, listOf(LiveEvent(28_000, "audio:음악 볼륨", "12/40")), close)
        assertTrue(lines.first(), lines.first().contains("후보 없음"))
    }

    @Test
    fun `timing-only match is not counted as a candidate`() {
        // 앱을 오갈 때마다 바뀌지만 값은 늘 같은 키(서라운드 켬/끔과 무관)
        val events = markers.map { LiveEvent(tMs = it.tMs - 6_000, key = "secure:launcher_state", value = "읽기 실패(SecurityException)") }
        val lines = SurroundAnalysis.analyze(emptyMap(), null, events, markers)
        assertFalse(lines.first(), lines.first().contains("서라운드와 같이 바뀐 값 후보"))
        assertTrue(lines.first(), lines.first().contains("시점만 맞은 값 1개"))
        assertTrue(lines.any { it.startsWith("  시점만 맞음 secure:launcher_state") })
        assertFalse(lines.any { it.startsWith("  후보 secure:launcher_state") })
    }

    @Test
    fun `two markers need a change near both`() {
        val two = listOf(Marker(tMs = 20_000, surroundOn = false), Marker(tMs = 60_000, surroundOn = true))
        val lines = SurroundAnalysis.analyze(emptyMap(), null, listOf(LiveEvent(18_000, "system:x", "0")), two)
        assertTrue(lines.first(), lines.first().contains("후보 없음"))
    }

    @Test
    fun `before and after diff is listed`() {
        val lines = SurroundAnalysis.analyze(mapOf("global:a" to "1", "global:b" to "x"), mapOf("global:a" to "2"), emptyList(), markers)
        assertTrue(lines.contains("처음↔끝 차이 2개:"))
        assertTrue(lines.contains("  global:a: 1 → 2"))
        assertTrue(lines.contains("  global:b: x → (없음)"))
    }
}
