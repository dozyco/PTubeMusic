/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

/**
 * 진단(AudioDiag)이 새로 나타난 안내음 플레이어를 우리 것으로 볼지 정한다. 진단 스레드에서만 쓰는 순수 모델.
 *
 * 우리 소리는 모두 표식(ALLOW_CAPTURE_BY_NONE)을 달고 나온다: 맞추기 신호·티맵식 경고음 시험(PROBE), 상시 내비
 * 신호(KEEPER), 내비/음성 채널로 돌린 우리 음악(MUSIC). 표식만으로는 티맵이 같은 표식을 쓸 가능성을 배제할 수
 * 없으므로, 지금 켜져 있다고 알려진 개수까지만 우리 것으로 본다. 한 번 정한 판정은 플레이어가 목록에서 빠질
 * 때까지 바꾸지 않는다(그 판정은 AudioDiag 가 piid 별로 들고 있다).
 *
 * 맞추기 신호·상시 신호는 play() 직전에 [announce] 로 알리므로, 그 뒤 처음 나타나는 표식 붙은 내비 플레이어가
 * 그것이다. 알림 없이 나타나는 표식 붙은 플레이어(곡 전환·크로스페이드로 새로 만든 음악 트랙)는 음악 채널이면 음악이다.
 */
internal class OwnPlayerClassifier(
    private val pendingTtlMs: Long = 2_000,
) {
    enum class Kind(
        val label: String,
    ) {
        PROBE("맞추기 신호"),
        KEEPER("상시 내비 신호"),
        MUSIC("우리 음악"),
    }

    var probeOn = false
        private set
    var keeperOn = false
        private set

    /** 음악이 미디어가 아닌 채널로 나가면 그 usage 이름, 미디어면 null. */
    var musicUsage: String? = null

    private val pending = ArrayDeque<Pair<Kind, Long>>()

    /** 맞추기 신호·상시 신호가 곧 재생을 시작하거나(on) 멈췄음. */
    fun announce(
        kind: Kind,
        on: Boolean,
        now: Long,
    ) {
        when (kind) {
            Kind.PROBE -> probeOn = on
            Kind.KEEPER -> keeperOn = on
            Kind.MUSIC -> return
        }
        pending.removeAll { it.first == kind }
        if (on) pending.addLast(kind to now)
    }

    private fun limit(kind: Kind): Int =
        when (kind) {
            Kind.PROBE -> if (probeOn) 1 else 0
            Kind.KEEPER -> if (keeperOn) 1 else 0
            // 크로스페이드 중에는 음악 트랙이 둘이다
            Kind.MUSIC -> if (musicUsage != null) MAX_MUSIC_PLAYERS else 0
        }

    /**
     * 새로 나타난 플레이어의 판정. marked 는 우리 표식, claimed 는 지금 목록에서 이미 우리 것으로 잡힌 종류별 개수.
     * 우리 것이 아니면 null.
     */
    fun classify(
        usage: String,
        marked: Boolean,
        claimed: Map<Kind, Int>,
        now: Long,
    ): Kind? {
        if (!marked) return null
        pending.removeAll { now - it.second > pendingTtlMs }

        fun open(kind: Kind) = (claimed[kind] ?: 0) < limit(kind)

        if (usage == NAV_USAGE) {
            pending.firstOrNull { open(it.first) }?.let { entry ->
                pending.remove(entry)
                return entry.first
            }
        }
        if (usage == musicUsage && open(Kind.MUSIC)) return Kind.MUSIC
        if (usage == NAV_USAGE) return listOf(Kind.KEEPER, Kind.PROBE).firstOrNull(::open)
        return null
    }

    companion object {
        const val NAV_USAGE = "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE"
        const val MAX_MUSIC_PLAYERS = 2
    }
}
