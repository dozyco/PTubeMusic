/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.automotive

import java.net.URI
import java.security.MessageDigest
import java.util.Base64

/**
 * 차량 미디어센터용 앨범아트 요청. 원본 URL·크기·크롭 여부를 content URI 경로에 그대로 담아서
 * provider 가 상태(매핑 표) 없이 동작한다 → 앱 프로세스가 다시 떠도 차량이 들고 있는 URI 가 계속 열린다.
 *
 * 경로 형식: a2/<크롭 0|1>/<크기 px>/<base64url(원본 URL)>
 */
internal data class AlbumArtRequest(
    val sourceUrl: String,
    val sizePx: Int,
    val crop: Boolean,
) {
    /**
     * 디스크 캐시 파일 이름·동시 요청 합치기 키. 원본 문자열(=w120-…, =w1080-…-rw 등)이 달라도 실제로 받는
     * 크기 맞춘 URL 이 같으면 같은 파일이다 → 폴더마다 같은 아트를 따로 받지 않는다. 크기·크롭은 출력(축소·
     * letterbox/center-crop)을 바꾸므로 키에 남긴다(i.ytimg 는 크기 맞춘 URL 이 원본 그대로라 특히 필요).
     * 경로를 그대로 쓰면 255바이트를 넘을 수 있어 해시로 만든다.
     */
    val cacheKey: String
        get() = sha256Hex("v3|${sizedUrl(sourceUrl, sizePx, crop)}|$sizePx|${if (crop) 1 else 0}")

    fun pathSegments(): List<String> =
        listOf(PATH_PREFIX, if (crop) "1" else "0", sizePx.toString(), encodeUrl(sourceUrl))

    /**
     * 시도할 URL 순서. 크기를 맞춘 URL → (maxresdefault 가 없는 영상 대비) hqdefault → 원본 URL.
     * 예전 포크 빌드가 i.ytimg 썸네일을 maxresdefault 로 바꿔 DB 에 저장해 둔 곡이 있다.
     */
    fun candidateUrls(): List<String> {
        val sized = sizedUrl(sourceUrl, sizePx, crop)
        return listOfNotNull(sized, hqFallbackOf(sized), sourceUrl).distinct()
    }

    companion object {
        const val PATH_PREFIX = "a2"
        const val MIN_SIZE_PX = 64
        const val MAX_SIZE_PX = 1080

        private val ALLOWED_HOST_SUFFIXES = listOf(".googleusercontent.com", ".ggpht.com", ".ytimg.com")
        private val FIFE_HOST_SUFFIXES = listOf(".googleusercontent.com", ".ggpht.com")
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val decoder = Base64.getUrlDecoder()

        fun create(sourceUrl: String, sizePx: Int, crop: Boolean): AlbumArtRequest? {
            val normalized = normalizeSource(sourceUrl) ?: return null
            return AlbumArtRequest(normalized, sizePx.coerceIn(MIN_SIZE_PX, MAX_SIZE_PX), crop)
        }

        /** content URI 경로 조각에서 요청을 복원한다. 형식이 다르거나 허용하지 않은 호스트면 null. */
        fun fromPathSegments(segments: List<String>): AlbumArtRequest? {
            if (segments.size != 4 || segments[0] != PATH_PREFIX) return null
            val crop =
                when (segments[1]) {
                    "0" -> false
                    "1" -> true
                    else -> return null
                }
            val size = segments[2].toIntOrNull()?.takeIf { it in MIN_SIZE_PX..MAX_SIZE_PX } ?: return null
            val url = runCatching { String(decoder.decode(segments[3]), Charsets.UTF_8) }.getOrNull() ?: return null
            // exported provider 가 임의 URL 프록시가 되지 않게 유튜브 이미지 호스트만 받는다.
            if (normalizeSource(url) != url) return null
            return AlbumArtRequest(url, size, crop)
        }

        /** https + 유튜브 이미지 호스트만 허용. http 는 https 로 올린다. */
        fun normalizeSource(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (ALLOWED_HOST_SUFFIXES.none { host.endsWith(it) }) return null
            return when (uri.scheme?.lowercase()) {
                "https" -> url
                "http" -> "https" + url.substring(url.indexOf(':'))
                else -> null
            }
        }

        /**
         * Google 이미지 CDN(FIFE) URL 의 옵션을 차량용으로 바꾼다. 원래 옵션(=s88-c-k-…, =w120-c-h120-…)이 어떤
         * 모양이든 마지막 '=' 뒤를 통째로 교체한다. -rj(정지 JPEG): 어떤 차량 렌더러든 디코드할 수 있고,
         * 움직이는 원본이나 무손실 WebP 처럼 크기가 튀는 응답이 없다. 크롭이면 -p(스마트 크롭)로 CDN 이 정사각형을
         * 만들어 주므로 받은 바이트를 그대로 넘길 수 있다. i.ytimg 는 고정 변형만 있어 그대로 둔다.
         */
        fun sizedUrl(url: String, sizePx: Int, crop: Boolean): String {
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return url
            if (FIFE_HOST_SUFFIXES.none { host.endsWith(it) }) return url
            val queryStart = url.indexOf('?').let { if (it < 0) url.length else it }
            val base = url.substring(0, queryStart)
            val query = url.substring(queryStart)
            val lastSegmentStart = base.lastIndexOf('/') + 1
            val optionsStart = base.indexOf('=', lastSegmentStart)
            val stem = if (optionsStart < 0) base else base.substring(0, optionsStart)
            val cropOption = if (crop) "-p" else ""
            return "$stem=w$sizePx-h$sizePx$cropOption-l90-rj$query"
        }

        fun hqFallbackOf(url: String): String? =
            if (url.contains("/maxresdefault.")) url.replace("/maxresdefault.", "/hqdefault.") else null

        /**
         * 예전 형식(경로 = 고해상도 URL 의 경로, '/' → ':')의 URI 에서 원본 URL 후보를 만든다. 호스트가 빠져 있어
         * 형식으로 추정한다. lh3/yt3 는 같은 이미지 ID 를 둘 다 제공한다.
         * provider 는 반드시 uri.path(디코드된 경로)를 넘겨야 한다 — 예전 mapUri 가 Uri.Builder.path() 로 넣어서 실제
         * URI 에는 ':' '=' 가 %3A %3D 로 인코딩돼 있다. '..' 검사는 디코드된 문자열에 하므로 %2E%2E·%2F 우회도 막는다.
         */
        fun legacySourceCandidates(legacyPath: String): List<String> {
            val path = legacyPath.trimStart('/').replace(':', '/')
            if (path.isBlank() || path.contains("..")) return emptyList()
            return when {
                path.startsWith("vi/") || path.startsWith("vi_webp/") -> listOf("https://i.ytimg.com/$path")
                path.contains('=') ->
                    listOf(
                        "https://yt3.googleusercontent.com/$path",
                        "https://lh3.googleusercontent.com/$path",
                    )
                else -> emptyList()
            }
        }

        const val NEGATIVE_TTL_PERMANENT_MS = 5 * 60_000L // 없는/거부된 URL: 다시 받아도 같은 결과
        const val NEGATIVE_TTL_THROTTLED_MS = 60_000L // 429: 곧바로 다시 두드리지 않는다
        const val NEGATIVE_TTL_TRANSIENT_MS = 20_000L // 5xx·타임아웃·디코드 등 일시 오류
        private val PERMANENT_HTTP_CODES = setOf(400, 403, 404, 410)

        /** 실패 후 같은 아트를 다시 시도하지 않을 시간. [httpCode] 가 null 이면 HTTP 외 오류. */
        fun negativeTtlMs(httpCode: Int?): Long =
            when (httpCode) {
                null -> NEGATIVE_TTL_TRANSIENT_MS
                in PERMANENT_HTTP_CODES -> NEGATIVE_TTL_PERMANENT_MS
                429 -> NEGATIVE_TTL_THROTTLED_MS
                else -> NEGATIVE_TTL_TRANSIENT_MS // 5xx 및 기타
            }

        /** 다른 후보 URL 로 넘어갈 가치가 있는 코드인가. 429 는 같은 호스트라 더 두드려도 소용없다. */
        fun shouldTryNextCandidate(httpCode: Int): Boolean = httpCode != 429

        /** 목표 크기 이상을 유지하는 가장 큰 2의 거듭제곱 축소 배율(BitmapFactory.inSampleSize). */
        fun sampleSizeFor(sourceMaxSidePx: Int, targetPx: Int): Int {
            var sample = 1
            while (sourceMaxSidePx / (sample * 2) >= targetPx) sample *= 2
            return sample
        }

        /** 받은 이미지를 다시 인코딩하지 않고 그대로 넘겨도 되는지(정사각형이고 지나치게 크지 않음). */
        fun canPassThrough(width: Int, height: Int, targetPx: Int): Boolean =
            width > 0 && width == height && width <= targetPx * 2

        fun encodeUrl(url: String): String = encoder.encodeToString(url.toByteArray(Charsets.UTF_8))

        private fun sha256Hex(text: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
