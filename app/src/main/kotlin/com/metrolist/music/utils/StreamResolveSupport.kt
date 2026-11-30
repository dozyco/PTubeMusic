/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.innertube.models.response.PlayerResponse
import java.net.URLEncoder

/** googlevideo 스트림 URL 의 쿼리 파라미터를 다룬다. 값 비교만 하므로 디코딩하지 않는다. */
internal object StreamUrlParams {
    fun get(url: String, name: String): String? =
        query(url)?.split('&')?.firstNotNullOfOrNull { part ->
            if (part.startsWith("$name=")) part.substring(name.length + 1) else null
        }

    fun has(url: String, name: String): Boolean = get(url, name) != null

    /** [value] 는 인코딩해서 붙인다. */
    fun append(url: String, name: String, value: String): String {
        val separator = if ('?' in url) "&" else "?"
        return "$url$separator$name=${URLEncoder.encode(value, "UTF-8")}"
    }

    fun remove(url: String, name: String): String {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return url
        val fragmentStart = url.indexOf('#', queryStart).takeIf { it >= 0 } ?: url.length
        val kept = url.substring(queryStart + 1, fragmentStart)
            .split('&')
            .filter { it.isNotEmpty() && it != name && !it.startsWith("$name=") }
        val base = url.substring(0, queryStart)
        val rebuilt = if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
        return rebuilt + url.substring(fragmentStart)
    }

    private fun query(url: String): String? {
        val queryStart = url.indexOf('?')
        if (queryStart < 0) return null
        val fragmentStart = url.indexOf('#', queryStart).takeIf { it >= 0 } ?: url.length
        return url.substring(queryStart + 1, fragmentStart)
    }
}

/**
 * /player 에 보낼 서명 타임스탬프(STS)와 해독기 선택. STS 는 YouTube 가 어느 player.js 세대로 서명을 만들지
 * 정하므로, 실제로 서명을 푸는 해독기의 STS 를 보내야 한다(세대가 어긋나면 첫 요청부터 403).
 * 로컬 해독기(EJS → 자체 cipher)가 같은 player.js 를 쓰므로 그 player 의 STS 를 보내고, PipePipe 원격 해독(NewPipe)은
 * 원격 STS 가 같은 세대일 때만 3순위로 쓴다.
 */
internal data class StsPlan(
    // 로컬 player.js(EJS·자체 cipher)의 STS
    val cipherSts: Int?,
    // PipePipe 원격의 STS. 로컬 STS 가 있으면 잠깐만 기다리므로 알지 못할 수 있다.
    val newPipeSts: Int?,
    // [cipherSts] 를 낸 player.js 해시. 로컬 해독은 반드시 이 player 로 해야 보낸 STS 와 맞는다.
    val cipherPlayerHash: String? = null,
) {
    val chosen: Int? get() = cipherSts ?: newPipeSts

    /** 로컬 해독기를 써도 되는가: 보낸 STS 가 로컬 player 것이거나, 아무 STS 도 모를 때. */
    val cipherMatchesSent: Boolean get() = cipherSts != null || newPipeSts == null

    /** 원격 해독을 써도 되는가: 원격 STS 가 보낸 STS 와 같은 세대이거나, 아무 STS 도 모를 때. */
    val allowNewPipeSignature: Boolean get() = newPipeSts == chosen
    val allowCipherSignature: Boolean get() = cipherMatchesSent

    val label: String
        get() = when {
            newPipeSts != null && cipherSts == newPipeSts -> "same"
            newPipeSts != null && cipherSts != null -> "np≠cipher"
            newPipeSts != null -> "np"
            cipherSts != null -> "cipher"
            else -> "none"
        }

    /** 진단용: 실제로 보낸 STS 기준 라벨. 보내지 않았으면(연령 제한 폴백 등) 'none'. */
    fun sentLabel(sent: Int?): String = if (sent == null) "none" else label
}

/**
 * 자체 cipher WebView 를 그대로 써도 되는지. 설정표 세대가 같아도, 보낸 STS 를 낸 player([expectedHash])와
 * WebView 의 player([currentHash])가 다르면 다시 만든다(player 가 바뀐 뒤 옛 함수로 풀면 서명·n 이 틀린다).
 */
internal fun canReuseCipherWebView(
    hasWebView: Boolean,
    forceRefresh: Boolean,
    epochMatches: Boolean,
    currentHash: String?,
    expectedHash: String?,
): Boolean =
    hasWebView && !forceRefresh && epochMatches && (expectedHash == null || currentHash == expectedHash)

