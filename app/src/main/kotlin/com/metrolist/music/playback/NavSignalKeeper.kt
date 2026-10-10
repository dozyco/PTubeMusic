/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 묻힘 없애기 실험의 「상시 내비 신호」. 우리 음악이 재생되는 동안 내비 안내 usage(티맵과 같은 USAGE_ASSISTANCE_
 * NAVIGATION_GUIDANCE + CONTENT_TYPE_MUSIC)로 무음 트랙을 계속 틀거나, 내비 오디오 우선권(GAIN_TRANSIENT_MAY_DUCK)을
 * 쥐고 있거나, 둘 다 한다.
 *
 * 무음 트랙은 0.5초짜리 정적 버퍼를 끝없이 되풀이하므로 쓰는 스레드가 필요 없다. 우선권을 잃어도(티맵 안내 등) 기록만
 * 하고 다시 요청하지 않으며, 음악은 절대 멈추지 않는다. 음악 쪽 오디오 포커스(USAGE_MEDIA)는 건드리지 않는다.
 * 모든 호출과 콜백은 메인 스레드다.
 */
class NavSignalKeeper(
    private val audioManager: AudioManager,
    /** 무음 트랙을 틀기 직전(true)과 멈춘 직후(false). 진단이 우리 트랙을 알아보는 데 쓴다. */
    private val onTrackChanged: (on: Boolean) -> Unit,
    private val onEvent: (String) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val plan = NavSignalPlan()
    private val wake = Runnable { update() }
    private var running = NavSignalMode.OFF
    private var track: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusState = ""
    private var released = false

    private val attrs: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .apply {
                // 진단·맞추기 신호가 우리 트랙을 가려내는 표식(NavProbe 와 같음). 라우팅에는 영향 없음.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }.build()

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change -> onFocusChange(change) }

    fun setMode(mode: NavSignalMode) {
        if (released) return
        plan.setMode(mode, now())
        update()
    }

    /**
     * [playing] 은 실제로 소리가 나는지(isPlaying, 켜는 기준), [wantsPlay] 는 재생하려는 중인지(playWhenReady 로
     * 버퍼링 중 포함, 끄는 기준). 곡 전환·재버퍼링 동안에는 끄지 않는다(NavSignalPlan).
     */
    fun setPlaying(
        playing: Boolean,
        wantsPlay: Boolean = playing,
    ) {
        if (released) return
        plan.setPlaying(playing, now(), wantsPlay)
        update()
    }

    fun release() {
        if (released) return
        released = true
        handler.removeCallbacks(wake)
        if (running != NavSignalMode.OFF) {
            stopTrack()
            abandonFocus()
            onEvent("상시 신호 멈춤: 음악 서비스 종료")
        }
        running = NavSignalMode.OFF
        NavExperimentState.keeperStatus.value = "멈춤(음악 서비스 꺼짐)"
        NavExperimentState.keeperDegraded.value = false
    }

    private fun now() = SystemClock.uptimeMillis()

    private fun update() {
        if (released) return
        val t = now()
        val want = plan.evaluate(t)
        if (want != running) {
            val old = running
            running = want
            // 바뀐 부분만 멈춘다(두 무음 재생 방식 사이를 오가도 트랙은 끊기지 않게)
            val switch = NavSignalSwitch.between(old, want, trackAlive = track != null)
            if (switch.stopTrack) stopTrack()
            if (switch.abandonFocus) abandonFocus()
            onEvent(
                when {
                    old == NavSignalMode.OFF -> "상시 신호 시작: ${want.label}"
                    want == NavSignalMode.OFF ->
                        "상시 신호 멈춤: " + if (plan.mode == NavSignalMode.OFF) "끔으로 바뀜" else "음악이 멈춤"
                    else -> "상시 신호 방식 바뀜: ${old.label} → ${want.label}"
                },
            )
            if (switch.startTrack) startTrack()
            if (switch.requestFocus) requestFocus()
        }
        handler.removeCallbacks(wake)
        plan.nextWakeAt(t)?.let { handler.postAtTime(wake, it) }
        publish()
    }

    private fun stopTrack() {
        track?.let { t ->
            runCatching { t.stop() }
            runCatching { t.release() }
            track = null
            onTrackChanged(false)
        }
    }

    private fun abandonFocus() {
        focusRequest?.let { request ->
            runCatching { audioManager.abandonAudioFocusRequest(request) }
            focusRequest = null
            focusState = ""
        }
    }

    private fun startTrack() {
        val t =
            runCatching { buildSilentTrack() }.getOrElse {
                onEvent("상시 신호: 무음 트랙을 만들지 못함 (${it.javaClass.simpleName})")
                return
            }
        // 진단에 먼저 알려야 곧 나타날 내비 트랙을 우리 것으로 본다
        onTrackChanged(true)
        runCatching { t.play() }
            .onSuccess { track = t }
            .onFailure {
                runCatching { t.release() }
                onTrackChanged(false)
                onEvent("상시 신호: 무음 트랙 재생 실패 (${it.javaClass.simpleName})")
            }
    }

    /** 모노 48 kHz 16-bit 0.5초 무음 정적 버퍼를 끝없이 되풀이하는 트랙. */
    private fun buildSilentTrack(): AudioTrack {
        val frames = SAMPLE_RATE / 2
        val t =
            AudioTrack
                .Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                ).setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 2)
                .build()
        try {
            val written = t.write(ShortArray(frames), 0, frames)
            check(written == frames && t.state == AudioTrack.STATE_INITIALIZED) { "write=$written state=${t.state}" }
            check(t.setLoopPoints(0, frames, -1) == AudioTrack.SUCCESS) { "setLoopPoints" }
        } catch (e: Exception) {
            t.release()
            throw e
        }
        return t
    }

    private fun requestFocus() {
        val request =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener, handler)
                .build()
        focusRequest = request
        val result = runCatching { audioManager.requestAudioFocus(request) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusState = if (granted) FOCUS_HELD else "거부됨(코드 $result)"
        onEvent("상시 신호: 내비 우선권 요청 → ${if (granted) "승인" else "거부(코드 $result)"}")
    }

    private fun onFocusChange(change: Int) {
        if (released || focusRequest == null) return
        focusState =
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
                -> FOCUS_HELD

                AudioManager.AUDIOFOCUS_LOSS -> "잃음(LOSS -1)"
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "잠시 잃음(-2)"
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "잠시 잃음(CAN_DUCK -3)"
                else -> "코드 $change"
            }
        // 티맵과 우선권을 다투지 않는다 — 다시 요청하지 않고, 음악은 그대로 둔다(음악을 멈췄다 켜면 새로 요청)
        onEvent("상시 신호: 내비 우선권 $focusState (코드 $change) — 음악은 그대로")
        publish()
    }

    private fun publish() {
        NavExperimentState.keeperStatus.value =
            when {
                plan.mode == NavSignalMode.OFF -> NavSignalMode.OFF.label
                running == NavSignalMode.OFF -> "${plan.mode.label} — 음악이 멈춰 있어 쉬는 중"
                else ->
                    "${running.label} — " +
                        listOfNotNull(
                            if (running.track) (if (track != null) "무음 트랙 재생 중" else "무음 트랙 실패") else null,
                            if (running.focus) "내비 우선권 $focusState" else null,
                        ).joinToString(" · ")
            }
        // 설정과 실제 동작이 다른지(쉬는 중·무음 트랙 실패·우선권 거부/잃음) — 실험 답에 함께 남긴다
        NavExperimentState.keeperDegraded.value =
            plan.mode != NavSignalMode.OFF &&
            (running == NavSignalMode.OFF || (running.track && track == null) || (running.focus && focusState != FOCUS_HELD))
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val FOCUS_HELD = "보유"
    }
}
