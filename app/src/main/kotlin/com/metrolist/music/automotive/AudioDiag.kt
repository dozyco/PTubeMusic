/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import com.metrolist.music.BuildConfig
import com.metrolist.music.playback.MusicOutputChannel
import com.metrolist.music.playback.NavExperimentConfig
import com.metrolist.music.playback.NavExperimentState
import com.metrolist.music.playback.hasOwnMarker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import kotlin.math.log10

/**
 * 차량 경고음·안내음이 나올 때 음악이 작아지는 원인을 가리기 위한 오디오 진단 기록기.
 *
 * 경고음 한 번(덕킹 에피소드)마다 "그 순간 Android 에 무슨 신호가 있었고, 앱 출력 게인이
 * 실제로 변했는가"를 남긴다. 판정 기준:
 *  - A: Android 쪽 신호 없음 + 앱 게인 그대로 → 차량(앰프/DSP) 내부에서 줄임. 앱은 감지 불가.
 *  - B: 다른 Android 플레이어(내비 안내, 경고음 usage)가 재생 중
 *       → 차량이 Android 덕킹 신호로 음악을 낮추는 경로. 앱이 감지할 수 있어 보상 후보.
 *  - C: 포커스 CAN_DUCK(-3) 수신 → 기존 보상 기능이 동작하는 경로.
 *  - D: 포커스 일시 손실(-2)/손실(-1) → 덕킹이 아니라 일시정지 경로.
 *  - E: 앱 출력 게인 자체가 줄어듦 → 앱 쪽 원인.
 *  - T: 앱이 직접 낸 맞추기 신호(NavProbe).
 *
 * 우리 소리(맞추기 신호, 묻힘 없애기 실험의 상시 내비 신호, 내비/음성 채널로 돌린 음악)는 표식을 달고 나오며
 * OwnPlayerClassifier 가 '다른 소리'와 가른다. 실험 중에도 티맵 소리는 그대로 '다른 소리'로 남는다.
 *
 * 앱 PCM 레벨은 곡 내용에 따라 수 dB씩 흔들리므로 판정은 절대 레벨이 아니라 앱이 적용한
 * 게인(프로세서/enhancer 게인 + 메인 플레이어의 기본 volume + 티맵 보정의 쉬는 레벨)으로 한다.
 * 티맵 보정이 내비 소리 동안 올리는 몫(boost)은 게인에 넣지 않고 구간 이벤트로만 남긴다. 곡 전환이나 볼륨 조작으로
 * 게인이 바뀐 구간은 E 판정을 보류한다. 차량이 실제로 몇 dB 줄였는지는 앱 안에서 측정할 수
 * 없다(HAL/앰프 이후 출력을 볼 공개 API가 없음) — 외부 소음계 앱으로 잰다.
 *
 * 상태 변경은 전용 스레드 하나에서 처리한다. 사이드로드 앱의 일반 권한만 쓴다.
 */
@OptIn(UnstableApi::class)
object AudioDiag {
    private const val PREFS = "audio_diag"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SURROUND = "surround_tag"
    private const val KEY_CALIB_ANSWERS = "calib_answers"
    private const val KEY_CALIB_FINGERPRINT = "calib_fingerprint"
    private const val MAX_CALIB_ANSWERS = 20
    private const val KEY_EXP_ANSWERS = "exp_answers"
    private const val MAX_EXP_ANSWERS = 30

    private const val MAX_EVENTS = 3000
    private const val MAX_EPISODES = 200
    private const val LEVEL_FRAMES = 1200 // 10 Hz × 120초
    private const val HANG_MS = 1_500L
    private const val MAX_EPISODE_MS = 60_000L
    private const val BASELINE_MS = 3_000L
    private const val MARKER_LOOKBACK_MS = 30_000L
    private const val MARKER_CLASSIFY_MS = 10_000L
    private const val SIGNAL_KEEP_MS = 120_000L
    private const val CHECK_INTERVAL_MS = 250L
    private const val FILE_LIMIT_BYTES = 1_000_000L
    private const val GAIN_DROP_THRESHOLD_DB = 1.0f

    val SURROUND_TAGS = listOf("미지정", "끔", "낮음", "표준", "높음")
    const val SURROUND_OFF = "끔"

    private val MEDIA_USAGE_NAMES = setOf("USAGE_MEDIA", "USAGE_GAME", "USAGE_UNKNOWN")

    @Volatile
    var enabled: Boolean = false
        private set
    private val enabledState = MutableStateFlow(false)
    val enabledFlow: StateFlow<Boolean> = enabledState.asStateFlow()

    // 사용자가 표시한 차량 서라운드 설정. 진단 기록이 꺼져 있어도 init 에서 읽어 둔다(티맵 보정이 '끔'이면 올리지 않음).
    private val surroundState = MutableStateFlow(SURROUND_TAGS.first())
    val surroundTagFlow: StateFlow<String> = surroundState.asStateFlow()
    val surroundTag: String
        get() = surroundState.value

    // 티맵 보정 설정(MusicService 가 알려 줌). 에피소드마다 기록해 설정별 효과를 비교한다.
    // navCompTag 는 공백 없는 짧은 이름(에피소드 머리줄·집계용), navCompLabel 은 전체 설명.
    @Volatile
    private var navCompTag: String = "끔"

    @Volatile
    private var navCompLabel: String = "끔"

    // 묻힘 없애기 실험 설정(MusicService 가 알려 줌). experimentTag 는 공백 없는 짧은 이름(에피소드 머리줄·집계용).
    @Volatile
    private var experimentTag: String = NavExperimentConfig().tag

    @Volatile
    private var experimentLabel: String = NavExperimentConfig().label

    // 실험 카드가 마지막으로 확인한 우리 음악의 출력 장치(리포트용)
    @Volatile
    private var lastMusicOutput: String = "(확인 안 함)"

    private lateinit var appContext: Context
    private var handler: Handler? = null
    private var audioManager: AudioManager? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var car: AudioDiagCar? = null
    private var callbacksRegistered = false

    private val lock = Any()
    private val events = ArrayDeque<String>()
    private val episodes = ArrayDeque<String>()
    private val focusCounts = sortedMapOf<Int, Int>()
    private var snapshot: String = "(아직 없음)"

    // ── 아래는 진단 스레드에서만 접근 ─────────────────────────────────────
    private val frameTime = LongArray(LEVEL_FRAMES)
    private val frameGainDb = FloatArray(LEVEL_FRAMES)
    private val framePostDb = FloatArray(LEVEL_FRAMES)
    private var frameHead = 0
    private var frameCount = 0

    private class OtherPlayer(
        val usage: String,
        val content: String,
        val since: Long,
        val device: String,
        val own: OwnPlayerClassifier.Kind?,
    ) {
        val self: Boolean
            get() = own != null
    }

    private val otherPlayers = HashMap<String, OtherPlayer>()
    private val ownPlayers = OwnPlayerClassifier()
    private var mediaPlayerCount = 0
    private var transientFocusLoss = false
    private var probeSignalOn = false
    private var compensationOn = false
    private var lastGainLogged: String? = null
    private var lastNonDuckGainMb: Int? = null
    private var lastNonDuckChangeAt = Long.MIN_VALUE
    private var episodeSeq = 0
    private var lastClosedId = 0
    private var lastClosedAt = Long.MIN_VALUE

