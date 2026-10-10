/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import com.metrolist.music.playback.NavCompState
import com.metrolist.music.playback.NavExperimentState
import com.metrolist.music.playback.hasOwnMarker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.sin

/**
 * 티맵 보정 맞추기 신호. 티맵과 똑같이 내비 안내 usage + CONTENT_TYPE_MUSIC 으로, 신호마다
 * 포커스(GAIN_TRANSIENT_MAY_DUCK) 요청 → 재생 → 정지 → 포커스 반납을 되풀이한다.
 *
 * 신호는 실제 감시기 → NavGainController → player.volume 경로를 그대로 거치므로, 맞추기는 운행 때와
 * 같은 코드를 시험한다. ① 무음은 소리 없는 내비 신호만으로 차가 음악을 줄이는지(줄이는 깊이)를,
 * ② 경고음은 티맵 과속 경고와 같은 간격의 연속음을 들려준다.
 *
 * 묻힘 없애기 실험 카드의 「티맵식 경고음 시험」도 ② 를 그대로 쓴다(experiment=true). 그때는 상시 내비 신호·
 * 내비 채널 음악처럼 우리 표식이 붙은 내비 플레이어가 함께 있으므로, 표식 없는 내비 소리만 티맵으로 본다.
 *
 * 자체 스레드에서 돌고, 멈춤 요청은 50 ms 안에 반영된다. 어떤 경로로 끝나든 트랙 해제·포커스 반납·
 * 「비교」 해제를 한다.
 */
object NavProbe {
    enum class Kind(val label: String) {
        SILENT("무음"),
        BEEPS("경고음"),
    }

    data class State(
        val running: Boolean = false,
        val kind: Kind? = null,
        val inSignal: Boolean = false,
        val cycle: Int = 0,
        val message: String = "",
        /** 묻힘 없애기 실험 카드가 시작한 「티맵식 경고음 시험」인지(아니면 티맵 보정 맞추기). */
        val experiment: Boolean = false,
    )

    /** 지금 재생 중인 내비 안내 usage 플레이어 수. marked 는 그중 우리 표식(ALLOW_CAPTURE_BY_NONE)이 붙은 것. */
    internal data class NavPlayers(
        val all: Int,
        val marked: Int,
    )

    /** 신호 길이 목록과, 각 신호 뒤에 쉬는 시간(마지막은 한 바퀴 끝의 휴식). */
    internal data class Schedule(
        val signalMs: List<Long>,
        val gapAfterMs: List<Long>,
    ) {
        val restMs: Long
            get() = gapAfterMs.last()
    }

    const val MSG_STOPPED = "멈췄습니다"
    const val MSG_LEFT_SCREEN = "화면을 벗어나 신호를 멈췄습니다"
    const val MSG_SURROUND_OFF = "서라운드가 '끔'으로 표시돼 있어 맞출 수 없습니다"
    private const val MSG_NOT_PLAYING = "음악을 먼저 재생하세요"
    private const val MSG_NAV_BUSY = "티맵 소리가 나고 있어 시작할 수 없습니다. 경로 안내를 끄고 다시 시도하세요"
    private const val MSG_EXPERIMENT_ACTIVE = "묻힘 없애기 실험 중에는 맞출 수 없습니다. 실험을 모두 기본값으로 돌려 주세요"
    private const val MSG_NAV_INTRUDED = "티맵 소리가 끼어들어 멈췄습니다"
    private const val MSG_TIMEOUT = "3분이 지나 신호를 멈췄습니다"
    private const val MSG_FOCUS_LOST = "다른 소리가 오디오 우선권을 가져가 멈췄습니다"

    private const val SAMPLE_RATE = 48_000
    private const val BEEP_AMPLITUDE = 0.2 // -14 dBFS
    private const val BEEP_FADE_MS = 10

    // stop() 은 정적 트랙을 즉시 끊으므로(남은 버퍼를 흘려보내지 않음) 음은 창 끝보다 일찍 끝내고 뒤는 무음으로 둔다
    private const val BEEP_TAIL_SILENCE_MS = 150
    private const val MAX_RUN_MS = 180_000L
    private const val SLICE_MS = 50L
    private const val NAV_QUIET_AFTER_STOP_MS = 400L
    private const val NAV_CHECK_INTERVAL_MS = 200L

    // 우리 트랙은 하나뿐이라 재생 중 2개 이상은 언제나 남의 소리다 — 신호 시작 직후부터 본다
    private const val NAV_CHECK_IN_SIGNAL_MS = NAV_CHECK_INTERVAL_MS

    // 티맵 정지 → 포커스 반납 지연(실차 리포트 중앙값 3 ms). 0 이면 정지 직후 반납한다.
    private const val ABANDON_LAG_MS = 0L
    private const val NAV_USAGE = "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE"
    private val usageRegex = Regex("usage=(\\S+)")

    private val stateFlow = MutableStateFlow(State())
    val state: StateFlow<State> = stateFlow.asStateFlow()

    private val lock = Any()
    private var worker: Thread? = null

