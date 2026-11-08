package com.metrolist.innertube.strategy

import com.metrolist.innertube.models.YouTubeClient

data class ContentHints(
    val isExplicit: Boolean? = null,
    val isKidsContent: Boolean? = null,
    val isLive: Boolean? = null,
    val isUploaded: Boolean? = null,
)

class ContentAwareFallbackStrategy {
    fun resolveClients(hints: ContentHints): List<YouTubeClient> =
        when {
            hints.isUploaded == true -> uploadedClients
            hints.isLive == true -> liveClients
            hints.isKidsContent == true -> kidsClients
            hints.isExplicit == true -> explicitClients
            else -> defaultClients
        }

    private companion object {
        val uploadedClients = listOf(
            YouTubeClient.TVHTML5,
            YouTubeClient.WEB_REMIX,
            YouTubeClient.WEB_CREATOR,
        )

        // ANDROID_VR 계열은 2026-08-17 이후 모든 오디오 포맷이 CDN 403 이라(yt-dlp #17461,
        // InnerTubeX 카탈로그 실측) 재생 30초쯤에서 끊기는 폴백이 되므로 기본 목록에서 뺀다.
        // TVHTML5 도 InnerTubeX 기기 실측(PlaybackClientCatalog, 2026-10)에서 소리를 하나도 못 줘(0/3) 일반 곡 목록에서
        // 뺀다 — 폴백 때 계정 쿠키를 실은 헛요청이 1회 준다. 연령 제한·키즈·라이브·업로드 목록은 그대로 둔다.
        val defaultClients = listOf(
            YouTubeClient.VISIONOS,
            YouTubeClient.WEB_REMIX,
            YouTubeClient.TVHTML5_SIMPLY,
        )

        val explicitClients = listOf(
            YouTubeClient.VISIONOS,
            YouTubeClient.TVHTML5,
            YouTubeClient.WEB_REMIX,
        )

        val kidsClients = listOf(
            YouTubeClient.TVHTML5,
            YouTubeClient.WEB_REMIX,
            YouTubeClient.TVHTML5_SIMPLY,
            YouTubeClient.WEB_CREATOR,
        )

        val liveClients = listOf(
            YouTubeClient.TVHTML5,
            YouTubeClient.WEB_REMIX,
            YouTubeClient.WEB_CREATOR,
            YouTubeClient.TVHTML5_SIMPLY,
        )
    }
}
