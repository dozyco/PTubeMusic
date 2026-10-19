/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 차량 브라우즈용 메모리 캐시. 키마다 마지막 결과(와 [keepPrevious] 면 그 직전 결과)를 보관하고, 같은 키의 동시
 * 로드를 하나로 합친다. 로드는 호출자가 아니라 [scope] 에서 돌아서, 기다리던 요청 하나가 취소돼도 다른 요청은 영향이 없다.
 * 로더가 null 을 돌려주면(실패·타임아웃·빈 결과) 캐시하지 않고 이전 결과가 있으면 그걸 돌려준다.
 */
internal class CoalescingCache<K : Any, V : Any>(
    private val capacity: Int,
    // 직전 결과도 보관할지. 홈 피드처럼 peekPrevious 를 쓰는 캐시만 켠다(곡 목록은 두 벌이 남아 메모리만 차지).
    private val keepPrevious: Boolean = false,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry<V>(
        val value: V,
        val storedAtMs: Long,
        val previous: V?,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)
    private val inFlight = HashMap<K, CompletableDeferred<V?>>()

    // clear() 마다 올린다(lock 안에서만 접근). 비우기 전에 출발한 로드의 결과는 저장하지 않는다.
    private var generation = 0L

    /** 나이와 상관없이 마지막 결과. */
    fun peek(key: K): V? = synchronized(lock) { entries[key]?.value }

    /** 마지막 결과 직전의 결과(갱신 직후에도 차량이 들고 있는 예전 목록을 찾을 때). [keepPrevious] 일 때만 있다. */
    fun peekPrevious(key: K): V? = synchronized(lock) { entries[key]?.previous }

    /** 마지막 결과의 나이(ms). 없으면 null. */
    fun ageMs(key: K): Long? = synchronized(lock) { entries[key]?.let { clock() - it.storedAtMs } }

    fun put(key: K, value: V) = synchronized(lock) { store(key, value) }

    /** 계정이 바뀌면 전부 버린다. 이미 출발한 로드 결과도 저장하지 않는다(이전 계정 응답). */
    fun clear() =
        synchronized(lock) {
            entries.clear()
            inFlight.clear()
            generation++
        }

    /** 다음 [get] 은 새로 받게 하되, [peek] 으로는 계속 보이게 둔다(차량이 들고 있는 목록과 큐를 맞추려고). */
    fun markStale(key: K) {
        synchronized(lock) {
            val entry = entries[key] ?: return
            entries[key] = Entry(entry.value, Long.MIN_VALUE / 2, entry.previous)
        }
    }

    /**
     * [maxAgeMs] 보다 새 결과가 있으면 바로 돌려주고, 아니면 [loader] 를 (진행 중이면 합류해서) 기다린다.
     * 로드가 실패하면 오래된 결과라도 돌려준다.
     */
    suspend fun get(
        key: K,
        maxAgeMs: Long,
        scope: CoroutineScope,
        loader: suspend () -> V?,
    ): V? {
        var started: CompletableDeferred<V?>? = null
        var startedGeneration = 0L
        val pending =
            synchronized(lock) {
                val entry = entries[key]
                if (entry != null && clock() - entry.storedAtMs < maxAgeMs) return entry.value
                inFlight[key] ?: CompletableDeferred<V?>().also {
                    inFlight[key] = it
                    started = it
                    startedGeneration = generation
                }
            }
        started?.let { startLoad(key, it, startedGeneration, scope, loader) }
        return pending.await() ?: peek(key)
    }

    private fun startLoad(
        key: K,
        result: CompletableDeferred<V?>,
        startedGeneration: Long,
        scope: CoroutineScope,
        loader: suspend () -> V?,
    ) {
        scope
            .launch {
                val value =
                    try {
                        loader()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                synchronized(lock) {
                    if (value != null && startedGeneration == generation) store(key, value)
                    inFlight.remove(key, result)
                }
                result.complete(value)
            }.invokeOnCompletion {
                // 취소되거나 scope 가 이미 닫혔으면 기다리는 쪽이 영원히 매달리지 않게 끝낸다.
                synchronized(lock) { inFlight.remove(key, result) }
                result.complete(null)
            }
    }

    private fun store(key: K, value: V) {
        val previous = if (keepPrevious) entries[key]?.value else null
        entries[key] = Entry(value, clock(), previous)
        while (entries.size > capacity) {
            entries.remove(entries.keys.first())
        }
    }
}

/** 차량에서 누른 곡의 mediaId("부모/곡id")로 큐를 만드는 순수 함수들. */
internal object BrowseQueue {
    /** 곡 선택 결과를 플레이어에 넘길지. 그사이 더 최근 선택이 있었거나 결과가 비었으면 넘기지 않는다(지금 재생 유지). */
    fun isApplicable(
        requestGeneration: Long,
        latestGeneration: Long,
        itemCount: Int,
    ): Boolean = requestGeneration == latestGeneration && itemCount > 0

    /**
     * 누른 곡 하나로 시작한 큐에 나머지 목록을 붙인 뒤, 그 곡이 이미 최종 실패로 멈춰 있었으면 다음 곡으로 넘길지.
     * 멈춘 곡·누른 곡·지금 곡이 모두 같고, 오류가 남아 있고(그사이 다시 재생하지 않음), 넘길 곡이 생겼을 때만.
     */
    fun shouldContinueAfterAppend(
        stalledId: String?,
        tappedId: String,
        currentId: String?,
        hasError: Boolean,
        hasNext: Boolean,
    ): Boolean = stalledId == tappedId && currentId == tappedId && hasError && hasNext

    /** "artist/UC1/abc" → ("artist/UC1", "abc"). 곡 id 는 항상 마지막 조각이다. */
    fun splitMediaId(mediaId: String): Pair<String, String>? {
        val slash = mediaId.lastIndexOf('/')
        if (slash <= 0 || slash == mediaId.length - 1) return null
        return mediaId.substring(0, slash) to mediaId.substring(slash + 1)
    }

    /** 누른 곡 앞·뒤 목록(누른 곡 제외). 목록에 없으면 앞은 비우고 나머지 전부를 뒤에 둔다. */
    fun <T> around(
        items: List<T>,
        idOf: (T) -> String,
        songId: String,
    ): Pair<List<T>, List<T>> {
        val index = items.indexOfFirst { idOf(it) == songId }
        return if (index < 0) {
            emptyList<T>() to items
        } else {
            items.subList(0, index).filter { idOf(it) != songId } to
                items.subList(index + 1, items.size).filter { idOf(it) != songId }
        }
    }
}

/**
 * 연속 페이지(continuation)를 차례로 받아 모은다. 이미 본 continuation, [maxRequests] 회, 빈 응답 2번 연속,
 * [fetchNext] 실패(null)면 멈춘다. [budgetExceeded] 가 참이 되면 거기서 멈추되 그때까지 모은 목록은 버리지 않는다.
 */
internal suspend fun <T> collectPages(
    firstItems: List<T>,
    firstContinuation: String?,
    maxRequests: Int,
    budgetExceeded: () -> Boolean,
    fetchNext: suspend (String) -> Pair<List<T>, String?>?,
): List<T> {
    val items = firstItems.toMutableList()
    var continuation = firstContinuation
    val seen = HashSet<String>()
    var requests = 0
    var consecutiveEmpty = 0
    while (continuation != null && requests < maxRequests && !budgetExceeded()) {
        if (!seen.add(continuation)) break
        requests++
        val (pageItems, next) = fetchNext(continuation) ?: break
        if (pageItems.isEmpty()) {
            consecutiveEmpty++
            if (consecutiveEmpty >= 2) break
        } else {
            consecutiveEmpty = 0
            items += pageItems
        }
        continuation = next
    }
    return items
}

/** 홈 피드 스냅샷. [complete] = 마지막 페이지(continuation 없음 또는 최대 페이지)까지 다 받았는지. */
internal class HomeSnapshot<S>(
    val sections: List<S>,
    val complete: Boolean,
)

internal object HomeFeedPolicy {
    /** 일부만 받은 홈은 짧게만 믿고 다음 진입 때 나머지를 다시 받는다. */
    fun maxAgeMs(
        current: HomeSnapshot<*>?,
        fullMs: Long,
        partialMs: Long,
    ): Long = if (current?.complete == false) partialMs else fullMs

    /**
     * 새로 받은 결과 중 캐시에 넣을 것. null 이면 넣지 않는다(캐시는 기존 결과를 돌려준다).
     * 중간 페이지가 실패·타임아웃이면 이미 있는 완전한 스냅샷을 덮지 않는다.
     */
    fun <S> toStore(
        fetched: List<S>,
        complete: Boolean,
        current: HomeSnapshot<S>?,
    ): HomeSnapshot<S>? =
        when {
            fetched.isEmpty() -> null
            complete -> HomeSnapshot(fetched, complete = true)
            current?.complete == true -> null
            else -> HomeSnapshot(fetched, complete = false)
        }
}
