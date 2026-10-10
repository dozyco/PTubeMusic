/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.datastore.preferences.core.Preferences
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ATTACK_DELAY_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ATTACK_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_DEPTH_DB
import com.metrolist.music.constants.DEFAULT_NAV_COMP_ENABLED
import com.metrolist.music.constants.DEFAULT_NAV_COMP_HOLD_MS
import com.metrolist.music.constants.DEFAULT_NAV_COMP_RELEASE_MS
import com.metrolist.music.constants.NavCompAttackDelayMsKey
import com.metrolist.music.constants.NavCompAttackMsKey
import com.metrolist.music.constants.NavCompDepthDbKey
import com.metrolist.music.constants.NavCompEnabledKey
import com.metrolist.music.constants.NavCompHoldMsKey
import com.metrolist.music.constants.NavCompReleaseMsKey
import kotlinx.coroutines.flow.MutableStateFlow
import timber.log.Timber
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow

/** 티맵 보정 설정. 범위는 설정 화면 슬라이더와 같다. */
data class NavCompConfig(
    val enabled: Boolean = DEFAULT_NAV_COMP_ENABLED,
    val depthDb: Int = DEFAULT_NAV_COMP_DEPTH_DB,
    val attackDelayMs: Int = DEFAULT_NAV_COMP_ATTACK_DELAY_MS,
    val attackMs: Int = DEFAULT_NAV_COMP_ATTACK_MS,
    val holdMs: Int = DEFAULT_NAV_COMP_HOLD_MS,
    val releaseMs: Int = DEFAULT_NAV_COMP_RELEASE_MS,
) {
    /** 리포트·이벤트용 한 줄 요약. 예: 「켬 H=10 지연0/상승40/유지450/복귀800」 */
    val label: String
        get() = "${if (enabled) "켬" else "끔"} H=$depthDb 지연$attackDelayMs/상승$attackMs/유지$holdMs/복귀$releaseMs"

    /** 평소(내비 소리가 없을 때) 레벨. 꺼져 있으면 0 dB. */
    val restDb: Float
        get() = if (enabled) -depthDb.toFloat() else 0f

    fun coerced(): NavCompConfig =
        copy(
            depthDb = depthDb.coerceIn(DEPTH_RANGE),
            attackDelayMs = attackDelayMs.coerceIn(ATTACK_DELAY_RANGE),
            attackMs = attackMs.coerceIn(ATTACK_RANGE),
            holdMs = holdMs.coerceIn(HOLD_RANGE),
            releaseMs = releaseMs.coerceIn(RELEASE_RANGE),
        )

    companion object {
        val DEPTH_RANGE = 0..20
        val ATTACK_DELAY_RANGE = 0..300
        val ATTACK_RANGE = 0..300
        val HOLD_RANGE = 100..3000
        val RELEASE_RANGE = 0..3000
    }
}

fun Preferences.toNavCompConfig(): NavCompConfig =
    NavCompConfig(
        enabled = this[NavCompEnabledKey] ?: DEFAULT_NAV_COMP_ENABLED,
        depthDb = this[NavCompDepthDbKey] ?: DEFAULT_NAV_COMP_DEPTH_DB,
        attackDelayMs = this[NavCompAttackDelayMsKey] ?: DEFAULT_NAV_COMP_ATTACK_DELAY_MS,
        attackMs = this[NavCompAttackMsKey] ?: DEFAULT_NAV_COMP_ATTACK_MS,
        holdMs = this[NavCompHoldMsKey] ?: DEFAULT_NAV_COMP_HOLD_MS,
        releaseMs = this[NavCompReleaseMsKey] ?: DEFAULT_NAV_COMP_RELEASE_MS,
    ).coerced()

/**
 * 티맵 보정의 순수 모델. 시간은 밖에서 넘겨받고, 게인은 dB 로 구간별 직선이다.
 *
 * 평소(rest)는 -depth dB, 내비 안내 usage 소리가 나는 동안은 0 dB(player.volume 1.0)를 향한다.
 * 소리가 끝나면 hold 동안 그대로 두었다가 release 에 걸쳐 rest 로 돌아간다. 각 구간의 길이는
 * 움직이는 거리에 비례한다(depth 전체를 움직일 때 attack/release ms).
 */
