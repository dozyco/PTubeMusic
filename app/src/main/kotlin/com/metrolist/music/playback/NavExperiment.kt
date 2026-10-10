/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.media.AudioAttributes
import android.os.Build
import androidx.datastore.preferences.core.Preferences
import androidx.media3.common.C
import com.metrolist.music.constants.NavExpMusicChannelKey
import com.metrolist.music.constants.NavExpSignalModeKey
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 묻힘 없애기 실험 ①: 우리 음악이 재생되는 동안 내비 안내 usage 를 계속 켜 둔다(NavSignalKeeper).
 * 차가 "내비 채널이 쓰이기 시작할 때" 음악을 줄인다면, 계속 켜 두었을 때 티맵 소리에 따로 반응하는지 본다.
 */
enum class NavSignalMode(
    val label: String,
    val tag: String,
    val track: Boolean,
    val focus: Boolean,
) {
    OFF("끔", "신호끔", track = false, focus = false),
    SILENT_TRACK("무음 재생만", "무음재생", track = true, focus = false),
    TRACK_AND_FOCUS("무음 재생 + 우선권", "무음재생+우선권", track = true, focus = true),
    FOCUS_ONLY("우선권만", "우선권만", track = false, focus = true),
}

/** 묻힘 없애기 실험 ②: 음악 플레이어의 usage. 앱의 오디오 포커스 요청은 어느 채널이든 USAGE_MEDIA 그대로다. */
enum class MusicOutputChannel(
    val label: String,
    val optionLabel: String,
    val tag: String,
    @C.AudioUsage val usage: Int,
    /** AudioAttributes.toString() 에 찍히는 usage 이름(익명 재생 목록에서 찾을 때 쓴다). */
    val usageName: String,
) {
    MEDIA("미디어", "미디어 (기본)", "미디어", C.USAGE_MEDIA, "USAGE_MEDIA"),
    NAVIGATION("내비게이션 채널", "내비게이션 채널", "내비채널", C.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE"),
    ASSISTANT("음성 명령 채널", "음성 명령 채널", "음성채널", C.USAGE_ASSISTANT, "USAGE_ASSISTANT"),
}

data class NavExperimentConfig(
    val signal: NavSignalMode = NavSignalMode.OFF,
    val channel: MusicOutputChannel = MusicOutputChannel.MEDIA,
) {
    /** 하나라도 기본값이 아니면 실험 중이다(티맵 보정은 올리지 않고, 맞추기는 막는다). */
    val active: Boolean
        get() = signal != NavSignalMode.OFF || channel != MusicOutputChannel.MEDIA

    /** 이벤트·리포트용. 예: 「상시 신호=무음 재생만, 출력 채널=미디어」 */
    val label: String
        get() = "상시 신호=${signal.label}, 출력 채널=${channel.label}"

    /** 에피소드 머리줄·집계용 공백 없는 이름. 실험이 아니면 「끔」. */
    val tag: String
        get() = if (active) "${signal.tag}/${channel.tag}" else "끔"
}

/**
 * 음악 플레이어가 오디오 오프로드를 쓸지. 크로스페이드(볼륨 램프)와 실험 채널(내비/음성 명령)에서는 끈다 —
 * 오프로드 sink 에 다른 usage 를 걸면 Media3 가 passthrough 로 넘어가다 재생 오류로 멈출 수 있다.
 */
internal fun useOffloadFor(
    offloadPref: Boolean,
    crossfadeEnabled: Boolean,
    channel: MusicOutputChannel,
): Boolean = offloadPref && !crossfadeEnabled && channel == MusicOutputChannel.MEDIA

fun Preferences.toNavExperimentConfig(): NavExperimentConfig =
    NavExperimentConfig(
        signal = NavSignalMode.entries.firstOrNull { it.name == this[NavExpSignalModeKey] } ?: NavSignalMode.OFF,
        channel = MusicOutputChannel.entries.firstOrNull { it.name == this[NavExpMusicChannelKey] } ?: MusicOutputChannel.MEDIA,
    )

/** 실험 카드·맞추기 신호·리포트와 서비스가 함께 보는 상태(같은 프로세스). */
object NavExperimentState {
    /** MusicService 가 실제로 적용한 설정. 서비스가 없으면 기본값. */
    val applied = MutableStateFlow(NavExperimentConfig())

    /** 상시 신호가 지금 하는 일(카드·리포트 표시용). */
    val keeperStatus = MutableStateFlow(NavSignalMode.OFF.label)

    /** 상시 신호가 설정과 다르게 동작 중(음악 멈춰 쉬는 중·무음 트랙 실패·우선권 거부/잃음). 실험 답 기록에 쓴다. */
    val keeperDegraded = MutableStateFlow(false)
}

/**
 * 우리 내비 신호(맞추기 신호·상시 신호)와 실험 채널의 음악에 다는 표식(ALLOW_CAPTURE_BY_NONE). 비특권 앱이 받는
 * 익명 재생 목록에도 BY_ALL/BY_NONE 으로 남는다. 라우팅에는 영향이 없다. Android 10 미만은 구분할 수 없어 false.
 */
fun AudioAttributes.hasOwnMarker(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && allowedCapturePolicy == AudioAttributes.ALLOW_CAPTURE_BY_NONE

/**
 * 상시 신호를 언제 켜 둘지 정하는 순수 모델. 시간은 밖에서 넘겨받는다.
 *
 * 음악이 실제로 [startDelayMs] 동안 계속 소리를 내면 켜고, 재생하려는 뜻(소리 나는 중, 또는 playWhenReady 로
 * 재생을 기다리며 버퍼링하는 중)이 [stopDelayMs] 동안 계속 없으면 끈다. 그래서 곡 전환·스킵·재버퍼링으로 소리가
 * 끊긴 동안은 그 길이와 상관없이 끄지 않는다 — 다만 기다림이 [maxWaitMs] 를 넘기면(터널 등에서 망이 끊긴 채
 * 버퍼링만 계속) 그때부터 [stopDelayMs] 뒤에 끈다. 일시정지·곡 끝·오류는 곧바로 '재생 의도 없음'이다.
 *
 * 켜는 쪽을 조금 늦추는 것은 진단이 새로 나타난 우리 음악 트랙과 상시 신호 트랙을 순서로 가려내기 위해서다.
 * 방식이 바뀌면 켜져 있던 것은 곧바로 새 방식으로 바뀐다.
 */
internal class NavSignalPlan(
    val startDelayMs: Long = 300,
    val stopDelayMs: Long = 1_500,
    val maxWaitMs: Long = 30_000,
) {
    var mode = NavSignalMode.OFF
        private set
    private var playing = false // 실제로 소리가 나는 중(isPlaying) — 켜는 쪽 기준
    private var playingSince = 0L
    private var keep = false // 재생하려는 중(isPlaying 또는 재생 대기 버퍼링) — 끄는 쪽 기준
    private var keepSince = 0L
    private var on = false

    fun setMode(mode: NavSignalMode, t: Long) {
        this.mode = mode
        evaluate(t)
    }

    fun setPlaying(
        playing: Boolean,
        t: Long,
        wantsPlay: Boolean = playing,
    ) {
        if (playing != this.playing) {
            this.playing = playing
            playingSince = t
        }
        val k = playing || wantsPlay
        if (k != keep) {
            keep = k
            keepSince = t
        }
        evaluate(t)
    }

    /** 재생 의도가 끝난 시각(소리 없이 기다린 지 [maxWaitMs] 가 지난 때 포함). 아직 이어지면 null. */
    private fun keepEndsAt(): Long? =
        when {
            playing -> null
            keep -> playingSince + maxWaitMs
            else -> minOf(keepSince, playingSince + maxWaitMs)
        }

    /** 지금 켜 둬야 하는 방식(꺼야 하면 OFF). */
    fun evaluate(t: Long): NavSignalMode {
        on =
            when {
                mode == NavSignalMode.OFF -> false
                on -> keepEndsAt().let { it == null || t - it < stopDelayMs }
                else -> playing && t - playingSince >= startDelayMs
            }
        return if (on) mode else NavSignalMode.OFF
    }

    /** 다음에 다시 계산해야 하는 시각. 기다릴 것이 없으면 null. */
    fun nextWakeAt(t: Long): Long? {
        if (mode == NavSignalMode.OFF) return null
        val at =
            when {
                on -> (keepEndsAt() ?: return null) + stopDelayMs
                playing -> playingSince + startDelayMs
                else -> return null
            }
        return at.takeIf { it > t }
    }
}

/**
 * 상시 신호 방식이 바뀔 때 실제로 멈추고 시작할 부분. 바뀐 부분만 건드려, 두 무음 재생 방식 사이를 오가도
 * 무음 트랙은 끊기지 않는다(차는 내비 채널이 새로 쓰이기 시작하는 것에 반응하므로 트랙 재시작 자체가 실험을 흐린다).
 * [trackAlive] 가 false 면(전에 트랙을 만들지 못함) 트랙을 쓰는 방식 사이에서도 다시 만들어 본다.
 */
internal data class NavSignalSwitch(
    val stopTrack: Boolean,
    val abandonFocus: Boolean,
    val startTrack: Boolean,
    val requestFocus: Boolean,
) {
    companion object {
        fun between(
            old: NavSignalMode,
            new: NavSignalMode,
            trackAlive: Boolean = old.track,
        ): NavSignalSwitch =
            NavSignalSwitch(
                stopTrack = old.track && !new.track,
                abandonFocus = old.focus && !new.focus,
                startTrack = new.track && (!old.track || !trackAlive),
                requestFocus = new.focus && !old.focus,
            )
    }
}
