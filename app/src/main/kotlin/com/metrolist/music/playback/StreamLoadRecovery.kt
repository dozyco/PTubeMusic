/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.io.EOFException
import java.io.IOException

/**
 * 해석한 스트림 URL 마다 어떤 곡·클라이언트·포맷인지와, 그 URL 로 실제 HTTP 요청을 몇 번 보냈고(요청 수),
 * 서버가 몇 번 받아 줬고(2xx 로 열림), 몇 바이트를 받았는지 기록한다. 재생 중 403 을 '새 URL 첫 요청 거부'와
 * '받던 URL 의 이어받기 거부'로 가르는 데 쓴다.
 * 로더 스레드(요청)와 메인 스레드(진단)가 함께 쓰므로 모든 접근을 동기화한다.
 */
internal class StreamUrlTracker(
    // songUrlCache 가 다시 내줄 수 있는 URL(최대 500곡·약 6시간)은 모두 기억해야 재생 중 403 을 같은 포맷으로 살린다.
    // 64 로 두면 긴 주행 뒤 다시 듣는 곡의 캐시 URL 이 밀려나 GIVE_UP→VISIONOS 251 로 떨어지고 cipher 재조회까지 일어난다.
    private val maxEntries: Int = StreamUrlCache.DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long,
) {
    data class Meta(
        val mediaId: String,
        val clientName: String,
        val itag: Int,
        val contentLength: Long?,
        val lastModified: Long?,
        val resolvedAtMs: Long,
        val hasPot: Boolean,
        val variant: String = VARIANT_RESOLVED,
    )

    data class Snapshot(
        val url: String,
        val meta: Meta,
        val requests: Int,
        val bytesServed: Long,
        val failures: Int,
        val opens: Int = 0,
    ) {
        /**
         * 이 URL 을 서버가 한 번도 받아 준 적이 없다(2xx 로 열린 적도, 바이트를 내준 적도 없음). 네트워크 오류로
         * 끝난 요청은 세지 않는다. [requests] 는 진단용으로만 쓴다.
         */
        val isFirstRequest: Boolean get() = opens == 0 && bytesServed == 0L

        fun secondsSinceResolved(nowMs: Long): Long = (nowMs - meta.resolvedAtMs) / 1000
    }

    private class Entry(val meta: Meta) {
        var requests = 0
        var opens = 0
        var bytes = 0L
        var failures = 0
    }

    private val latestByMedia = HashMap<String, String>()
    private val entries =
        object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean {
                if (size <= maxEntries) return false
                if (latestByMedia[eldest.value.meta.mediaId] == eldest.key) latestByMedia.remove(eldest.value.meta.mediaId)
                return true
            }
        }

    fun now(): Long = clock()

    @Synchronized
    fun register(url: String, meta: Meta) {
        entries[url] = Entry(meta)
        latestByMedia[meta.mediaId] = url
    }

    /** 이 URL 로 HTTP 요청을 하나 보낸다. 모르는 URL 이면 null. */
    @Synchronized
    fun onRequest(url: String): Snapshot? {
        val entry = entries[url] ?: return null
        entry.requests++
        return entry.snapshot(url)
    }

    /** 서버가 이 URL 요청을 받아 줬다(2xx 로 열림). */
    @Synchronized
    fun onOpened(url: String) {
        entries[url]?.let { it.opens++ }
    }

    @Synchronized
    fun onBytes(url: String, count: Long) {
        entries[url]?.let { it.bytes += count }
    }

    @Synchronized
    fun onFailure(url: String) {
        entries[url]?.let { it.failures++ }
    }

    @Synchronized
    fun find(url: String): Snapshot? = entries[url]?.snapshot(url)

    @Synchronized
    fun latest(mediaId: String): Snapshot? = latestByMedia[mediaId]?.let { url -> entries[url]?.snapshot(url) }

    private fun Entry.snapshot(url: String) = Snapshot(url, meta, requests, bytes, failures, opens)

    companion object {
        const val VARIANT_RESOLVED = "resolve"
        const val VARIANT_NO_POT = "no-pot"
        const val VARIANT_REFRESHED = "refresh"
    }
}

/** googlevideo 가 403/410 을 준 요청을 어떻게 살릴지 정한다(순수 로직). */
internal object ForbiddenStreamDecider {
    enum class Action {
        /** pot 을 붙인 새 URL 이 첫 요청부터 거부됨 → 같은 URL 에서 pot 만 빼고 한 번 더. */
        RETRY_WITHOUT_POT,

