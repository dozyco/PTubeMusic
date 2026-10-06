/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.net.ConnectivityManager
import android.net.Uri
import androidx.media3.common.PlaybackException
import com.metrolist.innertube.NewPipeExtractor
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.metrolist.innertube.models.response.PlayerResponse
import com.metrolist.innertube.strategy.ContentAwareFallbackStrategy
import com.metrolist.innertube.strategy.ContentHints
import com.metrolist.music.constants.AudioQuality
import com.metrolist.music.utils.YTPlayerUtils.MAIN_CLIENT
import com.metrolist.music.utils.YTPlayerUtils.validateStatus
import com.metrolist.music.utils.cipher.CipherDeobfuscator
import com.metrolist.music.utils.cipher.FunctionNameExtractor
import com.metrolist.music.utils.cipher.PlayerJsFetcher
import com.metrolist.music.utils.potoken.PoTokenGenerator
import com.metrolist.music.utils.potoken.PoTokenResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import timber.log.Timber

object YTPlayerUtils {
    private const val logTag = "YTPlayerUtils"
    private const val TAG = "YTPlayerUtils"

    private val httpClient = OkHttpClient.Builder()
        .proxy(YouTube.proxy)
        .build()

    private val poTokenGenerator = PoTokenGenerator()

    private const val WEB_REMIX_FAILURE_TTL_MS = 5 * 60 * 1000L

    // Temporarily skip WEB_REMIX after its stream is rejected so refresh can fall through without
    // permanently pinning a video to fallback clients after a transient CDN failure.
    private val webRemixFailures = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // "원본 URL이 n-변환 없이 유효" 판정이 연속 성공한 횟수. 이 판정은 곡이 아니라 player.js
    // 세대에 따라 일정하므로, 스트릭이 차면 곡마다 하던 HEAD 검증을 생략한다(왕복 1회 절약).
    // 403이 나거나 cipher 설정이 갱신되면 리셋해 다음 곡부터 다시 검증한다.
    private val consecutiveValidOriginalUrls = java.util.concurrent.atomic.AtomicInteger(0)
    private const val TRUSTED_VALID_STREAK = 3

    fun markWebRemixFailed(videoId: String) {
        webRemixFailures[videoId] = System.currentTimeMillis()
        consecutiveValidOriginalUrls.set(0)
    }

    private fun hasRecentWebRemixFailure(videoId: String): Boolean {
        val failedAt = webRemixFailures[videoId] ?: return false
        if ((System.currentTimeMillis() - failedAt) !in 0 until WEB_REMIX_FAILURE_TTL_MS) {
            webRemixFailures.remove(videoId, failedAt)
            return false
        }
        return true
    }

    /**
     * Cleared when the cipher recovers (player config refreshed after a stream rejection): the
     * prior WEB_REMIX failures were caused by the stale cipher, so let resolution try WEB_REMIX
     * again instead of staying pinned to a lower fallback client for the rest of the process.
     */
    fun clearWebRemixFailures() {
        webRemixFailures.clear()
        consecutiveValidOriginalUrls.set(0)
    }

    // ── 봇 챌린지 서킷브레이커 ─────────────────────────────────────────────
    // "Sign in to confirm you're not a bot"은 클라이언트가 아니라 계정/세션 레벨 판정이라
    // 다른 클라이언트로 재시도해도 소용없고, 요청 폭주(곡당 5~6개 × 재시도)가 오히려
    // 플래그를 굳힌다. 감지 시 남은 클라이언트를 건너뛰고, 쿨다운 동안 새 해석 요청을
    // 네트워크 없이 즉시 실패시킨다. 쿨다운이 끝나면 요청 1개로만 다시 프로브한다.
    private val botChallengeUntilMs = java.util.concurrent.atomic.AtomicLong(0)
    private const val BOT_CHALLENGE_COOLDOWN_MS = 90_000L

    private fun isBotChallengeReason(reason: String?): Boolean {
        if (reason == null) return false
        return reason.contains("not a bot", ignoreCase = true) ||
            reason.contains("로봇") ||
            reason.contains("봇이 아님")
    }

    // Fire-and-forget scope for the cipher config self-heal triggered when a cipher client fails
    // stream validation during resolution. Only WEB_REMIX skips HEAD validation (so its bad URL
    // 403s on ExoPlayer and hits MusicService's handler); WEB_CREATOR / TVHTML5 / WEB are validated
    // here and never reach ExoPlayer, so without this trigger a WEB_REMIX-disabled user would never
    // self-heal a stale/wrong cipher config. Kept off the resolution coroutine so the (network)
    // refresh never blocks falling through to the next client.
    private val cipherRefreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val MAIN_CLIENT: YouTubeClient = WEB_REMIX
    private val fallbackStrategy = ContentAwareFallbackStrategy()

    /** Client names disabled by the user in Settings → Stream sources. Updated reactively by MusicService. */
    @Volatile
    var disabledStreamClients: Set<String> = emptySet()

    // A stable video id used only to warm the local BotGuard token generator; the token is
    // discarded. PoToken generation is a local WebView computation (no YouTube /player call), so
    // this triggers no network request to YouTube for the video itself.
    private const val POTOKEN_WARMUP_VIDEO_ID = "jNQXAC9IVRw"

    /**
     * Best-effort warm-up of the PoToken/BotGuard generator (BotGuard cold-start is ~2–5s) so the
     * first real playback skips it. Requires a session (visitorData); the caller should gate this on
     * visitorData being ready. The cipher WebView warm-up is separate (CipherDeobfuscator.prewarm)
     * since it needs no session. Failure is swallowed; playback falls back to lazy init unchanged.
     */
    suspend fun prewarmPoToken() {
        val sessionId = YouTube.visitorData?.takeIf { YouTube.isValidVisitorData(it) } ?: return
        if (!MAIN_CLIENT.useWebPoTokens) return
        runCatching {
            withContext(Dispatchers.IO) {
                poTokenGenerator.getWebClientPoToken(POTOKEN_WARMUP_VIDEO_ID, sessionId)
            }
        }.onFailure { Timber.tag(TAG).w(it, "PoToken prewarm skipped: ${it.message}") }
    }

    /**
     * 이 곡은 조각 단위(OTF) 오디오만 있고 범위 요청으로 받을 수 있는 포맷이 없다(새로 올라와 아직 처리 중인
     * 영상 등). 다시 해석해도 결과가 같으므로 재시도하지 말고 건너뛰어야 한다.
     */
    class NoPlayableFormatException(videoId: String) : Exception("No ranged audio format (OTF only) for $videoId")

    private fun isOtfOnly(response: PlayerResponse): Boolean {
        val streaming = response.streamingData ?: return false
        val audio = streaming.adaptiveFormats.filter { it.isAudio }
        val muxed = streaming.formats.orEmpty().filter { it.contentLength != null && it.mimeType.contains("mp4a") }
        return audio.isNotEmpty() && audio.all { it.contentLength == null } && muxed.isEmpty()
    }

