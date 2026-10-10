/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.CarPropertyConfig
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import com.metrolist.music.playback.MusicOutputChannel
import com.metrolist.music.playback.NavExperimentState
import com.metrolist.music.playback.hasOwnMarker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 서라운드 인식 실험(읽기 전용). 사용자가 차량 서라운드를 켜고 끌 때, 비특권 앱이 볼 수 있는 값
 * (Settings 표, 차량 속성, AudioManager 상태) 중 같이 바뀌는 것이 있는지 찾는다. 찾으면 다음 버전에서
 * 서라운드를 자동으로 알아낼 수 있다.
 *
 * [실험 시작]에서 기준 스냅샷(A)을 찍고 변화 감시를 건다. 사용자는 서라운드를 바꿀 때마다 바로 표시
 * 버튼을 누른다. [실험 끝](또는 5분 뒤 자동)에서 끝 스냅샷(B)을 찍고 차이를 계산한 뒤 모든 감시를
 * 풀고 결과를 파일로 남긴다(리포트에 들어감). 어떤 설정도 쓰지 않는다.
 *
 * 상태는 전용 스레드 하나에서만 바꾼다(차량 생명주기 콜백은 메인으로 오므로 실험 스레드로 넘겨 처리).
 */
object SurroundProbe {
    data class State(
        val running: Boolean = false,
        val startedAtElapsed: Long = 0L,
        val markers: Int = 0,
        val liveChanges: Int = 0,
        val status: String = "",
    )

    private const val AUTO_STOP_MS = 5 * 60_000L
    private const val AUDIO_POLL_MS = 1_000L
    private const val PARTIAL_SAVE_MS = 30_000L
    private const val MAX_LIVE_EVENTS = 5_000
    private const val MAX_RESULT_LINES = 300
    private const val MAX_VALUE_CHARS = 160
    private const val RESULT_FILE = "surround_probe.txt"

    // 앰프/DSP 업체가 쓸 법한 오디오 HAL 파라미터 이름. 없으면 빈 문자열이 돌아온다(읽기만 함).
    private val VENDOR_PARAM_KEYS =
        listOf(
            "surround", "surround_mode", "surround_level", "surround_sound", "SurroundSound",
            "sound_field", "soundfield", "upmix", "upmixer", "qls", "quantumlogic", "QuantumLogic",
            "harman_surround", "harman_qls", "hk_surround", "logic7", "ecarx_surround", "audio_surround",
            "vendor.audio.surround", "car_audio_surround", "sound_mode", "audio_effect_mode", "effect_mode",
            "dsp_mode", "sound_stage", "soundstage", "listening_mode", "speaker_mode",
        )

    private val SURROUND_FORMATS =
        listOf(
            AudioFormat.ENCODING_AC3 to "AC3",
            AudioFormat.ENCODING_E_AC3 to "E_AC3",
            AudioFormat.ENCODING_E_AC3_JOC to "E_AC3_JOC",
            AudioFormat.ENCODING_DTS to "DTS",
            AudioFormat.ENCODING_DTS_HD to "DTS_HD",
            AudioFormat.ENCODING_DOLBY_TRUEHD to "TRUEHD",
            AudioFormat.ENCODING_AC4 to "AC4",
            AudioFormat.ENCODING_DOLBY_MAT to "DOLBY_MAT",
        )

    private val stateFlow = MutableStateFlow(State())
    val state: StateFlow<State> = stateFlow.asStateFlow()

