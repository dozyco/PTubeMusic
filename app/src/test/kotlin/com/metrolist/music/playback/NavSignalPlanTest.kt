package com.metrolist.music.playback

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.media3.common.C
import com.metrolist.music.constants.NavExpMusicChannelKey
import com.metrolist.music.constants.NavExpSignalModeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavSignalPlanTest {
    private val silent = NavSignalMode.SILENT_TRACK

    private fun plan() = NavSignalPlan(startDelayMs = 300, stopDelayMs = 1_500)

    @Test
    fun `off mode never runs`() {
        val p = plan()
        p.setPlaying(true, 0)
        assertEquals(NavSignalMode.OFF, p.evaluate(10_000))
        assertNull(p.nextWakeAt(10_000))
    }

    @Test
    fun `starts only after music keeps playing for the start delay`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 1_000)
        assertEquals(NavSignalMode.OFF, p.evaluate(1_000))
        assertEquals(1_300L, p.nextWakeAt(1_000))
        assertEquals(NavSignalMode.OFF, p.evaluate(1_299))
        assertEquals(silent, p.evaluate(1_300))
        assertNull(p.nextWakeAt(1_300))
    }

    @Test
    fun `a play blip shorter than the start delay does not start it`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 1_000)
        p.setPlaying(false, 1_200)
        assertEquals(NavSignalMode.OFF, p.evaluate(1_400))
        assertNull(p.nextWakeAt(1_400))
    }

    @Test
    fun `track change gaps do not stop it`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(500))
        // 곡 전환: 0.8초 멈췄다가 다시 재생
        p.setPlaying(false, 10_000)
        assertEquals(silent, p.evaluate(10_000))
        assertEquals(11_500L, p.nextWakeAt(10_000))
        p.setPlaying(true, 10_800)
        assertEquals(silent, p.evaluate(12_000))
        assertNull(p.nextWakeAt(12_000))
    }

    @Test
    fun `stops after music stays paused for the stop delay`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(300))
        p.setPlaying(false, 5_000)
        assertEquals(silent, p.evaluate(6_499))
        assertEquals(NavSignalMode.OFF, p.evaluate(6_500))
        assertNull(p.nextWakeAt(6_500))
        // 다시 재생하면 시작 지연 뒤 다시 켠다
        p.setPlaying(true, 9_000)
        assertEquals(NavSignalMode.OFF, p.evaluate(9_100))
        assertEquals(silent, p.evaluate(9_300))
    }

    @Test
    fun `buffering while waiting to play does not stop it, however long the gap`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(500))
        // 스킵·느린 스트림 시작: 소리는 멎었지만 playWhenReady 로 버퍼링 중
        p.setPlaying(false, 10_000, wantsPlay = true)
        assertEquals(silent, p.evaluate(14_000))
        // 깨울 일은 기다림 상한(30초) + 끄기 지연뿐
        assertEquals(41_500L, p.nextWakeAt(14_000))
        p.setPlaying(true, 14_000)
        assertEquals(silent, p.evaluate(14_000))
        assertEquals(silent, p.evaluate(20_000))
        assertNull(p.nextWakeAt(20_000))
    }

    @Test
    fun `a real pause still stops it after the stop delay`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(500))
        p.setPlaying(false, 10_000, wantsPlay = false)
        assertEquals(silent, p.evaluate(11_499))
        assertEquals(11_500L, p.nextWakeAt(10_000))
        assertEquals(NavSignalMode.OFF, p.evaluate(11_500))
    }

    @Test
    fun `pausing during a rebuffer stops it after the stop delay from the pause`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(500))
        p.setPlaying(false, 10_000, wantsPlay = true)
        assertEquals(silent, p.evaluate(12_000))
        // 버퍼링 도중 사용자가 일시정지
        p.setPlaying(false, 12_000, wantsPlay = false)
        assertEquals(13_500L, p.nextWakeAt(12_000))
        assertEquals(silent, p.evaluate(13_499))
        assertEquals(NavSignalMode.OFF, p.evaluate(13_500))
    }

    @Test
    fun `endless buffering is capped`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(500))
        // 터널 등에서 망이 끊겨 버퍼링만 계속
        p.setPlaying(false, 10_000, wantsPlay = true)
        assertEquals(silent, p.evaluate(41_499))
        assertEquals(NavSignalMode.OFF, p.evaluate(41_500))
        assertNull(p.nextWakeAt(41_500))
        // 소리가 다시 나면 시작 지연 뒤 다시 켠다
        p.setPlaying(true, 50_000)
        assertEquals(NavSignalMode.OFF, p.evaluate(50_100))
        assertEquals(50_300L, p.nextWakeAt(50_100))
        assertEquals(silent, p.evaluate(50_300))
    }

    @Test
    fun `waiting to play does not start it before sound actually plays`() {
        val p = plan()
        p.setMode(silent, 0)
        // 멈춰 있다가 재생을 눌러 버퍼링 중
        p.setPlaying(false, 1_000, wantsPlay = true)
        assertEquals(NavSignalMode.OFF, p.evaluate(5_000))
        assertNull(p.nextWakeAt(5_000))
        p.setPlaying(true, 5_000)
        assertEquals(NavSignalMode.OFF, p.evaluate(5_299))
        assertEquals(silent, p.evaluate(5_300))
    }

    @Test
    fun `switching between modes only touches the parts that differ`() {
        // 두 무음 재생 방식 사이: 트랙은 그대로, 우선권만
        assertEquals(
            NavSignalSwitch(stopTrack = false, abandonFocus = false, startTrack = false, requestFocus = true),
            NavSignalSwitch.between(NavSignalMode.SILENT_TRACK, NavSignalMode.TRACK_AND_FOCUS),
        )
        assertEquals(
            NavSignalSwitch(stopTrack = false, abandonFocus = true, startTrack = false, requestFocus = false),
            NavSignalSwitch.between(NavSignalMode.TRACK_AND_FOCUS, NavSignalMode.SILENT_TRACK),
        )
        assertEquals(
            NavSignalSwitch(stopTrack = false, abandonFocus = true, startTrack = true, requestFocus = false),
            NavSignalSwitch.between(NavSignalMode.FOCUS_ONLY, NavSignalMode.SILENT_TRACK),
        )
        assertEquals(
            NavSignalSwitch(stopTrack = true, abandonFocus = false, startTrack = false, requestFocus = true),
            NavSignalSwitch.between(NavSignalMode.SILENT_TRACK, NavSignalMode.FOCUS_ONLY),
        )
        assertEquals(
            NavSignalSwitch(stopTrack = false, abandonFocus = false, startTrack = true, requestFocus = true),
            NavSignalSwitch.between(NavSignalMode.OFF, NavSignalMode.TRACK_AND_FOCUS),
        )
        assertEquals(
            NavSignalSwitch(stopTrack = true, abandonFocus = true, startTrack = false, requestFocus = false),
            NavSignalSwitch.between(NavSignalMode.TRACK_AND_FOCUS, NavSignalMode.OFF),
        )
        // 전에 트랙을 만들지 못했으면 트랙을 쓰는 방식 사이에서도 다시 만들어 본다
        assertTrue(NavSignalSwitch.between(NavSignalMode.SILENT_TRACK, NavSignalMode.TRACK_AND_FOCUS, trackAlive = false).startTrack)
        assertFalse(NavSignalSwitch.between(NavSignalMode.SILENT_TRACK, NavSignalMode.TRACK_AND_FOCUS, trackAlive = true).startTrack)
    }

    @Test
    fun `offload is used only on the media channel without crossfade`() {
        assertTrue(useOffloadFor(offloadPref = true, crossfadeEnabled = false, channel = MusicOutputChannel.MEDIA))
        assertFalse(useOffloadFor(offloadPref = false, crossfadeEnabled = false, channel = MusicOutputChannel.MEDIA))
        assertFalse(useOffloadFor(offloadPref = true, crossfadeEnabled = true, channel = MusicOutputChannel.MEDIA))
        assertFalse(useOffloadFor(offloadPref = true, crossfadeEnabled = false, channel = MusicOutputChannel.NAVIGATION))
        assertFalse(useOffloadFor(offloadPref = true, crossfadeEnabled = false, channel = MusicOutputChannel.ASSISTANT))
    }

    @Test
    fun `mode change while running switches immediately and off stops immediately`() {
        val p = plan()
        p.setMode(silent, 0)
        p.setPlaying(true, 0)
        assertEquals(silent, p.evaluate(1_000))
        p.setMode(NavSignalMode.TRACK_AND_FOCUS, 2_000)
        assertEquals(NavSignalMode.TRACK_AND_FOCUS, p.evaluate(2_000))
        p.setMode(NavSignalMode.OFF, 3_000)
        assertEquals(NavSignalMode.OFF, p.evaluate(3_000))
        assertNull(p.nextWakeAt(3_000))
    }

    @Test
    fun `turning a mode on while music already plays starts at once, but not while paused`() {
        val p = plan()
        p.setPlaying(true, 0)
        p.setMode(NavSignalMode.FOCUS_ONLY, 60_000)
        assertEquals(NavSignalMode.FOCUS_ONLY, p.evaluate(60_000))

        val paused = plan()
        paused.setPlaying(true, 0)
        paused.setPlaying(false, 1_000)
        paused.setMode(silent, 1_200)
        assertEquals(NavSignalMode.OFF, paused.evaluate(1_200))
        assertNull(paused.nextWakeAt(1_200))
    }

    @Test
    fun `mode flags`() {
        assertFalse(NavSignalMode.OFF.track || NavSignalMode.OFF.focus)
        assertTrue(NavSignalMode.SILENT_TRACK.track && !NavSignalMode.SILENT_TRACK.focus)
        assertTrue(NavSignalMode.TRACK_AND_FOCUS.track && NavSignalMode.TRACK_AND_FOCUS.focus)
        assertTrue(!NavSignalMode.FOCUS_ONLY.track && NavSignalMode.FOCUS_ONLY.focus)
    }

    @Test
    fun `experiment config labels and activity`() {
        val default = NavExperimentConfig()
        assertFalse(default.active)
        assertEquals("끔", default.tag)
        assertEquals("상시 신호=끔, 출력 채널=미디어", default.label)

        val silentOnly = NavExperimentConfig(signal = silent)
        assertTrue(silentOnly.active)
        assertEquals("상시 신호=무음 재생만, 출력 채널=미디어", silentOnly.label)
        assertEquals("무음재생/미디어", silentOnly.tag)

        val navChannel = NavExperimentConfig(channel = MusicOutputChannel.NAVIGATION)
        assertTrue(navChannel.active)
        assertEquals("신호끔/내비채널", navChannel.tag)
        assertFalse(navChannel.tag.contains(' '))
        NavSignalMode.entries.forEach { s ->
            MusicOutputChannel.entries.forEach { c -> assertFalse(NavExperimentConfig(s, c).tag.contains(' ')) }
        }

        assertEquals(C.USAGE_MEDIA, MusicOutputChannel.MEDIA.usage)
        assertEquals(C.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, MusicOutputChannel.NAVIGATION.usage)
        assertEquals(C.USAGE_ASSISTANT, MusicOutputChannel.ASSISTANT.usage)
    }

    @Test
    fun `preferences parse with safe defaults`() {
        assertEquals(NavExperimentConfig(), mutablePreferencesOf().toNavExperimentConfig())
        assertEquals(
            NavExperimentConfig(NavSignalMode.TRACK_AND_FOCUS, MusicOutputChannel.ASSISTANT),
            mutablePreferencesOf(
                NavExpSignalModeKey to "TRACK_AND_FOCUS",
                NavExpMusicChannelKey to "ASSISTANT",
            ).toNavExperimentConfig(),
        )
        // 모르는 값(이전/이후 버전)은 기본값
        assertEquals(
            NavExperimentConfig(),
            mutablePreferencesOf(NavExpSignalModeKey to "BOGUS", NavExpMusicChannelKey to "").toNavExperimentConfig(),
        )
    }
}