    data class PlaybackData(
        val audioConfig: PlayerResponse.PlayerConfig.AudioConfig?,
        val videoDetails: PlayerResponse.VideoDetails?,
        val playbackTracking: PlayerResponse.PlaybackTracking?,
        val format: PlayerResponse.StreamingData.Format,
        val streamUrl: String,
        val streamExpiresInSeconds: Int,
        // googlevideo는 URL을 발급한 클라이언트와 다른 User-Agent로 요청하면 403을 줄 수 있어
        // 스트림 URL을 얻은 클라이언트의 UA를 재생 요청까지 전달한다.
        val streamUserAgent: String? = null,
        val streamClient: String = "unknown",
        val streamHeaders: Map<String, String> = emptyMap(),
    )
    /**
     * Custom player response intended to use for playback.
     * Metadata like audioConfig and videoDetails are from [MAIN_CLIENT].
     * Metadata and stream formats may come from different clients.
     */
    suspend fun playerResponseForPlayback(
        videoId: String,
        playlistId: String? = null,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
        contentHints: ContentHints = ContentHints(),
    ): Result<PlaybackData> = runCatching {
        // 봇 챌린지 쿨다운 중이면 네트워크 요청 없이 즉시 실패 (요청 폭주 방지)
        val botCooldownRemainingMs = botChallengeUntilMs.get() - System.currentTimeMillis()
        if (botCooldownRemainingMs > 0) {
            Timber.tag(TAG).w("봇 챌린지 쿨다운 중 (${botCooldownRemainingMs / 1000}s 남음) — 요청 생략: $videoId")
            throw PlaybackException(
                "Sign in to confirm you’re not a bot",
                null,
                PlaybackException.ERROR_CODE_REMOTE_ERROR,
            )
        }

        Timber.tag(TAG).d("=== PLAYER RESPONSE FOR PLAYBACK ===")
        Timber.tag(TAG).d("videoId: $videoId")
        Timber.tag(TAG).d("playlistId: $playlistId")
        Timber.tag(TAG).d("audioQuality: $audioQuality")

        // Check if this is an uploaded/privately owned track
        val isUploadedTrack = contentHints.isUploaded == true ||
            playlistId == "MLPT" || playlistId?.contains("MLPT") == true
        Timber.tag(TAG).d("Content type detection (preliminary):")
        Timber.tag(TAG).d("  isUploadedTrack (from playlistId): $isUploadedTrack")

        val isLoggedIn = YouTube.cookie != null
        Timber.tag(TAG).d("Authentication status: ${if (isLoggedIn) "LOGGED_IN" else "ANONYMOUS"}")

        // 서명 타임스탬프 조회와 PoToken 생성은 서로 독립 — 병렬로 실행해 로딩을 줄인다.
        val sessionId = YouTube.visitorData?.takeIf { YouTube.isValidVisitorData(it) }
        val (signatureTimestamp, poToken) = coroutineScope {
            val stsDeferred = async(Dispatchers.IO) { getSignatureTimestampOrNull(videoId) }
            val poTokenDeferred = async(Dispatchers.IO) {
                if (MAIN_CLIENT.useWebPoTokens && sessionId != null) {
                    Timber.tag(logTag).d("Generating PoToken for WEB_REMIX with sessionId")
                    try {
                        poTokenGenerator.getWebClientPoToken(videoId, sessionId)
                            ?.also { Timber.tag(logTag).d("PoToken generated successfully") }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(logTag).e(e, "PoToken generation failed: ${e.message}")
                        null
                    }
                } else {
                    null
                }
            }
            stsDeferred.await() to poTokenDeferred.await()
        }
        Timber.tag(logTag).d("Signature timestamp: ${signatureTimestamp.timestamp}")

        // Try WEB_REMIX with signature timestamp and poToken (same as before)
        Timber.tag(logTag).d("Attempting to get player response using MAIN_CLIENT: ${MAIN_CLIENT.clientName}")
        val mainPlayerResponse = YouTube
            .player(videoId, playlistId, MAIN_CLIENT, signatureTimestamp.timestamp, poToken?.playerRequestPoToken)
            .onFailure { Timber.tag(logTag).w(it, "Metadata client failed; continuing with playback fallbacks") }
            .getOrNull()

        // Debug uploaded track response
        if (isUploadedTrack || playlistId?.contains("MLPT") == true) {
            println("[PLAYBACK_DEBUG] Main player response status: ${mainPlayerResponse?.playabilityStatus?.status}")
            println("[PLAYBACK_DEBUG] Playability reason: ${mainPlayerResponse?.playabilityStatus?.reason}")
            println("[PLAYBACK_DEBUG] Video details: title=${mainPlayerResponse?.videoDetails?.title}, videoId=${mainPlayerResponse?.videoDetails?.videoId}")
            println("[PLAYBACK_DEBUG] Streaming data null? ${mainPlayerResponse?.streamingData == null}")
            println("[PLAYBACK_DEBUG] Adaptive formats count: ${mainPlayerResponse?.streamingData?.adaptiveFormats?.size ?: 0}")
        }

        // Check if WEB_REMIX response indicates age-restricted
        val mainStatus = mainPlayerResponse?.playabilityStatus?.status
        val isAgeRestrictedFromResponse = mainStatus in listOf("AGE_CHECK_REQUIRED", "AGE_VERIFICATION_REQUIRED", "LOGIN_REQUIRED", "CONTENT_CHECK_REQUIRED")
        val wasOriginallyAgeRestricted = isAgeRestrictedFromResponse

        var audioConfig = mainPlayerResponse?.playerConfig?.audioConfig
        var videoDetails = mainPlayerResponse?.videoDetails
        var playbackTracking = mainPlayerResponse?.playbackTracking
        var format: PlayerResponse.StreamingData.Format? = null
        var streamUrl: String? = null
        var streamExpiresInSeconds: Int? = null
        var streamUserAgent: String? = null
        var streamPlayerResponse: PlayerResponse? = null

        // Check current status
        val currentStatus = mainPlayerResponse?.playabilityStatus?.status
        val isAgeRestricted = currentStatus in listOf("AGE_CHECK_REQUIRED", "AGE_VERIFICATION_REQUIRED", "LOGIN_REQUIRED", "CONTENT_CHECK_REQUIRED")

        if (isAgeRestricted) {
            Timber.tag(logTag).d("Content is still age-restricted (status: $currentStatus), will try fallback clients")
            Timber.tag(TAG)
                .i("Age-restricted content detected: videoId=$videoId, status=$currentStatus")
        }

        val musicVideoType = mainPlayerResponse?.videoDetails?.musicVideoType.orEmpty()
        val effectiveHints = contentHints.copy(
            isExplicit = contentHints.isExplicit == true || isAgeRestrictedFromResponse,
            isKidsContent = contentHints.isKidsContent
                ?: musicVideoType.contains("KIDS", ignoreCase = true).takeIf { it },
            isLive = contentHints.isLive
                ?: musicVideoType.contains("LIVE", ignoreCase = true).takeIf { it },
            isUploaded = isUploadedTrack,
        )
        // 업스트림 전략(ContentAwareFallbackStrategy)이 반환한 순서에 WEB_REMIX(MAIN_CLIENT)가
        // 1순위가 아니면, 로그인 프리미엄의 고음질(itag 774)을 못 받고 저음질 클라이언트로 떨어진다.
        // MAIN_CLIENT를 맨 앞에 넣어 itag 774를 먼저 시도한다(우리 고음질 요구사항). 나머지는 폴백 유지.
        //
        // 단, 이 videoId가 최근(5분) WEB_REMIX에서 403난 적이 있으면(webRemixFailures) MAIN_CLIENT를
        // 앞에 넣지 않는다. 넣으면 재생 재시도마다 또 WEB_REMIX를 먼저 시도→또 403→재해석 루프가
        // 돌아 로딩이 크게 느려진다. 이 경우엔 전략이 준 폴백 순서를 그대로 써서 바로 폴백한다.
        val resolvedClients = fallbackStrategy.resolveClients(effectiveHints)
        val webRemixAlreadyFailed = hasRecentWebRemixFailure(videoId)
        val streamClients = when {
            webRemixAlreadyFailed -> resolvedClients.filter { it != MAIN_CLIENT }
            resolvedClients.firstOrNull() == MAIN_CLIENT -> resolvedClients
            else -> listOf(MAIN_CLIENT) + resolvedClients.filter { it != MAIN_CLIENT }
        }

        var bestFallbackFormat: PlayerResponse.StreamingData.Format? = null
        var bestFallbackUrl: String? = null
        var bestFallbackExpiry: Int? = null
        var bestFallbackResponse: PlayerResponse? = null
        var bestFallbackClient: String? = null
        var bestFallbackUserAgent: String? = null
        var bestFallbackHeaders: Map<String, String> = emptyMap()
        var successClient: String? = null
        var successHeaders: Map<String, String> = emptyMap()

        val hasHighQuality = mainPlayerResponse?.streamingData?.adaptiveFormats?.any { it.audioQuality == "AUDIO_QUALITY_HIGH" } == true

        for ((clientIndex, client) in streamClients.withIndex()) {
            // reset for each client
            format = null
            streamUrl = null
            streamExpiresInSeconds = null
            streamUserAgent = null
            var streamAlreadyValidated = false

            // decide which client to use for streams and load its player response
            val disabledClientName = if (client.clientName == "TVHTML5_SIMPLY") {
                "TVHTML5"
            } else {
                client.clientName
            }
            if (disabledClientName in disabledStreamClients) {
                Timber.tag(logTag).d("Skipping client ${client.clientName} - disabled in stream sources")
                continue
            }

            if (client.clientName == "WEB_REMIX" && hasRecentWebRemixFailure(videoId)) {
                Timber.tag(logTag).d("Skipping WEB_REMIX after a rejected stream for $videoId")
                continue
            }

            if (client.loginRequired && !isLoggedIn) {
                Timber.tag(logTag).d("Skipping client ${client.clientName} - requires login")
                continue
            }

            if (client.requirePoToken && poToken == null) {
                Timber.tag(logTag).d("Skipping client ${client.clientName} - requires a PoToken")
                continue
            }

            if (client == MAIN_CLIENT) {
                streamPlayerResponse = mainPlayerResponse
                Timber.tag(logTag).d("Reusing response from metadata client: ${client.clientName}")
            } else {
                Timber.tag(logTag).d("Trying fallback client ${clientIndex + 1}/${streamClients.size}: ${client.clientName}")
                Timber.tag(logTag).d("Fetching player response for fallback client: ${client.clientName}")
                // Only pass poToken for clients that support it
                val clientPoToken = if (client.useWebPoTokens) poToken?.playerRequestPoToken else null
                // Skip signature timestamp for age-restricted (faster), use it for normal content
                val clientSigTimestamp = if (wasOriginallyAgeRestricted) null else signatureTimestamp.timestamp
                streamPlayerResponse =
                    YouTube.player(videoId, playlistId, client, clientSigTimestamp, clientPoToken)
                        .onFailure {
                            Timber.tag(logTag).e(it, "player() request FAILED for %s", client.clientName)
                        }.getOrNull()
            }

            // process current client response
            if (streamPlayerResponse?.playabilityStatus?.status == "OK") {
                Timber.tag(logTag).d("Player response status OK for client: ${client.clientName}")
                videoDetails = videoDetails ?: streamPlayerResponse.videoDetails
                playbackTracking = playbackTracking ?: streamPlayerResponse.playbackTracking

                // NewPipe 풀 추출(StreamInfo.getInfo — watch 페이지+player 왕복 수회, 곡당 1~3초)을
                // 여기서 매곡 실행하지 않는다. findUrlOrNull()이 이 응답의 signatureCipher를
                // 로컬(캐시된 player.js)로 해독하고, 실패하면 그 안에서 StreamInfo를 최후 폴백으로 쓴다.
                val responseToUse = streamPlayerResponse

                if (audioConfig == null) {
                    audioConfig = responseToUse.playerConfig?.audioConfig

                    if (audioConfig != null) {
                        Timber.tag(logTag).d("AudioConfig obtained from response of client: ${client.clientName}")
                    } else {
                        Timber.tag(logTag).d("No audioConfig found in responseToUse.")
                    }
                }

                format =
                    findFormat(
                        responseToUse,
                        audioQuality,
                        connectivityManager,
                    )

                if (format == null) {
                    Timber.tag(logTag).d("No suitable format found for client: ${client.clientName}")
                    continue
                }

                Timber.tag(logTag).d("Format found: ${format.mimeType}, bitrate: ${format.bitrate}")

                // 일반 경로(cipher/NewPipe 해독)를 먼저 시도한다. NewPipe 추출기가 최신이면
                // WEB_REMIX의 고음질(itag 774) URL을 여기서 바로 얻는다.
                streamUrl = findUrlOrNull(format, videoId, responseToUse, skipNewPipe = wasOriginallyAgeRestricted)

                if ((audioQuality == AudioQuality.HIGH || audioQuality == AudioQuality.VERY_HIGH)
                    && client == MAIN_CLIENT   // MAIN_CLIENT(WEB_REMIX) 시도일 때만 (v13.6.1 루프 구조 대응)
                ) {
                    val isHighFormat = format.itag == 774 || format.audioQuality == "AUDIO_QUALITY_HIGH"
                    // 응답에 고음질(774/HIGH)이 아예 없는 곡(일반 업로드 영상 등)은 yt-dlp 도 고음질을 얻을 수 없어
                    // 곡마다 10초 넘게 낭비하고 요청만 늘린다 → 해독 실패(streamUrl == null)일 때만 시도한다.
                    val highOffered = responseToUse.streamingData?.adaptiveFormats
                        ?.any { it.itag == 774 || it.audioQuality == "AUDIO_QUALITY_HIGH" } == true
                    // 일반 경로가 실패했거나, 고음질이 있는데 선택된 포맷이 고음질이 아닐 때만 yt-dlp 폴백.
                    if (streamUrl == null || (!isHighFormat && highOffered)) {
                        Timber.tag(TAG).d("yt-dlp 고음질 폴백 시도 (현재 itag=${format.itag}, streamUrl=${if (streamUrl == null) "null" else "있음"})")
                        // 1순위: YtdlpDroid(QuickJS, 고속) 시도
                        val ytdlpDroidResult = YtdlpDroidExtractor.getAudioStream(videoId)
                        var ytdlpUrl = ytdlpDroidResult?.url
                        // 2순위: 실패하면 기존 yt-dlp(Python, 느림)
                        if (ytdlpUrl == null) {
                            ytdlpUrl = YtdlpStreamExtractor.getStreamUrl(videoId, itag = 774)
                        }
                        // yt-dlp가 가져온 포맷 확인 — 이미 확보한 스트림보다 나을 때만 교체.
                        // (yt-dlp가 774 대신 251 같은 저음질을 주면 기존 스트림을 유지한다.)
                        val matchedFormat = ytdlpDroidResult?.itag?.let { droidItag ->
                            responseToUse.streamingData?.adaptiveFormats
                                ?.firstOrNull { it.itag == droidItag }
                        }
                        val ytdlpIsBetter = streamUrl == null ||
                            (matchedFormat != null && matchedFormat.bitrate > format.bitrate)
                        if (ytdlpUrl != null && ytdlpIsBetter) {
                            if (matchedFormat != null) {
                                format = matchedFormat
                            }
                            // yt-dlp URL은 이미 완성형 → n-transform/poToken/validate 건너뛰고 바로 사용.
                            Timber.tag(TAG).i("yt-dlp 폴백 URL 채택: videoId=$videoId, itag=${format.itag}")
                            streamUrl = ytdlpUrl
                            streamUserAgent = ytdlpDroidResult?.userAgent
                            streamExpiresInSeconds = streamPlayerResponse.streamingData?.expiresInSeconds ?: 21540
                            // 출처를 남겨야 이 URL 이 403/Source error 로 실패했을 때 WEB_REMIX(이 경로를
                            // 시도하는 클라이언트)가 실패 표시돼 다음 해석이 폴백 클라이언트로 넘어간다.
                            successClient = YTDLP_HQ_CLIENT
                            break
                        } else if (ytdlpUrl != null) {
                            Timber.tag(TAG).d("yt-dlp 결과(itag=${ytdlpDroidResult?.itag})가 기존 스트림(itag=${format.itag})보다 낫지 않음 → 기존 스트림 유지")
                        } else {
                            Timber.tag(TAG).d("yt-dlp 폴백 실패 → 기존 흐름 계속")
                        }
                    }
                }

                if (streamUrl == null) {
                    Timber.tag(logTag).d("Stream URL not found for format")
                    continue
                }

                // Apply n-transform for throttle parameter handling
                val currentClient = client
                // 스트림 URL을 발급한 클라이언트의 UA를 재생 요청까지 전달(403 방지) — 우리 커스터마이징
                streamUserAgent = currentClient.userAgent

                val musicVideoType = streamPlayerResponse.videoDetails?.musicVideoType

                Timber.tag(TAG).d("=== N-TRANSFORM DECISION ===")
                Timber.tag(TAG).d("Content type analysis:")
                Timber.tag(TAG).d("  musicVideoType: $musicVideoType")
                Timber.tag(TAG).d("  isUploadedTrack (from playlistId): $isUploadedTrack")
                Timber.tag(TAG).d("  wasOriginallyAgeRestricted: $wasOriginallyAgeRestricted")
                Timber.tag(TAG).d("Client analysis:")
                Timber.tag(TAG).d("  currentClient: ${currentClient.clientName}")
                Timber.tag(TAG).d("  useWebPoTokens: ${currentClient.useWebPoTokens}")

                // Apply n-transform and PoToken for web clients (WEB, WEB_REMIX, WEB_CREATOR, TVHTML5)
                val needsNTransform = currentClient.useWebPoTokens ||
                        currentClient.clientName in listOf("WEB", "WEB_REMIX", "WEB_CREATOR", "TVHTML5")

                Timber.tag(TAG).d("N-transform decision:")
                Timber.tag(TAG).d("  needsNTransform: $needsNTransform")
                Timber.tag(TAG).d("  Reason: useWebPoTokens=${currentClient.useWebPoTokens}, " +
                        "clientInList=${currentClient.clientName in listOf("WEB", "WEB_REMIX", "WEB_CREATOR", "TVHTML5")}")

                if (needsNTransform) {
                    // 로그인 + sts + PoToken으로 받은 WEB_REMIX URL은 대개 그대로 유효하며,
                    // 잘못 계산된 n-변환이 오히려 403을 유발한다(2026-07 실측).
                    // 원본 URL이 이미 유효하면 n-변환을 건너뛴다.
                    //
                    // 스트릭이 차 있으면(연속 TRUSTED_VALID_STREAK곡 유효) HEAD 검증 자체를 생략하고
                    // 바로 재생으로 넘긴다. WEB_REMIX 한정 — 판단이 틀려도 ExoPlayer의 403 →
                    // markWebRemixFailed 복구 경로가 받아주며, 그때 스트릭이 리셋된다.
                    val trustOriginalUrl = currentClient == MAIN_CLIENT &&
                        consecutiveValidOriginalUrls.get() >= TRUSTED_VALID_STREAK
                    if (trustOriginalUrl) {
                        Timber.tag(TAG).d("Skipping HEAD validation (valid-URL streak=${consecutiveValidOriginalUrls.get()})")
                        streamAlreadyValidated = true
                    } else if (validateStatus(streamUrl, currentClient.streamHeaders())) {
                        Timber.tag(TAG).d("Original URL already valid — skipping n-transform")
                        if (currentClient == MAIN_CLIENT) consecutiveValidOriginalUrls.incrementAndGet()
                        streamAlreadyValidated = true
                    } else try {
                        if (currentClient == MAIN_CLIENT) consecutiveValidOriginalUrls.set(0)
                        Timber.tag(TAG).d("Applying n-transform to stream URL...")
                        Timber.tag(TAG).d("  Original URL length: ${streamUrl.length}")
                        Timber.tag(TAG).d("  Original URL preview: ${streamUrl.take(100)}...")

                        val originalUrl = streamUrl
                        // NewPipe 추출기의 n-변환을 우선 사용 (player.js 갱신에 가장 잘 대응),
                        // 실패 시 자체 WebView 방식(CipherDeobfuscator)으로 폴백.
                        val newPipeTransformed = NewPipeExtractor.getUrlWithNTransformed(videoId, streamUrl)
                        streamUrl = if (newPipeTransformed != null && newPipeTransformed != originalUrl) {
                            Timber.tag(TAG).d("N-transform applied via NewPipe")
                            newPipeTransformed
                        } else {
                            CipherDeobfuscator.transformNParamInUrl(streamUrl)
                        }

                        Timber.tag(TAG).d("  Transformed URL length: ${streamUrl.length}")
                        Timber.tag(TAG).d("  URL changed: ${originalUrl != streamUrl}")

                        // Append pot= parameter with streaming data poToken
                        val needsPoToken = currentClient.useWebPoTokens && poToken?.streamingDataPoToken != null
                        Timber.tag(TAG).d("PoToken decision:")
                        Timber.tag(TAG).d("  needsPoToken: $needsPoToken")
                        Timber.tag(TAG).d("  hasStreamingDataPoToken: ${poToken?.streamingDataPoToken != null}")

                        if (needsPoToken) {
                            Timber.tag(TAG).d("Appending pot= parameter to stream URL")
                            val separator = if ("?" in streamUrl) "&" else "?"
                            streamUrl = "${streamUrl}${separator}pot=${Uri.encode(poToken.streamingDataPoToken)}"
                            Timber.tag(TAG).d("  Final URL length (with pot): ${streamUrl.length}")
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e // request superseded/cancelled — abort cleanly, don't validate an un-transformed URL
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "N-transform or pot append failed: ${e.message}")
                        Timber.tag(TAG).e("Stack trace: ${e.stackTraceToString().take(500)}")
                        // Continue with original URL
                    }
                } else {
                    Timber.tag(TAG).d("Skipping n-transform (not required for this client/content)")
                }

                streamExpiresInSeconds = streamPlayerResponse.streamingData?.expiresInSeconds
                if (streamExpiresInSeconds == null) {
                    Timber.tag(logTag).d("Stream expiration time not found")
                    continue
                }

                Timber.tag(logTag).d("Stream expires in: $streamExpiresInSeconds seconds")

                fun scoreFallbackQuality(quality: String?): Int = when (quality) {
                    "AUDIO_QUALITY_HIGH" -> 3
                    "AUDIO_QUALITY_MEDIUM" -> 2
                    "AUDIO_QUALITY_LOW" -> 1
                    else -> 0
                }

                fun scoreFallbackCodec(mimeType: String): Int = when {
                    mimeType.contains("opus", ignoreCase = true) -> 2
                    mimeType.contains("mp4a", ignoreCase = true) -> 1
                    else -> 0
                }

                if (audioQuality == AudioQuality.HIGH && format.audioQuality != "AUDIO_QUALITY_HIGH" && hasHighQuality) {
                    val isBetter = bestFallbackFormat == null ||
                        compareValuesBy(
                            format, bestFallbackFormat,
                            { scoreFallbackQuality(it.audioQuality) },
                            { it.audioChannels ?: 2 },
                            { scoreFallbackCodec(it.mimeType) },
                            { it.bitrate }
                        ) > 0
                    if (isBetter) {
                        Timber.tag(logTag).d("Saving fallback format: ${format.mimeType}, bitrate: ${format.bitrate}")
                        bestFallbackFormat = format
                        bestFallbackUrl = streamUrl
                        bestFallbackExpiry = streamExpiresInSeconds
                        bestFallbackResponse = streamPlayerResponse
                        bestFallbackClient = currentClient.clientName
                        bestFallbackUserAgent = currentClient.userAgent
                        bestFallbackHeaders = currentClient.streamHeaders()
                    }
                    continue
                }

                if (clientIndex == streamClients.lastIndex) {
                    /** skip [validateStatus] for last client */
                    Timber.tag(logTag).d("Using last fallback client without validation: ${client.clientName}")
                    Timber.tag(TAG)
                        .i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    successClient = currentClient.clientName
                    successHeaders = currentClient.streamHeaders()
                    break
                }

                // WEB_REMIX authenticated CDN URLs can 403 on HEAD yet serve fine on the byte-range
                // GET that ExoPlayer makes. Skip HEAD validation for the main client and let ExoPlayer
                // try directly. WEB_REMIX streams that recently failed are filtered out of the client
                // order before this point. UGC/podcast URLs are still validated (they 403 more often).
                // Saves a validateStatus round-trip per resolve.
                val isUgcOrPodcast = musicVideoType == "MUSIC_VIDEO_TYPE_UGC" ||
                    musicVideoType?.contains("PODCAST") == true ||
                    musicVideoType == null

                if (currentClient.clientName == "WEB_REMIX" &&
                    !isUgcOrPodcast
                ) {
                    Timber.tag(logTag).d("WEB_REMIX — skipping HEAD validation, letting ExoPlayer try directly")
                    Timber.tag(TAG).i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    successClient = currentClient.clientName
                    successHeaders = currentClient.streamHeaders()
                    break
                }

                // n-변환 스킵 판정에서 이미 검증됐으면 같은 URL을 다시 HEAD로 검증하지 않는다 (~1.5초 절약)
                if (streamAlreadyValidated || validateStatus(streamUrl, currentClient.streamHeaders())) {
                    // working stream found
                    Timber.tag(logTag).d("Stream validated successfully with client: ${currentClient.clientName}")
                    // Log for release builds
                    Timber.tag(TAG).i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    successClient = currentClient.clientName
                    successHeaders = currentClient.streamHeaders()
                    break
                } else {
                    Timber.tag(logTag).d("Stream validation failed for client: ${currentClient.clientName}")
                    // A cipher client failing validation can mean a wrong-but-non-throwing signature
                    // from a stale/wrong player config — caught here at resolution, so it never
                    // reaches ExoPlayer and MusicService's 403 handler never fires. Ask the cipher to
                    // re-fetch its config (rate-limited, off this coroutine); if it changes, the
                    // cipher rebuilds its WebView and the next resolution returns to this client — no
                    // app restart. This is what covers WEB_CREATOR/TVHTML5/WEB-only users.
                    if (needsNTransform) {
                        cipherRefreshScope.launch {
                            if (CipherDeobfuscator.onStreamRejected()) clearWebRemixFailures()
                        }
                    }
                }
            } else {
                val failReason = streamPlayerResponse?.playabilityStatus?.reason
                Timber.tag(logTag).d("Player response status not OK: ${streamPlayerResponse?.playabilityStatus?.status}, reason: $failReason")
                // 봇 챌린지는 계정/세션 레벨 판정 — 남은 클라이언트를 시도해봐야 전부
                // 같은 사유로 거부되며 요청만 폭증한다. 즉시 중단하고 쿨다운 설정.
                if (isBotChallengeReason(failReason)) {
                    botChallengeUntilMs.set(System.currentTimeMillis() + BOT_CHALLENGE_COOLDOWN_MS)
                    Timber.tag(TAG).w("봇 챌린지 감지 — 남은 클라이언트 생략, ${BOT_CHALLENGE_COOLDOWN_MS / 1000}s 쿨다운 시작")
                    break
                }
            }
        }

        if (audioQuality == AudioQuality.HIGH && format?.audioQuality != "AUDIO_QUALITY_HIGH" && bestFallbackFormat != null) {
            Timber.tag(logTag).d("Using best fallback format: ${bestFallbackFormat.mimeType}, bitrate: ${bestFallbackFormat.bitrate}")
            format = bestFallbackFormat
            streamUrl = bestFallbackUrl
            streamExpiresInSeconds = bestFallbackExpiry
            streamPlayerResponse = bestFallbackResponse
            successClient = bestFallbackClient
            successHeaders = bestFallbackHeaders
            // 폴백 스트림을 채택하면 UA도 해당 클라이언트의 것으로 맞춘다
            streamUserAgent = bestFallbackUserAgent
        }

        // ── 최후 yt-dlp 폴백 ──────────────────────────────────────────────
        // 모든 클라이언트가 스트림 확보에 실패했을 때(응답 없음/재생불가/URL 해독 실패)
        // 포기하기 전에 yt-dlp 계열 추출기로 마지막 시도를 한다. yt-dlp는 자체 추출
        // 경로를 쓰므로 player.js 갱신 직후처럼 앱 해독기가 일제히 실패하는 시기에도
        // 살아 있는 경우가 많다. 실패해도 기존과 동일하게 아래에서 예외로 떨어진다.
        // (FormatEntity 저장이 contentLength 를 요구하므로 포맷 메타데이터가 있을 때만 채택)
        if (streamUrl == null || format == null || streamPlayerResponse?.playabilityStatus?.status != "OK") {
            Timber.tag(TAG).w("모든 클라이언트 실패 → 최후 yt-dlp 폴백 시도: videoId=$videoId")
            val referenceResponse = streamPlayerResponse ?: mainPlayerResponse
            val adaptiveFormats = referenceResponse?.streamingData?.adaptiveFormats
            if (referenceResponse != null && isOtfOnly(referenceResponse)) {
                Timber.tag(TAG).w("OTF 전용 곡 — yt-dlp 최후 폴백도 범위 재생 포맷을 얻을 수 없어 생략: videoId=$videoId")
            } else if (!adaptiveFormats.isNullOrEmpty()) {
                val droidResult = YtdlpDroidExtractor.getAudioStream(videoId)
                var lastResortUrl = droidResult?.url
                var lastResortFormat = droidResult?.itag
                    ?.let { droidItag -> adaptiveFormats.firstOrNull { it.itag == droidItag } }
                if (lastResortUrl == null || lastResortFormat?.contentLength == null) {
                    val bestAudio = adaptiveFormats
                        .filter { it.isAudio && it.contentLength != null }
                        .maxByOrNull { it.bitrate }
                    if (lastResortUrl == null && bestAudio != null) {
                        lastResortUrl = YtdlpStreamExtractor.getStreamUrl(videoId, itag = bestAudio.itag)
                    }
                    if (lastResortFormat?.contentLength == null) {
                        lastResortFormat = bestAudio
                    }
                }
                if (lastResortUrl != null && lastResortFormat?.contentLength != null) {
                    Timber.tag(TAG).i("최후 yt-dlp 폴백 채택: videoId=$videoId, itag=${lastResortFormat.itag}, bitrate=${lastResortFormat.bitrate}")
                    format = lastResortFormat
                    streamUrl = lastResortUrl
                    streamUserAgent = droidResult?.userAgent
                    streamExpiresInSeconds = referenceResponse.streamingData?.expiresInSeconds ?: 21540
                    streamPlayerResponse = referenceResponse
                    successClient = "ytdlp"
                } else {
                    Timber.tag(TAG).w("최후 yt-dlp 폴백도 실패 (url=${lastResortUrl != null}, format=${lastResortFormat != null})")
                }
            } else {
                Timber.tag(TAG).w("최후 yt-dlp 폴백 불가: 포맷 메타데이터 없음")
            }
        }

        // 라이브 방송·처리 중인 영상처럼 조각 전송(OTF/HLS)만 있는 곡은 이 앱의 범위 요청 재생으로는
        // 틀 수 없다. 다시 해석해도 같으므로 전용 예외로 알려 재시도 없이 건너뛰게 한다.
        if (format == null) {
            val reference = streamPlayerResponse ?: mainPlayerResponse
            if (reference != null && isOtfOnly(reference)) throw NoPlayableFormatException(videoId)
        }

        if (streamPlayerResponse == null) {
            Timber.tag(logTag).e("Bad stream player response - all clients failed")
            if (isUploadedTrack) {
                println("[PLAYBACK_DEBUG] FAILURE: All clients failed for uploaded track videoId=$videoId")
            }
            throw Exception("Bad stream player response")
        }

        // yt-dlp 최후 폴백이 채택된 경우엔 참조 응답의 재생불가 상태를 무시한다
        // (yt-dlp 가 자체 경로로 유효한 스트림을 확보했으므로)
        if (streamPlayerResponse.playabilityStatus.status != "OK" && successClient != "ytdlp") {
            val errorReason = streamPlayerResponse.playabilityStatus.reason
            // YouTube often surfaces generic reasons (e.g. "error 2000") for restricted or
            // unavailable streams; Metrolist cannot recover those without official playback.
            Timber.tag(logTag).e("Playability status not OK: $errorReason")
            if (isUploadedTrack) {
                println("[PLAYBACK_DEBUG] FAILURE: Playability not OK for uploaded track - status=${streamPlayerResponse.playabilityStatus.status}, reason=$errorReason")
            }
            throw PlaybackException(
                errorReason,
                null,
                PlaybackException.ERROR_CODE_REMOTE_ERROR
            )
        }

        if (streamExpiresInSeconds == null) {
            Timber.tag(logTag).e("Missing stream expire time")
            throw Exception("Missing stream expire time")
        }

        if (format == null) {
            Timber.tag(logTag).e("Could not find format")
            val reference = streamPlayerResponse ?: mainPlayerResponse
            throw Exception("Could not find format")
        }

        if (streamUrl == null) {
            Timber.tag(logTag).e("Could not find stream url")
            throw Exception("Could not find stream url")
        }

        // 해석 성공 = 봇 챌린지 해제 상태 — 쿨다운이 남아 있었다면 즉시 풀어준다
        botChallengeUntilMs.set(0)
        Timber.tag(logTag).d("Successfully obtained playback data with format: ${format.mimeType}, bitrate: ${format.bitrate}")
        if (isUploadedTrack) {
            println("[PLAYBACK_DEBUG] SUCCESS: Got playback data for uploaded track - format=${format.mimeType}, streamUrl=${streamUrl.take(100)}...")
        }
        PlaybackData(
            audioConfig,
            videoDetails,
            playbackTracking,
            format,
            streamUrl,
            streamExpiresInSeconds,
            streamUserAgent,
            streamClient = successClient ?: "unknown",
            streamHeaders = successHeaders,
        )
    }.onFailure { e ->
        println("[PLAYBACK_DEBUG] EXCEPTION during playback for videoId=$videoId: ${e::class.simpleName}: ${e.message}")
        e.printStackTrace()
    }
    /**
     * Player response intended for metadata / playback-tracking retrieval.
     * Stream URLs of this response might not work so don't use them.
     */
    suspend fun playerResponseForMetadata(
        videoId: String,
        playlistId: String? = null,
    ): Result<PlayerResponse> {
        // 봇 챌린지 쿨다운 중에는 메타데이터용 인증 /player 도 보내지 않는다(재생 경로와 같은 규칙)
        if (botChallengeUntilMs.get() > System.currentTimeMillis()) {
            return Result.failure(IllegalStateException("bot challenge cooldown"))
        }
        Timber.tag(logTag).d("Fetching metadata player response for videoId: $videoId using MAIN_CLIENT: ${MAIN_CLIENT.clientName}")
        val signatureTimestamp = getSignatureTimestampOrNull(videoId)
        val sessionId = YouTube.visitorData?.takeIf { YouTube.isValidVisitorData(it) }
        var poToken: PoTokenResult? = null
        if (MAIN_CLIENT.useWebPoTokens && sessionId != null) {
            try {
                poToken = poTokenGenerator.getWebClientPoToken(videoId, sessionId)
            } catch (_: Exception) { }
        }
        return YouTube.player(videoId, playlistId, WEB_REMIX, signatureTimestamp.timestamp, poToken?.playerRequestPoToken)
            .onSuccess { Timber.tag(logTag).d("Successfully fetched metadata player response") }
            .onFailure { Timber.tag(logTag).e(it, "Failed to fetch metadata player response") }
    }