    private val resultFlow = MutableStateFlow("")
    val result: StateFlow<String> = resultFlow.asStateFlow()

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // ── 아래는 실험 스레드에서만 접근 ─────────────────────────────────────
    private lateinit var appContext: Context
    private var startElapsed = 0L
    private var startWall = 0L
    private val snapshotA = HashMap<String, String>()
    private val current = HashMap<String, String>()
    private val live = ArrayList<SurroundAnalysis.LiveEvent>()
    private val markers = ArrayList<SurroundAnalysis.Marker>()
    private val notes = LinkedHashMap<String, String>()
    private val observers = ArrayList<ContentObserver>()
    private var deviceCallback: AudioDeviceCallback? = null
    private var car: Car? = null
    private var propertyManager: CarPropertyManager? = null
    private var propertyCallback: CarPropertyManager.CarPropertyEventCallback? = null
    private var carSnapshotTaken = false
    private var droppedEvents = 0
    private var lastPartialSave = 0L
    private var finished = false

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun start(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (handler != null) return
            val t = HandlerThread("PTubeSurroundProbe").apply { start() }
            val h = Handler(t.looper)
            thread = t
            handler = h
            stateFlow.value = State(running = true, startedAtElapsed = SystemClock.elapsedRealtime(), status = "기준 값을 읽는 중…")
            h.post { guarded { begin(ctx, h) } }
            h.postDelayed(autoStopRunnable, AUTO_STOP_MS)
        }
    }

    /** 사용자가 방금 서라운드를 바꿨다고 표시. */
    fun mark(surroundOn: Boolean) {
        val now = SystemClock.elapsedRealtime()
        post {
            if (finished) return@post
            markers += SurroundAnalysis.Marker(now - startElapsed, surroundOn)
            AudioDiag.event("서라운드 인식 실험 표시: 방금 서라운드 ${if (surroundOn) "켬" else "끔"}")
            publish()
            savePartial(force = true)
        }
    }

    fun stop(reason: String = "실험 끝 버튼") = post { finish(reason, readCar = true) }

    /**
     * 프로세스를 직접 끝내기 전(앱 재시작 버튼)에 결과를 남기고 감시를 푼다. 최대 timeoutMs 기다린다.
     * 차량 속성 전체를 다시 읽는 것(수 초 걸릴 수 있음)은 건너뛴다 — 변화 시 속성은 감시 콜백이 이미 남겼다.
     */
    fun stopBlocking(reason: String, timeoutMs: Long) {
        val latch = CountDownLatch(1)
        val posted =
            post {
                try {
                    finish(reason, readCar = false)
                } finally {
                    latch.countDown()
                }
            }
        if (posted) runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    /** 리포트의 「[서라운드 인식 실험]」 부분. */
    fun reportSection(context: Context): String {
        val text = resultFlow.value.ifEmpty { readResultFile(context) }
        val running = if (state.value.running) "(지금 실험 중 — 아래는 중간 결과)\n" else ""
        return "[서라운드 인식 실험]\n$running${text.ifEmpty { "(아직 안 함)" }}\n\n"
    }

    /** 화면이 열릴 때 지난 결과를 불러온다(IO 스레드에서 호출). */
    fun loadResult(context: Context) {
        if (resultFlow.value.isEmpty()) resultFlow.value = readResultFile(context)
    }

    private fun post(block: () -> Unit): Boolean =
        synchronized(lock) {
            handler?.post { guarded(block) } ?: false
        }

    /** 실험 스레드의 모든 콜백을 감싼다. 실험 중 오류로 앱이 죽지 않게 하고, 결과의 '읽은 곳'에 남긴다. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            note("내부 오류", e.javaClass.simpleName)
        }
    }

    private val pollRunnable = Runnable { guarded { pollAudio() } }
    private val autoStopRunnable = Runnable { guarded { finish("5분이 지나 자동 종료", readCar = true) } }

    // ── 시작/끝 ─────────────────────────────────────────────────────────

    private fun begin(ctx: Context, h: Handler) {
        appContext = ctx
        startElapsed = SystemClock.elapsedRealtime()
        startWall = System.currentTimeMillis()
        snapshotA.clear()
        current.clear()
        live.clear()
        markers.clear()
        notes.clear()
        droppedEvents = 0
        carSnapshotTaken = false
        finished = false
        lastPartialSave = startElapsed

        val base = HashMap<String, String>()
        base.putAll(readSettings(countNotes = true))
        base.putAll(readAudio())
        snapshotA.putAll(base)
        current.putAll(base)

        registerSettingsObservers(h)
        registerDeviceCallback(h)
        connectCar(h)
        AudioDiag.event("서라운드 인식 실험 시작 (기준 값 ${snapshotA.size}개)")
        publish("실험 중 — 서라운드를 바꿀 때마다 표시 버튼을 누르세요")
        // 지난 실험 결과가 리포트에 남지 않도록 바로 중간 결과로 덮어쓴다
        savePartial(force = true)
        h.postDelayed(pollRunnable, AUDIO_POLL_MS)
    }

    private fun finish(reason: String, readCar: Boolean) {
        if (finished) return
        finished = true
        val h = synchronized(lock) { handler } ?: return
        // 우리 타이머만 지운다. 대기 중인 stop/stopBlocking/mark 는 그대로 돌아 finished 로 바로 끝난다
        // (stopBlocking 의 래치가 언제나 풀린다).
        h.removeCallbacks(pollRunnable)
        h.removeCallbacks(autoStopRunnable)
        // 끝 스냅샷(B)은 느릴 수 있다 — 그 사이 프로세스가 끝나도 지금까지의 기록이 남도록 차이 없이 먼저 저장한다
        saveResult(buildResult(reason, snapshotB = null))
        // 앱 재시작 경로는 exit 가 끼어들어도 등록이 남지 않도록 감시부터 푼다
        if (!readCar) unregisterAll()

        val snapshotB = HashMap<String, String>()
        runCatching { snapshotB.putAll(readSettings(countNotes = false)) }
        runCatching { snapshotB.putAll(readAudio()) }
        val pm = propertyManager
        if (readCar && pm != null) {
            runCatching { snapshotB.putAll(readCarProperties(pm, countNotes = false)) }
        } else if (carSnapshotTaken) {
            // 다시 읽지 않은(또는 연결이 끊겨 못 읽은) 차량 속성은 감시로 알게 된 마지막 값으로 둔다(없어진 것으로 보이지 않게)
            snapshotB.putAll(current.filterKeys { it.startsWith("prop:") })
            note("차량 속성 끝 값", if (readCar) "연결 끊김 — 변화 감시 값 사용" else "다시 읽지 않음(앱 재시작) — 변화 감시 값 사용")
        }
        unregisterAll()

        saveResult(buildResult(reason, snapshotB))
        AudioDiag.event("서라운드 인식 실험 끝 ($reason)")
        stateFlow.value = State(running = false, markers = markers.size, liveChanges = live.size, status = "끝: $reason")
        synchronized(lock) {
            handler = null
            thread?.quitSafely()
            thread = null
        }
    }

    // 차량(SDK 32)에서 쓸 수 있는 API 라 새 플랫폼의 사용 중단 표시는 무시한다
    @Suppress("DEPRECATION")
    private fun unregisterAll() {
        val resolver = appContext.contentResolver
        observers.forEach { runCatching { resolver.unregisterContentObserver(it) } }
        observers.clear()
        val am = appContext.getSystemService(AudioManager::class.java)
        deviceCallback?.let { cb -> runCatching { am?.unregisterAudioDeviceCallback(cb) } }
        deviceCallback = null
        propertyCallback?.let { cb -> runCatching { propertyManager?.unregisterCallback(cb) } }
        propertyCallback = null
        propertyManager = null
        runCatching { car?.disconnect() }
        car = null
    }

    // ── Settings 표 ─────────────────────────────────────────────────────

    private data class Table(val prefix: String, val label: String, val uri: Uri)

    private val tables by lazy {
        listOf(
            Table("system", "System", Settings.System.CONTENT_URI),
            Table("global", "Global", Settings.Global.CONTENT_URI),
            Table("secure", "Secure", Settings.Secure.CONTENT_URI),
        )
    }

    private fun readSettings(countNotes: Boolean): Map<String, String> {
        val result = HashMap<String, String>()
        val resolver = appContext.contentResolver
        for (table in tables) {
            val outcome =
                runCatching {
                    val cursor =
                        resolver.query(table.uri, arrayOf("name", "value"), null, null, null)
                            ?: return@runCatching "조회 결과 없음(null)"
                    var rows = 0
                    cursor.use {
                        val nameIndex = it.getColumnIndex("name")
                        val valueIndex = it.getColumnIndex("value")
                        while (it.moveToNext()) {
                            val name = if (nameIndex >= 0) it.getString(nameIndex) else null
                            if (name.isNullOrEmpty()) continue
                            result["${table.prefix}:$name"] = (if (valueIndex >= 0) it.getString(valueIndex) else null).clip()
                            rows++
                        }
                    }
                    "${rows}행"
                }.getOrElse { "전체 조회 실패(${it.javaClass.simpleName})" }
            if (countNotes) note("설정 ${table.label}", outcome)
        }
        return result
    }

    private fun registerSettingsObservers(h: Handler) {
        val resolver = appContext.contentResolver
        for (table in tables) {
            val observer =
                object : ContentObserver(h) {
                    override fun onChange(selfChange: Boolean, uri: Uri?) {
                        guarded { onSettingChanged(resolver, table, uri) }
                    }
                }
            runCatching {
                resolver.registerContentObserver(table.uri, true, observer)
                observers += observer
            }.onFailure { note("설정 ${table.label} 감시", "등록 실패(${it.javaClass.simpleName})") }
        }
    }

    private fun onSettingChanged(resolver: ContentResolver, table: Table, uri: Uri?) {
        if (finished) return
        val name = uri?.lastPathSegment?.takeIf { uri.pathSegments.size >= 2 }
        if (name == null) {
            addLive("${table.prefix}:(이름 없음)", "변경 알림 ${uri ?: ""}")
            return
        }
        val value =
            runCatching {
                when (table.prefix) {
                    "system" -> Settings.System.getString(resolver, name)
                    "global" -> Settings.Global.getString(resolver, name)
                    else -> Settings.Secure.getString(resolver, name)
                }.clip()
            }.getOrElse { "읽기 실패(${it.javaClass.simpleName})" }
        val key = "${table.prefix}:$name"
        current[key] = value
        addLive(key, value)
    }

    // ── 차량 속성 ───────────────────────────────────────────────────────

    private fun connectCar(h: Handler) {
        if (!AudioDiagCar.isSupported(appContext)) {
            note("차량 속성", "차량(AAOS) 아님")
            return
        }
        runCatching {
            car =
                // CarServiceLifecycleListener 는 넘긴 handler 와 상관없이 항상 메인 스레드로 온다(AOSP Car.java).
                // 속성 전체 읽기/등록(바인더 수백 번)이 메인을 막지 않고 finish() 와 순서가 맞도록 실험 스레드로 넘긴다.
                // 실험이 끝나 루퍼가 멈춘 뒤면 post 는 버려진다.
                Car.createCar(appContext, h, Car.CAR_WAIT_TIMEOUT_DO_NOT_WAIT) { connected, ready ->
                    h.post {
                        guarded {
                            if (finished) return@guarded
                            if (ready) {
                                onCarReady(connected, h)
                            } else {
                                propertyManager = null
                                propertyCallback = null
                                note("차량 서비스", "연결 끊김")
                            }
                        }
                    }
                }
        }.onFailure { note("차량 속성", "연결 실패(${it.javaClass.simpleName})") }
    }

    @Suppress("DEPRECATION")
    private fun onCarReady(connected: Car, h: Handler) {
        // 차량 서비스가 다시 붙은 경우 앞의 등록을 먼저 푼다(콜백이 두 번 걸리지 않게)
        propertyCallback?.let { old -> runCatching { propertyManager?.unregisterCallback(old) } }
        propertyCallback = null
        val pm =
            runCatching { connected.getCarManager(Car.PROPERTY_SERVICE) as CarPropertyManager }
                .onFailure { note("차량 속성", "관리자 없음(${it.javaClass.simpleName})") }
                .getOrNull() ?: return
        propertyManager = pm
        val values = readCarProperties(pm, countNotes = true)
        if (!carSnapshotTaken) {
            carSnapshotTaken = true
            snapshotA.putAll(values)
        }
        current.putAll(values)

        val callback =
            object : CarPropertyManager.CarPropertyEventCallback {
                override fun onChangeEvent(value: CarPropertyValue<*>) {
                    h.post { guarded { onCarProperty(value) } }
                }

                override fun onErrorEvent(propertyId: Int, areaId: Int) {
                    h.post { guarded { if (!finished) addLive(propertyKey(propertyId, areaId), "오류 이벤트") } }
                }
            }
        if (finished) return
        propertyCallback = callback
        var registered = 0
        var failed = 0
        val configs = runCatching { pm.propertyList }.getOrDefault(emptyList())
        for (config in configs) {
            if (config.changeMode != CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_ONCHANGE) continue
            val ok = runCatching { pm.registerCallback(callback, config.propertyId, CarPropertyManager.SENSOR_RATE_ONCHANGE) }.getOrDefault(false)
            if (ok) registered++ else failed++
        }
        note("차량 속성 변화 감시", "등록 ${registered}개, 실패 ${failed}개(연속 변화 속성은 제외)")
    }

    private fun onCarProperty(value: CarPropertyValue<*>) {
        if (finished) return
        val key = propertyKey(value.propertyId, value.areaId)
        val text = describe(value)
        // 등록 직후 현재값이 한 번 오므로 값이 실제로 달라졌을 때만 남긴다
        if (current[key] == text) return
        current[key] = text
        addLive(key, text)
    }

    private fun readCarProperties(pm: CarPropertyManager, countNotes: Boolean): Map<String, String> {
        val result = HashMap<String, String>()
        val configs =
            runCatching { pm.propertyList }
                .onFailure { if (countNotes) note("차량 속성", "목록 조회 실패(${it.javaClass.simpleName})") }
                .getOrNull() ?: return result
        var readFailed = 0
        var onChange = 0
        var continuous = 0
        var static = 0
        for (config in configs) {
            when (config.changeMode) {
                CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_ONCHANGE -> onChange++
                CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_CONTINUOUS -> continuous++
                else -> static++
            }
            val areas = config.areaIds.takeIf { it.isNotEmpty() } ?: intArrayOf(0)
            for (area in areas) {
                val key = propertyKey(config.propertyId, area)
                result[key] =
                    runCatching { describe(pm.getProperty<Any>(config.propertyId, area)) }
                        .getOrElse {
                            readFailed++
                            "읽기 실패(${it.javaClass.simpleName})"
                        }
            }
        }
        if (countNotes) {
            note("차량 속성", "${configs.size}개(변화 시 $onChange, 연속 $continuous, 고정 $static), 읽기 실패 ${readFailed}건")
        }
        return result
    }

    private fun propertyKey(propertyId: Int, areaId: Int): String {
        val name = runCatching { VehiclePropertyIds.toString(propertyId) }.getOrNull() ?: "0x${Integer.toHexString(propertyId)}"
        return "prop:$name@0x${Integer.toHexString(areaId)}"
    }

    @Suppress("DEPRECATION")
    private fun describe(value: CarPropertyValue<*>?): String {
        if (value == null) return "null"
        val status = if (value.status != CarPropertyValue.STATUS_AVAILABLE) " (상태 ${value.status})" else ""
        return (stringify(value.value) + status).clip()
    }

    private fun stringify(value: Any?): String =
        when (value) {
            null -> "null"
            is Array<*> -> value.joinToString(",", "[", "]") { stringify(it) }
            is IntArray -> value.joinToString(",", "[", "]")
            is LongArray -> value.joinToString(",", "[", "]")
            is FloatArray -> value.joinToString(",", "[", "]")
            is BooleanArray -> value.joinToString(",", "[", "]")
            is ByteArray -> value.joinToString("", "[", "]") { "%02x".format(it) }
            else -> value.toString()
        }

    // ── AudioManager ────────────────────────────────────────────────────

    @Suppress("DEPRECATION")
    private fun readAudio(): Map<String, String> {
        val result = HashMap<String, String>()
        val am = appContext.getSystemService(AudioManager::class.java) ?: return result
        runCatching {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            result["audio:출력 장치 목록"] = devices.map { it.id }.sorted().joinToString(",")
            devices.forEach { result["audio:장치${it.id}"] = describeDevice(it) }
        }.onFailure { note("오디오 장치", "조회 실패(${it.javaClass.simpleName})") }
        if (Build.VERSION.SDK_INT >= 32) {
            runCatching {
                val spatializer = am.spatializer
                result["audio:spatializer"] =
                    "가능=${spatializer.isAvailable} 켜짐=${spatializer.isEnabled} 레벨=${spatializer.immersiveAudioLevel}"
            }.onFailure { result["audio:spatializer"] = "조회 실패(${it.javaClass.simpleName})" }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { result["audio:encodedSurroundMode"] = am.encodedSurroundMode.toString() }
                .onFailure { result["audio:encodedSurroundMode"] = "조회 실패(${it.javaClass.simpleName})" }
            SURROUND_FORMATS.forEach { (format, name) ->
                result["audio:surroundFormat:$name"] =
                    runCatching { am.isSurroundFormatEnabled(format).toString() }.getOrElse { "조회 실패(${it.javaClass.simpleName})" }
            }
            runCatching {
                // 실험 채널(내비/음성 명령)이면 우리 음악은 그 usage 에 표식(ALLOW_CAPTURE_BY_NONE)이 붙어 나간다 —
                // AudioDiag.musicOutputDevices 와 같은 규칙. 미디어는 예전처럼 USAGE_MEDIA 전부.
                val channel = NavExperimentState.applied.value.channel
                val routes =
                    am.activePlaybackConfigurations
                        .filter {
                            val attrs = it.audioAttributes
                            usageRegex.find(attrs.toString())?.groupValues?.get(1) == channel.usageName &&
                                (channel == MusicOutputChannel.MEDIA || attrs.hasOwnMarker())
                        }.map { config -> config.audioDeviceInfo?.let { "${it.id}/${it.type}/${it.address}" } ?: "?" }
                        .distinct()
                result["audio:음악 출력 채널"] = channel.label
                result["audio:음악 출력 경로"] = routes.sorted().joinToString(",").ifEmpty { "(재생 중 아님)" }
            }
        }
        var answered = 0
        VENDOR_PARAM_KEYS.forEach { key ->
            val value = runCatching { am.getParameters(key).orEmpty() }.getOrElse { "조회 실패(${it.javaClass.simpleName})" }
            if (value.isNotEmpty()) answered++
            result["audio:param:$key"] = value.clip()
        }
        note("오디오 파라미터", "${VENDOR_PARAM_KEYS.size}개 중 값 있음 ${answered}개")
        runCatching { result["audio:음악 볼륨"] = "${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}" }
        runCatching { result["audio:모드"] = am.mode.toString() }
        return result
    }

    private val usageRegex = Regex("usage=(\\S+)")

    private fun describeDevice(device: AudioDeviceInfo): String {
        val encapsulation =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { device.encapsulationModes.joinToString(",") }.getOrDefault("?")
            } else {
                "-"
            }
        return buildString {
            append("type=${device.type} addr=${device.address} 이름=${device.productName}")
            append(" 채널마스크=${device.channelMasks.joinToString(",")} 채널수=${device.channelCounts.joinToString(",")}")
            append(" 인코딩=${device.encodings.joinToString(",")} 캡슐화=$encapsulation")
        }.clip()
    }

    private fun registerDeviceCallback(h: Handler) {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        val callback =
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) =
                    guarded {
                        if (finished) return@guarded
                        // 등록 직후 이미 있던 장치가 한 번 통째로 오므로, 기준 스냅샷에 없던 장치만 남긴다
                        addedDevices
                            .filter { it.isSink && !current.containsKey("audio:장치${it.id}") }
                            .forEach {
                                current["audio:장치${it.id}"] = describeDevice(it)
                                addLive("audio:장치 추가", describeDevice(it))
                            }
                    }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) =
                    guarded {
                        if (finished) return@guarded
                        removedDevices
                            .filter { it.isSink }
                            .forEach { addLive("audio:장치 제거", "id=${it.id} type=${it.type} addr=${it.address}") }
                    }
            }
        runCatching {
            am.registerAudioDeviceCallback(callback, h)
            deviceCallback = callback
        }.onFailure { note("오디오 장치 감시", "등록 실패(${it.javaClass.simpleName})") }
    }

    /** 콜백이 없는 오디오 값은 1초마다 다시 읽어 바뀐 것만 남긴다. */
    private fun pollAudio() {
        if (finished) return
        val fresh = readAudio()
        for ((key, value) in fresh) {
            if (current[key] != value) {
                current[key] = value
                addLive(key, value)
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastPartialSave >= PARTIAL_SAVE_MS) savePartial(force = false)
        synchronized(lock) { handler }?.postDelayed(pollRunnable, AUDIO_POLL_MS)
    }

    // ── 기록 ───────────────────────────────────────────────────────────

    private fun addLive(key: String, value: String) {
        if (live.size >= MAX_LIVE_EVENTS) {
            droppedEvents++
            return
        }
        live += SurroundAnalysis.LiveEvent(SystemClock.elapsedRealtime() - startElapsed, key, value)
        publish()
    }

    private fun note(source: String, text: String) {
        notes[source] = text
    }

    private fun publish(status: String? = null) {
        val previous = stateFlow.value
        stateFlow.value =
            previous.copy(
                running = !finished,
                markers = markers.size,
                liveChanges = live.size,
                status = status ?: previous.status,
            )
    }

    private fun savePartial(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPartialSave < PARTIAL_SAVE_MS) return
        lastPartialSave = now
        saveResult(buildResult(reason = null, snapshotB = null))
    }

    private fun buildResult(reason: String?, snapshotB: Map<String, String>?): String {
        val durationSec = (SystemClock.elapsedRealtime() - startElapsed) / 1000
        val header =
            buildString {
                append("${timeFormat.format(Date(startWall))} 시작, ${durationSec / 60}분 ${durationSec % 60}초")
                append(if (reason != null) " (끝: $reason)" else " (진행 중 저장 — 끝나지 않음)")
            }
        val sources = notes.entries.joinToString(" · ") { "${it.key} ${it.value}" }
        val lines =
            SurroundAnalysis.analyze(snapshotA, snapshotB, live, markers).toMutableList()
        lines.add(0, header)
        lines.add(1, "읽은 곳: $sources")
        if (droppedEvents > 0) lines += "(변화 기록 상한 ${MAX_LIVE_EVENTS}건 초과로 ${droppedEvents}건 버림)"
        return lines.take(MAX_RESULT_LINES).joinToString("\n")
    }

    private fun resultFile(context: Context): File = File(File(context.filesDir, "audio_diag").apply { mkdirs() }, RESULT_FILE)

    private fun saveResult(text: String) {
        resultFlow.value = text
        // 임시 파일에 다 쓴 뒤 이름을 바꾼다(같은 파일 시스템에서 원자적) — 쓰는 중 프로세스가 끝나도 앞 결과가 남는다
        runCatching {
            val target = resultFile(appContext)
            val tmp = File(target.parentFile, "$RESULT_FILE.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }
    }

    private fun readResultFile(context: Context): String = runCatching { resultFile(context).takeIf { it.exists() }?.readText() }.getOrNull().orEmpty()

    private fun String?.clip(): String = (this ?: "null").let { if (it.length > MAX_VALUE_CHARS) it.take(MAX_VALUE_CHARS) + "…" else it }
}

/** 서라운드 인식 실험의 판정. 안드로이드 API 없이 시험할 수 있게 분리했다. */
internal object SurroundAnalysis {
    data class LiveEvent(
        val tMs: Long,
        val key: String,
        val value: String,
    )

    data class Marker(
        val tMs: Long,
        val surroundOn: Boolean,
    )

    // 표시 버튼은 차량 설정에서 돌아온 뒤 누르므로 앞쪽 창을 넓게 본다. ±3초 안의 변화는 * 로 따로 표시.
    const val WINDOW_BEFORE_MS = 15_000L
    const val WINDOW_AFTER_MS = 3_000L
    const val CLOSE_MS = 3_000L

    /**
     * 표시(마커)와 변화 기록을 맞춰 본다. 각 변화는 그 변화를 창(앞 15초~뒤 3초) 안에 두는 표시 중 가장
     * 가까운 하나에만 센다(창이 겹쳐도 두 번 세지 않음). 어떤 값이 표시의 절반 이상(표시가 2개 이하면 전부)
     * 근처에서 바뀌었고, 표시와 무관한 때 바뀐 횟수가 그보다 많지 않으면 시점이 맞은 것이다.
     * 켬·끔 표시가 둘 다 있으면 그중 값까지 켬/끔과 맞는 것만 후보로 세고, 시점만 맞은 값(앱 전환마다
     * 바뀌는 값 등)은 약한 단서로 따로 적는다.
     */
    fun analyze(
        before: Map<String, String>,
        after: Map<String, String>?,
        events: List<LiveEvent>,
        marks: List<Marker>,
    ): List<String> {
        val lines = ArrayList<String>()
        val byKey = events.groupBy { it.key }

        fun near(event: LiveEvent, marker: Marker) =
            event.tMs >= marker.tMs - WINDOW_BEFORE_MS && event.tMs <= marker.tMs + WINDOW_AFTER_MS

        fun valueAt(key: String, t: Long): String? = byKey[key]?.lastOrNull { it.tMs <= t }?.value ?: before[key]

        data class Score(val key: String, val near: Int, val far: Int, val count: Int, val consistency: String?)

        // 창이 겹쳐도 각 변화는 가장 가까운 표시 하나에만 센다(Marker 는 값이 같으면 같은 것으로 보므로 번호로 센다)
        fun owner(event: LiveEvent): Int? =
            marks.indices.filter { near(event, marks[it]) }.minByOrNull { kotlin.math.abs(event.tMs - marks[it].tMs) }

        val scores =
            byKey.map { (key, keyEvents) ->
                val owners = keyEvents.map { owner(it) }
                val nearMarkers = owners.filterNotNull().toSet().size
                val far = owners.count { it == null }
                val onValues = marks.filter { it.surroundOn }.map { valueAt(key, it.tMs + WINDOW_AFTER_MS) }.toSet()
                val offValues = marks.filter { !it.surroundOn }.map { valueAt(key, it.tMs + WINDOW_AFTER_MS) }.toSet()
                val consistency =
                    if (onValues.size == 1 && offValues.size == 1 && onValues != offValues) {
                        "켬=${onValues.first()} / 끔=${offValues.first()}"
                    } else {
                        null
                    }
                Score(key, nearMarkers, far, keyEvents.size, consistency)
            }
        val needed = if (marks.size <= 2) marks.size else (marks.size + 1) / 2
        val bothKinds = marks.any { it.surroundOn } && marks.any { !it.surroundOn }
        val timingMatches =
            if (marks.isEmpty()) {
                emptyList()
            } else {
                scores
                    .filter { it.near >= maxOf(1, needed) && it.far <= it.near }
                    .sortedWith(compareByDescending<Score> { it.near }.thenBy { it.far })
            }
        val (candidates, timingOnly) =
            if (bothKinds) timingMatches.partition { it.consistency != null } else timingMatches to emptyList()

        lines +=
            when {
                marks.isEmpty() -> "결론: 표시가 없어 판단할 수 없음 — 서라운드를 바꿀 때마다 표시 버튼을 눌러 주세요"
                candidates.isEmpty() && timingOnly.isEmpty() -> "결론: 후보 없음 — 앱이 볼 수 있는 곳에는 서라운드 흔적이 없음"
                candidates.isEmpty() -> "결론: 켬/끔과 값이 맞는 후보 없음 — 시점만 맞은 값 ${timingOnly.size}개(약한 단서, 아래)"
                else ->
                    "결론: 서라운드와 같이 바뀐 값 후보: ${candidates.size}개" +
                        (if (!bothKinds) " (켬·끔 표시가 둘 다 있어야 값 일치를 확인할 수 있음)" else "") +
                        (if (timingOnly.isNotEmpty()) " · 시점만 맞은 값 ${timingOnly.size}개 따로" else "")
            }
        candidates.take(20).forEach {
            lines += "  후보 ${it.key}: 표시 ${it.near}/${marks.size}개 근처에서 바뀜, 무관한 때 ${it.far}회" +
                (it.consistency?.let { c -> " — 값이 켬/끔과 일치($c)" } ?: "")
        }
        timingOnly.take(20).forEach {
            lines += "  시점만 맞음 ${it.key}: 표시 ${it.near}/${marks.size}개 근처에서 바뀜, 무관한 때 ${it.far}회 (값은 켬/끔과 안 맞음)"
        }

        lines += "표시 ${marks.size}개 (각 표시 앞 15초~뒤 3초에 바뀐 값, *=±3초 안):"
        marks.forEachIndexed { index, marker ->
            val hits =
                events
                    .filter { near(it, marker) }
                    .groupBy { it.key }
                    .map { (key, keyEvents) ->
                        val closest = keyEvents.minBy { kotlin.math.abs(it.tMs - marker.tMs) }
                        val delta = (closest.tMs - marker.tMs) / 100 / 10f
                        val close = if (kotlin.math.abs(closest.tMs - marker.tMs) <= CLOSE_MS) "*" else ""
                        "$key=${closest.value}(${"%+.1f".format(Locale.US, delta)}초)$close"
                    }
            val label = if (marker.surroundOn) "켬" else "끔"
            lines += "  #${index + 1} +${marker.tMs / 1000}초 $label: ${if (hits.isEmpty()) "바뀐 값 없음" else hits.take(15).joinToString(", ")}" +
                if (hits.size > 15) " 외 ${hits.size - 15}개" else ""
        }

        lines += "실험 중 바뀐 값 ${byKey.size}종 (키: 횟수, 표시 근처 수):"
        scores
            .sortedWith(compareByDescending<Score> { it.near }.thenByDescending { it.count })
            .take(60)
            .forEach { lines += "  ${it.key}: ${it.count}회, 표시 근처 ${it.near}" }
        if (scores.size > 60) lines += "  … 외 ${scores.size - 60}종"

        if (after != null) {
            val keys = (before.keys + after.keys).toSortedSet()
            val diffs = keys.filter { before[it] != after[it] }
            lines += "처음↔끝 차이 ${diffs.size}개:"
            diffs.take(60).forEach { lines += "  $it: ${before[it] ?: "(없음)"} → ${after[it] ?: "(없음)"}" }
            if (diffs.size > 60) lines += "  … 외 ${diffs.size - 60}개"
        }
        return lines
    }
}
