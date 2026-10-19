/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 썸네일 전용 HTTP 클라이언트(쿠키·계정 없음, 이미지 CDN 만). 앱 화면(Coil)과 차량 아트 provider 가 같은
 * 연결 풀을 써서 lh3/yt3/i.ytimg 로의 HTTP/2 연결을 재사용한다. InnerTube·스트림 클라이언트와는 섞지 않는다.
 */
object ImageHttpClient {
    val client: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .dispatcher(
                Dispatcher().apply {
                    // OkHttp 기본(호스트당 5)은 차량 그리드처럼 썸네일이 한꺼번에 깔릴 때 줄을 세운다.
                    // 너무 늘리면 곡 스트림과 대역을 다투니 8 로 둔다.
                    maxRequests = 32
                    maxRequestsPerHost = 8
                },
            ).connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
