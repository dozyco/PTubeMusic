/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

/**
 * 재생할 수 없는 라이브 방송 id 를 기억한다. 다시 고르거나 큐에서 다시 만나도 /player 를 보내지 않고 바로 건너뛰기
 * 위함이다. 항목마다 기억할 시간을 따로 둔다(방송 중 Station 은 [ttlMs], 공개 예정·종료 직후·프리미어는 더 짧게).
 * 시동을 껐다 켜도 유지되게 [load]/[save] 로 저장한다. 저장값은 항목의 만료 시각이다
 * (예전 형식 — 기억한 시각 — 은 이미 지난 시각이라 한 번 버려진다).
 */
internal class LiveStreamMemory(
    private val ttlMs: Long = 24 * 60 * 60_000L,
    private val maxEntries: Int = 200,
    private val clock: () -> Long = System::currentTimeMillis,
    private val load: () -> Map<String, Long> = { emptyMap() },
    private val save: (Map<String, Long>) -> Unit = {},
) {
    private val entries = LinkedHashMap<String, Long>()
    private var loaded = false

    @Synchronized
    fun isKnownLive(videoId: String): Boolean {
        ensureLoaded()
        val until = entries[videoId] ?: return false
        if (isLive(until, clock())) return true
        entries.remove(videoId)
        save(entries.toMap())
        return false
    }

    /** [videoId] 를 [entryTtlMs] 동안 기억한다([ttlMs] 를 넘지 않는다). */
    @Synchronized
    fun remember(
        videoId: String,
        entryTtlMs: Long = ttlMs,
    ) {
        ensureLoaded()
        val now = clock()
        entries.remove(videoId)
        entries[videoId] = now + entryTtlMs.coerceIn(1L, ttlMs)
        entries.entries.removeAll { !isLive(it.value, now) }
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        save(entries.toMap())
    }

    /** 만료 시각 [until] 이 아직 오지 않았고, 시계가 뒤로 가 터무니없이 먼 값도 아니다. */
    private fun isLive(
        until: Long,
        now: Long,
    ): Boolean = until - now in 1..ttlMs

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching { load() }.getOrNull()?.let { stored ->
            val now = clock()
            stored.entries
                .filter { isLive(it.value, now) }
                .sortedBy { it.value }
                .forEach { entries[it.key] = it.value }
        }
    }

    companion object {
        /** SharedPreferences 문자열 하나에 담는 형식("id=만료epochMs" 를 줄바꿈으로 잇는다). */
        fun encode(map: Map<String, Long>): String = map.entries.joinToString("\n") { "${it.key}=${it.value}" }

        fun decode(text: String?): Map<String, Long> =
            text
                ?.lineSequence()
                ?.mapNotNull { line ->
                    val idx = line.lastIndexOf('=')
                    if (idx <= 0) return@mapNotNull null
                    val at = line.substring(idx + 1).toLongOrNull() ?: return@mapNotNull null
                    line.substring(0, idx) to at
                }?.toMap()
                .orEmpty()
    }
}
