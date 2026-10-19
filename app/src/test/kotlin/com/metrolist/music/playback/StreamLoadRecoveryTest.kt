package com.metrolist.music.playback

import com.metrolist.music.playback.ForbiddenStreamDecider.Action
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLoadRecoveryTest {
    private var now = 1_000_000L
    private val tracker = StreamUrlTracker(maxEntries = 3, clock = { now })

    private fun meta(
        mediaId: String = "song",
        client: String = "WEB_REMIX",
        hasPot: Boolean = true,
        variant: String = StreamUrlTracker.VARIANT_RESOLVED,
        contentLength: Long? = 4_000_000L,
        lastModified: Long? = 1700000000000000L,
    ) = StreamUrlTracker.Meta(mediaId, client, 774, contentLength, lastModified, now, hasPot, variant)

    @Test
    fun `tracker counts requests and bytes per url`() {
        tracker.register("u1", meta())
        val first = tracker.onRequest("u1")!!
        assertEquals(1, first.requests)
        assertTrue(first.isFirstRequest)
        tracker.onBytes("u1", 512L * 1024)
        val second = tracker.onRequest("u1")!!
        assertEquals(2, second.requests)
        assertEquals(512L * 1024, second.bytesServed)
        assertFalse(second.isFirstRequest)
        now += 72_000
        assertEquals(72, second.secondsSinceResolved(now))
        assertNull(tracker.onRequest("unknown"))
    }

    @Test
    fun `latest url per song follows the newest registration and eviction`() {
        tracker.register("a1", meta(mediaId = "a"))
        tracker.register("a2", meta(mediaId = "a", variant = StreamUrlTracker.VARIANT_REFRESHED))
        assertEquals("a2", tracker.latest("a")?.url)
        tracker.register("b1", meta(mediaId = "b"))
        tracker.register("c1", meta(mediaId = "c"))
        tracker.register("d1", meta(mediaId = "d"))
        // 용량 3: 가장 오래된 a1, a2 가 빠지고 a 의 최신 항목도 사라진다
        assertNull(tracker.find("a1"))
        assertNull(tracker.latest("a"))
        assertEquals("d1", tracker.latest("d")?.url)
    }

    @Test
    fun `first request rejection of a pot url retries without pot once`() {
        tracker.register("u", meta(hasPot = true))
        val snap = tracker.onRequest("u")
        assertEquals(Action.RETRY_WITHOUT_POT, ForbiddenStreamDecider.decide(403, snap, refreshAllowed = true))

        tracker.register("u-nopot", meta(hasPot = false, variant = StreamUrlTracker.VARIANT_NO_POT))
        val noPot = tracker.onRequest("u-nopot")
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, noPot, refreshAllowed = true))
    }

    @Test
    fun `first request rejection without pot gives up to the fallback path`() {
        tracker.register("u", meta(hasPot = false))
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, tracker.onRequest("u"), refreshAllowed = true))
        // pot 제거 재시도는 WEB_REMIX 에만(TV 클라이언트의 pot 은 HEAD 가 거부해서 붙인 것)
        tracker.register("tv", meta(client = "TVHTML5", hasPot = true))
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, tracker.onRequest("tv"), refreshAllowed = true))
    }

    @Test
    fun `mid song rejection of web remix refreshes the same format`() {
        tracker.register("u", meta())
        tracker.onRequest("u")
        tracker.onBytes("u", 524_288)
        val reconnect = tracker.onRequest("u")
        assertEquals(Action.REFRESH_SAME_FORMAT, ForbiddenStreamDecider.decide(403, reconnect, refreshAllowed = true))
        assertEquals(Action.REFRESH_SAME_FORMAT, ForbiddenStreamDecider.decide(410, reconnect, refreshAllowed = true))
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, reconnect, refreshAllowed = false))
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(404, reconnect, refreshAllowed = true))
    }

    @Test
    fun `mid song rejection of other clients is left to the fallback path`() {
        tracker.register("v", meta(client = "VISIONOS", hasPot = false))
        tracker.onRequest("v")
        tracker.onBytes("v", 1)
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, tracker.onRequest("v"), refreshAllowed = true))
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, null, refreshAllowed = true))
    }

    @Test
    fun `swap is accepted only for byte identical files`() {
        val old = meta()
        assertTrue(ForbiddenStreamDecider.isSameFile(old, 774, 4_000_000L, 1700000000000000L))
        assertTrue(ForbiddenStreamDecider.isSameFile(old, 774, 4_000_000L, null))
        assertFalse(ForbiddenStreamDecider.isSameFile(old, 251, 4_000_000L, 1700000000000000L))
        assertFalse(ForbiddenStreamDecider.isSameFile(old, 774, 4_000_001L, 1700000000000000L))
        assertFalse(ForbiddenStreamDecider.isSameFile(old, 774, 4_000_000L, 1700000000000001L))
        assertFalse(ForbiddenStreamDecider.isSameFile(meta(contentLength = null), 774, null, null))
    }

    @Test
    fun `refresh budget limits per song and globally`() {
        val budget = SameFormatRefreshBudget(maxPerSong = 2, minIntervalMs = 20_000, clock = { now })
        assertTrue(budget.canRefresh("a"))
        assertNotNull(budget.tryAcquire("a"))
        // 전체 간격 20초 안에는 다른 곡도 안 된다
        assertFalse(budget.canRefresh("b"))
        assertNull(budget.tryAcquire("b"))
        now += 20_000
        assertNotNull(budget.tryAcquire("a"))
        now += 20_000
        // 곡당 2회 소진
        assertFalse(budget.canRefresh("a"))
        assertNull(budget.tryAcquire("a"))
        assertNotNull(budget.tryAcquire("b"))
        // 30분이 지나면 같은 곡도 다시 허용
        now += 31 * 60_000L
        assertNotNull(budget.tryAcquire("a"))
    }

    @Test
    fun `default refresh budget allows one same format refresh per song`() {
        val budget = SameFormatRefreshBudget(clock = { now })
        assertNotNull(budget.tryAcquire("a"))
        now += 20_000
        // 곡당 1회 — 갱신 URL 마저 거부되면 기존 폴백으로 넘겨 곡당 /player 가 HEAD(3회)를 넘지 않는다
        assertFalse(budget.canRefresh("a"))
        assertNull(budget.tryAcquire("a"))
        assertNotNull(budget.tryAcquire("b"))
    }

    @Test
    fun `released ticket restores the budget only when nothing was acquired after it`() {
        val budget = SameFormatRefreshBudget(clock = { now })
        val ticket = budget.tryAcquire("a")!!
        assertFalse(budget.canRefresh("a"))
        budget.release(ticket)
        // /player 를 보내기 전에 취소된 시도는 곡당·전체 예산을 쓰지 않는다
        assertTrue(budget.canRefresh("a"))
        assertTrue(budget.canRefresh("b"))
        val again = budget.tryAcquire("a")!!
        now += 20_000
        val other = budget.tryAcquire("b")!!
        // 다른 곡이 그 뒤에 예산을 썼으면 옛 사용권 반납은 무시한다
        budget.release(again)
        assertFalse(budget.canRefresh("a"))
        budget.release(other)
        now += 20_000
        assertFalse(budget.canRefresh("a"))
        assertTrue(budget.canRefresh("b"))
    }

    @Test
    fun `refreshed url rejected again on reconnect gives up to the fallback path`() {
        tracker.register("r", meta(variant = StreamUrlTracker.VARIANT_REFRESHED))
        tracker.onRequest("r")
        tracker.onOpened("r")
        tracker.onBytes("r", 524_288)
        val reconnect = tracker.onRequest("r")
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(403, reconnect, refreshAllowed = true))
        // 첫 요청에서 pot 이 거부된 재해석 URL 은 여전히 pot 만 빼고 다시 열 수 있다
        tracker.register("r2", meta(variant = StreamUrlTracker.VARIANT_REFRESHED, hasPot = true))
        assertEquals(Action.RETRY_WITHOUT_POT, ForbiddenStreamDecider.decide(403, tracker.onRequest("r2"), refreshAllowed = true))
    }

    @Test
    fun `only 403 and 410 mean the url itself was rejected`() {
        assertTrue(ForbiddenStreamDecider.isUrlRejected(403))
        assertTrue(ForbiddenStreamDecider.isUrlRejected(410))
        listOf(null, 404, 416, 500, 503).forEach { assertFalse(ForbiddenStreamDecider.isUrlRejected(it)) }
        tracker.register("u", meta())
        tracker.onRequest("u")
        tracker.onBytes("u", 1)
        val reconnect = tracker.onRequest("u")
        assertEquals(Action.GIVE_UP, ForbiddenStreamDecider.decide(500, reconnect, refreshAllowed = true))
        assertEquals(Action.REFRESH_SAME_FORMAT, ForbiddenStreamDecider.decide(410, reconnect, refreshAllowed = true))
    }

    @Test
    fun `network failure before any response still counts as first request`() {
        tracker.register("u", meta(hasPot = true))
        // 연결 시간 초과 등으로 응답 없이 끝난 요청(열리지도, 바이트도 없음)
        tracker.onRequest("u")
        val snap = tracker.onRequest("u")!!
        assertEquals(2, snap.requests)
        assertTrue(snap.isFirstRequest)
        assertEquals(Action.RETRY_WITHOUT_POT, ForbiddenStreamDecider.decide(403, snap, refreshAllowed = true))
    }

    @Test
    fun `accepted url with zero bytes is not first request`() {
        tracker.register("u", meta())
        tracker.onRequest("u")
        tracker.onOpened("u")
        val snap = tracker.onRequest("u")!!
        assertEquals(1, snap.opens)
        assertFalse(snap.isFirstRequest)
        assertEquals(Action.REFRESH_SAME_FORMAT, ForbiddenStreamDecider.decide(403, snap, refreshAllowed = true))
    }

    @Test
    fun `default tracker keeps as many urls as the stream url cache`() {
        val big = StreamUrlTracker(clock = { now })
        (0..64).forEach { big.register("u$it", meta(mediaId = "m$it")) }
        big.onRequest("u0")
        big.onBytes("u0", 1)
        val snapshot = big.onRequest("u0")
        assertNotNull(snapshot)
        assertNotNull(big.latest("m0"))
        assertEquals(Action.REFRESH_SAME_FORMAT, ForbiddenStreamDecider.decide(403, snapshot, refreshAllowed = true))
    }

    private data class Candidate(val itag: Int, val clen: Long?, val lmt: Long?)

    private fun pick(old: StreamUrlTracker.Meta, vararg candidates: Candidate) =
        ForbiddenStreamDecider.pickSameFile(old, candidates.toList(), { it.itag }, { it.clen }, { it.lmt })

    @Test
    fun `same file is picked among variants sharing an itag`() {
        val old = meta(contentLength = 1_200L, lastModified = 2L)
        val dubbed = Candidate(774, 1_000L, 1L)
        val original = Candidate(774, 1_200L, 2L)
        assertEquals(original, pick(old, dubbed, original))
        // 길이가 맞는 후보가 없으면 null
        assertNull(pick(old, dubbed, Candidate(774, 1_300L, 2L)))
        // 길이는 같고 lmt 만 다르면 다른 파일
        assertNull(pick(old, Candidate(774, 1_200L, 3L)))
        // lmt 가 한쪽만 없으면 길이로 허용
        assertEquals(Candidate(774, 1_200L, null), pick(old, dubbed, Candidate(774, 1_200L, null)))
        assertEquals(Candidate(774, 1_200L, 9L), pick(meta(contentLength = 1_200L, lastModified = null), Candidate(774, 1_200L, 9L)))
        // lmt 가 정확히 같은 후보를 null 후보보다 먼저 고른다
        assertEquals(original, pick(old, Candidate(774, 1_200L, null), original))
        // 받던 파일의 길이를 모르면 이어 받을 수 없다
        assertNull(pick(meta(contentLength = null), original))
        // itag 가 다르면 고르지 않는다
        assertNull(pick(old, Candidate(251, 1_200L, 2L)))
    }

    @Test
    fun `shared refresh is joined only for the same failed url while running or after success`() {
        val shared = SharedSameFormatRefreshes<String>(reuseWindowMs = 60_000, clock = { now })
        val running = CompletableDeferred<String?>()
        shared.put("a", "u1", running)
        assertSame(running, shared.joinable("a", "u1"))
        assertNull(shared.joinable("a", "other"))
        assertNull(shared.joinable("b", "u1"))
        running.complete("u2")
        assertSame(running, shared.joinable("a", "u1"))
        now += 60_000
        assertNull(shared.joinable("a", "u1"))

        val failed = CompletableDeferred<String?>()
        shared.put("c", "x1", failed)
        failed.complete(null)
        assertNull(shared.joinable("c", "x1"))

        val cancelled = CompletableDeferred<String?>()
        shared.put("d", "y1", cancelled)
        cancelled.cancel()
        assertNull(shared.joinable("d", "y1"))
    }

    @Test
    fun `pot rejection needs two different songs within the window`() {
        val evidence = PotRejectionEvidence(windowMs = 10 * 60_000L, clock = { now })
        assertFalse(evidence.record("a"))
        assertFalse(evidence.record("a"))
        assertTrue(evidence.record("b"))

        evidence.reset()
        assertFalse(evidence.record("a"))
        now += 10 * 60_000L
        // 첫 곡이 창을 벗어난 뒤 온 두 번째 곡은 증거가 되지 않는다
        assertFalse(evidence.record("b"))
        evidence.reset()
        assertFalse(evidence.record("c"))
    }

    @Test
    fun `rate limiter reports how many events were suppressed`() {
        val limiter = DiagRateLimiter(maxEvents = 2, windowMs = 60_000, clock = { now })
        assertEquals(0, limiter.tryAcquire())
        assertEquals(0, limiter.tryAcquire())
        assertNull(limiter.tryAcquire())
        assertNull(limiter.tryAcquire())
        now += 60_000
        assertEquals(2, limiter.tryAcquire())
        assertEquals(0, limiter.tryAcquire())
    }
}
