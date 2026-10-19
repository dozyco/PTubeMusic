/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import coil3.EventListener
import coil3.decode.DataSource
import coil3.network.HttpException
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.net.URI
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 썸네일 진단. 앱 화면(Coil 전역 EventListener)과 차량 미디어센터 아트(AlbumArtContentProvider.openFile)의
 * 성공·실패 횟수와 최근 실패를 모아 진단 리포트의 [썸네일] 섹션으로 내보낸다.
 * 이벤트가 올 때 카운터만 올리므로 평소(유휴)에는 비용이 없다.
 */
object ArtDiag {
    private val log = ArtDiagLog()

    /** 네트워크·provider 를 타는 요청만 추적한다(리소스 아이콘 등은 NONE). */
    val coilEventListenerFactory: EventListener.Factory =
        object : EventListener.Factory {
            override fun create(request: ImageRequest): EventListener =
                if (isTracked(request.data)) CoilTracker(System.nanoTime()) else EventListener.NONE
        }

    fun onProviderOpen(
        kind: ArtDiagLog.OpenKind,
        elapsedMs: Long,
        bytes: Int = 0,
        fallbackUsed: Boolean = false,
    ) = log.recordOpen(kind, elapsedMs, bytes, fallbackUsed)

    fun onProviderFailure(
        url: String,
        sizePx: Int,
        error: String,
        elapsedMs: Long,
    ) = log.recordOpenFailure(url, sizePx, error, elapsedMs)

    fun reportSection(): String = log.render()

    fun errorLabel(error: Throwable?): String =
        when (error) {
            null -> "알 수 없음"
            is HttpException -> "HTTP ${error.response.code}"
            is ArtHttpException -> "HTTP ${error.code}"
            else -> error.javaClass.simpleName.ifBlank { "예외" }
        }

    private fun isTracked(data: Any?): Boolean {
        val text = data?.toString() ?: return false
        return text.startsWith("https://") || text.startsWith("http://") || text.startsWith("content://")
    }

    private class CoilTracker(
        private val startNanos: Long,
    ) : EventListener() {
        override fun onSuccess(
            request: ImageRequest,
            result: SuccessResult,
        ) {
            val source =
                when (result.dataSource) {
                    DataSource.MEMORY_CACHE, DataSource.MEMORY -> ArtDiagLog.CoilSource.MEMORY
                    DataSource.DISK -> ArtDiagLog.CoilSource.DISK
                    DataSource.NETWORK -> ArtDiagLog.CoilSource.NETWORK
                }
            log.recordCoilSuccess(source)
        }

        override fun onError(
            request: ImageRequest,
            result: ErrorResult,
        ) {
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
            log.recordCoilFailure(request.data.toString(), errorLabel(result.throwable), elapsedMs)
        }

        override fun onCancel(request: ImageRequest) = log.recordCoilCancel()
    }
}

/**
 * provider 다운로드가 HTTP 오류 코드로 끝났을 때. 다른 후보 URL 로 바꿔 시도할 근거가 된다(429 제외).
 * 실패 기억 시간: 400/403/404/410 은 영구 오류(5분), 429 는 1분, 5xx 는 일시 오류(20초) — AlbumArtRequest.negativeTtlMs.
 */
class ArtHttpException(
    val code: Int,
    url: String,
) : java.io.IOException("HTTP $code for $url")