        /** 받던 WEB_REMIX URL 의 이어받기가 거부됨 → 같은 itag 의 새 URL 로 같은 위치부터 이어 받기. */
        REFRESH_SAME_FORMAT,
        GIVE_UP,
    }

    /** URL 자체가 거부된 응답(같은 URL 로 다시 보내도 결과가 같다). */
    fun isUrlRejected(responseCode: Int?): Boolean = responseCode == 403 || responseCode == 410

    fun decide(
        responseCode: Int,
        snapshot: StreamUrlTracker.Snapshot?,
        refreshAllowed: Boolean,
    ): Action {
        if (!isUrlRejected(responseCode)) return Action.GIVE_UP
        val s = snapshot ?: return Action.GIVE_UP
        val isWebRemix = s.meta.clientName == WEB_REMIX
        return when {
            s.isFirstRequest && isWebRemix && s.meta.hasPot && s.meta.variant != StreamUrlTracker.VARIANT_NO_POT ->
                Action.RETRY_WITHOUT_POT
            s.isFirstRequest -> Action.GIVE_UP
            // 재해석한 URL 도 이어받기에서 거부됨 → 같은 포맷 재해석이 이미 한 번 실패한 것이라 폴백으로 넘긴다
            s.meta.variant == StreamUrlTracker.VARIANT_REFRESHED -> Action.GIVE_UP
            isWebRemix && refreshAllowed -> Action.REFRESH_SAME_FORMAT
            else -> Action.GIVE_UP
        }
    }

    private const val WEB_REMIX = "WEB_REMIX"

    /**
     * 같은 itag 라도 자동 더빙 오디오 트랙·DRC 변형처럼 다른 파일이 여러 개 올 수 있다. 후보 가운데 받던 파일과
     * 길이(가능하면 lmt 도)가 같은 것만 이어 받을 수 있다. lmt 까지 정확히 같은 후보를 먼저 고르고, 없으면
     * [isSameFile] 규칙(lmt 한쪽이 없으면 허용)으로 고른다. 맞는 후보가 없으면 null.
     */
    fun <T> pickSameFile(
        old: StreamUrlTracker.Meta,
        candidates: List<T>,
        itag: (T) -> Int,
        contentLength: (T) -> Long?,
        lastModified: (T) -> Long?,
    ): T? =
        candidates.firstOrNull {
            old.lastModified != null && lastModified(it) == old.lastModified &&
                isSameFile(old, itag(it), contentLength(it), lastModified(it))
        } ?: candidates.firstOrNull { isSameFile(old, itag(it), contentLength(it), lastModified(it)) }

    /** 새 URL 이 바이트 단위로 같은 파일인가. 다르면 이미 받은 바이트와 위치가 어긋나므로 이어 받을 수 없다. */
    fun isSameFile(
        old: StreamUrlTracker.Meta,
        newItag: Int,
        newContentLength: Long?,
        newLastModified: Long?,
    ): Boolean =
        old.itag == newItag &&
            old.contentLength != null && old.contentLength == newContentLength &&
            (old.lastModified == null || newLastModified == null || old.lastModified == newLastModified)
}

/**
 * 같은 포맷 재해석(/player 1회)의 상한. 곡당 [maxPerSong] 회, 전체로는 [minIntervalMs] 에 1회까지만 한다.
 * 곡당 1회 — 갱신 URL 마저 거부되면 기존 폴백(메모 재사용 + 폴백 클라이언트 1회)으로 넘겨, 곡당 인증 /player 가
 * HEAD 경로(해석+메인+폴백=3회)를 넘지 않는다(계정 요청량을 늘리지 않기 위함).
 */