    private fun findFormat(
        playerResponse: PlayerResponse,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): PlayerResponse.StreamingData.Format? {
        Timber.tag(logTag).d("Finding format with audioQuality: $audioQuality, network metered: ${connectivityManager.isActiveNetworkMetered}")

        val adaptiveFormats = playerResponse.streamingData?.adaptiveFormats ?: return null

        val offeredAudio = adaptiveFormats.filter { it.isAudio }
        Timber.tag(TAG).i(
            "Audio formats offered: " +
                offeredAudio.joinToString {
                    "${it.itag}(${it.bitrate / 1000}k ${it.audioQuality}${if (it.contentLength == null) " no-length" else ""})"
                },
        )
        // contentLength 가 없는 포맷은 OTF(조각 단위 전송) 스트림이라 범위 요청으로 받으면 초기화 조각만 오고
        // 오디오가 오지 않아 버퍼링에서 멈춘다(2026-10 실측). 길이가 있는 포맷만 쓰고, 하나도 없으면 영상+음성
        // 합본 포맷(progressive, 예: itag 18)으로 대신 재생한다(앱에 영상 렌더러가 없어 소리만 나온다).
        val audioCapableFormats = offeredAudio.filter { it.contentLength != null }
        if (audioCapableFormats.isEmpty()) {
            val muxed = playerResponse.streamingData?.formats
                ?.filter { it.contentLength != null && it.mimeType.contains("mp4a") }
                ?.maxByOrNull { it.bitrate }
            Timber.tag(TAG).w(
                "No ranged audio format (all OTF/no-length) — using muxed fallback: ${muxed?.itag ?: "none"}",
            )
            return muxed
        }

        val maxBitrate = audioCapableFormats.maxOfOrNull { it.bitrate } ?: return null

        fun scoreCodec(mimeType: String): Int = when {
            mimeType.contains("opus", ignoreCase = true) -> 2
            mimeType.contains("mp4a", ignoreCase = true) -> 1
            else -> 0
        }

        val format = when (audioQuality) {
            AudioQuality.VERY_HIGH -> {
                // 품질 등급 → 코덱(opus 우선) → bitrate 순. Premium 의 774(opus)와 141(AAC)은 둘 다
                // HIGH 라서, bitrate 만 보면 곡에 따라 141 이 774 를 이길 수 있다.
                audioCapableFormats.maxWithOrNull(
                    compareBy<PlayerResponse.StreamingData.Format> { format ->
                        when (format.audioQuality) {
                            "AUDIO_QUALITY_HIGH" -> 3
                            "AUDIO_QUALITY_MEDIUM" -> 2
                            "AUDIO_QUALITY_LOW" -> 1
                            else -> 0
                        }
                    }
                        .thenBy { scoreCodec(it.mimeType) }
                        .thenBy { it.bitrate }
                        .thenBy { it.audioChannels ?: 2 }
                )
            }

            AudioQuality.HIGH -> {
                audioCapableFormats.maxWithOrNull(
                    compareBy<PlayerResponse.StreamingData.Format> { format ->
                        when (format.audioQuality) {
                            "AUDIO_QUALITY_HIGH" -> 3
                            "AUDIO_QUALITY_MEDIUM" -> 2
                            "AUDIO_QUALITY_LOW" -> 1
                            else -> 0
                        }
                    }.thenBy { it.audioChannels ?: 2 }
                        .thenBy { scoreCodec(it.mimeType) }
                        .thenBy { it.bitrate }
                )
            }

            AudioQuality.LOW -> {
                val cappedFormats = audioCapableFormats.filter { it.bitrate <= 128000 }
                val lowFormat = cappedFormats
                    .filter { it.isOriginal }
                    .maxByOrNull { it.bitrate }
                    ?: cappedFormats.maxByOrNull { it.bitrate }
                    ?: audioCapableFormats
                        .filter { it.isOriginal }
                        .minByOrNull { kotlin.math.abs(it.bitrate.toDouble() - 128000.0) }
                    ?: audioCapableFormats.maxByOrNull { it.bitrate }

                if (lowFormat != null) {
                    Timber.tag(logTag).d("Selected LOW format: itag=${lowFormat.itag}, bitrate: ${lowFormat.bitrate}")
                }

                lowFormat
            }

            AudioQuality.AUTO -> {
                val targetBitrate = if (connectivityManager.isActiveNetworkMetered) 128000.0 else maxBitrate.toDouble()
                val cappedFormats = audioCapableFormats.filter { it.bitrate <= targetBitrate }
                val autoFormat = cappedFormats
                    .filter { it.isOriginal }
                    .maxByOrNull { it.bitrate }
                    ?: cappedFormats.maxByOrNull { it.bitrate }
                    ?: audioCapableFormats
                        .filter { it.isOriginal }
                        .minByOrNull { kotlin.math.abs(it.bitrate - targetBitrate) }
                    ?: audioCapableFormats.maxByOrNull { it.bitrate }

                if (autoFormat != null) {
                    Timber.tag(logTag).d("Selected AUTO format: itag=${autoFormat.itag}, bitrate: ${autoFormat.bitrate}")
                }

                autoFormat
            }
        }

        if (format != null) {
            Timber.tag(logTag).d("Selected format: itag=${format.itag}, mimeType=${format.mimeType}, bitrate=${format.bitrate}, audioQuality label: ${format.audioQuality}")
        } else {
            Timber.tag(logTag).d("No suitable audio format found")
        }

        return format
    }
    /**
     * Checks if the stream url returns a successful status.
     * If this returns true the url is likely to work.
     * If this returns false the url might cause an error during playback.
     */
    private fun validateStatus(
        url: String,
        requestHeaders: Map<String, String>,
    ): Boolean {
        Timber.tag(logTag).d("Validating stream URL status")
        try {
            val requestBuilder = okhttp3.Request.Builder()
                .head()
                .url(url)

            // googlevideo는 URL 발급 클라이언트와 헤더(UA·Origin·Referer)가 다르면 403을 줄 수 있으므로
            // 해당 클라이언트의 헤더로 검증한다.
            requestHeaders.forEach { (name, value) ->
                requestBuilder.header(name, value)
            }

            // Add authentication cookie for privately owned tracks
            YouTube.cookie?.let { cookie ->
                requestBuilder.addHeader("Cookie", cookie)
                println("[PLAYBACK_DEBUG] Added cookie to validation request")
            }

            val response = httpClient.newCall(requestBuilder.build()).execute()
            val isSuccessful = response.isSuccessful
            Timber.tag(logTag).d("Stream URL validation result: ${if (isSuccessful) "Success" else "Failed"} (${response.code})")
            return isSuccessful
        } catch (e: Exception) {
            Timber.tag(logTag).e(e, "Stream URL validation failed with exception")
            reportException(e)
        }
        return false
    }