    @Volatile
    private var stopRequest: String? = null

    internal fun schedule(kind: Kind): Schedule =
        when (kind) {
            Kind.SILENT -> Schedule(signalMs = listOf(2_500L), gapAfterMs = listOf(3_500L))
            // 실차 리포트의 티맵 단속 경고 간격(200/200/620/200/1180 ms)을 그대로 쓴다
            Kind.BEEPS ->
                Schedule(
                    signalMs = List(6) { 1_800L },
                    gapAfterMs = listOf(200L, 200L, 620L, 200L, 1_180L, 5_000L),
                )
        }

    /**
     * 우리 신호 말고 다른 내비 소리(티맵)가 있는지. 우리 트랙이 재생 중이면 1개까지는 우리 것,
     * 정지 뒤에는 목록에서 빠질 시간(400 ms)이 지나야 0개를 요구한다.
     */
    internal fun foreignNav(navCount: Int, ownPlaying: Boolean, msSinceOwnStop: Long): Boolean =
        when {
            ownPlaying -> navCount > 1
            msSinceOwnStop >= NAV_QUIET_AFTER_STOP_MS -> navCount > 0
            else -> false
        }

    /**
     * markedAreOurs(실험 시험)면 우리 표식이 붙은 내비 플레이어 — 이 신호, 상시 내비 신호, 내비 채널로 돌린 음악 — 를
     * 모두 빼고 남은 것이 있으면 티맵이다(티맵은 표식이 없다). 아니면(맞추기) 예전처럼 개수로 본다.
     */
    internal fun foreignNav(
        players: NavPlayers,
        ownPlaying: Boolean,
        msSinceOwnStop: Long,
        markedAreOurs: Boolean,
    ): Boolean = if (markedAreOurs) players.all - players.marked > 0 else foreignNav(players.all, ownPlaying, msSinceOwnStop)

    /** experiment=true 는 묻힘 없애기 실험의 「티맵식 경고음 시험」(서라운드 표시와 무관하게 시험할 수 있다). */
    fun start(
        context: Context,
        kind: Kind,
        experiment: Boolean = false,
    ) {
        val appContext = context.applicationContext
        synchronized(lock) {
            if (worker != null) return
            val am = appContext.getSystemService(AudioManager::class.java) ?: return
            val gateMessage =
                when {
                    !experiment && AudioDiag.surroundTag == AudioDiag.SURROUND_OFF -> MSG_SURROUND_OFF
                    !experiment && NavExperimentState.applied.value.active -> MSG_EXPERIMENT_ACTIVE
                    !AudioDiag.isMusicPlaying -> MSG_NOT_PLAYING
                    foreignNav(navPlayers(am), ownPlaying = false, msSinceOwnStop = Long.MAX_VALUE, markedAreOurs = experiment) -> MSG_NAV_BUSY
                    else -> null
                }
            if (gateMessage != null) {
                stateFlow.value = State(message = gateMessage, experiment = experiment)
                return
            }
            stopRequest = null
            stateFlow.value = State(running = true, kind = kind, cycle = 1, experiment = experiment)
            worker = Thread({ run(am, kind, experiment) }, "PTubeNavProbe").also { it.start() }
        }
    }

    fun stop(message: String) {
        synchronized(lock) {
            if (worker == null) return
            if (stopRequest == null) stopRequest = message
        }
    }

    private fun run(
        am: AudioManager,
        kind: Kind,
        experiment: Boolean,
    ) {
        val attrs =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                // 진단(AudioDiag)이 우리 신호를 가려내는 데 쓰는 공개 속성(익명 사본에도 남음). 라우팅에는 영향 없음.
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                .build()
        val focusRequest =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                // 티맵의 MAY_DUCK 요청은 AAOS 에서 우리에게 손실을 보내지 않고, 우리 플레이어의 GAIN 재요청은
                // 영구 손실(-1)로 온다. 통화 등 다른 소리가 잠시 가져간 경우(-2)만 멈춘다(메인 스레드에서 옴).
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop(MSG_FOCUS_LOST)
                }
                .build()
        val plan = schedule(kind)
        val diagLabel = if (experiment) "실험 ${kind.label}" else kind.label
        val startedAt = SystemClock.elapsedRealtime()
        var track: AudioTrack? = null
        var focusHeld = false
        var signalOn = false
        var endMessage = MSG_STOPPED

        fun now() = SystemClock.elapsedRealtime()

        /** 멈춰야 하면 이유를 돌려준다. */
        fun stopReason(): String? =
            stopRequest ?: if (now() - startedAt >= MAX_RUN_MS) MSG_TIMEOUT else null