internal class SameFormatRefreshBudget(
    private val maxPerSong: Int = 1,
    private val minIntervalMs: Long = 20_000L,
    private val songWindowMs: Long = 30 * 60_000L,
    private val clock: () -> Long,
) {
    /** [tryAcquire] 로 얻은 사용권. /player 를 보내기 전에 취소되면 [release] 로 돌려준다. */
    class Ticket internal constructor(
        val mediaId: String,
        internal val acquiredAtMs: Long,
        internal val previousLastRefreshAtMs: Long,
        internal val previousPerSong: Pair<Long, Int>?,
    )

    private val perSong =
        object : LinkedHashMap<String, Pair<Long, Int>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Int>>) = size > 64
        }
    private var lastRefreshAtMs = Long.MIN_VALUE / 2

    @Synchronized
    fun canRefresh(mediaId: String): Boolean = remaining(mediaId, clock()) > 0 && clock() - lastRefreshAtMs >= minIntervalMs

    @Synchronized
    fun tryAcquire(mediaId: String): Ticket? {
        val now = clock()
        if (now - lastRefreshAtMs < minIntervalMs) return null
        if (remaining(mediaId, now) <= 0) return null
        val previous = perSong[mediaId]
        val (since, used) = previous?.takeIf { now - it.first < songWindowMs } ?: (now to 0)
        val ticket = Ticket(mediaId, now, lastRefreshAtMs, previous)
        perSong[mediaId] = since to used + 1
        lastRefreshAtMs = now
        return ticket
    }

    /**
     * 요청을 보내지 않고 끝난 사용권을 돌려준다. 그 뒤에 다른 사용권이 나갔으면(전역 간격을 이미 새로 썼으면)
     * 아무것도 되돌리지 않는다.
     */
    @Synchronized
    fun release(ticket: Ticket) {
        if (lastRefreshAtMs != ticket.acquiredAtMs) return
        lastRefreshAtMs = ticket.previousLastRefreshAtMs
        if (ticket.previousPerSong == null) {
            perSong.remove(ticket.mediaId)
        } else {
            perSong[ticket.mediaId] = ticket.previousPerSong
        }
    }

    private fun remaining(mediaId: String, now: Long): Int {
        val used = perSong[mediaId]?.takeIf { now - it.first < songWindowMs }?.second ?: 0
        return maxPerSong - used
    }
}

/**
 * 곡마다 진행 중이거나 막 성공한 같은 포맷 갱신. 갱신을 기다리던 로드가 seek·스킵으로 취소돼도 결과를 버리지 않고,
 * 같은 URL 의 다음 403 이 예산·/player 를 다시 쓰지 않고 그 결과에 합류하게 한다.
 */
internal class SharedSameFormatRefreshes<T : Any>(
    private val reuseWindowMs: Long = 3 * 60_000L,
    private val maxEntries: Int = 16,
    private val clock: () -> Long,
) {
    private class Entry<T>(
        val failedUrl: String,
        val result: Deferred<T?>,
    ) {
        @Volatile
        var completedAtMs: Long? = null
    }

    private val entries =
        object : LinkedHashMap<String, Entry<T>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>) = size > maxEntries
        }

    /**
     * [failedUrl] 의 거부에 합류할 갱신. 같은 URL 에서 시작했고, 아직 진행 중이거나 null 아닌 결과로 끝난 지
     * [reuseWindowMs] 안일 때만 돌려준다.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Synchronized
    fun joinable(
        mediaId: String,
        failedUrl: String,
    ): Deferred<T?>? {
        val entry = entries[mediaId] ?: return null
        if (entry.failedUrl != failedUrl) return null
        val result = entry.result
        if (!result.isCompleted) return result
        val completedAt = entry.completedAtMs
        val fresh = completedAt != null && clock() - completedAt < reuseWindowMs
        val succeeded = !result.isCancelled && runCatching { result.getCompleted() }.getOrNull() != null
        return result.takeIf { fresh && succeeded }
    }

    @Synchronized
    fun put(
        mediaId: String,
        failedUrl: String,
        result: Deferred<T?>,
    ) {
        val entry = Entry(failedUrl, result)
        entries[mediaId] = entry
        result.invokeOnCompletion { entry.completedAtMs = clock() }
    }
}

/**
 * pot 을 붙인 URL 만 첫 요청에서 거부되고 pot 을 뺀 같은 URL 은 열린 곡들. 서로 다른 곡이 [requiredSongs] 개
 * 이상이면 토큰 쪽 문제로 본다(한 곡의 일시적 거부만으로 전역 pot 생략을 켜지 않는다).
 */
internal class PotRejectionEvidence(
    private val requiredSongs: Int = 2,
    private val windowMs: Long = 10 * 60_000L,
    private val clock: () -> Long,
) {
    private val hits = LinkedHashMap<String, Long>()

    /** 기록한 뒤, 전역 억제를 걸 만큼 증거가 모였으면 true. */
    @Synchronized
    fun record(mediaId: String): Boolean {
        val now = clock()
        hits.entries.removeAll { now - it.value >= windowMs }
        hits[mediaId] = now
        return hits.size >= requiredSongs
    }

    @Synchronized
    fun reset() = hits.clear()
}