    private fun YouTubeClient.streamHeaders(): Map<String, String> =
        buildMap {
            put("User-Agent", userAgent)
            put("Accept", "*/*")
            put("Accept-Language", "en-US,en;q=0.9")

            when (clientName) {
                "WEB_REMIX" -> {
                    put("Referer", "https://music.youtube.com/")
                    put("Origin", "https://music.youtube.com")
                }

                "WEB_CREATOR" -> {
                    put("Referer", "https://studio.youtube.com/")
                    put("Origin", "https://studio.youtube.com")
                }

                else -> {
                    put("Referer", "https://www.youtube.com/")
                    put("Origin", "https://www.youtube.com")
                }
            }
        }

    data class SignatureTimestampResult(
        val timestamp: Int?,
        val isAgeRestricted: Boolean
    )

    private suspend fun getSignatureTimestampOrNull(videoId: String): SignatureTimestampResult {
        Timber.tag(logTag).d("Getting signature timestamp for videoId: $videoId")

        // Prefer the STS of the player the cipher actually deciphers with. The STS decides which
        // player generation YouTube mints the signatureCipher for; during A/B rollouts NewPipe's
        // independently fetched player can be a DIFFERENT generation, and a sig minted for one
        // player but deciphered by another 403s on the CDN. NewPipe is kept for age-restriction
        // detection and as the STS source only when the cipher player fetch fails.
        // 두 STS 조회는 서로 독립 — 병렬로 실행해 로딩을 줄인다.
        val (cipherSts, result) = coroutineScope {
            val cipherDeferred = async(Dispatchers.IO) {
                try {
                    CipherDeobfuscator.signatureTimestamp()
                        ?.also { Timber.tag(logTag).d("Signature timestamp from cipher player: $it") }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // cooperative cancellation: don't swallow, let the playback coroutine unwind
                } catch (e: Exception) {
                    Timber.tag(logTag).e(e, "Cipher player STS fetch failed")
                    null
                }
            }
            val newPipeDeferred = async(Dispatchers.IO) {
                NewPipeExtractor.getSignatureTimestamp(videoId)
            }
            cipherDeferred.await() to newPipeDeferred.await()
        }
        return result.fold(
            onSuccess = { timestamp ->
                val chosen = cipherSts ?: timestamp
                Timber.tag(logTag).d("Signature timestamp resolved: cipher=$cipherSts newpipe=$timestamp -> using $chosen")
                SignatureTimestampResult(chosen, isAgeRestricted = false)
            },
            onFailure = { error ->
                val isAgeRestricted = error.message?.contains("age-restricted", ignoreCase = true) == true ||
                    error.cause?.message?.contains("age-restricted", ignoreCase = true) == true
                when {
                    isAgeRestricted -> {
                        Timber.tag(logTag).d("Age-restricted content detected from NewPipe")
                        Timber.tag(TAG).i("Age-restricted detected early via NewPipe: videoId=$videoId")
                    }
                    cipherSts != null -> {
                        // Non-fatal: the cipher player's STS already covers us, so NewPipe is just
                        // a fallback here — don't report its failure as an exception (avoids noise).
                        Timber.tag(logTag).w("NewPipe STS unavailable, using cipher player STS: ${error.message}")
                    }
                    else -> {
                        Timber.tag(logTag).e(error, "Failed to get signature timestamp via NewPipe")
                        reportException(error)
                    }
                }
                // The cipher player's STS is exactly the one the cipher will decipher with.
                Timber.tag(logTag).d("Signature timestamp resolved: cipher=$cipherSts (NewPipe failed)")
                SignatureTimestampResult(cipherSts, isAgeRestricted)
            }
        )
    }

