/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

internal data class CachedStreamUrl(
    val url: String,
    val requestHeaders: Map<String, String>,
    val clientName: String,
)

internal class StreamUrlCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
    }

    private data class Entry(
        val stream: CachedStreamUrl,
        val expiresAtMillis: Long,
    )

    private val entries =
        object : LinkedHashMap<String, Entry>(0, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean =
                size > maxEntries
        }
    private val generations = HashMap<String, Long>()

    init {
        require(maxEntries > 0) { "maxEntries must be greater than zero" }
    }

    operator fun get(mediaId: String): CachedStreamUrl? =
        synchronized(entries) {
            val entry = entries[mediaId] ?: return@synchronized null
            if (entry.expiresAtMillis <= currentTimeMillis()) {
                entries.remove(mediaId)
                advanceGeneration(mediaId)
                null
            } else {
                entry.stream
            }
        }

    fun clientName(mediaId: String): String? =
        synchronized(entries) { entries[mediaId]?.stream?.clientName }

    fun generation(mediaId: String): Long =
        synchronized(entries) { generations[mediaId] ?: 0L }

    fun put(
        mediaId: String,
        url: String,
        requestHeaders: Map<String, String>,
        clientName: String,
        expiresInSeconds: Int,
        expectedGeneration: Long = generation(mediaId),
    ): Boolean {
        val now = currentTimeMillis()
        val ttlMillis = expiresInSeconds.coerceAtLeast(0).toLong() * 1_000L
        val expiresAtMillis =
            runCatching { Math.addExact(now, ttlMillis) }
                .getOrDefault(Long.MAX_VALUE)

        synchronized(entries) {
            if ((generations[mediaId] ?: 0L) != expectedGeneration) return false
            entries[mediaId] =
                Entry(
                    stream = CachedStreamUrl(url, requestHeaders.toMap(), clientName),
                    expiresAtMillis = expiresAtMillis,
                )
            return true
        }
    }

    /**
     * 재생 중 거부된 [expectedUrl] 을 같은 파일의 새 URL 로 바꾼다. 그사이 다른 URL 로 바뀌었으면(새로 해석됨)
     * 건드리지 않는다. 세대를 올려 진행 중이던 해석이 옛 결과로 덮어쓰지 못하게 한다.
     * [onlyIfPresent] 면 항목이 지금도 [expectedUrl] 일 때만 바꾼다(무효화 뒤 시작된 폴백 해석과 겹치지 않게).
     */
    fun replaceUrl(
        mediaId: String,
        expectedUrl: String,
        newUrl: String,
        requestHeaders: Map<String, String>? = null,
        clientName: String? = null,
        expiresInSeconds: Int? = null,
        onlyIfPresent: Boolean = false,
    ): Boolean {
        val expiresAtMillis =
            expiresInSeconds?.let { seconds ->
                runCatching { Math.addExact(currentTimeMillis(), seconds.coerceAtLeast(0).toLong() * 1_000L) }
                    .getOrDefault(Long.MAX_VALUE)
            }
        synchronized(entries) {
            val current = entries[mediaId]
            if (current == null && onlyIfPresent) return false
            if (current != null && current.stream.url != expectedUrl) return false
            // 비어 있으면(만료·무효화됨) 새로 넣을 정보가 다 있을 때만 넣는다
            val headers = requestHeaders ?: current?.stream?.requestHeaders ?: return false
            val client = clientName ?: current?.stream?.clientName ?: return false
            val expiresAt = expiresAtMillis ?: current?.expiresAtMillis ?: return false
            advanceGeneration(mediaId)
            entries[mediaId] =
                Entry(
                    stream = CachedStreamUrl(newUrl, headers.toMap(), client),
                    expiresAtMillis = expiresAt,
                )
            return true
        }
    }

    fun invalidate(mediaId: String) {
        synchronized(entries) {
            entries.remove(mediaId)
            advanceGeneration(mediaId)
        }
    }

    private fun advanceGeneration(mediaId: String) {
        generations[mediaId] = (generations[mediaId] ?: 0L) + 1L
    }
}