/** 진단 이벤트가 리포트를 덮지 않게 [windowMs] 동안 [maxEvents] 건까지만 통과시킨다. */
internal class DiagRateLimiter(
    private val maxEvents: Int,
    private val windowMs: Long,
    private val clock: () -> Long,
) {
    private val stamps = ArrayDeque<Long>()
    private var suppressed = 0

    /** 기록해도 되면 그동안 생략한 건수를, 아니면 null 을 돌려준다. */
    @Synchronized
    fun tryAcquire(): Int? {
        val now = clock()
        while (stamps.isNotEmpty() && now - stamps.first() >= windowMs) stamps.removeFirst()
        if (stamps.size >= maxEvents) {
            suppressed++
            return null
        }
        stamps.addLast(now)
        return suppressed.also { suppressed = 0 }
    }
}

internal fun httpResponseCodeOf(error: Throwable?): Int? =
    generateSequence(error) { it.cause }
        .take(8)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
        ?.responseCode

/**
 * 403/410 은 같은 URL 로 다시 보내도 결과가 같다(URL 자체가 거부됨). 기본 정책은 0/1/2초 간격으로 같은 URL 을
 * 3번 더 보내 오류가 ~3.7초 늦게 올라오고 googlevideo 에 헛요청만 남기므로 즉시 실패시킨다. 살릴 수 있는 403 은
 * [ForbiddenRecoveringDataSource] 가 그 자리에서 처리하고, 나머지 오류는 기본 정책 그대로다.
 */
@OptIn(UnstableApi::class)
internal class StreamLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (ForbiddenStreamDecider.isUrlRejected(httpResponseCodeOf(loadErrorInfo.exception))) return C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

internal data class ForbiddenStreamFailure(
    val mediaId: String,
    val url: String,
    val responseCode: Int,
    val position: Long,
    val snapshot: StreamUrlTracker.Snapshot?,
)

internal data class StreamReplacement(
    val mediaId: String,
    val failedUrl: String,
    val url: String,
    val action: ForbiddenStreamDecider.Action,
    // null 이면 실패한 요청의 헤더·캐시 항목의 클라이언트·만료를 그대로 쓴다
    val requestHeaders: Map<String, String>? = null,
    val clientName: String? = null,
    val expiresInSeconds: Int? = null,
)

internal interface ForbiddenStreamHandler {
    /** 거부된 요청 대신 열 URL. null 이면 오류를 그대로 올린다. 로더 스레드에서 불리며 블로킹해도 된다. */
    fun replacementFor(failure: ForbiddenStreamFailure): StreamReplacement?

    /** 대체 URL 로 연 결과. [error] 가 null 이면 성공. */
    fun onReplacementOpened(
        replacement: StreamReplacement,
        error: IOException?,
    )
}

/**
 * 실제 HTTP 요청 바로 위(캐시 아래)에 놓여 URL 별 요청 수·받은 바이트를 세고, 403/410 을 받으면 [handler] 가 준
 * URL 로 같은 위치를 그 자리에서 다시 연다. 로더는 오류를 보지 않으므로 버퍼가 남아 있는 동안 끊김 없이 이어진다.
 */