        try {
            val audio = buildTrack(attrs, kind, plan.signalMs.max()).also { track = it }
            var cycle = 0
            run@ while (true) {
                cycle++
                for (index in plan.signalMs.indices) {
                    stopReason()?.let {
                        endMessage = it
                        break@run
                    }
                    val result = am.requestAudioFocus(focusRequest)
                    if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        endMessage = "오디오 우선권을 받지 못해 멈췄습니다(코드 $result)"
                        break@run
                    }
                    focusHeld = true
                    AudioDiag.onProbeSignal(diagLabel, on = true)
                    signalOn = true
                    stateFlow.value = State(running = true, kind = kind, inSignal = true, cycle = cycle, experiment = experiment)
                    // 정적 트랙은 stop() 전까지 STARTED 로 남으므로, 매번 처음으로 되감아 다시 튼다
                    audio.stop()
                    audio.reloadStaticData()
                    audio.play()

                    val signalStart = now()
                    var lastSignalNavCheck = 0L
                    while (now() - signalStart < plan.signalMs[index]) {
                        SystemClock.sleep(SLICE_MS)
                        stopReason()?.let {
                            endMessage = it
                            break@run
                        }
                        // 우리 트랙이 도는 동안 내내 200 ms마다 확인한다(한 번만 보면 신호 중간에 끝나는 티맵 소리를 놓친다)
                        if (now() - signalStart >= NAV_CHECK_IN_SIGNAL_MS && now() - lastSignalNavCheck >= NAV_CHECK_INTERVAL_MS) {
                            lastSignalNavCheck = now()
                            if (foreignNav(navPlayers(am), ownPlaying = true, msSinceOwnStop = 0, markedAreOurs = experiment)) {
                                endMessage = MSG_NAV_INTRUDED
                                break@run
                            }
                        }
                    }

                    audio.stop()
                    signalOn = false
                    AudioDiag.onProbeSignal(diagLabel, on = false)
                    val stoppedAt = now()
                    if (ABANDON_LAG_MS > 0) SystemClock.sleep(ABANDON_LAG_MS)
                    am.abandonAudioFocusRequest(focusRequest)
                    focusHeld = false
                    stateFlow.value = State(running = true, kind = kind, inSignal = false, cycle = cycle, experiment = experiment)

                    var lastNavCheck = 0L
                    while (now() - stoppedAt < plan.gapAfterMs[index]) {
                        SystemClock.sleep(SLICE_MS)
                        stopReason()?.let {
                            endMessage = it
                            break@run
                        }
                        val sinceStop = now() - stoppedAt
                        if (sinceStop >= NAV_QUIET_AFTER_STOP_MS && now() - lastNavCheck >= NAV_CHECK_INTERVAL_MS) {
                            lastNavCheck = now()
                            if (foreignNav(navPlayers(am), ownPlaying = false, msSinceOwnStop = sinceStop, markedAreOurs = experiment)) {
                                endMessage = MSG_NAV_INTRUDED
                                break@run
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            endMessage = "신호 오류로 멈췄습니다: ${e.javaClass.simpleName}"
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            if (signalOn) AudioDiag.onProbeSignal(diagLabel, on = false)
            if (focusHeld) runCatching { am.abandonAudioFocusRequest(focusRequest) }
            NavCompState.bypass.value = false
            AudioDiag.event("${if (experiment) "티맵식 경고음 시험" else "맞추기 신호(${kind.label})"} 끝: $endMessage")
            synchronized(lock) {
                worker = null
                stopRequest = null
                stateFlow.value = State(message = endMessage, experiment = experiment)
            }
        }
    }

    private fun navPlayers(am: AudioManager): NavPlayers =
        runCatching {
            var all = 0
            var marked = 0
            for (config in am.activePlaybackConfigurations) {
                val attrs = config.audioAttributes
                if (usageRegex.find(attrs.toString())?.groupValues?.get(1) != NAV_USAGE) continue
                all++
                if (attrs.hasOwnMarker()) marked++
            }
            NavPlayers(all, marked)
        }.getOrDefault(NavPlayers(0, 0))

    /**
     * 모노 48 kHz 16-bit 정적 트랙. 무음은 0, 경고음은 880 Hz → 660 Hz 두 음(-14 dBFS, 10 ms 페이드)이고
     * 음은 창 끝 150 ms 전에 끝난다(남은 부분은 무음이라 내비 스트림은 창 끝까지 재생 중으로 남는다).
     */
    private fun buildTrack(attrs: AudioAttributes, kind: Kind, durationMs: Long): AudioTrack {
        val samples = (SAMPLE_RATE * durationMs / 1000).toInt()
        val pcm = ShortArray(samples)
        if (kind == Kind.BEEPS) {
            val toneSamples = (samples - SAMPLE_RATE * BEEP_TAIL_SILENCE_MS / 1000).coerceAtLeast(0)
            val fade = SAMPLE_RATE * BEEP_FADE_MS / 1000
            var phase = 0.0
            for (i in 0 until toneSamples) {
                val envelope = minOf(1.0, i / fade.toDouble(), (toneSamples - i) / fade.toDouble())
                val freq = if (i < toneSamples / 2) 880.0 else 660.0
                phase += 2.0 * PI * freq / SAMPLE_RATE
                pcm[i] = (sin(phase) * envelope * BEEP_AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
            }
        }
        val track =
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
                .setBufferSizeInBytes(samples * 2)
                .build()
        track.write(pcm, 0, samples)
        return track
    }
}
