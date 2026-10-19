package com.metrolist.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLoadingTest {
    @Test
    fun `single pick resolves immediately`() {
        val gate = ResolveSettleGate(rapidWindowMs = 3_000, settleMs = 1_500)
        gate.onManualTransition(10_000, isSkip = false)
        assertEquals(0, gate.remainingWaitMs(10_000))
        // 3초 넘게 지나 다시 고르면 역시 바로
        gate.onManualTransition(14_000, isSkip = false)
        assertEquals(0, gate.remainingWaitMs(14_000))
    }

    @Test
    fun `first skip already waits so a burst resolves only the last track`() {
        val gate = ResolveSettleGate(rapidWindowMs = 3_000, settleMs = 1_500)
        gate.onManualTransition(10_000, isSkip = true)
        assertEquals(1_500, gate.remainingWaitMs(10_000))
        // 대기 중 또 넘기면 첫 곡은 요청 없이 버려지고 마지막 전환 기준으로 다시 기다린다
        gate.onManualTransition(10_300, isSkip = true)
        assertEquals(800, gate.remainingWaitMs(11_000))
        assertEquals(0, gate.remainingWaitMs(11_800))
    }

    @Test
    fun `pick right after a skip waits`() {
        val gate = ResolveSettleGate(rapidWindowMs = 3_000, settleMs = 1_500)
        gate.onManualTransition(10_000, isSkip = true)
        gate.onManualTransition(11_000, isSkip = false)
        assertEquals(1_500, gate.remainingWaitMs(11_000))
    }

    @Test
    fun `rapid skipping waits until the skipping settles`() {
        val gate = ResolveSettleGate(rapidWindowMs = 3_000, settleMs = 1_500)
        gate.onManualTransition(10_000, isSkip = false)
        gate.onManualTransition(11_000, isSkip = false)
        assertEquals(1_500, gate.remainingWaitMs(11_000))
        assertEquals(500, gate.remainingWaitMs(12_000))
        // 대기 중 또 넘기면 마지막 전환 기준으로 늘어난다
        gate.onManualTransition(12_200, isSkip = false)
        assertEquals(1_500, gate.remainingWaitMs(12_200))
        assertEquals(0, gate.remainingWaitMs(13_700))
    }

    @Test
    fun `live memory remembers for a day and survives restart`() {
        var now = 1_000L
        var stored: Map<String, Long> = emptyMap()
        val memory = LiveStreamMemory(ttlMs = 24 * 3_600_000L, clock = { now }, load = { stored }, save = { stored = it })
        assertFalse(memory.isKnownLive("SIYoSJ-KvHQ"))
        memory.remember("SIYoSJ-KvHQ")
        assertTrue(memory.isKnownLive("SIYoSJ-KvHQ"))

        val restored = LiveStreamMemory(ttlMs = 24 * 3_600_000L, clock = { now }, load = { stored }, save = { stored = it })
        assertTrue(restored.isKnownLive("SIYoSJ-KvHQ"))

        now += 24 * 3_600_000L
        assertFalse(restored.isKnownLive("SIYoSJ-KvHQ"))
        assertTrue(stored.isEmpty())
    }

    @Test
    fun `tentative live entries expire sooner than ongoing stations`() {
        var now = 1_000L
        var stored: Map<String, Long> = emptyMap()
        val day = 24 * 3_600_000L
        val memory = LiveStreamMemory(ttlMs = day, clock = { now }, load = { stored }, save = { stored = it })
        memory.remember("premiere", 30 * 60_000L)
        memory.remember("station")
        now += 29 * 60_000L
        assertTrue(memory.isKnownLive("premiere"))
        now += 2 * 60_000L
        assertFalse(memory.isKnownLive("premiere"))
        assertTrue(memory.isKnownLive("station"))
        now = 1_000L + 23 * 3_600_000L
        assertTrue(memory.isKnownLive("station"))
        // 다시 띄워도 항목별 만료 시각이 유지된다
        val restored = LiveStreamMemory(ttlMs = day, clock = { now }, load = { stored }, save = { stored = it })
        assertTrue(restored.isKnownLive("station"))
        assertFalse(restored.isKnownLive("premiere"))
    }

    @Test
    fun `entries stored in the old since format are dropped once`() {
        val now = 10 * 3_600_000L
        // 예전 형식은 기억한 시각(과거)을 저장했다
        val memory = LiveStreamMemory(clock = { now }, load = { mapOf("old" to now - 60_000L) })
        assertFalse(memory.isKnownLive("old"))
    }

    @Test
    fun `live memory is bounded and its storage format round trips`() {
        val memory = LiveStreamMemory(maxEntries = 2, clock = { 5_000L })
        memory.remember("a")
        memory.remember("b")
        memory.remember("c")
        assertFalse(memory.isKnownLive("a"))
        assertTrue(memory.isKnownLive("c"))

        val map = mapOf("ZcCrxy_B4fg" to 123L, "a=b" to 7L)
        assertEquals(map, LiveStreamMemory.decode(LiveStreamMemory.encode(map)))
        assertEquals(emptyMap<String, Long>(), LiveStreamMemory.decode(null))
        assertEquals(mapOf("x" to 1L), LiveStreamMemory.decode("x=1\ngarbage\n=5\ny=notanumber"))
    }

    @Test
    fun `audio track buffer speed multiplier is capped at 2x`() {
        assertEquals(2.0, CappedSpeedAudioTrackBufferSizeProvider.cappedSpeed(8.0), 0.0)
        assertEquals(1.0, CappedSpeedAudioTrackBufferSizeProvider.cappedSpeed(1.0), 0.0)
        assertEquals(1.5, CappedSpeedAudioTrackBufferSizeProvider.cappedSpeed(1.5), 0.0)
    }
}