@OptIn(UnstableApi::class)
internal class ForbiddenRecoveringDataSource(
    private val upstream: DataSource,
    private val tracker: StreamUrlTracker,
    private val handler: ForbiddenStreamHandler,
) : DataSource {
    private var openUrl: String? = null
    private var bytesThisOpen = 0L

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme
        if (scheme != "https" && scheme != "http") return upstream.open(dataSpec)
        val url = dataSpec.uri.toString()
        val snapshot = tracker.onRequest(url)
        openUrl = url
        bytesThisOpen = 0
        try {
            val length = upstream.open(dataSpec)
            tracker.onOpened(url)
            return length
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (!ForbiddenStreamDecider.isUrlRejected(e.responseCode)) throw e
            tracker.onFailure(url)
            val mediaId = dataSpec.key ?: throw e
            val replacement =
                handler.replacementFor(ForbiddenStreamFailure(mediaId, url, e.responseCode, dataSpec.position, snapshot))
                    ?: throw e
            runCatching { upstream.close() }
            val replacementSpec =
                dataSpec
                    .buildUpon()
                    .setUri(Uri.parse(replacement.url))
                    .setHttpRequestHeaders(dataSpec.httpRequestHeaders + replacement.requestHeaders.orEmpty())
                    .build()
            tracker.onRequest(replacement.url)
            openUrl = replacement.url
            try {
                val length = upstream.open(replacementSpec)
                tracker.onOpened(replacement.url)
                handler.onReplacementOpened(replacement, null)
                return length
            } catch (retryError: IOException) {
                tracker.onFailure(replacement.url)
                handler.onReplacementOpened(replacement, retryError)
                throw retryError
            }
        }
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val read = upstream.read(buffer, offset, length)
        if (read > 0) bytesThisOpen += read
        return read
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        try {
            upstream.close()
        } finally {
            openUrl?.let { if (bytesThisOpen > 0) tracker.onBytes(it, bytesThisOpen) }
            openUrl = null
            bytesThisOpen = 0
        }
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val tracker: StreamUrlTracker,
        private val handler: ForbiddenStreamHandler,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ForbiddenRecoveringDataSource(upstreamFactory.createDataSource(), tracker, handler)
    }
}

/**
 * 스트림 로드 진단. 살리지 못한 로드 오류(응답 코드, 바이트 위치, 그 URL 의 몇 번째 요청인지, 해석 후 경과,
 * 클라이언트·itag·pot)를 남기고, 완료된 로드는 곡별로 횟수·바이트만 센다. 512KB 첫 구간 끝에서 매 곡 나는
 * EOF 재연결은 정상이라 세기만 한다. 리포트를 덮지 않게 분당 건수를 제한한다.
 */
@OptIn(UnstableApi::class)
internal class StreamLoadDiagnostics(
    private val tracker: StreamUrlTracker,
    private val log: (String) -> Unit,
) : AnalyticsListener {
    private val limiter = DiagRateLimiter(maxEvents = 6, windowMs = 60_000L, clock = tracker::now)
    private val completed =
        object : LinkedHashMap<String, LongArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LongArray>) = size > 32
        }
    private var routineEofCount = 0

    override fun onLoadCompleted(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
    ) {
        val mediaId = loadEventInfo.dataSpec.key ?: return
        synchronized(completed) {
            val counts = completed.getOrPut(mediaId) { LongArray(2) }
            counts[0]++
            counts[1] += loadEventInfo.bytesLoaded
        }
    }

    override fun onLoadError(
        eventTime: AnalyticsListener.EventTime,
        loadEventInfo: LoadEventInfo,
        mediaLoadData: MediaLoadData,
        error: IOException,
        wasCanceled: Boolean,
    ) {
        if (wasCanceled) return
        val code = httpResponseCodeOf(error)
        if (code == null && generateSequence(error as Throwable) { it.cause }.take(4).any { it is EOFException }) {
            routineEofCount++
            return
        }
        val skipped = limiter.tryAcquire() ?: return
        val mediaId = loadEventInfo.dataSpec.key
        val snapshot = tracker.find(loadEventInfo.uri.toString()) ?: mediaId?.let(tracker::latest)
        val counts = mediaId?.let { synchronized(completed) { completed[it]?.copyOf() } }
        val position = loadEventInfo.dataSpec.position
        val length = loadEventInfo.dataSpec.length.takeIf { it != C.LENGTH_UNSET.toLong() }?.toString() ?: "?"
        val what = if (code != null) "HTTP $code" else error.javaClass.simpleName
        val line =
            buildString {
                append("로드 오류 $what: $mediaId pos=$position len=$length")
                if (snapshot != null) {
                    append(" 요청#${snapshot.requests} 해석후 ${snapshot.secondsSinceResolved(tracker.now())}s")
                    append(" client=${snapshot.meta.clientName} itag=${snapshot.meta.itag}")
                    append(" pot=${if (snapshot.meta.hasPot) "Y" else "N"} 변형=${snapshot.meta.variant}")
                    append(" 받은바이트=${snapshot.bytesServed / 1024}KB")
                }
                if (counts != null) append(" 완료로드 ${counts[0]}회/${counts[1] / 1024}KB")
                if (routineEofCount > 0) append(" (구간 끝 재연결 누적 $routineEofCount)")
                if (code == null) append(" | ${error.message?.take(80)}")
                if (skipped > 0) append(" (생략 ${skipped}건)")
            }
        log(line)
    }
}
