/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper

/**
 * 다른 앱의 안내음(티맵 과속·단속 경고, 내비 음성, 알림음)과 끼어들기(통화, 음성비서, 알람)를
 * 감지한다. 사이드로드 앱은 AAOS 에서 덕킹 콜백(CAN_DUCK)을 받지 못하므로, 다른 플레이어의
 * 재생 상태(AudioPlaybackCallback)와 녹음 상태(음성비서 청취)로 대신 판단한다.
 *
 * 비특권 앱이 받는 AudioPlaybackConfiguration 은 익명화돼 있고 시스템 usage 는 getUsage() 가
 * UNKNOWN 으로 가리지만, AudioAttributes.toString() 에는 원래 usage 이름이 남는다.
 * 모든 콜백은 메인 스레드에서 호출된다.
 */
class NavPromptWatcher(
    private val audioManager: AudioManager,
    private val listener: Listener,
) {
    interface Listener {
        /** 안내음이 하나라도 재생 중인지가 바뀔 때. usages 는 지금 재생 중인 안내음 usage 이름. */
        fun onPromptActiveChanged(active: Boolean, usages: Set<String>)

        /** 통화·음성비서·알람 등 음악이 멈춰야 하는 소리/상태가 시작되거나 끝날 때. */
        fun onInterruptionChanged(active: Boolean, reason: String)

        /** 내비 안내 usage(티맵은 음성·경고음 모두 이 usage) 소리가 하나라도 재생 중인지가 바뀔 때. */
        fun onNavGuidanceChanged(active: Boolean) {}

        /** Android 로 나오는 차량 경고음(SAFETY·VEHICLE_STATUS·EMERGENCY)이 재생 중인지가 바뀔 때. */
        fun onCarSoundChanged(active: Boolean) {}
    }

    var promptActive = false
        private set
    var navGuidanceActive = false
        private set
    var carSoundActive = false
        private set
    var interruptionActive = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    // 묻힘 없애기 실험 중에는 우리 표식(ALLOW_CAPTURE_BY_NONE)이 붙은 플레이어 — 상시 내비 신호, 내비/음성 채널로
    // 돌린 우리 음악 — 를 안내음·끼어들기로 세지 않는다. 실험이 아니면 맞추기 신호도 세야 하므로(보정 경로 시험) 끈다.
    private var ignoreOwnMarked = false
    private var playbackInterruption: String? = null
    private var recordingInterruption: String? = null
    private var modeInterruption: String? = null

    private val playbackCallback =
        object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
                onPlayback(configs)
            }
        }

    private val recordingCallback =
        object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                onRecording(configs)
            }
        }

    private val modeListener: Any? =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            AudioManager.OnModeChangedListener { mode -> onMode(mode) }
        } else {
            null
        }

    fun start() {
        if (started) return
        started = true
        runCatching { audioManager.registerAudioPlaybackCallback(playbackCallback, handler) }
        runCatching { audioManager.registerAudioRecordingCallback(recordingCallback, handler) }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching {
                audioManager.addOnModeChangedListener({ handler.post(it) }, modeListener as AudioManager.OnModeChangedListener)
            }
        }
        runCatching { onPlayback(audioManager.activePlaybackConfigurations) }
        runCatching { onRecording(audioManager.activeRecordingConfigurations) }
        onMode(audioManager.mode)
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        runCatching { audioManager.unregisterAudioRecordingCallback(recordingCallback) }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching { audioManager.removeOnModeChangedListener(modeListener as AudioManager.OnModeChangedListener) }
        }
        playbackInterruption = null
        recordingInterruption = null
        modeInterruption = null
        updatePrompt(emptySet())
        updateInterruption()
        updateNavAndCar(nav = false, car = false)
    }

    /** 지금 시점의 통화 모드를 다시 읽는다(포커스 손실 직후처럼 콜백보다 먼저 판단해야 할 때). */
    fun refreshMode() = onMode(audioManager.mode)

    fun setIgnoreOwnMarked(value: Boolean) {
        if (value == ignoreOwnMarked) return
        ignoreOwnMarked = value
        if (started) runCatching { onPlayback(audioManager.activePlaybackConfigurations) }
    }

    private fun onPlayback(configs: List<AudioPlaybackConfiguration>) {
        if (!started) return
        val prompts = LinkedHashSet<String>()
        var interruption: String? = null
        var nav = false
        var car = false
        for (config in configs) {
            val attrs = config.audioAttributes
            if (ignoreOwnMarked && attrs.hasOwnMarker()) continue
            val usage = usageRegex.find(attrs.toString())?.groupValues?.get(1) ?: continue
            if (usage == NAV_GUIDANCE_USAGE) nav = true
            if (usage in CAR_SOUND_USAGES) car = true
            when (usage) {
                in PROMPT_USAGES -> prompts += usage
                in INTERRUPT_USAGES -> interruption = interruption ?: usage
            }
        }
        playbackInterruption = interruption
        // 보정 해제(차량 경고음)를 먼저 알려야 같은 콜백에서 내비가 함께 시작돼도 올라가지 않는다
        updateNavAndCar(nav, car)
        updatePrompt(prompts)
        updateInterruption()
    }

    private fun updateNavAndCar(nav: Boolean, car: Boolean) {
        if (car != carSoundActive) {
            carSoundActive = car
            listener.onCarSoundChanged(car)
        }
        if (nav != navGuidanceActive) {
            navGuidanceActive = nav
            listener.onNavGuidanceChanged(nav)
        }
    }

    private fun onRecording(configs: List<AudioRecordingConfiguration>) {
        if (!started) return
        recordingInterruption =
            configs.firstOrNull { it.clientAudioSource in LISTENING_SOURCES }?.let { "녹음(source=${it.clientAudioSource})" }
        updateInterruption()
    }

    private fun onMode(mode: Int) {
        if (!started) return
        modeInterruption =
            when (mode) {
                AudioManager.MODE_IN_CALL -> "통화"
                AudioManager.MODE_IN_COMMUNICATION -> "VoIP 통화"
                AudioManager.MODE_RINGTONE -> "벨소리"
                else -> null
            }
        updateInterruption()
    }

    private fun updatePrompt(usages: Set<String>) {
        val active = usages.isNotEmpty()
        if (active != promptActive) {
            promptActive = active
            listener.onPromptActiveChanged(active, usages)
        }
    }

    private fun updateInterruption() {
        val reason = modeInterruption ?: playbackInterruption ?: recordingInterruption
        val active = reason != null
        if (active != interruptionActive) {
            interruptionActive = active
            listener.onInterruptionChanged(active, reason ?: "")
        }
    }

    companion object {
        private val usageRegex = Regex("usage=(\\S+)")

        const val NAV_GUIDANCE_USAGE = "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE"

        /** Android 로 재생되는 차량 경고음. 이 소리가 나는 동안은 티맵 보정을 바로 내린다. */
        private val CAR_SOUND_USAGES = setOf("USAGE_SAFETY", "USAGE_VEHICLE_STATUS", "USAGE_EMERGENCY")

        /** 음악을 계속 들려도 되는 짧은 안내음. 차량 안전 경고(SAFETY 등)는 넣지 않는다. */
        private val PROMPT_USAGES =
            setOf(
                "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE",
                "USAGE_ASSISTANCE_SONIFICATION",
                "USAGE_NOTIFICATION",
                "USAGE_NOTIFICATION_EVENT",
                "USAGE_ANNOUNCEMENT",
            )

        /** 들려야 하는 대화·호출 — 음악이 멈춰야 한다. */
        private val INTERRUPT_USAGES =
            setOf(
                "USAGE_VOICE_COMMUNICATION",
                "USAGE_VOICE_COMMUNICATION_SIGNALLING",
                "USAGE_NOTIFICATION_RINGTONE",
                "USAGE_ASSISTANT",
                "USAGE_CALL_ASSISTANT",
                "USAGE_ALARM",
                "USAGE_EMERGENCY",
            )

        /** 음성비서·통화가 마이크로 듣고 있는 상태. */
        private val LISTENING_SOURCES =
            setOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
            )
    }
}
