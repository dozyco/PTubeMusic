/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

/**
 * 스킵 안정화 대기(봇 플래그 예방). 연속 스킵은 곡마다 /player 를 터뜨리므로 해석을 미룬다.
 * 다음·이전(휠 연타 포함)·오류 건너뛰기([onManualTransition] 의 isSkip)는 첫 전환부터 [settleMs] 동안 미뤄 지나친
 * 곡은 요청 없이 버린다(첫 스킵을 바로 해석하면 연타 묶음마다 /player 가 1회 늘어난다).
 * 곡을 직접 고른 전환은 직전 수동 전환에서 [rapidWindowMs] 안이 아니면 바로 해석한다.
 * 큐 복원 같은 프로그램 전환은 기록하지 않는다(호출하는 쪽이 거른다).
 */
internal class ResolveSettleGate(
    private val rapidWindowMs: Long = 3_000L,
    private val settleMs: Long = 1_500L,
) {
    @Volatile
    private var lastTransitionMs = Long.MIN_VALUE / 2

    @Volatile
    private var settleUntilMs = Long.MIN_VALUE / 2

    @Synchronized
    fun onManualTransition(
        nowMs: Long,
        isSkip: Boolean,
    ) {
        if (isSkip || nowMs - lastTransitionMs < rapidWindowMs) settleUntilMs = nowMs + settleMs
        lastTransitionMs = nowMs
    }

    /** 해석 전에 더 기다려야 하는 시간(ms). 0 이면 바로 해석한다. */
    fun remainingWaitMs(nowMs: Long): Long = (settleUntilMs - nowMs).coerceAtLeast(0L)
}