/** [ArtDiag] 의 순수 집계 부분(안드로이드 의존 없음). */
class ArtDiagLog(
    private val capacity: Int = 20,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    enum class CoilSource { NETWORK, DISK, MEMORY }

    enum class OpenKind {
        /** 디스크 캐시에 있던 파일을 바로 넘김 */
        HIT,

        /** 이 요청이 직접 받아서 저장 */
        DOWNLOADED,

        /** 같은 아트를 받는 중인 다른 요청을 기다려서 받음 */
        JOINED,

        /** 예전 형식 URI 의 옛 캐시 파일을 넘김 */
        LEGACY_FILE,

        /** 실패(다운로드·디코드 오류, 대기 초과) */
        FAILED,

        /** 최근 같은 아트가 실패해서 다시 받지 않고 바로 실패 */
        SKIPPED_RECENT_FAILURE,
    }

    private val coilNetwork = AtomicLong()
    private val coilDisk = AtomicLong()
    private val coilMemory = AtomicLong()
    private val coilFailed = AtomicLong()
    private val coilCancelled = AtomicLong()

    private val openCounts = OpenKind.entries.associateWith { AtomicLong() }
    private val openFallbacks = AtomicLong()
    private val downloadCount = AtomicLong()
    private val downloadTotalMs = AtomicLong()
    private val downloadMaxMs = AtomicLong()
    private val downloadTotalBytes = AtomicLong()

    private val failures = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun recordCoilSuccess(source: CoilSource) {
        when (source) {
            CoilSource.NETWORK -> coilNetwork
            CoilSource.DISK -> coilDisk
            CoilSource.MEMORY -> coilMemory
        }.incrementAndGet()
    }

    fun recordCoilFailure(
        url: String,
        error: String,
        elapsedMs: Long,
    ) {
        coilFailed.incrementAndGet()
        addFailure("앱", hostOf(url), sizeLabelOf(url), error, elapsedMs)
    }

    fun recordCoilCancel() {
        coilCancelled.incrementAndGet()
    }

    fun recordOpen(
        kind: OpenKind,
        elapsedMs: Long,
        bytes: Int,
        fallbackUsed: Boolean,
    ) {
        openCounts.getValue(kind).incrementAndGet()
        if (fallbackUsed) openFallbacks.incrementAndGet()
        if (kind == OpenKind.DOWNLOADED) {
            downloadCount.incrementAndGet()
            downloadTotalMs.addAndGet(elapsedMs)
            downloadTotalBytes.addAndGet(bytes.toLong())
            downloadMaxMs.accumulateAndGet(elapsedMs) { a, b -> maxOf(a, b) }
        }
    }

    fun recordOpenFailure(
        url: String,
        sizePx: Int,
        error: String,
        elapsedMs: Long,
    ) {
        openCounts.getValue(OpenKind.FAILED).incrementAndGet()
        addFailure("미디어센터", hostOf(url), "${sizePx}px", error, elapsedMs)
    }

    fun recentFailures(): List<String> = synchronized(failures) { failures.toList() }

    fun render(): String =
        buildString {
            append("[썸네일]\n")
            val coilOk = coilNetwork.get() + coilDisk.get() + coilMemory.get()
            append("앱 화면(Coil): 성공 $coilOk (네트워크 ${coilNetwork.get()} · 디스크 ${coilDisk.get()} · 메모리 ${coilMemory.get()})")
            append(", 실패 ${coilFailed.get()}, 취소 ${coilCancelled.get()}\n")
            val c = openCounts.mapValues { it.value.get() }
            val total = c.values.sum()
            append("미디어센터 아트: 요청 $total — 캐시 ${c[OpenKind.HIT]}, 새로 받음 ${c[OpenKind.DOWNLOADED]}")
            append(", 같이 기다림 ${c[OpenKind.JOINED]}, 옛 캐시 ${c[OpenKind.LEGACY_FILE]}")
            append(", 실패 ${c[OpenKind.FAILED]}, 최근 실패로 건너뜀 ${c[OpenKind.SKIPPED_RECENT_FAILURE]}")
            append(", 대체 주소 사용 ${openFallbacks.get()}\n")
            val downloads = downloadCount.get()
            if (downloads > 0) {
                append("새로 받기: 평균 ${downloadTotalMs.get() / downloads}ms, 최대 ${downloadMaxMs.get()}ms")
                append(", 평균 ${downloadTotalBytes.get() / downloads / 1024}KB\n")
            }
            append("최근 실패(최대 ${capacity}개, 최신순):\n")
            val recent = recentFailures()
            if (recent.isEmpty()) append("  (없음)\n") else recent.asReversed().forEach { append("  ").append(it).append('\n') }
            append('\n')
        }

    private fun addFailure(
        origin: String,
        host: String,
        size: String,
        error: String,
        elapsedMs: Long,
    ) {
        val time = synchronized(timeFormat) { timeFormat.format(Date(wallClock())) }
        val line = "$time $origin $host $size $error ${elapsedMs}ms"
        synchronized(failures) {
            failures.addLast(line)
            while (failures.size > capacity) failures.removeFirst()
        }
    }

    companion object {
        private val FIFE_SIZE = Regex("=w(\\d+)-h(\\d+)")
        private val FIFE_SQUARE = Regex("=s(\\d+)")
        private val YTIMG_VARIANT = Regex("/(\\w+default|hq720|maxres\\d?)\\.(?:jpg|webp)")

        fun hostOf(url: String): String =
            runCatching { URI(url).host }.getOrNull()
                ?: url.substringAfter("://", "").substringBefore('/').ifBlank { "?" }

        /** 요청 URL 에 적힌 크기('144x144', 's88', 'hqdefault'). 모르면 '-'. */
        fun sizeLabelOf(url: String): String {
            FIFE_SIZE.find(url)?.let { return "${it.groupValues[1]}x${it.groupValues[2]}" }
            FIFE_SQUARE.find(url)?.let { return "s${it.groupValues[1]}" }
            YTIMG_VARIANT.find(url)?.let { return it.groupValues[1] }
            return "-"
        }
    }
}