    /** 판정 근거가 되는 신호. endTime 이 null 이면 아직 진행 중. */
    private class Signal(
        val time: Long,
        val description: String,
        val focusCode: Int?,
        val usage: String?,
        val key: String?,
    ) {
        var endTime: Long? = null
    }

    private val signals = ArrayDeque<Signal>()

    private class Episode(
        val id: Int,
        val start: Long,
        val startWall: Long,
        val baselineGainDb: Float?,
        val streamVolumeBefore: String,
        // 열릴 때의 실험 설정(머리줄·집계는 소리가 난 때 기준)
        val experimentTag: String,
    ) {
        val triggers = LinkedHashSet<String>()
        val focusCodes = mutableListOf<Int>()
        val usages = LinkedHashSet<String>()
        var markers = 0
        var selfTest = false
        var yielded = false
        var wasPlaying = false
        var compensationApplied = false
        var nonDuckGainChange = false
        var lastActive = start
        var minGainDb = Float.POSITIVE_INFINITY
        var maxGainDb = Float.NEGATIVE_INFINITY
        var frames = 0
    }

    private var episode: Episode? = null

    // 메인 스레드·오디오 스레드에서 갱신되는 현재값
    @Volatile
    private var playerVolume = 1f

    @Volatile
    private var enhancerGainMb = 0

    // 티맵 보정의 쉬는 레벨(-H 또는 0 dB). 올림(boost)은 빼고 이것만 프레임 게인에 더해, 켜기·깊이 변경으로 앱이 줄인 것을 E 로 판정한다.
    @Volatile
    private var navRestDb = 0f

    @Volatile
    private var crossfading = false

    // 메인 플레이어가 실제로 소리를 내는 중인지. 레벨 프레임 유무와 별개로 "재생 안 함"을 가른다
    // (크로스페이드·오프로드 중에는 재생 중이어도 프레임이 없다).
    @Volatile
    private var playing = false

    @Volatile
    private var offloadActual: Boolean? = null

    @Volatile
    private var trackInfo: String = "?"

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileStampFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    // ── 초기화 ──────────────────────────────────────────────────────────