    private suspend fun findUrlOrNull(
        format: PlayerResponse.StreamingData.Format,
        videoId: String,
        playerResponse: PlayerResponse,
        skipNewPipe: Boolean = false
    ): String? {
        Timber.tag(logTag).d("Finding stream URL for format: ${format.mimeType}, videoId: $videoId, skipNewPipe: $skipNewPipe")

        // First check if format already has a URL
        if (!format.url.isNullOrEmpty()) {
            Timber.tag(logTag).d("Using URL from format directly")
            return format.url
        }

        // NewPipe 서명 해독을 먼저 시도 — 최신 추출기가 새 player.js에 가장 잘 대응하고,
        // 자체 WebView 방식(CipherDeobfuscator)은 실패 시 매번 ~1초를 낭비하므로 폴백으로 내린다.
        // 인증이 필요 없고 player.js의 cipher 알고리즘만 적용하므로 비공개 트랙에도 안전하다.
        val deobfuscatedUrl = NewPipeExtractor.getStreamUrl(format, videoId)
        if (deobfuscatedUrl != null) {
            Timber.tag(logTag).d("Stream URL obtained via NewPipe deobfuscation")
            return deobfuscatedUrl
        }

        // Fallback: custom cipher deobfuscation for signatureCipher formats
        val signatureCipher = format.signatureCipher ?: format.cipher
        if (!signatureCipher.isNullOrEmpty()) {
            Timber.tag(logTag).d("NewPipe failed; trying custom cipher deobfuscation")
            val customDeobfuscatedUrl = CipherDeobfuscator.deobfuscateStreamUrl(signatureCipher, videoId)
            if (customDeobfuscatedUrl != null) {
                Timber.tag(logTag).d("Stream URL obtained via custom cipher deobfuscation")
                return customDeobfuscatedUrl
            }
            Timber.tag(logTag).d("Custom cipher deobfuscation failed")
        }

        // Skip StreamInfo fallback for age-restricted or private content
        // (StreamInfo fetch may fail without auth for these)
        if (skipNewPipe) {
            Timber.tag(logTag).d("Skipping StreamInfo fallback for age-restricted/private content")
            return null
        }

        // Fallback: try to get URL from StreamInfo
        Timber.tag(logTag).d("Trying StreamInfo fallback for URL")
        val streamUrls = YouTube.getNewPipeStreamUrls(videoId)
        if (streamUrls.isNotEmpty()) {
            val streamUrl = streamUrls.find { it.first == format.itag }?.second
            if (streamUrl != null) {
                Timber.tag(logTag).d("Stream URL obtained from StreamInfo")
                return streamUrl
            }

            // If exact itag not found, try to find any audio stream
            val audioStream = streamUrls.find { urlPair ->
                playerResponse.streamingData?.adaptiveFormats?.any {
                    it.itag == urlPair.first && it.isAudio
                } == true
            }?.second

            if (audioStream != null) {
                Timber.tag(logTag).d("Audio stream URL obtained from StreamInfo (different itag)")
                return audioStream
            }
        }

        Timber.tag(logTag).e("Failed to get stream URL")
        return null
    }

    fun forceRefreshForVideo(videoId: String) {
        Timber.tag(logTag).d("Force refreshing for videoId: $videoId")
        // 거부된 URL 을 yt-dlp 5시간 캐시에서 다시 꺼내 쓰지 않게 비운다
        YtdlpStreamExtractor.invalidate(videoId)
    }

    /** yt-dlp 고음질 폴백(WEB_REMIX 시도 안에서 채택)으로 받은 스트림의 출처 이름. */
    const val YTDLP_HQ_CLIENT = "ytdlp-hq"
}
