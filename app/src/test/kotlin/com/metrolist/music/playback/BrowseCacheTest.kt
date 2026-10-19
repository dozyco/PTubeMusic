package com.metrolist.music.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class BrowseCacheTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 1_000L

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `fresh entry is returned without loading`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        val loads = AtomicInteger()
        assertEquals("a", cache.get("k", 10_000, scope) { loads.incrementAndGet(); "a" })
        now += 9_999
        assertEquals("a", cache.get("k", 10_000, scope) { loads.incrementAndGet(); "b" })
        assertEquals(1, loads.get())
    }

    @Test
    fun `concurrent requests share a single load`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        val loads = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val waiters =
            (1..8).map {
                async(Dispatchers.Default) {
                    cache.get("home", 10_000, scope) {
                        loads.incrementAndGet()
                        gate.await()
                        "sections"
                    }
                }
            }
        // 모두 대기열에 들어갈 시간을 준 뒤 로드를 끝낸다
        while (loads.get() == 0) Thread.sleep(5)
        Thread.sleep(50)
        gate.complete(Unit)
        assertEquals(List(8) { "sections" }, waiters.awaitAll())
        assertEquals(1, loads.get())
    }

    @Test
    fun `expired entry reloads and keeps the previous value`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, keepPrevious = true, clock = { now })
        cache.get("home", 600_000, scope) { "v1" }
        now += 600_000
        assertEquals("v2", cache.get("home", 600_000, scope) { "v2" })
        assertEquals("v2", cache.peek("home"))
        assertEquals("v1", cache.peekPrevious("home"))
    }

    @Test
    fun `default cache does not keep the previous value`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        cache.get("k", 1_000, scope) { "v1" }
        now += 1_000
        assertEquals("v2", cache.get("k", 1_000, scope) { "v2" })
        assertEquals("v2", cache.peek("k"))
        assertNull(cache.peekPrevious("k"))
    }

    @Test
    fun `clear drops every entry and forces a reload`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, keepPrevious = true, clock = { now })
        cache.put("home", "v1")
        cache.put("home", "v2")
        cache.clear()
        assertNull(cache.peek("home"))
        assertNull(cache.peekPrevious("home"))
        assertNull(cache.ageMs("home"))
        val loads = AtomicInteger()
        assertEquals("v3", cache.get("home", 600_000, scope) { loads.incrementAndGet(); "v3" })
        assertEquals(1, loads.get())
    }

    @Test
    fun `a load that started before clear is not stored`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val waiter =
            async(Dispatchers.Default) {
                cache.get("liked", 180_000, scope) {
                    started.complete(Unit)
                    gate.await()
                    "old-account"
                }
            }
        started.await()
        cache.clear()
        gate.complete(Unit)
        waiter.await()
        assertNull(cache.peek("liked"))
    }

    @Test
    fun `tap result applies only to the latest non empty selection`() {
        assertTrue(BrowseQueue.isApplicable(requestGeneration = 1, latestGeneration = 1, itemCount = 3))
        assertFalse(BrowseQueue.isApplicable(requestGeneration = 1, latestGeneration = 2, itemCount = 3))
        assertFalse(BrowseQueue.isApplicable(requestGeneration = 2, latestGeneration = 2, itemCount = 0))
    }

    @Test
    fun `stalled tapped song continues only when the list arrived for it`() {
        assertTrue(BrowseQueue.shouldContinueAfterAppend("x", "x", "x", hasError = true, hasNext = true))
        // 오류가 지워짐(사용자가 다시 재생)
        assertFalse(BrowseQueue.shouldContinueAfterAppend("x", "x", "x", hasError = false, hasNext = true))
        // 다른 곡
        assertFalse(BrowseQueue.shouldContinueAfterAppend("x", "x", "y", hasError = true, hasNext = true))
        assertFalse(BrowseQueue.shouldContinueAfterAppend("y", "x", "x", hasError = true, hasNext = true))
        assertFalse(BrowseQueue.shouldContinueAfterAppend(null, "x", "x", hasError = true, hasNext = true))
        // 다음 곡 없음
        assertFalse(BrowseQueue.shouldContinueAfterAppend("x", "x", "x", hasError = true, hasNext = false))
    }

    @Test
    fun `partial home result never replaces a complete snapshot`() {
        val complete = HomeSnapshot(listOf("a", "b", "c"), complete = true)
        val partial = HomeSnapshot(listOf("a"), complete = false)
        assertNull(HomeFeedPolicy.toStore(emptyList<String>(), complete = true, current = null))
        assertEquals(true, HomeFeedPolicy.toStore(listOf("a", "b"), complete = true, current = partial)?.complete)
        assertNull(HomeFeedPolicy.toStore(listOf("a"), complete = false, current = complete))
        assertEquals(false, HomeFeedPolicy.toStore(listOf("a"), complete = false, current = null)?.complete)
        assertEquals(listOf("a", "b"), HomeFeedPolicy.toStore(listOf("a", "b"), complete = false, current = partial)?.sections)
        assertEquals(600_000L, HomeFeedPolicy.maxAgeMs(null, 600_000, 60_000))
        assertEquals(600_000L, HomeFeedPolicy.maxAgeMs(complete, 600_000, 60_000))
        assertEquals(60_000L, HomeFeedPolicy.maxAgeMs(partial, 600_000, 60_000))
    }

    @Test
    fun `collecting pages keeps what was fetched when the budget runs out`() = runBlocking {
        var calls = 0
        val pages = mapOf("c1" to (listOf(3, 4) to "c2"), "c2" to (listOf(5) to "c3"), "c3" to (listOf(6) to null))
        val partial =
            collectPages(listOf(1, 2), "c1", maxRequests = 50, budgetExceeded = { calls >= 2 }) { c -> calls++; pages[c] }
        assertEquals(listOf(1, 2, 3, 4, 5), partial)
        val all = collectPages(listOf(1, 2), "c1", maxRequests = 50, budgetExceeded = { false }) { c -> pages[c] }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), all)
    }

    @Test
    fun `collecting pages stops on repeats empties request cap and failures`() = runBlocking {
        // 같은 continuation 이 다시 오면 멈춘다
        val looping = collectPages(listOf(1), "c", maxRequests = 50, budgetExceeded = { false }) { listOf(2) to "c" }
        assertEquals(listOf(1, 2), looping)
        // 빈 응답 2번 연속이면 멈춘다
        var n = 0
        val empties = collectPages(listOf(1), "c0", maxRequests = 50, budgetExceeded = { false }) { emptyList<Int>() to "c${++n}" }
        assertEquals(listOf(1), empties)
        assertEquals(2, n)
        // 요청 상한
        var m = 0
        val capped = collectPages(emptyList<Int>(), "c0", maxRequests = 3, budgetExceeded = { false }) { listOf(++m) to "c$m" }
        assertEquals(listOf(1, 2, 3), capped)
        // 실패(null)면 그때까지의 목록
        val failed = collectPages(listOf(1), "c", maxRequests = 50, budgetExceeded = { false }) { null }
        assertEquals(listOf(1), failed)
    }

    @Test
    fun `failed load returns the stale value and is not cached`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        cache.get("k", 1_000, scope) { "old" }
        now += 5_000
        assertEquals("old", cache.get("k", 1_000, scope) { null })
        assertEquals("old", cache.get("k", 1_000, scope) { throw IllegalStateException("boom") })
        assertEquals(5_000L, cache.ageMs("k"))
    }

    @Test
    fun `failed first load returns null`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 4, clock = { now })
        assertNull(cache.get("k", 1_000, scope) { null })
        assertNull(cache.peek("k"))
    }

    @Test
    fun `least recently used entry is evicted beyond capacity`() = runBlocking {
        val cache = CoalescingCache<String, String>(capacity = 2, clock = { now })
        cache.put("a", "1")
        cache.put("b", "2")
        cache.peek("a")
        cache.put("c", "3")
        assertEquals("1", cache.peek("a"))
        assertNull(cache.peek("b"))
        assertEquals("3", cache.peek("c"))
    }

    @Test
    fun `stale mark forces a reload but keeps the shown list visible`() = runBlocking {
        val cache = CoalescingCache<String, List<String>>(capacity = 4, clock = { now })
        cache.put("playlist/LP_LIKED", listOf("a", "b"))
        cache.markStale("playlist/LP_LIKED")
        assertEquals(listOf("a", "b"), cache.peek("playlist/LP_LIKED"))
        assertEquals(listOf("b"), cache.get("playlist/LP_LIKED", 180_000, scope) { listOf("b") })
    }

    @Test
    fun `media id splits into parent and song id`() {
        assertEquals("playlist/LP_LIKED" to "abc", BrowseQueue.splitMediaId("playlist/LP_LIKED/abc"))
        assertEquals("artist/UC1" to "__shuffle__", BrowseQueue.splitMediaId("artist/UC1/__shuffle__"))
        assertEquals("song" to "abc", BrowseQueue.splitMediaId("song/abc"))
        assertNull(BrowseQueue.splitMediaId("abc"))
        assertNull(BrowseQueue.splitMediaId("song/"))
        assertNull(BrowseQueue.splitMediaId("/abc"))
    }

    @Test
    fun `items around the tapped song exclude it`() {
        val songs = listOf("a", "b", "c", "d")
        assertEquals(listOf("a", "b") to listOf("d"), BrowseQueue.around(songs, { it }, "c"))
        assertEquals(emptyList<String>() to listOf("b", "c", "d"), BrowseQueue.around(songs, { it }, "a"))
        assertEquals(emptyList<String>() to songs, BrowseQueue.around(songs, { it }, "x"))
        assertEquals(listOf("a") to listOf("c"), BrowseQueue.around(listOf("a", "b", "c", "b"), { it }, "b").let { (before, after) ->
            before to after.filter { it != "b" }
        })
    }
}
