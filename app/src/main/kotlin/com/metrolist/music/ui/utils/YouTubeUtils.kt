/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.ui.utils

import kotlin.math.roundToInt

// Match BOTH lh3 and yt3 googleusercontent: YouTube migrated music/album art from
// lh3.googleusercontent.com to yt3.googleusercontent.com. Both serve the same =wW-hH resize
// params; matching only lh3 silently no-ops on the new host, so the player upscales the raw
// ~60px thumbnail (blurry). Verified live: a yt3 URL + =w544-h544 returns a sharp full-size image.
private val GOOGLEUSERCONTENT_SIZE_PATTERN =
    Regex("^(https://(?:lh3|yt3)\\.googleusercontent\\.com/[^?]*?)=w(\\d+)-h(\\d+)[^?]*(\\?.*)?$")
private val GGPHT_SIZE_PATTERN =
    Regex("^(https://yt3\\.ggpht\\.com/[^?=]+)=(?:s\\d+|w\\d+-h\\d+)[^?]*(\\?.*)?$")

// -rw: JPEG(-rj) 대신 WebP 응답 — 같은 품질(l90)에서 전송량이 평균 16~29% 작아
// 목록 썸네일 로딩이 빨라진다 (특히 차량 LTE).
private const val GOOGLEUSERCONTENT_OPTIONS = "-p-l90-rw"

// ggpht(채널 아바타)는 움직이는 원본이 있어 -rw 로 받으면 수 MB짜리 GIF 가 내려올 수 있다. 정지 JPEG 로 고정.
private const val GGPHT_OPTIONS = "-p-l90-rj"

// 썸네일 요청 크기 단계. YTM 이 원래 쓰는 크기(120/226/544)라 CDN·Coil 캐시를 화면끼리 같이 쓴다.
private val THUMBNAIL_BUCKETS_PX = intArrayOf(120, 226, 544, 1080)

/**
 * Google 이미지 CDN URL 의 크기 지정을 바꾼다. 한 변만 주면 원본 비율로 다른 변을 계산한다.
 * i.ytimg 영상 썸네일은 고정 변형(hq/mq/sd/maxres)만 있어 건드리지 않는다(maxresdefault 는 없는 영상이 많아 404).
 */
fun String.resize(
    width: Int? = null,
    height: Int? = null,
): String {
    if (width == null && height == null) return this

    GOOGLEUSERCONTENT_SIZE_PATTERN.matchEntire(this)?.groupValues?.let { group ->
        val (targetWidth, targetHeight) =
            scaledThumbnailSize(
                width = width,
                height = height,
                originalWidth = group[2].toIntOrNull() ?: 0,
                originalHeight = group[3].toIntOrNull() ?: 0,
            )
        return "${group[1]}=w$targetWidth-h$targetHeight$GOOGLEUSERCONTENT_OPTIONS${group[4]}"
    }

    GGPHT_SIZE_PATTERN.matchEntire(this)?.groupValues?.let { group ->
        val query = group[2]
        return if (width != null && height != null) {
            "${group[1]}=w${width.coerceAtLeast(1)}-h${height.coerceAtLeast(1)}$GGPHT_OPTIONS$query"
        } else {
            "${group[1]}=s${(width ?: height!!).coerceAtLeast(1)}$query"
        }
    }

    return this
}

/**
 * 요청 크기를 계산한다. 예전 코드는 `(w / W) * H` 정수 나눗셈이라 요청 폭이 원본보다 작으면 h=0 이 되고,
 * CDN 은 '-p'(스마트 크롭)와 0 치수 조합(=w144-h0-p-…)을 HTTP 400 으로 거부했다(라이브러리 재생목록 커버 누락).
 */
internal fun scaledThumbnailSize(
    width: Int?,
    height: Int?,
    originalWidth: Int,
    originalHeight: Int,
): Pair<Int, Int> {
    require(width != null || height != null)
    if (originalWidth <= 0 || originalHeight <= 0) {
        // 원본 비율을 모르면 요청한 한 변으로 정사각형을 만든다(0 나눗셈·NaN 방지).
        val side = width ?: height!!
        return (width ?: side).coerceAtLeast(1) to (height ?: side).coerceAtLeast(1)
    }
    val targetWidth = width ?: (height!!.toDouble() * originalWidth / originalHeight).roundToInt()
    val targetHeight = height ?: (width!!.toDouble() * originalHeight / originalWidth).roundToInt()
    return targetWidth.coerceAtLeast(1) to targetHeight.coerceAtLeast(1)
}

/** 화면에 그려지는 크기(px)를 덮는 가장 작은 요청 크기 단계. */
fun thumbnailBucketPx(displayPx: Int): Int =
    THUMBNAIL_BUCKETS_PX.firstOrNull { it >= displayPx } ?: THUMBNAIL_BUCKETS_PX.last()