class NavGainModel(
    val maxActiveMs: Long = 30_000,
    val fastFallMs: Int = 50,
    val enableGlideMs: Int = 500,
    val disableGlideMs: Int = 2_000,
    val tickMs: Long = 20,
) {
    var cfg = NavCompConfig()
        private set

    private var navActive = false
    private var carSound = false
    private var bypass = false
    private var boostAllowed = true

    /** 한 번 올라간 뒤 maxActiveMs 를 넘겨 강제로 내린 상태. 내비 소리가 실제로 끝나야 풀린다. */
    var latched = false
        private set

    var boosting = false
        private set

    private var riseT = 0L

    /** 지금 구간이 신호가 끝난 뒤의 유지·되돌림인지(빠른 내림·설정 글라이드는 아님). */
    private var releasing = false
    private var fromDb = 0f
    private var toDb = 0f
    private var durMs = 0f

    /** 지금 구간이 움직이기 시작하는 시각. 그 전까지는 시작값을 유지한다(유지·시작 지연). */
    var segmentStart = 0L
        private set

    val restDb: Float
        get() = cfg.restDb

    private val depth: Float
        get() = maxOf(cfg.depthDb.toFloat(), 0.01f)

    fun dbAt(t: Long): Float =
        when {
            t < segmentStart -> fromDb
            durMs <= 0f || t - segmentStart >= durMs -> toDb
            else -> fromDb + (toDb - fromDb) * ((t - segmentStart) / durMs)
        }

    fun segmentEnded(t: Long): Boolean = t >= segmentStart && (durMs <= 0f || t - segmentStart >= durMs)

    private fun seg(t: Long, target: Float, delay: Long, fullScaleMs: Int) {
        val cur = dbAt(t)
        fromDb = cur
        toDb = target
        segmentStart = t + delay
        // depth 가 방금 줄었으면(0 포함) 거리가 depth 보다 클 수 있다 — 한 구간은 attack/release 전체 길이를 넘지 않는다
        durMs = fullScaleMs * minOf(1f, abs(target - cur) / depth)
    }

    fun configure(new: NavCompConfig, t: Long, initial: Boolean) {
        val wasEnabled = cfg.enabled
        cfg = new
        if (initial) {
            fromDb = restDb
            toDb = restDb
            segmentStart = t
            durMs = 0f
            releasing = false
            evaluate(t)
            return
        }
        // 쉬는 레벨이 바뀌었으면 건너뛰지 않고 옮긴다. 유지·되돌림 중이면 남은 유지는 그대로 두고 목표만 바꾼다.
        if (!evaluate(t) && !boosting && toDb != restDb) {
            if (releasing && wasEnabled && new.enabled && !segmentEnded(t)) {
                if (t >= segmentStart) {
                    val cur = dbAt(t)
                    fromDb = cur
                    segmentStart = t
                }
                toDb = restDb
                durMs = (cfg.releaseMs * abs(restDb - fromDb) / depth).coerceAtMost(cfg.releaseMs.toFloat())
            } else {
                val cur = dbAt(t)
                fromDb = cur
                toDb = restDb
                segmentStart = t
                durMs = (if (wasEnabled && !new.enabled) disableGlideMs else enableGlideMs).toFloat()
                releasing = false
            }
        }
    }

    fun setNavActive(active: Boolean, t: Long) {
        navActive = active
        if (!active) latched = false
        evaluate(t)
    }

    fun setCarSound(active: Boolean, t: Long) {
        carSound = active
        if (!evaluate(t) && active) yieldToRest(t)
    }

    fun setBypass(value: Boolean, t: Long) {
        bypass = value
        if (!evaluate(t) && value) yieldToRest(t)
    }

    /** 올림은 이미 끝났지만 유지·되돌림으로 아직 쉬는 레벨보다 크면 곧바로(fastFallMs) 내린다. 내렸으면 true. */
    private fun yieldToRest(t: Long): Boolean {
        // 끄는 글라이드 중이면 쉬는 레벨(0 dB)이 지금보다 위라 여기서 걸러진다 — 위로 튀지 않는다
        if (boosting || dbAt(t) <= restDb + 0.01f) return false
        seg(t, restDb, 0, fastFallMs)
        releasing = false
        return true
    }

    /** 차량 서라운드를 '끔'으로 표시하면 올리지 않는다(쉬는 레벨은 그대로). */
    fun setBoostAllowed(allowed: Boolean, t: Long) {
        boostAllowed = allowed
        evaluate(t)
    }

    /** 감시 시간 초과 처리까지 포함한다. 올림 상태가 바뀌었으면 true. */
    fun evaluate(t: Long): Boolean {
        // 내비 소리가 이미 끝났으면(감시 시각 뒤에 늦게 처리된 하강 에지) 잠그지 않는다 — 잠그면 다음 안내 전체가 보정되지 않는다
        if (boosting && navActive && t - riseT >= maxActiveMs) latched = true
        val want = cfg.enabled && cfg.depthDb > 0 && navActive && !carSound && !bypass && boostAllowed && !latched
        if (want == boosting) return false
        boosting = want
        if (want) {
            riseT = t
            releasing = false
            seg(t, 0f, cfg.attackDelayMs.toLong(), cfg.attackMs)
        } else {
            val fast = carSound || bypass
            releasing = !fast && cfg.enabled
            val hold = if (fast || latched || !cfg.enabled || !boostAllowed) 0L else cfg.holdMs.toLong()
            val duration =
                when {
                    fast -> fastFallMs
                    !cfg.enabled -> disableGlideMs
                    else -> cfg.releaseMs
                }
            seg(t, restDb, hold, duration)
        }
        return true
    }

    /** 다음에 다시 계산해야 하는 시각. 더 바뀔 것이 없으면 null. */
    fun nextWakeAt(t: Long): Long? {
        val end = segmentStart + ceil(durMs).toLong()
        val segWake =
            when {
                t < segmentStart -> segmentStart
                t < end -> minOf(t + tickMs, end)
                else -> null
            }
        val watchdog = if (boosting) riseT + maxActiveMs else null
        return listOfNotNull(segWake, watchdog).minOrNull()
    }
}

