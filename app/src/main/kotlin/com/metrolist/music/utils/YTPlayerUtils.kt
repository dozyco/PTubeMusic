/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.net.ConnectivityManager
import androidx.media3.common.PlaybackException
import com.metrolist.innertube.NewPipeExtractor
import com.metrolist.innertube.PipePipeApiGuard
import com.metrolist.innertube.YouTube
import com.metrolist.music.BuildConfig
import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.metrolist.innertube.models.response.PlayerResponse
import com.metrolist.innertube.strategy.ContentAwareFallbackStrategy
import com.metrolist.innertube.strategy.ContentHints
import com.metrolist.music.constants.AudioQuality
import com.metrolist.music.playback.ForbiddenStreamDecider
import com.metrolist.music.playback.StreamUrlTracker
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    init {
        // 에뮬 시험: adb shell setprop debug.ptube.pipepipe_fault hang|error|off,
        // debug.ptube.pipepipe_skip_ms 60000 (건너뛰는 시간을 줄여 30분 뒤 확인 과정을 본다)
        if (BuildConfig.DEBUG) {
            PipePipeApiGuard.debugFault = { DebugProps.get("debug.ptube.pipepipe_fault") }
            PipePipeApiGuard.debugSkipMs = { DebugProps.get("debug.ptube.pipepipe_skip_ms")?.toLongOrNull() }
        }
    }

    private const val WEB_REMIX_FAILURE_TTL_MS = 5 * 60 * 1000L

    // Temporarily skip WEB_REMIX after its stream is rejected so refresh can fall through without
    // permanently pinning a video to fallback clients after a transient CDN failure.
    private val webRemixFailures = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun markWebRemixFailed(videoId: String) {
        webRemixFailures[videoId] = System.currentTimeMillis()
    }

    // WEB_REMIX 가 거부된 곡을 5분 안에 다시 해석할 때는 메타데이터(라우드니스·재생 기록 URL 등)만 필요하므로
    // 직전 WEB_REMIX 응답을 재사용해 인증 /player 1회를 아낀다(스트림은 폴백 클라이언트가 준다).
    private const val MAIN_RESPONSE_MEMO_MAX = 16
    private val mainResponseMemo =
        object : LinkedHashMap<String, Pair<Long, PlayerResponse>>(MAIN_RESPONSE_MEMO_MAX, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, PlayerResponse>>) =
                size > MAIN_RESPONSE_MEMO_MAX
        }

    private fun rememberMainResponse(videoId: String, response: PlayerResponse) {
        if (response.playabilityStatus.status != "OK") return
        synchronized(mainResponseMemo) { mainResponseMemo[videoId] = System.currentTimeMillis() to response }
    }

    private fun recentMainResponse(videoId: String): PlayerResponse? =
        synchronized(mainResponseMemo) {
            val (savedAt, response) = mainResponseMemo[videoId] ?: return@synchronized null
            response.takeIf { System.currentTimeMillis() - savedAt in 0 until WEB_REMIX_FAILURE_TTL_MS }
        }

    // pot 을 붙인 WEB_REMIX URL 이 첫 요청부터 거부되고 pot 만 뺀 같은 URL 은 통과했으면(MusicService 가 알려 줌),
    // 이 세션에서는 토큰이 거부 사유라는 뜻이다. 잠시 붙이지 않아 곡마다 헛요청이 1회씩 늘지 않게 한다.
    private val streamPotSuppressedUntilMs = java.util.concurrent.atomic.AtomicLong(0)

    fun suppressStreamPot(durationMs: Long) {
        streamPotSuppressedUntilMs.set(System.currentTimeMillis() + durationMs)
    }

    /** pot 없는 URL 이 받던 도중 거부되는 등 pot 생략이 틀렸다는 증거가 나오면 바로 다시 붙인다. 억제 중이었으면 true. */
    fun clearStreamPotSuppression(): Boolean = streamPotSuppressedUntilMs.getAndSet(0) > System.currentTimeMillis()

    private fun streamPotSuppressed(): Boolean = System.currentTimeMillis() < streamPotSuppressedUntilMs.get()

    private fun hasRecentWebRemixFailure(videoId: String): Boolean {
        val failedAt = webRemixFailures[videoId] ?: return false
        if ((System.currentTimeMillis() - failedAt) !in 0 until WEB_REMIX_FAILURE_TTL_MS) {
            webRemixFailures.remove(videoId, failedAt)
            return false
        }
        return true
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
    open class NoPlayableFormatException(
        videoId: String,
        message: String = "No ranged audio format (OTF only) for $videoId",
    ) : Exception(message)

    /**
     * 24시간 Station 같은 라이브 방송. 범위 요청 오디오가 없어 이 앱으로는 틀 수 없고(HLS 미지원), 다른 클라이언트로
     * 다시 물어도 같으므로 /player 를 더 보내지 않고 바로 건너뛴다.
     * [ongoing] 은 지금 방송 중인 Station 으로 확정된 경우(오래 기억해도 된다). 공개 예정·진행 중 프리미어·끝난 직후
     * 라이브는 곧 일반 영상이 될 수 있어 false 이고, 짧게만 기억한다.
     */
    class LiveStreamUnsupportedException(
        val videoId: String,
        hasHls: Boolean,
        val ongoing: Boolean,
    ) : NoPlayableFormatException(
        videoId,
        if (ongoing) {
            "라이브 방송(Station)은 아직 재생할 수 없어 건너뜀: $videoId (hls=${if (hasHls) "Y" else "N"})"
        } else {
            "공개 예정·종료 직후 라이브라 지금은 재생할 수 없어 건너뜀: $videoId (hls=${if (hasHls) "Y" else "N"})"
        },
    )

    private fun liveUnsupported(
        videoId: String,
        response: PlayerResponse,
    ) = LiveStreamUnsupportedException(
        videoId,
        hasHls = response.streamingData?.hlsManifestUrl != null,
        ongoing = LiveStreamDetection.isOngoingLive(response),
    )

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
        // URL 을 어떻게 만들었는지(pot·n·해독기·검증) — 진단과 재생 중 403 복구가 쓴다
        val urlInfo: StreamUrlInfo? = null,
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
        // pot 거부 안전망(ForbiddenRecoveringDataSource)이 없는 호출자(다운로드)는 false. 다운로드는 &range=0-clen 한 번의
        // 요청으로 파일 전체를 받아 '나중 범위 요청 거부'를 겪지 않으므로 pot 이 얻는 게 없고, 거부되면 같은 URL 로 6번 재시도된다.
        attachStreamPot: Boolean = true,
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
        Timber.tag(logTag).d("Signature timestamp: ${signatureTimestamp.timestamp} (${signatureTimestamp.plan.label})")
        val stsPlan = signatureTimestamp.plan

        // WEB_REMIX 가 최근 거부된 곡이면 스트림은 폴백 클라이언트가 주므로, 메타데이터는 직전 응답을 재사용한다.
        val memoizedMain = if (hasRecentWebRemixFailure(videoId)) recentMainResponse(videoId) else null
        val mainPlayerResponse = memoizedMain?.also {
            Timber.tag(logTag).d("Reusing recent ${MAIN_CLIENT.clientName} response for metadata (stream client excluded)")
        } ?: run {
            Timber.tag(logTag).d("Attempting to get player response using MAIN_CLIENT: ${MAIN_CLIENT.clientName}")
            YouTube
                .player(videoId, playlistId, MAIN_CLIENT, signatureTimestamp.timestamp, poToken?.playerRequestPoToken)
                .onFailure { Timber.tag(logTag).w(it, "Metadata client failed; continuing with playback fallbacks") }
                .getOrNull()
                ?.also { rememberMainResponse(videoId, it) }
        }

        // 재생 중인 라이브(24시간 Station)는 어느 클라이언트도 범위 요청 오디오를 주지 않는다. 폴백 클라이언트
        // 순회(/player 약 4회)와 yt-dlp 를 건너뛰고 바로 실패시킨다.
        if (mainPlayerResponse != null && LiveStreamDetection.isUnplayableLive(mainPlayerResponse)) {
            Timber.tag(TAG).w("Live stream (no ranged audio) — skipping fallback clients: $videoId")
            throw liveUnsupported(videoId, mainPlayerResponse)
        }
        // 예정·오프라인 라이브는 어느 클라이언트도 스트림을 주지 않는다. 폴백 순회(/player 약 3~4회)와 yt-dlp 없이
        // 건너뛰고, 곧 공개될 수 있으므로 짧게만 기억한다(ongoing=false).
        if (mainPlayerResponse != null && mainPlayerResponse.playabilityStatus.status == "LIVE_STREAM_OFFLINE") {
            Timber.tag(TAG).w("Scheduled/offline live (${mainPlayerResponse.playabilityStatus.reason}) — skipping fallback clients: $videoId")
            throw LiveStreamUnsupportedException(videoId, hasHls = false, ongoing = false)
        }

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
        var bestFallbackInfo: StreamUrlInfo? = null
        var successClient: String? = null
        var successHeaders: Map<String, String> = emptyMap()
        var urlInfo: StreamUrlInfo? = null

        val hasHighQuality = mainPlayerResponse?.streamingData?.adaptiveFormats?.any { it.audioQuality == "AUDIO_QUALITY_HIGH" } == true

        for ((clientIndex, client) in streamClients.withIndex()) {
            // reset for each client
            format = null
            streamUrl = null
            streamExpiresInSeconds = null
            streamUserAgent = null
            urlInfo = null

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

            // 연령 제한 곡의 폴백 클라이언트는 STS 를 보내지 않는다(더 빠름) — 진단에도 보낸 그대로 남긴다
            val sentSts = if (client == MAIN_CLIENT || !wasOriginallyAgeRestricted) signatureTimestamp.timestamp else null
            if (client == MAIN_CLIENT) {
                streamPlayerResponse = mainPlayerResponse
                Timber.tag(logTag).d("Reusing response from metadata client: ${client.clientName}")
            } else {
                Timber.tag(logTag).d("Trying fallback client ${clientIndex + 1}/${streamClients.size}: ${client.clientName}")
                Timber.tag(logTag).d("Fetching player response for fallback client: ${client.clientName}")
                // Only pass poToken for clients that support it
                val clientPoToken = if (client.useWebPoTokens) poToken?.playerRequestPoToken else null
                streamPlayerResponse =
                    YouTube.player(videoId, playlistId, client, sentSts, clientPoToken)
                        .onFailure {
                            Timber.tag(logTag).e(it, "player() request FAILED for %s", client.clientName)
                        }.getOrNull()
            }

            // process current client response
            if (streamPlayerResponse?.playabilityStatus?.status == "OK") {
                Timber.tag(logTag).d("Player response status OK for client: ${client.clientName}")
                // 폴백 클라이언트가 알려 준 라이브(메인 응답이 OK 가 아니어서 위에서 못 거른 것)도 남은 클라이언트 요청 없이 바로 건너뛴다
                if (LiveStreamDetection.isUnplayableLive(streamPlayerResponse)) {
                    Timber.tag(TAG).w("Live stream reported by ${client.clientName} — skipping remaining clients: $videoId")
                    throw liveUnsupported(videoId, streamPlayerResponse)
                }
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
                val decoded = findUrlOrNull(format, videoId, responseToUse, skipStreamInfo = wasOriginallyAgeRestricted, sts = stsPlan)
                streamUrl = decoded?.url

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
                            urlInfo = StreamUrlInfo(
                                decoder = StreamDecoder.YTDLP,
                                nState = NParamState.EXTERNAL,
                                hasPot = StreamUrlParams.has(ytdlpUrl, "pot"),
                                validation = UrlValidation.NONE,
                                sts = "ext", // yt-dlp 는 자기 STS 로 /player 를 받는다(앱 STS 와 무관)
                            )
                            break
                        } else if (ytdlpUrl != null) {
                            Timber.tag(TAG).d("yt-dlp 결과(itag=${ytdlpDroidResult?.itag})가 기존 스트림(itag=${format.itag})보다 낫지 않음 → 기존 스트림 유지")
                        } else {
                            Timber.tag(TAG).d("yt-dlp 폴백 실패 → 기존 흐름 계속")
                        }
                    }
                }

                if (decoded == null) {
                    Timber.tag(logTag).d("Stream URL not found for format")
                    continue
                }

                val currentClient = client
                val isMainClient = currentClient == MAIN_CLIENT
                // 스트림 URL을 발급한 클라이언트의 UA를 재생 요청까지 전달(403 방지) — 우리 커스터마이징
                streamUserAgent = currentClient.userAgent
                val clientHeaders = currentClient.streamHeaders()
                val musicVideoType = streamPlayerResponse.videoDetails?.musicVideoType
                val isWebClient = currentClient.useWebPoTokens || currentClient.clientName in N_TRANSFORM_CLIENTS
                val streamingPot = poToken?.streamingDataPoToken

                // n 은 아직 변환되지 않았을 때만 정확히 한 번 변환하고(HEAD 결과와 무관), WEB_REMIX 에는 GVS PoToken 을
                // 항상 붙인다(업스트림 InnerTubeX 와 같음). 토큰은 이미 병렬로 만들어 두었으므로 추가 요청은 없다.
                val prepared = prepareStreamUrl(
                    client = currentClient,
                    decoded = decoded,
                    videoId = videoId,
                    sts = stsPlan,
                    streamingPot = streamingPot,
                    attachPot = isMainClient && attachStreamPot && !streamPotSuppressed(),
                    stsLabel = stsPlan.sentLabel(sentSts),
                )
                streamUrl = prepared.url
                var info = prepared.info
                if (isMainClient && streamingPot == null) {
                    Timber.tag(TAG).w("WEB_REMIX stream without PoToken (generation failed or no session): $videoId")
                }

                // 메인이 아닌 웹 클라이언트(WEB_CREATOR·TVHTML5 계열)는 예전처럼 원본 URL 을 HEAD 로 보고, 거부되면
                // pot 을 붙인다(요청 수는 예전과 같은 최대 2회).
                var secondaryHeadOk = false
                var headRejectedUrl: String? = null
                if (!isMainClient && isWebClient) {
                    if (validateStatus(streamUrl, clientHeaders)) {
                        secondaryHeadOk = true
                        info = info.copy(validation = UrlValidation.HEAD_OK)
                    } else {
                        headRejectedUrl = streamUrl
                    }
                    if (!secondaryHeadOk && streamingPot != null && !info.hasPot) {
                        streamUrl = StreamUrlParams.append(streamUrl, "pot", streamingPot)
                        info = info.copy(hasPot = true)
                    }
                }
                urlInfo = info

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
                        bestFallbackHeaders = clientHeaders
                        bestFallbackInfo = info
                    }
                    continue
                }

                if (clientIndex == streamClients.lastIndex) {
                    /** skip [validateStatus] for last client */
                    Timber.tag(logTag).d("Using last fallback client without validation: ${client.clientName}")
                    Timber.tag(TAG)
                        .i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    successClient = currentClient.clientName
                    successHeaders = clientHeaders
                    break
                }

                // WEB_REMIX 는 HEAD 를 하지 않는다. HEAD 200 이 뒤 범위 요청의 성공을 보장하지 않고(2026-10 실측),
                // 첫 요청 403 은 MusicService 의 즉시 실패 정책과 pot 제거 재시도가 빠르게 받아 준다.
                // UGC/팟캐스트 URL 은 403 이 더 잦아 계속 검증한다.
                val isUgcOrPodcast = musicVideoType == "MUSIC_VIDEO_TYPE_UGC" ||
                    musicVideoType?.contains("PODCAST") == true ||
                    musicVideoType == null

                if (isMainClient && !isUgcOrPodcast) {
                    Timber.tag(logTag).d("WEB_REMIX — skipping HEAD validation, letting ExoPlayer try directly")
                    Timber.tag(TAG).i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    urlInfo = info.copy(validation = UrlValidation.SKIPPED)
                    successClient = currentClient.clientName
                    successHeaders = clientHeaders
                    break
                }

                // 검증: WEB_REMIX(UGC 등)는 pot 이 거부 사유일 수 있어 실패하면 pot 만 뺀 URL 을 한 번 더 본다.
                val validatedUrl = when {
                    secondaryHeadOk -> streamUrl
                    streamUrl == headRejectedUrl -> null // 같은 URL 을 HEAD 로 두 번 보지 않는다
                    validateStatus(streamUrl, clientHeaders) -> streamUrl
                    isMainClient && info.hasPot ->
                        StreamUrlParams.remove(streamUrl, "pot").takeIf { validateStatus(it, clientHeaders) }
                    else -> null
                }
                if (validatedUrl != null) {
                    // working stream found
                    streamUrl = validatedUrl
                    urlInfo = info.copy(hasPot = StreamUrlParams.has(validatedUrl, "pot"), validation = UrlValidation.HEAD_OK)
                    Timber.tag(logTag).d("Stream validated successfully with client: ${currentClient.clientName}")
                    // Log for release builds
                    Timber.tag(TAG).i("Playback: client=${currentClient.clientName}, videoId=$videoId")
                    successClient = currentClient.clientName
                    successHeaders = clientHeaders
                    break
                } else {
                    Timber.tag(logTag).d("Stream validation failed for client: ${currentClient.clientName}")
                    // A cipher client failing validation can mean a wrong-but-non-throwing signature
                    // from a stale/wrong player config — caught here at resolution, so it never
                    // reaches ExoPlayer and MusicService's 403 handler never fires. Ask the cipher to
                    // re-fetch its config (rate-limited, off this coroutine); if it changes, the
                    // cipher rebuilds its WebView and the next resolution returns to this client — no
                    // app restart. This is what covers WEB_CREATOR/TVHTML5/WEB-only users.
                    if (isWebClient) {
                        // 설정표가 바뀌어도 WEB_REMIX 제외 기록은 지우지 않는다. 바뀜 여부는 표 전체 기준이라 이번 거부와
                        // 무관하고, 곡 중간 403(cipher 무관)으로 제외된 곡까지 다시 열려 새 /player + 403 재시도를 낭비한다
                        // (MusicService 와 같은 정책, 차량 리포트 06:58). 제외는 5분 TTL 로 저절로 풀린다.
                        cipherRefreshScope.launch { CipherDeobfuscator.onStreamRejected() }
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
            urlInfo = bestFallbackInfo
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
                    urlInfo = StreamUrlInfo(
                        decoder = StreamDecoder.YTDLP,
                        nState = NParamState.EXTERNAL,
                        hasPot = StreamUrlParams.has(lastResortUrl, "pot"),
                        validation = UrlValidation.NONE,
                        sts = "ext", // yt-dlp 는 자기 STS 로 /player 를 받는다(앱 STS 와 무관)
                    )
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
            // 메인 응답이 OK 가 아니어서 위에서 못 거른 라이브도 여기서 라이브로 알린다(다음 선택 때 네트워크 없이 건너뛰게).
            // 오래 기억하는 것은 OK 응답으로 방송 중임이 확정된 Station 뿐이고, 예정·종료 직후 라이브는 짧게만 기억한다.
            val responses = listOfNotNull(mainPlayerResponse, streamPlayerResponse)
            responses.firstOrNull { LiveStreamDetection.isUnplayableLive(it) }
                ?.let { throw liveUnsupported(videoId, it) }
            responses.firstOrNull { LiveStreamDetection.isOfflineLive(it) }
                ?.let { throw LiveStreamUnsupportedException(videoId, it.streamingData?.hlsManifestUrl != null, ongoing = false) }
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
            urlInfo = urlInfo,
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
            // 해당 클라이언트의 헤더로 검증한다. 계정 쿠키는 싣지 않는다 — 스트림 URL 은 서명으로 인증되고
            // 실제 재생 요청도 쿠키 없이 나가므로, 쿠키는 googlevideo 에 계정만 이어 붙일 뿐이다.
            requestHeaders.forEach { (name, value) ->
                requestBuilder.header(name, value)
            }

            return httpClient.newCall(requestBuilder.build()).execute().use { response ->
                Timber.tag(logTag).d("Stream URL validation result: ${if (response.isSuccessful) "Success" else "Failed"} (${response.code})")
                response.isSuccessful
            }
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

    internal data class SignatureTimestampResult(
        val timestamp: Int?,
        val isAgeRestricted: Boolean,
        val plan: StsPlan = StsPlan(cipherSts = null, newPipeSts = timestamp),
    )

    private suspend fun getSignatureTimestampOrNull(videoId: String): SignatureTimestampResult {
        Timber.tag(logTag).d("Getting signature timestamp for videoId: $videoId")

        // 보내는 STS 는 실제로 서명을 푸는 해독기의 것이어야 한다(세대가 다르면 서명이 틀려 CDN 이 403).
        // NewPipe 가 1순위 해독기이므로 NewPipe STS 를 보내고, 자체 cipher 는 같은 세대일 때만 서명 폴백으로 쓴다
        // (StsPlan). NewPipe STS 가 없으면 cipher STS 를 보내고 cipher 로만 푼다.
        // 두 STS 조회는 서로 독립 — 병렬로 실행해 로딩을 줄인다.
        val (cipher, result) = coroutineScope {
            val cipherDeferred = async(Dispatchers.IO) {
                try {
                    CipherDeobfuscator.signatureTimestamp()
                        ?.also { Timber.tag(logTag).d("Signature timestamp from cipher player: ${it.sts} (player ${it.playerHash})") }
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
        val cipherSts = cipher?.sts
        return result.fold(
            onSuccess = { timestamp ->
                // 해독 서버 시험 중(PipePipeApiGuard)엔 두 해독기 세대가 같을 때만 NewPipe STS 를 낸다. 다르면 서버 해독이
                // 또 실패했을 때 cipher 로 넘어가지 못하고 yt-dlp 로 떨어지므로, 시험은 세대가 같은 곡에서 한다.
                val trialMismatch = PipePipeApiGuard.isOnTrial() && cipherSts != null && timestamp != cipherSts
                val plan =
                    StsPlan(
                        cipherSts = cipherSts,
                        newPipeSts = timestamp.takeUnless { trialMismatch },
                        cipherPlayerHash = cipher?.playerHash,
                    )
                Timber.tag(logTag).d("Signature timestamp resolved: cipher=$cipherSts newpipe=$timestamp -> using ${plan.chosen} (${plan.label})")
                SignatureTimestampResult(plan.chosen, isAgeRestricted = false, plan = plan)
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
                val plan = StsPlan(cipherSts = cipherSts, newPipeSts = null, cipherPlayerHash = cipher?.playerHash)
                Timber.tag(logTag).d("Signature timestamp resolved: cipher=$cipherSts (NewPipe failed)")
                SignatureTimestampResult(plan.chosen, isAgeRestricted, plan = plan)
            }
        )
    }

    /** 해독한 URL 과 그 URL 을 만든 해독기. [nDone] 이면 n 은 이미 변환돼 있어 다시 손대지 않는다. */
    private data class DecodedUrl(
        val url: String,
        val decoder: StreamDecoder,
        val nDone: Boolean,
    )

    private data class PreparedStreamUrl(
        val url: String,
        val info: StreamUrlInfo,
    )

    // n(스로틀 파라미터) 변환이 필요한 웹 계열 클라이언트. useWebPoTokens 클라이언트도 포함한다.
    private val N_TRANSFORM_CLIENTS = setOf("WEB", "WEB_REMIX", "WEB_CREATOR", "TVHTML5")

    /**
     * 해독한 URL 을 재생용으로 다듬는다. n 은 아직 변환되지 않았을 때만 정확히 한 번 변환하고(보낸 STS 와 같은
     * 세대의 해독기로 — 가능하면 로컬 cipher), [attachPot] 이면 GVS PoToken(videoId 바인딩)을 붙인다.
     * 네트워크 검증(HEAD)은 하지 않는다.
     */
    private suspend fun prepareStreamUrl(
        client: YouTubeClient,
        decoded: DecodedUrl,
        videoId: String,
        sts: StsPlan,
        streamingPot: String?,
        attachPot: Boolean,
        // 진단용: 이 클라이언트 요청에 실제로 보낸 STS 기준 라벨(보내지 않았으면 none)
        stsLabel: String = sts.label,
    ): PreparedStreamUrl {
        var url = decoded.url
        val originalN = StreamUrlParams.get(url, "n")
        val needsN = client.useWebPoTokens || client.clientName in N_TRANSFORM_CLIENTS
        val nState = when {
            originalN == null -> NParamState.NONE
            decoded.nDone ->
                if (decoded.decoder == StreamDecoder.NEWPIPE) NParamState.NEWPIPE else NParamState.EXTERNAL
            !needsN -> NParamState.RAW
            else -> {
                val viaCipher = sts.cipherMatchesSent
                val transformed =
                    try {
                        if (viaCipher) {
                            CipherDeobfuscator.transformNParamInUrl(url, sts.cipherPlayerHash)
                        } else {
                            NewPipeExtractor.getUrlWithNTransformed(videoId, url) ?: url
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "n-transform failed: ${e.message}")
                        url
                    }
                val newN = StreamUrlParams.get(transformed, "n")
                if (newN != null && newN != originalN) {
                    url = transformed
                    if (viaCipher) NParamState.CIPHER_ONCE else NParamState.NEWPIPE_ONCE
                } else {
                    Timber.tag(TAG).w("n-transform left n unchanged (${decoded.decoder.label}) — using raw n")
                    NParamState.RAW
                }
            }
        }
        if (attachPot && streamingPot != null && !StreamUrlParams.has(url, "pot")) {
            url = StreamUrlParams.append(url, "pot", streamingPot)
        }
        return PreparedStreamUrl(
            url = url,
            info = StreamUrlInfo(
                decoder = decoded.decoder,
                nState = nState,
                hasPot = StreamUrlParams.has(url, "pot"),
                validation = UrlValidation.NONE,
                sts = stsLabel,
            ),
        )
    }

    private suspend fun findUrlOrNull(
        format: PlayerResponse.StreamingData.Format,
        videoId: String,
        playerResponse: PlayerResponse,
        skipStreamInfo: Boolean,
        sts: StsPlan,
    ): DecodedUrl? {
        Timber.tag(logTag).d("Finding stream URL for format: ${format.mimeType}, videoId: $videoId, skipStreamInfo: $skipStreamInfo")

        // First check if format already has a URL
        if (!format.url.isNullOrEmpty()) {
            Timber.tag(logTag).d("Using URL from format directly")
            return DecodedUrl(format.url!!, StreamDecoder.DIRECT, nDone = false)
        }

        // NewPipe 서명 해독을 먼저 시도 — 최신 추출기가 새 player.js에 가장 잘 대응하고,
        // 자체 WebView 방식(CipherDeobfuscator)은 실패 시 매번 ~1초를 낭비하므로 폴백으로 내린다.
        // 인증이 필요 없고 player.js의 cipher 알고리즘만 적용하므로 비공개 트랙에도 안전하다.
        // 보낸 STS 와 세대가 다른 해독기로는 풀지 않는다(StsPlan).
        if (sts.allowNewPipeSignature) {
            NewPipeExtractor.getDecipheredStreamUrl(format, videoId)?.let {
                Timber.tag(logTag).d("Stream URL obtained via NewPipe deobfuscation (nTransformed=${it.nTransformed})")
                return DecodedUrl(it.url, StreamDecoder.NEWPIPE, nDone = it.nTransformed)
            }
        }

        // Fallback: custom cipher deobfuscation for signatureCipher formats
        val signatureCipher = format.signatureCipher ?: format.cipher
        if (sts.allowCipherSignature && !signatureCipher.isNullOrEmpty()) {
            Timber.tag(logTag).d("NewPipe failed; trying custom cipher deobfuscation")
            val customDeobfuscatedUrl = CipherDeobfuscator.deobfuscateStreamUrl(signatureCipher, videoId, sts.cipherPlayerHash)
            if (customDeobfuscatedUrl != null) {
                Timber.tag(logTag).d("Stream URL obtained via custom cipher deobfuscation")
                return DecodedUrl(customDeobfuscatedUrl, StreamDecoder.CIPHER, nDone = false)
            }
            Timber.tag(logTag).d("Custom cipher deobfuscation failed")
        }

        // Skip StreamInfo fallback for age-restricted or private content
        // (StreamInfo fetch may fail without auth for these). 서명 해독기가 보낸 STS 와 세대가 달라 막힌 경우도
        // StreamInfo(watch 페이지 + /player 여러 번)로 가지 않고 다음 클라이언트로 넘긴다 — 요청을 늘리지 않기 위함.
        if (skipStreamInfo || (!sts.allowCipherSignature && !signatureCipher.isNullOrEmpty())) {
            Timber.tag(logTag).d("Skipping StreamInfo fallback")
            return null
        }

        // Fallback: try to get URL from StreamInfo
        Timber.tag(logTag).d("Trying StreamInfo fallback for URL")
        val streamUrls = YouTube.getNewPipeStreamUrls(videoId)
        if (streamUrls.isNotEmpty()) {
            val streamUrl = streamUrls.find { it.first == format.itag }?.second
            if (streamUrl != null) {
                Timber.tag(logTag).d("Stream URL obtained from StreamInfo")
                return DecodedUrl(streamUrl, StreamDecoder.STREAMINFO, nDone = true)
            }

            // If exact itag not found, try to find any audio stream
            val audioStream = streamUrls.find { urlPair ->
                playerResponse.streamingData?.adaptiveFormats?.any {
                    it.itag == urlPair.first && it.isAudio
                } == true
            }?.second

            if (audioStream != null) {
                Timber.tag(logTag).d("Audio stream URL obtained from StreamInfo (different itag)")
                return DecodedUrl(audioStream, StreamDecoder.STREAMINFO, nDone = true)
            }
        }

        Timber.tag(logTag).e("Failed to get stream URL")
        return null
    }

    /**
     * 재생 중(이미 데이터를 받던) WEB_REMIX URL 이 403/410 으로 거부됐을 때, 받던 파일([expected]: itag·길이·lmt)과
     * 같은 새 URL 만 다시 받는다. /player 는 WEB_REMIX 1회뿐이고(폴백 클라이언트·yt-dlp·StreamInfo·HEAD 없음),
     * 호출한 쪽이 같은 바이트 위치에서 이어 받는다. 봇 챌린지 쿨다운 중이면 요청하지 않는다.
     * [onPlayerRequest] 는 /player 를 실제로 보내기 직전에 불린다(보내기 전에 취소되면 예산을 돌려주려고).
     */
    internal suspend fun refreshSameFormat(
        videoId: String,
        expected: StreamUrlTracker.Meta,
        onPlayerRequest: () -> Unit = {},
    ): Result<PlaybackData> = runCatching {
        check(botChallengeUntilMs.get() <= System.currentTimeMillis()) { "bot challenge cooldown" }
        check(MAIN_CLIENT.clientName !in disabledStreamClients) { "WEB_REMIX disabled" }

        val sessionId = YouTube.visitorData?.takeIf { YouTube.isValidVisitorData(it) }
        val (signatureTimestamp, poToken) = coroutineScope {
            val stsDeferred = async(Dispatchers.IO) { getSignatureTimestampOrNull(videoId) }
            val poTokenDeferred = async(Dispatchers.IO) {
                if (MAIN_CLIENT.useWebPoTokens && sessionId != null) {
                    try {
                        poTokenGenerator.getWebClientPoToken(videoId, sessionId)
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
        currentCoroutineContext().ensureActive()
        onPlayerRequest()
        val response = YouTube
            .player(videoId, null, MAIN_CLIENT, signatureTimestamp.timestamp, poToken?.playerRequestPoToken)
            .getOrThrow()
        val status = response.playabilityStatus
        if (status.status != "OK") {
            if (isBotChallengeReason(status.reason)) {
                botChallengeUntilMs.set(System.currentTimeMillis() + BOT_CHALLENGE_COOLDOWN_MS)
            }
            throw PlaybackException(status.reason, null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
        }
        rememberMainResponse(videoId, response)
        // 같은 itag 라도 더빙 트랙·DRC 변형이 여럿 올 수 있다. 받던 파일과 같은 것만 고르고, 없으면 해독 전에 끝낸다.
        val itag = expected.itag
        val sameItag = response.streamingData?.adaptiveFormats.orEmpty().filter { it.itag == itag }
        if (sameItag.isEmpty()) error("itag $itag not offered")
        val format = ForbiddenStreamDecider.pickSameFile(expected, sameItag, { it.itag }, { it.contentLength }, { it.lastModified })
            ?: error("itag $itag 같은 파일 없음 (clen=${expected.contentLength}, 후보 ${sameItag.map { it.contentLength }})")
        val decoded = findUrlOrNull(format, videoId, response, skipStreamInfo = true, sts = signatureTimestamp.plan)
            ?: error("could not decipher itag $itag")
        val prepared = prepareStreamUrl(
            client = MAIN_CLIENT,
            decoded = decoded,
            videoId = videoId,
            sts = signatureTimestamp.plan,
            streamingPot = poToken?.streamingDataPoToken,
            attachPot = !streamPotSuppressed(),
        )
        PlaybackData(
            audioConfig = response.playerConfig?.audioConfig,
            videoDetails = response.videoDetails,
            playbackTracking = response.playbackTracking,
            format = format,
            streamUrl = prepared.url,
            streamExpiresInSeconds = response.streamingData?.expiresInSeconds ?: 21540,
            streamUserAgent = MAIN_CLIENT.userAgent,
            streamClient = MAIN_CLIENT.clientName,
            streamHeaders = MAIN_CLIENT.streamHeaders(),
            urlInfo = prepared.info,
        )
    }

    fun forceRefreshForVideo(videoId: String) {
        Timber.tag(logTag).d("Force refreshing for videoId: $videoId")
        // 거부된 URL 을 yt-dlp 5시간 캐시에서 다시 꺼내 쓰지 않게 비운다
        YtdlpStreamExtractor.invalidate(videoId)
    }

    /** yt-dlp 고음질 폴백(WEB_REMIX 시도 안에서 채택)으로 받은 스트림의 출처 이름. */
    const val YTDLP_HQ_CLIENT = "ytdlp-hq"
}