/** 스트림 URL 을 만든 해독 경로. */
enum class StreamDecoder(val label: String) {
    DIRECT("direct"),
    EJS("ejs"),
    NEWPIPE("newpipe"),
    CIPHER("cipher"),
    STREAMINFO("streaminfo"),
    YTDLP("ytdlp"),
}

/** URL 의 n 파라미터 상태. 어떤 경우에도 두 번 변환하지 않는다. */
enum class NParamState(val label: String) {
    NEWPIPE("newpipe"), // NewPipe 가 서명 해독과 함께 변환
    EJS_ONCE("ejs-once"), // 원본 n 을 EJS 로 한 번 변환
    CIPHER_ONCE("cipher-once"), // 원본 n 을 자체 cipher 로 한 번 변환
    NEWPIPE_ONCE("newpipe-once"), // 원본 n 을 NewPipe 로 한 번 변환(보낸 STS 가 NewPipe 세대일 때)
    EXTERNAL("ext"), // StreamInfo·yt-dlp 가 완성한 URL
    RAW("raw"), // n 이 있지만 변환하지 않음(변환 실패 또는 비웹 클라이언트)
    NONE("none"), // URL 에 n 이 없음
}

enum class UrlValidation(val label: String) {
    HEAD_OK("head-ok"),
    SKIPPED("skipped"), // WEB_REMIX: HEAD 200 이 뒤 요청의 성공을 보장하지 않아 일부러 생략
    NONE("none"), // 마지막 클라이언트·yt-dlp: 검증 없이 채택
}

/** '스트림 확보' 진단에 남기는 URL 구성 정보. */
data class StreamUrlInfo(
    val decoder: StreamDecoder,
    val nState: NParamState,
    val hasPot: Boolean,
    val validation: UrlValidation,
    val sts: String,
) {
    fun describe(): String =
        "pot=${if (hasPot) "Y" else "N"} n=${nState.label} dec=${decoder.label} valid=${validation.label} sts=$sts"
}

/** 24시간 Station 같은 라이브 방송 판별. 이 앱은 범위 요청(progressive) 재생만 할 수 있다. */
internal object LiveStreamDetection {
    fun isLiveNow(response: PlayerResponse): Boolean {
        if (response.videoDetails?.isLive == true) return true
        if (response.playabilityStatus.liveStreamability != null) return true
        val audio = response.streamingData?.adaptiveFormats?.filter { it.isAudio }.orEmpty()
        return audio.isNotEmpty() && audio.all { it.targetDurationSec != null }
    }

    fun hasRangedAudio(response: PlayerResponse): Boolean {
        val streaming = response.streamingData ?: return false
        return streaming.adaptiveFormats.any { it.isAudio && it.contentLength != null } ||
            streaming.formats.orEmpty().any { it.contentLength != null && it.mimeType.contains("mp4a") }
    }

    /** 응답이 '재생 중인 라이브'이고 범위 요청 오디오가 없다 — 다른 클라이언트로 다시 물어도 결과가 같다. */
    fun isUnplayableLive(response: PlayerResponse): Boolean =
        response.playabilityStatus.status == "OK" && isLiveNow(response) && !hasRangedAudio(response)

    /** 예정(프리미어 대기)이거나 오프라인(방송 종료 직후)인 라이브. 곧 재생 가능해질 수 있어 오래 기억하면 안 된다. */
    fun isOfflineLive(response: PlayerResponse): Boolean =
        response.playabilityStatus.status == "LIVE_STREAM_OFFLINE" ||
            (response.playabilityStatus.status != "OK" && isLiveNow(response) && !hasRangedAudio(response))

    /**
     * 계속 방송 중인 라이브(24시간 Station)로 확정 — 예정·진행 중 프리미어·끝난 라이브(DVR)는 곧 VOD 가 될 수 있어
     * 제외한다. 프리미어는 미리 올린 영상의 실제 길이를 갖고 있어 lengthSeconds 가 "0" 이 아니다.
     */
    fun isOngoingLive(response: PlayerResponse): Boolean {
        val details = response.videoDetails ?: return false
        return response.playabilityStatus.status == "OK" && details.isLive == true &&
            details.isUpcoming != true && details.isPostLiveDvr != true && details.lengthSeconds == "0"
    }
}