/**
 * [NavGainModel] 을 메인 스레드에서 돌려 player.volume 배수(onGain)를 낸다.
 *
 * 모든 입력은 메인 스레드에서 들어오고, 같은 메시지 안에서 바로 onGain 까지 간다(감시기 에지 →
 * player.volume 사이에 post 지연이 없다). 램프는 경과 시간 기준이라 메인 스레드가 밀려도 단계만
 * 굵어지고 길이는 늘지 않는다. 0.1 dB 이상 바뀔 때만 쓰고, 구간 끝값은 정확히 쓴다.
 */
class NavGainController(
    private val onGain: (Float) -> Unit,
    private val onEvent: (String) -> Unit,
    private val onActiveChanged: (active: Boolean, depthDb: Int) -> Unit = { _, _ -> },
) {
    private val handler = Handler(Looper.getMainLooper())
    private val model = NavGainModel()
    private val tick = Runnable { step { } }
    private var released = false
    private var lastDb = Float.NaN
    private var boostAllowed = true

    // 올라갔다가 쉬는 레벨로 완전히 돌아올 때까지를 한 구간으로 묶어 요약을 남긴다
    private var intervalOpen = false
    private var intervalStart = 0L
    private var signals = 0
    private var minGapMs = Long.MAX_VALUE
    private var maxGapMs = 0L
    private var holdRerises = 0
    private var releaseRerises = 0
    private var lowestReriseDb = 0f
    private var lastFallAt = 0L

    /** 마지막으로 내보낸 게인(dB). */
    val gainDb: Float
        get() = if (lastDb.isNaN()) 0f else lastDb

    fun configure(cfg: NavCompConfig, initial: Boolean = false) {
        if (!initial && cfg == model.cfg) return
        step { now -> model.configure(cfg, now, initial) }
    }

    fun onNavActive(active: Boolean) =
        step { now ->
            Timber.tag(TAG).d("nav=%s", active)
            model.setNavActive(active, now)
        }

    fun onCarSound(active: Boolean) =
        step { now ->
            val wasBoosting = model.boosting
            val above = model.dbAt(now) > model.restDb + 0.01f
            model.setCarSound(active, now)
            if (active && (wasBoosting || above) && !model.boosting) onEvent("차량 경고음 감지 — 보정 해제")
        }

    fun setBypass(value: Boolean) = step { now -> model.setBypass(value, now) }

    /** 서라운드 '끔' 표시나 묻힘 없애기 실험 중이면 올리지 않는다. reason 은 이벤트에 남길 이유. */
    fun setBoostAllowed(allowed: Boolean, reason: String) {
        if (released || boostAllowed == allowed) return
        boostAllowed = allowed
        onEvent(if (allowed) "티맵 보정: 올림 허용($reason)" else "티맵 보정: 올리지 않음($reason — 평소 크기는 그대로)")
        step { now -> model.setBoostAllowed(allowed, now) }
    }

    fun release() {
        released = true
        handler.removeCallbacks(tick)
    }

    private fun step(change: (Long) -> Unit) {
        if (released) return
        val now = SystemClock.uptimeMillis()
        val wasBoosting = model.boosting
        val wasLatched = model.latched
        val dbBefore = model.dbAt(now)
        val inHold = !wasBoosting && now < model.segmentStart
        change(now)
        model.evaluate(now)
        if (model.latched && !wasLatched) onEvent("티맵 보정 최대 시간(${model.maxActiveMs / 1000}초) 초과 — 해제")
        if (!wasBoosting && model.boosting) onRise(now, dbBefore, inHold)
        if (wasBoosting && !model.boosting) lastFallAt = now
        apply(now)
    }

    private fun onRise(now: Long, dbBefore: Float, inHold: Boolean) {
        if (!intervalOpen) {
            intervalOpen = true
            intervalStart = now
            signals = 1
            minGapMs = Long.MAX_VALUE
            maxGapMs = 0L
            holdRerises = 0
            releaseRerises = 0
            lowestReriseDb = 0f
            onEvent("티맵 보정↑")
            onActiveChanged(true, model.cfg.depthDb)
            return
        }
        signals++
        val gap = now - lastFallAt
        minGapMs = minOf(minGapMs, gap)
        maxGapMs = maxOf(maxGapMs, gap)
        if (inHold) {
            holdRerises++
        } else {
            releaseRerises++
            lowestReriseDb = minOf(lowestReriseDb, dbBefore)
        }
    }

    private fun apply(now: Long) {
        val db = model.dbAt(now)
        val ended = model.segmentEnded(now)
        if (lastDb.isNaN() || abs(db - lastDb) >= WRITE_STEP_DB || (ended && db != lastDb)) {
            lastDb = db
            Timber.tag(TAG).v("gain %.1f dB", db)
            onGain(10f.pow(db / 20f).coerceAtMost(1f))
        }
        if (intervalOpen && !model.boosting && ended && db == model.restDb) closeInterval(now)
        handler.removeCallbacks(tick)
        model.nextWakeAt(now)?.let { handler.postAtTime(tick, it) }
    }

    private fun closeInterval(now: Long) {
        intervalOpen = false
        val gaps = if (signals > 1) "$minGapMs~${maxGapMs}ms" else "없음"
        val lowest = if (releaseRerises > 0) "%.1f".format(Locale.US, lowestReriseDb) else "-"
        onEvent(
            "티맵 보정 구간 ${"%.1f".format(Locale.US, (now - intervalStart) / 1000f)}초 · 신호 ${signals}개 · 틈 $gaps · " +
                "유지 중 재상승 ${holdRerises}회 · 되돌림 중 재상승 ${releaseRerises}회(최저 ${lowest}dB)",
        )
        onActiveChanged(false, model.cfg.depthDb)
    }

    private companion object {
        const val TAG = "PTubeNavComp"
        const val WRITE_STEP_DB = 0.1f
    }
}

/** 맞추기 카드와 서비스가 함께 보는 상태(같은 프로세스). */
object NavCompState {
    /** 「비교: 보정 잠시 끄기」. 켜져 있으면 올리지 않는다. */
    val bypass = MutableStateFlow(false)
}