    /**
     * 프로세스당 한 번 초기화하고, 이후 호출(서비스가 같은 프로세스에서 다시 만들어진 경우 등)에서는
     * 꺼져 있던 시스템 콜백을 다시 등록한다.
     */
    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) {
            post { if (enabled) startWatching() }
            return
        }
        appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = prefs.getBoolean(KEY_ENABLED, true)
        enabledState.value = enabled
        surroundState.value = prefs.getString(KEY_SURROUND, null)?.takeIf { it in SURROUND_TAGS } ?: SURROUND_TAGS.first()
        audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val thread = HandlerThread("PTubeAudioDiag").apply { start() }
        handler = Handler(thread.looper)
        post {
            loadPersisted()
            if (enabled) startWatching()
        }
    }

    /** 서비스 종료 시 열린 에피소드를 저장하고, 서비스에 딸린 상태를 초기화한 뒤 시스템 콜백을 해제한다. */
    fun stopWatching() {
        crossfading = false
        playing = false
        post {
            closeEpisode(SystemClock.elapsedRealtime())
            compensationOn = false
            transientFocusLoss = false
            unregisterCallbacks()
        }
    }

    fun setEnabled(value: Boolean) {
        if (!::appContext.isInitialized) return
        enabled = value
        enabledState.value = value
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
        post {
            if (value) {
                record("진단 켜짐")
                startWatching()
            } else {
                closeEpisode(SystemClock.elapsedRealtime())
                record("진단 꺼짐")
                unregisterCallbacks()
            }
        }
    }

    fun setSurroundTag(tag: String) {
        if (!::appContext.isInitialized || tag !in SURROUND_TAGS) return
        surroundState.value = tag
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SURROUND, tag).apply()
        post {
            record("서라운드 설정 표시: $tag")
            takeSnapshot()
        }
    }

    private fun startWatching() {
        if (callbacksRegistered) return
        val am = audioManager ?: return
        val h = handler ?: return
        // 감시가 꺼져 있던 동안 남은 에피소드는 신호가 비어 있어 판정이 틀리므로 버린다
        episode = null
        callbacksRegistered = true

        val cb =
            object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                    onPlaybackConfigs(configs)
                }
            }
        playbackCallback = cb
        runCatching { am.registerAudioPlaybackCallback(cb, h) }
            .onFailure { record("재생 감시 등록 실패: ${it.message}") }
        runCatching { onPlaybackConfigs(am.activePlaybackConfigurations) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode -> post { record("오디오 모드: ${modeName(mode)}") } }
            modeListener = listener
            runCatching { am.addOnModeChangedListener({ h.post(it) }, listener) }
        }

        if (car == null && AudioDiagCar.isSupported(appContext)) {
            car = runCatching { AudioDiagCar(appContext) { message -> post { record(message) } }.also { it.start() } }
                .onFailure { record("차량 API 사용 불가: ${it.javaClass.simpleName}") }
                .getOrNull()
        }
        takeSnapshot()
        scheduleCheck()
    }

    private fun unregisterCallbacks() {
        val am = audioManager ?: return
        playbackCallback?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
        playbackCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeListener?.let { runCatching { am.removeOnModeChangedListener(it) } }
        }
        modeListener = null
        car?.stop()
        car = null
        otherPlayers.clear()
        callbacksRegistered = false
    }

    // ── 외부 입력(MusicService, 오디오 프로세서) ───────────────────────────
    // 상태 추적은 진단이 꺼져 있어도 계속하고, 기록만 켜져 있을 때 한다.

    fun onFocusChange(code: Int, state: String) {
        val now = SystemClock.elapsedRealtime()
        post {
            transientFocusLoss =
                code == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || code == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
            if (code > 0) endFocusSignals(now)
            if (!enabled) return@post
            synchronized(lock) { focusCounts[code] = (focusCounts[code] ?: 0) + 1 }
            record("포커스 변경 ${focusName(code)} | $state")
            if (code < 0) {
                addSignal(Signal(now, "포커스 ${focusName(code)}", code, null, null))
                if (callbacksRegistered) openEpisode(now, "포커스 ${focusName(code)}").focusCodes += code
            }
        }
    }

    fun onFocusRequest(result: Int) {
        val now = SystemClock.elapsedRealtime()
        val name =
            when (result) {
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "승인"
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "지연"
                AudioManager.AUDIOFOCUS_REQUEST_FAILED -> "거부"
                else -> "코드 $result"
            }
        post {
            // 사용자가 직접 재생해 포커스를 다시 얻으면 GAIN 콜백이 오지 않으므로 여기서 손실 상태를 푼다
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                transientFocusLoss = false
                endFocusSignals(now)
            }
            if (enabled) record("포커스 요청 결과: $name")
        }
    }

    /**
     * 티맵 보정이 쉬는 레벨에서 처음 올라갈 때(active=true)와 다시 쉬는 레벨로 돌아왔을 때(false).
     * 램프 단계는 남기지 않는다(구간 요약은 NavGainController 가 event 로 남김).
     */
    fun onNavComp(active: Boolean, depthDb: Int) {
        post {
            compensationOn = active
            if (!enabled) return@post
            record(if (active) "티맵 보정 켬 (+$depthDb dB 여유분 사용)" else "티맵 보정 쉬는 레벨 복귀")
            if (active) episode?.compensationApplied = true
        }
    }

    /** 실제 오디오 경로에 적용된 총 게인(정규화+기본 부스트). 바뀌면 곡 전환 등 덕킹과 무관한 변화로 보고 E 판정을 보류한다. */
    fun onGainApplied(totalMb: Int, viaEnhancer: Boolean) {
        enhancerGainMb = if (viaEnhancer) totalMb else 0
        val now = SystemClock.elapsedRealtime()
        val path = if (viaEnhancer) "LoudnessEnhancer(오프로드 설정)" else "프로세서"
        val line = "앱 게인 적용: ${formatDb(totalMb / 100f)} dB ($path)"
        post {
            val nonDuck = totalMb
            if (lastNonDuckGainMb != null && lastNonDuckGainMb != nonDuck) markNonDuckGainChange(now)
            lastNonDuckGainMb = nonDuck
            if (enabled && line != lastGainLogged) {
                lastGainLogged = line
                record(line)
            }
        }
    }

    /** 메인 플레이어의 volume (사용자 슬라이더, 음소거, 수면 타이머 등). MusicService 가 메인 플레이어 기준으로만 알린다. */
    fun setPlayerVolume(volume: Float) {
        if (volume == playerVolume) return
        playerVolume = volume
        val now = SystemClock.elapsedRealtime()
        post {
            markNonDuckGainChange(now)
            if (enabled) record("플레이어 볼륨: ${"%.2f".format(Locale.US, volume)} (${formatDb(volumeDb(volume))} dB)")
        }
    }

    fun setPlaying(value: Boolean) {
        playing = value
    }

    /** 메인 플레이어가 지금 소리를 내는 중인지(진단 기록이 꺼져 있어도 추적한다). */
    val isMusicPlaying: Boolean
        get() = playing

    /** label 은 전체 설명(이벤트·리포트), tag 는 공백 없는 짧은 이름(에피소드 머리줄·집계). */
    fun setNavCompConfig(label: String, tag: String) {
        navCompTag = tag
        if (label == navCompLabel) return
        navCompLabel = label
        event("티맵 보정 설정: $label")
    }

    /** 티맵 보정의 쉬는 레벨(dB). MusicService 가 설정을 반영할 때마다 알린다. */
    fun setNavCompRest(db: Float) {
        if (db == navRestDb) return
        val old = navRestDb
        navRestDb = db
        event("티맵 보정 쉬는 레벨: ${formatDb(old)} → ${formatDb(db)} dB")
    }

    /** 맞추기 신호(NavProbe)가 나기 시작하거나(on) 멈췄을 때. 그동안의 내비 usage 소리는 우리 신호로 본다. */
    fun onProbeSignal(label: String, on: Boolean) {
        val now = SystemClock.elapsedRealtime()
        post {
            probeSignalOn = on
            ownPlayers.announce(OwnPlayerClassifier.Kind.PROBE, on, now)
            if (!enabled) return@post
            if (on) {
                record("맞추기 신호 시작: $label")
                if (callbacksRegistered) openEpisode(now, "맞추기 신호($label)").selfTest = true
            } else {
                record("맞추기 신호 끝: $label")
            }
        }
    }

    /** 상시 내비 신호(NavSignalKeeper)의 무음 트랙을 틀기 직전(on)과 멈춘 직후. 그 트랙은 우리 소리로 본다. */
    fun onKeeperTrack(on: Boolean) {
        val now = SystemClock.elapsedRealtime()
        post { ownPlayers.announce(OwnPlayerClassifier.Kind.KEEPER, on, now) }
    }

    /**
     * 음악 출력 채널(실험). 미디어가 아니면 그 usage 의 표식 붙은 플레이어를 우리 음악으로 본다. 플레이어의 속성을
     * 바꾸기 전에 불러야 새 오디오 트랙이 나타날 때 이미 알고 있다.
     */
    fun setMusicChannel(channel: MusicOutputChannel) {
        val usage = channel.usageName.takeIf { channel != MusicOutputChannel.MEDIA }
        post { ownPlayers.musicUsage = usage }
    }

    /** 묻힘 없애기 실험 설정. label 은 이벤트·리포트, tag 는 에피소드 머리줄·집계. */
    fun setExperiment(label: String, tag: String) {
        experimentTag = tag
        if (label == experimentLabel) return
        experimentLabel = label
        event("실험: $label")
    }

    /** 실험 카드가 확인한 우리 음악의 실제 출력 장치. 바뀔 때만 이벤트로 남긴다. */
    fun onMusicOutput(device: String, channelLabel: String) {
        val line = "$device (채널=$channelLabel)"
        if (line == lastMusicOutput) return
        lastMusicOutput = line
        event("실험: 지금 음악 출력 = $line")
    }

    /**
     * 지금 우리 음악이 나가는 장치(실험 카드용, 아무 스레드). 고른 채널의 usage 로 재생 중인 플레이어 — 미디어면 표식
     * 없는 것, 아니면 표식 붙은 것(같은 채널의 상시 신호도 같은 장치로 나간다) — 의 장치 주소. 없으면 null.
     */
    fun musicOutputDevices(channel: MusicOutputChannel): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "확인 불가(Android 11 미만)"
        val am = audioManager ?: return null
        val configs = runCatching { am.activePlaybackConfigurations }.getOrNull() ?: return null
        val wantMarked = channel != MusicOutputChannel.MEDIA
        return configs
            .filter {
                val attrs = it.audioAttributes
                usageRegex.find(attrs.toString())?.groupValues?.get(1) == channel.usageName && attrs.hasOwnMarker() == wantMarked
            }.mapNotNull { config -> runCatching { config.audioDeviceInfo }.getOrNull() }
            .map { device -> device.address.ifEmpty { deviceName(device) } }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
    }

    /** 실험 질문에 답함. 최근 답 30개를 리포트의 [묻힘 없애기 실험]에 남긴다. */
    fun onExperimentAnswer(question: String, answer: String, stateLabel: String) {
        if (!::appContext.isInitialized) return
        val line = "${SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())} $question → $answer ($stateLabel)"
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(lock) {
            val answers = (storedLines(prefs, KEY_EXP_ANSWERS) + line).takeLast(MAX_EXP_ANSWERS)
            prefs.edit().putString(KEY_EXP_ANSWERS, answers.joinToString("\n")).apply()
        }
        event("실험 답: $question → $answer ($stateLabel)")
    }

    /** 맞추기 질문에 답함. 최근 답 20개와 그때의 차량 소프트웨어 지문을 리포트 머리에 남긴다. */
    fun onCalibrationAnswer(question: String, answer: String, cfgLabel: String) {
        if (!::appContext.isInitialized) return
        val line = "${SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())} $question → $answer ($cfgLabel)"
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(lock) {
            val answers =
                (storedLines(prefs, KEY_CALIB_ANSWERS) + line).takeLast(MAX_CALIB_ANSWERS)
            prefs
                .edit()
                .putString(KEY_CALIB_ANSWERS, answers.joinToString("\n"))
                .putString(KEY_CALIB_FINGERPRINT, Build.FINGERPRINT)
                .apply()
        }
        event("맞추기 답: $question → $answer ($cfgLabel)")
    }

    private fun storedLines(prefs: SharedPreferences, key: String): List<String> =
        prefs.getString(key, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()

    /** 덕킹 회피 모드에서 -2 를 받고도 멈추지 않고 포커스만 양보함. */
    fun onYield() {
        post {
            if (!enabled) return@post
            record("덕킹 회피: 포커스만 양보하고 재생 유지")
            episode?.yielded = true
        }
    }

    /** 양보하던 중 끼어들기·안내음 미확인으로 실제로 일시정지함 — 이 에피소드는 회피(R)가 아니라 D 다. */
    fun onYieldAborted(reason: String) {
        post {
            if (!enabled) return@post
            record("덕킹 회피 중단: $reason → 일시정지")
            episode?.let {
                it.yielded = false
                it.triggers += "회피 중단($reason)"
            }
        }
    }

    /** 크로스페이드 동안에는 두 플레이어가 섞여 게인 판정이 무의미하므로 레벨 프레임을 버린다. */
    fun setCrossfading(active: Boolean) {
        crossfading = active
        event(if (active) "크로스페이드 시작 (레벨 측정 제외)" else "크로스페이드 끝")
    }

    fun onDeviceVolume(volume: Int, muted: Boolean) = event("기기 볼륨 변경: $volume${if (muted) " (음소거)" else ""} | ${streamVolume()}")

    fun event(message: String) {
        if (!enabled) return
        post { record(message) }
    }

    /** 오디오 프로세서가 100 ms마다 호출한다(오디오 스레드). gainMb 는 프로세서가 실제로 적용한 게인. */
    fun onLevelFrame(preDb: Float, postDb: Float, gainMb: Int) {
        if (crossfading) return
        val now = SystemClock.elapsedRealtime()
        val gainDb = (gainMb + enhancerGainMb) / 100f + volumeDb(playerVolume) + navRestDb
        post { pushFrame(now, gainDb, postDb) }
    }

    /** 사용자가 "방금 소리가 줄었다"고 표시. 방금 닫힌 에피소드가 있으면 그쪽에 붙이고, 없으면 직전 구간을 소급 판정한다. */
    fun mark(source: String) {
        if (!enabled) return
        val now = SystemClock.elapsedRealtime()
        post {
            record("마커: 소리 줄어듦 ($source)")
            val ep = episode
            when {
                ep != null -> {
                    ep.markers++
                    ep.triggers += "마커"
                }

                lastClosedId != 0 && now - lastClosedAt <= MARKER_LOOKBACK_MS && signals.none { it.time > lastClosedAt } -> {
                    val text = "#$lastClosedId 에 마커 추가 — 그 에피소드가 끝나고 ${(now - lastClosedAt) / 1000}초 뒤 '줄어듦' 표시 ($source)"
                    synchronized(lock) {
                        episodes.addLast(text)
                        while (episodes.size > MAX_EPISODES) episodes.removeFirst()
                    }
                    record(text)
                    appendFile(episodeFile(), "$text\n\n")
                }

                else -> writeRetroEpisode(now, source)
            }
        }
    }

    val analyticsListener: AnalyticsListener =
        object : AnalyticsListener {
            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig,
            ) {
                offloadActual = audioTrackConfig.offload
                val bytesPerFrame = Integer.bitCount(audioTrackConfig.channelConfig) * bytesPerSample(audioTrackConfig.encoding)
                val bufferMs =
                    if (bytesPerFrame > 0 && audioTrackConfig.sampleRate > 0) {
                        audioTrackConfig.bufferSize * 1000L / (bytesPerFrame.toLong() * audioTrackConfig.sampleRate)
                    } else {
                        -1L
                    }
                trackInfo =
                    "rate=${audioTrackConfig.sampleRate} enc=${audioTrackConfig.encoding} " +
                    "ch=0x${Integer.toHexString(audioTrackConfig.channelConfig)} buffer=${audioTrackConfig.bufferSize}B(~${bufferMs}ms) " +
                    "offload=${audioTrackConfig.offload}"
                event("AudioTrack 생성: $trackInfo")
            }

            override fun onAudioTrackReleased(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig,
            ) {
                event("AudioTrack 해제")
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                event("오디오 언더런 (버퍼 ${bufferSizeMs}ms, 마지막 공급 후 ${elapsedSinceLastFeedMs}ms)")
            }
        }

    // ── 다른 플레이어 감시 ────────────────────────────────────────────────

    private val piidRegex = Regex("piid:(\\d+)")
    private val usageRegex = Regex("usage=(\\S+)")
    private val contentRegex = Regex("content=(\\S+)")

    private fun onPlaybackConfigs(configs: List<AudioPlaybackConfiguration>) {
        val now = SystemClock.elapsedRealtime()
        val seen = HashMap<String, OtherPlayer>()
        var media = 0
        // 이미 우리 것으로 잡힌 플레이어(종류별). 켜져 있다고 알려진 개수를 넘는 새 플레이어는 티맵 등 남의 소리다
        val claimed = HashMap<OwnPlayerClassifier.Kind, Int>()
        configs.forEach { c ->
            piidRegex.find(c.toString())?.groupValues?.get(1)?.let { otherPlayers[it]?.own }?.let { claimed[it] = (claimed[it] ?: 0) + 1 }
        }
        configs.forEachIndexed { index, config ->
            val attrs = config.audioAttributes
            val attrText = attrs.toString()
            // 시스템 usage(SAFETY 등)는 getUsage() 가 UNKNOWN 으로 가리지만 toString() 에는 원래 이름이 남는다
            val usage = usageRegex.find(attrText)?.groupValues?.get(1)
            if (usage == null || usage in MEDIA_USAGE_NAMES) {
                media++
                return@forEachIndexed
            }
            val key = piidRegex.find(config.toString())?.groupValues?.get(1) ?: "$usage#$index"
            val content = contentRegex.find(attrText)?.groupValues?.get(1) ?: "?"
            seen[key] = otherPlayers[key] ?: run {
                val own = ownPlayers.classify(usage, hasProbeCapturePolicy(attrs), claimed, now)
                if (own != null) claimed[own] = (claimed[own] ?: 0) + 1
                OtherPlayer(usage, content, now, deviceOf(config), own)
            }
        }

        for ((key, player) in seen) {
            if (key in otherPlayers) continue
            if (player.own != null) {
                record("${player.own.label} 재생: ${player.usage}${player.device}")
                if (player.own == OwnPlayerClassifier.Kind.PROBE) episode?.triggers?.add("맞추기 신호")
                continue
            }
            record("다른 소리 시작: ${player.usage} (${player.content})${player.device}")
            addSignal(Signal(now, "다른 소리 ${player.usage}", null, player.usage, key))
            if (callbacksRegistered) openEpisode(now, "다른 소리 ${player.usage}").usages += player.usage
        }
        for ((key, player) in otherPlayers) {
            if (key in seen) continue
            record("${player.own?.label ?: "다른 소리"} 끝: ${player.usage} (${now - player.since}ms)")
            signals.lastOrNull { it.key == key && it.endTime == null }?.endTime = now
        }
        otherPlayers.clear()
        otherPlayers.putAll(seen)

        if (media != mediaPlayerCount) {
            if (media >= 2 && !crossfading) record("미디어 재생기 ${media}개 동시 활성 (다른 미디어 앱과 겹침 가능)")
            mediaPlayerCount = media
        }
    }

    // 우리 소리는 ALLOW_CAPTURE_BY_NONE 으로 튼다(익명 사본에도 BY_ALL/BY_NONE 으로 남음). BY_ALL 이면 확실히 남의 소리다.
    private fun hasProbeCapturePolicy(attrs: AudioAttributes): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            attrs.allowedCapturePolicy == AudioAttributes.ALLOW_CAPTURE_BY_NONE

    private fun deviceOf(config: AudioPlaybackConfiguration): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        val device = runCatching { config.audioDeviceInfo }.getOrNull() ?: return ""
        return " → ${deviceName(device)}"
    }

    // ── 에피소드 ─────────────────────────────────────────────────────────

    private fun openEpisode(now: Long, trigger: String): Episode {
        val existing = episode
        if (existing != null) {
            existing.triggers += trigger
            existing.lastActive = now
            return existing
        }
        val baseline = framesBetween(now - BASELINE_MS, now)
        val ep =
            Episode(
                id = ++episodeSeq,
                start = now,
                startWall = System.currentTimeMillis(),
                baselineGainDb = baseline.map { it.second }.medianOrNull(),
                streamVolumeBefore = streamVolume(),
                experimentTag = experimentTag,
            )
        ep.triggers += trigger
        ep.compensationApplied = compensationOn
        ep.wasPlaying = playing || crossfading
        // 시작 직전(기준선 구간)에 곡 전환·볼륨 조작이 있었으면 기준선 자체가 다른 게인이다
        ep.nonDuckGainChange = lastNonDuckChangeAt >= now - BASELINE_MS
        episode = ep
        return ep
    }

    private val checkRunnable = Runnable { checkEpisode() }

    private fun scheduleCheck() {
        handler?.apply {
            removeCallbacks(checkRunnable)
            postDelayed(checkRunnable, CHECK_INTERVAL_MS)
        }
    }

    private fun checkEpisode() {
        if (!callbacksRegistered) return
        val ep = episode
        if (ep != null) {
            val now = SystemClock.elapsedRealtime()
            // 상시 내비 신호·실험 채널의 음악은 계속 재생되므로 에피소드를 붙잡지 않는다
            val active = otherPlayers.values.any { !it.self } || transientFocusLoss || probeSignalOn
            if (active) ep.lastActive = now
            if (now - ep.lastActive >= HANG_MS || now - ep.start >= MAX_EPISODE_MS) {
                closeEpisode(now)
            }
        }
        pruneSignals()
        scheduleCheck()
    }

    private fun closeEpisode(now: Long) {
        val ep = episode ?: return
        episode = null
        lastClosedId = ep.id
        lastClosedAt = now
        val measured = ep.frames > 0 && ep.baselineGainDb != null
        val gainDrop = if (measured) (ep.baselineGainDb - ep.minGainDb).coerceAtLeast(0f) else null
        val verdict =
            judge(
                focusCodes = ep.focusCodes,
                usages = ep.usages,
                gainDropDb = gainDrop,
                wasPlaying = ep.wasPlaying,
                nonDuckGainChange = ep.nonDuckGainChange,
                marked = ep.markers > 0,
                selfTest = ep.selfTest,
                yielded = ep.yielded,
                compensated = ep.compensationApplied,
            )
        val text =
            buildString {
                append("#${ep.id} [${verdict.cls}${levelTag(ep.wasPlaying, measured)}] ${timeFormat.format(Date(ep.startWall))}")
                // 에피소드 도중 실험 설정이 바뀌었으면 섞인 구간으로 남긴다(집계에서도 따로 한 줄)
                val expTag = experimentTag.let { cur -> if (cur == ep.experimentTag) cur else "${ep.experimentTag}→$cur" }
                append(" (${"%.1f".format(Locale.US, (now - ep.start) / 1000f)}초) | ${contextLine(expTag)}\n")
                append("  트리거: ${ep.triggers.joinToString(", ")}")
                if (ep.markers > 0) append(" (줄어듦 표시 ${ep.markers}회)")
                append('\n')
                append("  포커스: ${if (ep.focusCodes.isEmpty()) "변화 없음" else ep.focusCodes.joinToString(" → ") { focusName(it) }}\n")
                append("  다른 소리: ${if (ep.usages.isEmpty()) "없음" else ep.usages.joinToString(", ")}\n")
                append("  앱 게인: ")
                if (measured) {
                    append(
                        "직전 ${formatDb(ep.baselineGainDb)} dB → 구간 ${formatDb(ep.minGainDb)} ~ ${formatDb(ep.maxGainDb)} dB " +
                            "(최대 감소 ${formatDb(gainDrop!!)} dB)",
                    )
                    if (ep.nonDuckGainChange) append(" — 곡 전환/볼륨 조작 포함")
                } else {
                    append(noLevelReason(ep.wasPlaying))
                }
                append(if (ep.compensationApplied) " | 보상 적용됨" else " | 보상 없음")
                append('\n')
                append("  시스템 음량: 전 ${ep.streamVolumeBefore} / 후 ${streamVolume()}\n")
                append("  판정: ${verdict.meaning}")
            }
        storeEpisode(text)
    }

    private fun writeRetroEpisode(now: Long, source: String) {
        // 이미 저장된 에피소드의 신호는 다시 세지 않되, 상한(60초)으로 닫힌 뒤에도 이어지던 신호는 포함한다.
        // 판정에는 마커 직전 10초 안에 살아 있던 신호만 쓴다.
        val shown =
            signals.filter {
                (it.time > lastClosedAt || carriedOver(it)) && (it.endTime ?: now) >= now - MARKER_LOOKBACK_MS
            }
        val recent = shown.filter { (it.endTime ?: now) >= now - MARKER_CLASSIFY_MS }
        val focusCodes = recent.mapNotNull { it.focusCode }
        val usages = recent.mapNotNull { it.usage }.toCollection(LinkedHashSet())
        val gains = framesBetween(now - MARKER_CLASSIFY_MS, now).map { it.second }.asReversed()
        val gainDrop = if (gains.isEmpty()) null else peakToTroughDrop(gains)
        val wasPlaying = gains.isNotEmpty() || playing || crossfading
        val verdict =
            judge(
                focusCodes = focusCodes,
                usages = usages,
                gainDropDb = gainDrop,
                wasPlaying = wasPlaying,
                nonDuckGainChange = lastNonDuckChangeAt >= now - MARKER_CLASSIFY_MS,
                marked = true,
                selfTest = false,
                yielded = false,
                compensated = false,
            )
        val text =
            buildString {
                append("#${++episodeSeq} [${verdict.cls}${levelTag(wasPlaying, gains.isNotEmpty())}] ${timeFormat.format(Date())} ")
                append("줄어듦 표시 기준 소급 ($source) | ${contextLine()}\n")
                append("  직전 30초 신호(참고): ")
                append(if (shown.isEmpty()) "없음" else shown.joinToString(", ") { "${it.description}(${(now - it.time) / 1000}초 전)" })
                append('\n')
                append("  판정에 쓴 직전 10초 신호: ${if (recent.isEmpty()) "없음" else recent.joinToString(", ") { it.description }}\n")
                append("  앱 게인(직전 10초): ")
                append(if (gains.isEmpty()) noLevelReason(wasPlaying) else "${formatDb(gains.min())} ~ ${formatDb(gains.max())} dB (최대 감소 ${formatDb(gainDrop ?: 0f)} dB)")
                append('\n')
                append("  판정: ${verdict.meaning}")
            }
        lastClosedId = episodeSeq
        lastClosedAt = now
        storeEpisode(text)
    }

    /** 시간순 값에서 앞선 최고값 대비 이후 최저값의 차이(감소 방향만). */
    private fun peakToTroughDrop(values: List<Float>): Float {
        var peak = Float.NEGATIVE_INFINITY
        var drop = 0f
        for (v in values) {
            if (v > peak) peak = v
            if (peak - v > drop) drop = peak - v
        }
        return drop
    }

    private class Verdict(val cls: Char, val meaning: String)

    /** 상한(60초) 종료로 닫힌 에피소드에서 이어져 lastClosedAt 이후에도 살아 있던 신호. 영구 LOSS 는 제외. */
    private fun carriedOver(s: Signal): Boolean =
        s.time <= lastClosedAt &&
            s.focusCode != AudioManager.AUDIOFOCUS_LOSS &&
            (s.endTime?.let { it > lastClosedAt } ?: (s.focusCode != null || s.key in otherPlayers))

    private fun levelTag(wasPlaying: Boolean, measured: Boolean): String =
        when {
            !wasPlaying -> "·재생안함"
            !measured -> "·측정불가"
            else -> ""
        }

    private fun judge(
        focusCodes: Collection<Int>,
        usages: Collection<String>,
        gainDropDb: Float?,
        wasPlaying: Boolean,
        nonDuckGainChange: Boolean,
        marked: Boolean,
        selfTest: Boolean,
        yielded: Boolean,
        compensated: Boolean,
    ): Verdict {
        val playing = gainDropDb != null
        val appDrop = gainDropDb != null && gainDropDb >= GAIN_DROP_THRESHOLD_DB
        val appDropNote =
            when {
                appDrop && nonDuckGainChange -> " (앱 게인 변화는 곡 전환/볼륨 조작 때문일 수 있어 판단 보류)"
                appDrop -> " (앱 게인도 ${formatDb(gainDropDb)} dB 줄어듦 — 함께 확인 필요)"
                else -> ""
            }
        val notPlaying =
            if (wasPlaying) {
                " (크로스페이드/오프로드 중이라 앱 출력 게인은 측정 못 함)"
            } else {
                " (음악이 재생 중이 아니어서 앱 출력은 확인 못 함)"
            }
        return when {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK in focusCodes ->
                Verdict('C', "차가 앱에 덕킹(CAN_DUCK)을 알려줌 → 기존 보상 기능이 동작하는 경로")

            yielded -> {
                val heard =
                    if (marked) {
                        "그런데 '줄어듦 표시'가 있음 → 차량이 포커스와 무관하게 줄이는 것(덕킹 회피로는 해결 안 됨)"
                    } else {
                        "'줄어듦 표시'가 없으면 회피 성공으로 볼 수 있음"
                    }
                val source = if (usages.isEmpty()) "" else " (${usages.joinToString()})"
                Verdict('R', "덕킹 회피 동작: 안내음$source 동안 포커스만 양보하고 음악은 계속 재생. $heard")
            }

            focusCodes.any { it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT } ->
                Verdict('D', "포커스 일시 손실/손실 → 덕킹이 아니라 일시정지 경로")

            usages.isNotEmpty() -> {
                val base = "Android 안내음/경고음(${usages.joinToString()})이 재생됨 → 차량이 이 신호로 음악을 낮추는 경로. 앱이 감지 가능(보상 후보)"
                val heard = if (marked) "" else " — 실제로 작아졌는지는 '줄어듦 표시'가 없어 미확인"
                Verdict('B', base + heard + (if (playing) appDropNote else notPlaying))
            }

            selfTest -> {
                val note =
                    if (compensated) {
                        " (티맵 보정이 동작한 상태 — 차량이 줄이는 것 자체를 보려면 '비교: 보정 잠시 끄기'를 켜고 비교)"
                    } else {
                        ""
                    }
                Verdict('T', "맞추기 신호 — 이 동안 음악이 작아졌다면 차가 내비 신호로 음악을 줄이는 것. 서라운드 설정별로 비교하세요$note")
            }

            appDrop && !nonDuckGainChange ->
                Verdict('E', "앱 출력 게인이 ${formatDb(gainDropDb)} dB 줄어듦 → 앱 쪽 원인")

            else -> {
                val base = "Android 쪽 신호 없음"
                val detail =
                    if (!playing) notPlaying else " + 앱 출력 그대로 → 차량(앰프/DSP) 내부에서 줄인 것으로 추정. 앱이 감지·보상할 수 없음$appDropNote"
                Verdict('A', base + detail)
            }
        }
    }

    private fun noLevelReason(wasPlaying: Boolean): String =
        when {
            offloadActual == true -> "오프로드 재생이라 앱 게인 측정 불가"
            wasPlaying -> "재생 중이지만 레벨 데이터 없음(크로스페이드 등)"
            else -> "재생 중 아님(레벨 데이터 없음)"
        }

    private fun contextLine(expTag: String = experimentTag): String =
        "서라운드=$surroundTag 대응=$navCompTag 기어=${car?.gear ?: "?"} 상태=${car?.driving ?: "?"} 오프로드=${offloadActual ?: "?"} 실험=$expTag"

    private fun storeEpisode(text: String) {
        synchronized(lock) {
            episodes.addLast(text)
            while (episodes.size > MAX_EPISODES) episodes.removeFirst()
        }
        record("에피소드 저장: ${text.lineSequence().first()}")
        appendFile(episodeFile(), "$text\n\n")
    }

    private fun markNonDuckGainChange(now: Long) {
        lastNonDuckChangeAt = now
        episode?.nonDuckGainChange = true
    }

    // ── 레벨 프레임 ──────────────────────────────────────────────────────

    private fun pushFrame(time: Long, gainDb: Float, postDb: Float) {
        frameTime[frameHead] = time
        frameGainDb[frameHead] = gainDb
        framePostDb[frameHead] = postDb
        frameHead = (frameHead + 1) % LEVEL_FRAMES
        if (frameCount < LEVEL_FRAMES) frameCount++
        episode?.let { ep ->
            ep.wasPlaying = true
            ep.frames++
            if (gainDb < ep.minGainDb) ep.minGainDb = gainDb
            if (gainDb > ep.maxGainDb) ep.maxGainDb = gainDb
        }
    }

    /** [from, to] 구간 프레임을 최신 → 과거 순으로 (time, gainDb) 로 돌려준다. */
    private fun framesBetween(from: Long, to: Long): List<Pair<Long, Float>> {
        val result = ArrayList<Pair<Long, Float>>()
        for (i in 0 until frameCount) {
            val idx = (frameHead - 1 - i + LEVEL_FRAMES) % LEVEL_FRAMES
            val t = frameTime[idx]
            if (t < from) break
            if (t <= to) result += t to frameGainDb[idx]
        }
        return result
    }

    private fun List<Float>.medianOrNull(): Float? = if (isEmpty()) null else sorted()[size / 2]

    private fun addSignal(signal: Signal) {
        signals.addLast(signal)
        pruneSignals()
    }

    private fun endFocusSignals(now: Long) {
        signals.filter { it.focusCode != null && it.endTime == null }.forEach { it.endTime = now }
    }

    private fun pruneSignals() {
        val limit = SystemClock.elapsedRealtime() - SIGNAL_KEEP_MS
        while (signals.isNotEmpty() && (signals.first().endTime ?: Long.MAX_VALUE) < limit) signals.removeFirst()
        while (signals.size > 500) signals.removeFirst()
    }

    // ── 환경 스냅샷 ──────────────────────────────────────────────────────

    fun requestSnapshot() =
        post {
            takeSnapshot()
            record("환경 스냅샷 갱신")
        }

    private fun takeSnapshot() {
        val am = audioManager ?: return
        val text =
            buildString {
                append("기기: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
                append("빌드: ${Build.DISPLAY}\n")
                append("앱: ${BuildConfig.VERSION_NAME} (${BuildConfig.ARCHITECTURE})\n")
                append("서라운드 표시: $surroundTag\n")
                append("고정 볼륨: ${am.isVolumeFixed} | ${streamVolume()} | 모드: ${modeName(am.mode)}\n")
                append(
                    "출력 샘플레이트: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)}, " +
                        "버퍼 프레임: ${am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)}\n",
                )
                append("앱 AudioTrack: $trackInfo | 실제 오프로드: ${offloadActual ?: "?"}\n")
                append("출력 장치:\n")
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { append("  - ${deviceName(it)}\n") }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val routes =
                        listOf(
                            "음악" to AudioAttributes.USAGE_MEDIA,
                            "내비" to AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                            "알림음" to AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                        )
                    routes.forEach { (name, usage) ->
                        val attrs = AudioAttributes.Builder().setUsage(usage).build()
                        val devices = runCatching { am.getAudioDevicesForAttributes(attrs) }.getOrNull()
                        append("  $name 경로: ${devices?.joinToString { deviceName(it) } ?: "조회 불가"}\n")
                    }
                }
                val effects = runCatching { AudioEffect.queryEffects() }.getOrNull()
                append("시스템 오디오 이펙트: ${effects?.joinToString { "${it.name}(${it.implementor})" } ?: "조회 불가"}\n")
                car?.let { append("차량 오디오 기능: ${it.audioFeatureSummary()}\n") }
                append("차량 상태: 기어=${car?.gear ?: "?"}, 주행=${car?.driving ?: "?"}")
            }
        synchronized(lock) { snapshot = text }
    }

    // ── 리포트/내보내기 ───────────────────────────────────────────────────

    fun episodeTexts(): List<String> = synchronized(lock) { episodes.toList().asReversed() }

    fun recentEvents(limit: Int = 300): List<String> = synchronized(lock) { events.toList().takeLast(limit) }

    private val headerRegex = Regex("^#\\d+ \\[([A-ETR])(·재생안함|·측정불가)?\\]")
    private val surroundRegex = Regex("서라운드=(\\S+)")
    private val modeRegex = Regex("대응=(\\S+)")
    private val experimentRegex = Regex("실험=(\\S+)")

    /** 저장된 에피소드 목록에서 판정 등급 × 서라운드 표를 만든다(재생 중이던 에피소드만). */
    fun summaryText(): String {
        val eps = synchronized(lock) { episodes.toList() }
        val table = sortedMapOf<String, MutableMap<Char, Int>>()
        var notPlaying = 0
        for (text in eps) {
            val header = headerRegex.find(text) ?: continue
            if (header.groupValues[2] == "·재생안함") {
                notPlaying++
                continue
            }
            val cls = header.groupValues[1].first()
            val surround = surroundRegex.find(text)?.groupValues?.get(1) ?: "?"
            val mode = modeRegex.find(text)?.groupValues?.get(1) ?: "끔"
            val experiment = experimentRegex.find(text)?.groupValues?.get(1)?.takeIf { it != "끔" }?.let { " 실험=$it" }.orEmpty()
            val row = table.getOrPut("서라운드=$surround 대응=$mode$experiment") { sortedMapOf() }
            row[cls] = (row[cls] ?: 0) + 1
        }
        if (table.isEmpty()) return "집계: 음악 재생 중 기록된 에피소드 없음 (재생 안 할 때 ${notPlaying}건)"
        return buildString {
            append("집계(음악 재생 중, 서라운드·대응 모드·실험별):\n")
            table.forEach { (key, row) ->
                append("  $key: ${row.entries.joinToString(" ") { "${it.key}=${it.value}" }}\n")
            }
            append("  (재생 안 할 때 ${notPlaying}건 별도)")
        }
    }

    fun buildReport(): String {
        val (eps, evs, snap, focus) =
            synchronized(lock) {
                ReportParts(episodes.toList().asReversed(), events.toList(), snapshot, focusCounts.toMap())
            }
        return buildString {
            append("PTubeMusic 오디오 진단 리포트 — ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}\n\n")
            append("[판정 기준]\n")
            append("A=Android 신호 없음(차량 내부 감쇠) B=Android 안내음/경고음 감지(보상 후보) C=CAN_DUCK 수신 ")
            append("D=포커스 손실(일시정지) E=앱 게인 감소(앱 원인) T=맞추기 신호 R=덕킹 회피 동작\n\n")
            append(navCompSection())
            append(experimentSection())
            append("[환경]\n$snap\n\n")
            if (::appContext.isInitialized) append(SurroundProbe.reportSection(appContext))
            append(ArtDiag.reportSection())
            append("[${summaryText()}]\n")
            append("포커스 콜백(이번 앱 실행): ${if (focus.isEmpty()) "없음" else focus.entries.joinToString { "${focusName(it.key)}=${it.value}" }}\n\n")
            append("[에피소드 — 최신순, 이전 실행 포함]\n")
            if (eps.isEmpty()) append("(없음)\n") else eps.forEach { append(it).append("\n\n") }
            append("\n[이벤트 기록]\n")
            evs.forEach { append(it).append('\n') }
        }
    }

    private fun navCompSection(): String {
        val prefs = if (::appContext.isInitialized) appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) else null
        val answers = prefs?.let { synchronized(lock) { storedLines(it, KEY_CALIB_ANSWERS) } }.orEmpty()
        val calibFingerprint = prefs?.getString(KEY_CALIB_FINGERPRINT, null)
        val fingerprintMatch =
            when (calibFingerprint) {
                null -> "맞춘 적 없음"
                Build.FINGERPRINT -> "예"
                else -> "아니오 (맞춘 때 $calibFingerprint)"
            }
        val gate =
            when {
                experimentTag != NavExperimentConfig().tag -> "올리지 않음(묻힘 없애기 실험 중 — 평소 크기는 그대로)"
                surroundTag == SURROUND_OFF -> "올리지 않음(서라운드 끔 — 평소 크기는 그대로)"
                else -> "올림 허용"
            }
        return buildString {
            append("[티맵 보정]\n")
            append("설정: $navCompLabel\n")
            append("서라운드 표시: $surroundTag → $gate\n")
            append("맞춘 기준 지문 일치: $fingerprintMatch\n")
            append("최근 맞추기 답(최대 ${MAX_CALIB_ANSWERS}개, 오래된 순):\n")
            if (answers.isEmpty()) append("  (없음)\n") else answers.forEach { append("  ").append(it).append('\n') }
            append('\n')
        }
    }

    private fun experimentSection(): String {
        val prefs = if (::appContext.isInitialized) appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) else null
        val answers = prefs?.let { synchronized(lock) { storedLines(it, KEY_EXP_ANSWERS) } }.orEmpty()
        return buildString {
            append("[묻힘 없애기 실험]\n")
            append("지금 상태: $experimentLabel\n")
            if (experimentTag != NavExperimentConfig().tag) append("실험 중: 볼륨 휠이 내비 볼륨을 바꿀 수 있음(끝나면 티맵 안내 볼륨 확인)\n")
            append("상시 신호 동작: ${NavExperimentState.keeperStatus.value}\n")
            append("마지막으로 확인한 음악 출력: $lastMusicOutput\n")
            append("최근 실험 답(최대 ${MAX_EXP_ANSWERS}개, 오래된 순):\n")
            if (answers.isEmpty()) append("  (없음)\n") else answers.forEach { append("  ").append(it).append('\n') }
            append('\n')
        }
    }

    private data class ReportParts(
        val episodes: List<String>,
        val events: List<String>,
        val snapshot: String,
        val focus: Map<Int, Int>,
    )

    val canUpload: Boolean
        get() = BuildConfig.PTUBE_REPORT_URL.isNotBlank() && BuildConfig.PTUBE_REPORT_KEY.isNotBlank()

    /**
     * 리포트(+디버그 로그)를 암호화해 ntfy 토픽에 첨부파일로 올리고 결과 설명을 돌려준다. 네트워크를 쓰므로 IO
     * 스레드에서 부른다. 토픽을 구독하는 개인 서버가 받아서 복호화·저장하며, ntfy 에는 암호문만 남는다.
     */
    fun uploadReport(): String {
        if (!canUpload) return "업로드 주소가 설정되지 않은 빌드입니다"
        val label = "${BuildConfig.VERSION_NAME}-${Build.MODEL}".replace(Regex("[^A-Za-z0-9._-]"), "_")
        return runCatching {
            val sealed = sealReport(buildReport() + "\n\n[디버그 로그]\n" + LogBuffer.getAllAsText())
            val request =
                okhttp3.Request
                    .Builder()
                    .url(BuildConfig.PTUBE_REPORT_URL)
                    .header("Filename", "$label.ptr")
                    .put(sealed.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
            uploadClient.newCall(request).execute().use { response ->
                when (response.code) {
                    200 -> "서버로 보냈습니다 (${sealed.size / 1024 + 1}KB)"
                    429 -> "요청이 많아 거절됐습니다 — 잠시 후 다시 올려 주세요"
                    413 -> "리포트가 너무 큽니다 — '비우기' 후 다시 기록해 주세요"
                    else -> "업로드 실패: HTTP ${response.code}"
                }
            }
        }.getOrElse { "업로드 실패: ${it.javaClass.simpleName} ${it.message.orEmpty()}" }.also { result ->
            post { record("리포트 업로드: $result") }
        }
    }

    /**
     * gzip 한 본문을 일회용 AES-256-GCM 키로 암호화하고, 그 키를 서버 공개키(RSA-OAEP/SHA-256)로 감싼다.
     * 형식: "PTR1" | 감싼 키 길이(u16 BE) | 감싼 키 | IV(12) | 암호문+태그. 서버 receiver 가 같은 형식으로 푼다.
     */
    private fun sealReport(text: String): ByteArray {
        val compressed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        val contentKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val ciphertext =
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, contentKey, GCMParameterSpec(128, iv))
                doFinal(compressed)
            }
        val serverKey =
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(BuildConfig.PTUBE_REPORT_KEY)))
        val wrappedKey =
            Cipher.getInstance("RSA/ECB/OAEPPadding").run {
                init(Cipher.ENCRYPT_MODE, serverKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(contentKey.encoded)
            }
        return ByteArrayOutputStream().apply {
            write("PTR1".toByteArray())
            write(wrappedKey.size shr 8)
            write(wrappedKey.size and 0xFF)
            write(wrappedKey)
            write(iv)
            write(ciphertext)
        }.toByteArray()
    }

    private val uploadClient by lazy {
        okhttp3.OkHttpClient
            .Builder()
            .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** 다운로드 폴더(Download/PTube)에 리포트를 저장하고 경로 설명을 돌려준다. */
    fun exportToDownloads(context: Context): String {
        val name = "audio-diag-${fileStampFormat.format(Date())}.txt"
        val report = buildReport()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val dir = context.getExternalFilesDir(null) ?: return "저장 실패: 저장소 없음"
            File(dir, name).writeText(report)
            return "${dir.absolutePath}/$name"
        }
        val values =
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PTube")
            }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return "저장 실패: 파일 생성 불가"
        resolver.openOutputStream(uri)?.use { it.write(report.toByteArray()) } ?: return "저장 실패: 쓰기 불가"
        return "Download/PTube/$name"
    }

    fun clear() =
        post {
            synchronized(lock) {
                events.clear()
                episodes.clear()
                focusCounts.clear()
            }
            signals.clear()
            lastClosedId = 0
            lastClosedAt = Long.MIN_VALUE
            runCatching { eventFile().delete() }
            runCatching { episodeFile().delete() }
            record("기록 비움")
        }

    // ── 기록/파일 ─────────────────────────────────────────────────────────

    private fun record(message: String) {
        val line = "${timeFormat.format(Date())} $message"
        synchronized(lock) {
            events.addLast(line)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
        appendFile(eventFile(), line + "\n")
    }

    private fun diagDir(): File = File(appContext.filesDir, "audio_diag").apply { mkdirs() }

    private fun eventFile() = File(diagDir(), "events.log")

    private fun episodeFile() = File(diagDir(), "episodes.log")

    private fun appendFile(file: File, text: String) {
        runCatching {
            if (file.length() > FILE_LIMIT_BYTES) {
                val old = File(file.parentFile, file.name + ".old")
                old.delete()
                file.renameTo(old)
            }
            file.appendText(text)
        }
    }

    private fun loadPersisted() {
        runCatching {
            val lines = eventFile().takeIf { it.exists() }?.readLines().orEmpty()
            val eps =
                episodeFile()
                    .takeIf { it.exists() }
                    ?.readText()
                    ?.split("\n\n")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
            synchronized(lock) {
                lines.takeLast(MAX_EVENTS).forEach { events.addLast(it) }
                eps.takeLast(MAX_EPISODES).forEach { episodes.addLast(it) }
            }
            episodeSeq = eps.mapNotNull { Regex("^#(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        }
        record("--- 진단 시작 (앱 프로세스 시작) ---")
    }

    private fun post(block: () -> Unit) {
        handler?.post { runCatching(block) }
    }

    // ── 표시용 이름 ───────────────────────────────────────────────────────

    private fun volumeDb(volume: Float): Float = if (volume > 0f) 20f * log10(volume) else -99f

    private fun streamVolume(): String {
        val am = audioManager ?: return "?"
        return runCatching {
            "음악 볼륨 ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        }.getOrDefault("?")
    }

    private fun focusName(code: Int): String =
        when (code) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN(+1)"
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT -> "GAIN_TRANSIENT(+2)"
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK -> "GAIN_MAY_DUCK(+3)"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS(-1)"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT(-2)"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "CAN_DUCK(-3)"
            else -> "코드($code)"
        }

    private fun modeName(mode: Int): String =
        when (mode) {
            AudioManager.MODE_NORMAL -> "일반"
            AudioManager.MODE_RINGTONE -> "벨소리"
            AudioManager.MODE_IN_CALL -> "통화"
            AudioManager.MODE_IN_COMMUNICATION -> "VoIP 통화"
            else -> "모드($mode)"
        }

    private fun deviceName(device: AudioDeviceInfo): String {
        val type =
            when (device.type) {
                AudioDeviceInfo.TYPE_BUS -> "BUS"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "내장스피커"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "블루투스A2DP"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "블루투스SCO"
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
                AudioDeviceInfo.TYPE_TELEPHONY -> "전화"
                else -> "type${device.type}"
            }
        val address = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) device.address else ""
        val channels = device.channelCounts.takeIf { it.isNotEmpty() }?.joinToString("/")?.let { " ch=$it" } ?: ""
        return "$type${if (address.isNotEmpty()) "($address)" else ""}$channels"
    }

    private fun bytesPerSample(encoding: Int): Int =
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> 0
        }

    private fun formatDb(value: Float): String = "%+.1f".format(Locale.US, value)
}
