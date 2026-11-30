package com.metrolist.music.utils

import com.metrolist.innertube.models.ResponseContext
import com.metrolist.innertube.models.Thumbnails
import com.metrolist.innertube.models.response.PlayerResponse
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamResolveSupportTest {
    private val base = "https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1&itag=774&n=AbCdEf&clen=123&sig=XYZ"

    @Test
    fun `query params are read without decoding`() {
        assertEquals("AbCdEf", StreamUrlParams.get(base, "n"))
        assertEquals("774", StreamUrlParams.get(base, "itag"))
        assertNull(StreamUrlParams.get(base, "pot"))
        // 이름이 접두사로 겹치는 파라미터(nsig 등)와 헷갈리지 않는다
        assertNull(StreamUrlParams.get("https://x/v?nsig=1", "n"))
    }

    @Test
    fun `pot is appended encoded and removed exactly`() {
        val withPot = StreamUrlParams.append(base, "pot", "a+b/c=")
        assertTrue(StreamUrlParams.has(withPot, "pot"))
        assertEquals("a%2Bb%2Fc%3D", StreamUrlParams.get(withPot, "pot"))
        assertEquals(base, StreamUrlParams.remove(withPot, "pot"))
    }

    @Test
    fun `removing the middle parameter keeps the others`() {
        val url = "https://x/v?a=1&pot=zz&b=2"
        assertEquals("https://x/v?a=1&b=2", StreamUrlParams.remove(url, "pot"))
        assertEquals("https://x/v", StreamUrlParams.remove("https://x/v?pot=1", "pot"))
        assertEquals("https://x/v", StreamUrlParams.remove("https://x/v", "pot"))
    }

    @Test
    fun `local player sts is sent and the remote decoder only deciphers the same generation`() {
        val same = StsPlan(cipherSts = 20739, newPipeSts = 20739)
        assertEquals(20739, same.chosen)
        assertTrue(same.allowNewPipeSignature)
        assertTrue(same.allowCipherSignature)
        assertTrue(same.cipherMatchesSent)

        val differ = StsPlan(cipherSts = 20740, newPipeSts = 20739)
        assertEquals(20740, differ.chosen)
        assertFalse(differ.allowNewPipeSignature)
        assertTrue(differ.allowCipherSignature)

        val cipherOnly = StsPlan(cipherSts = 20740, newPipeSts = null)
        assertEquals(20740, cipherOnly.chosen)
        assertFalse(cipherOnly.allowNewPipeSignature)
        assertTrue(cipherOnly.allowCipherSignature)

        val none = StsPlan(cipherSts = null, newPipeSts = null)
        assertNull(none.chosen)
        assertTrue(none.allowNewPipeSignature)
        assertTrue(none.allowCipherSignature)

        val newPipeOnly = StsPlan(cipherSts = null, newPipeSts = 20739)
        assertEquals(20739, newPipeOnly.chosen)
        assertTrue(newPipeOnly.allowNewPipeSignature)
        assertFalse(newPipeOnly.allowCipherSignature)
    }

    @Test
    fun `cipher player hash defaults to unknown`() {
        assertNull(StsPlan(cipherSts = 1, newPipeSts = 1).cipherPlayerHash)
        assertEquals("abc", StsPlan(cipherSts = 1, newPipeSts = 1, cipherPlayerHash = "abc").cipherPlayerHash)
    }

    @Test
    fun `cipher webview is rebuilt when the sent sts came from another player`() {
        // 해시가 다르면 설정표 세대가 같아도 다시 만든다
        assertFalse(canReuseCipherWebView(hasWebView = true, forceRefresh = false, epochMatches = true, currentHash = "p1", expectedHash = "p2"))
        assertTrue(canReuseCipherWebView(hasWebView = true, forceRefresh = false, epochMatches = true, currentHash = "p2", expectedHash = "p2"))
        // 기대 해시가 없으면 기존 규칙(WebView 있음 + 강제 갱신 아님 + 같은 세대)
        assertTrue(canReuseCipherWebView(hasWebView = true, forceRefresh = false, epochMatches = true, currentHash = "p1", expectedHash = null))
        assertFalse(canReuseCipherWebView(hasWebView = false, forceRefresh = false, epochMatches = true, currentHash = null, expectedHash = null))
        assertFalse(canReuseCipherWebView(hasWebView = true, forceRefresh = true, epochMatches = true, currentHash = "p1", expectedHash = null))
        assertFalse(canReuseCipherWebView(hasWebView = true, forceRefresh = false, epochMatches = false, currentHash = "p1", expectedHash = "p1"))
    }

    @Test
    fun `sts label reflects what was actually sent`() {
        assertEquals("none", StsPlan(1, 1).sentLabel(null))
        assertEquals("same", StsPlan(1, 1).sentLabel(1))
        assertEquals("np", StsPlan(null, 2).sentLabel(2))
    }

    @Test
    fun `stream url info describes the diagnostic fields`() {
        val info = StreamUrlInfo(StreamDecoder.NEWPIPE, NParamState.NEWPIPE, hasPot = true, UrlValidation.SKIPPED, "same")
        assertEquals("pot=Y n=newpipe dec=newpipe valid=skipped sts=same", info.describe())
    }

    @Test
    fun `live station without ranged audio is unplayable`() {
        val station =
            response(
                status = "OK",
                isLive = true,
                audio = listOf(audioFormat(itag = 140, contentLength = null, targetDurationSec = 5)),
            )
        assertTrue(LiveStreamDetection.isLiveNow(station))
        assertFalse(LiveStreamDetection.hasRangedAudio(station))
        assertTrue(LiveStreamDetection.isUnplayableLive(station))
    }

    @Test
    fun `live is detected from targetDurationSec or liveStreamability alone`() {
        val byTarget = response(status = "OK", audio = listOf(audioFormat(140, null, targetDurationSec = 5)))
        assertTrue(LiveStreamDetection.isUnplayableLive(byTarget))
        val byStreamability = response(status = "OK", liveStreamability = true, audio = emptyList())
        assertTrue(LiveStreamDetection.isUnplayableLive(byStreamability))
    }

    @Test
    fun `past live with ranged audio and normal songs stay playable`() {
        val pastLive =
            response(status = "OK", isLive = false, isLiveContent = true, audio = listOf(audioFormat(774, 4_000_000L)))
        assertFalse(LiveStreamDetection.isUnplayableLive(pastLive))
        val song = response(status = "OK", audio = listOf(audioFormat(251, 3_000_000L), audioFormat(774, 4_000_000L)))
        assertFalse(LiveStreamDetection.isLiveNow(song))
        assertFalse(LiveStreamDetection.isUnplayableLive(song))
        // 재생 불가 응답은 라이브라도 여기서 판정하지 않는다(다른 클라이언트에 맡김)
        val unplayable = response(status = "UNPLAYABLE", isLive = true, audio = emptyList())
        assertFalse(LiveStreamDetection.isUnplayableLive(unplayable))
    }

    @Test
    fun `scheduled or offline live is not an unplayable station`() {
        val upcoming = response(status = "LIVE_STREAM_OFFLINE", liveStreamability = true, audio = null, isUpcoming = true)
        assertTrue(LiveStreamDetection.isOfflineLive(upcoming))
        assertFalse(LiveStreamDetection.isUnplayableLive(upcoming))
        assertFalse(LiveStreamDetection.isOngoingLive(upcoming))
        val okLive = response(status = "OK", isLive = true, audio = listOf(audioFormat(140, null, targetDurationSec = 5)))
        assertFalse(LiveStreamDetection.isOfflineLive(okLive))
    }

    @Test
    fun `only an on air station with no length is an ongoing live`() {
        val station = response(status = "OK", isLive = true, audio = listOf(audioFormat(140, null, targetDurationSec = 5)))
        assertTrue(LiveStreamDetection.isOngoingLive(station))
        val offline = response(status = "LIVE_STREAM_OFFLINE", liveStreamability = true, audio = null)
        assertFalse(LiveStreamDetection.isOngoingLive(offline))
        val upcoming = response(status = "OK", isLive = true, isUpcoming = true, audio = emptyList())
        assertFalse(LiveStreamDetection.isOngoingLive(upcoming))
        val dvr = response(status = "OK", isLive = true, isPostLiveDvr = true, audio = emptyList())
        assertFalse(LiveStreamDetection.isOngoingLive(dvr))
        // 진행 중 프리미어는 미리 올린 영상의 길이를 가진다
        val premiere = response(status = "OK", isLive = true, lengthSeconds = "245", audio = emptyList())
        assertFalse(LiveStreamDetection.isOngoingLive(premiere))
        assertTrue(LiveStreamDetection.isUnplayableLive(premiere))
    }

    private fun audioFormat(
        itag: Int,
        contentLength: Long?,
        targetDurationSec: Int? = null,
    ) = PlayerResponse.StreamingData.Format(
        itag = itag,
        url = null,
        mimeType = "audio/webm; codecs=\"opus\"",
        bitrate = 256_000,
        width = null,
        height = null,
        contentLength = contentLength,
        quality = "tiny",
        fps = null,
        qualityLabel = null,
        averageBitrate = null,
        audioQuality = "AUDIO_QUALITY_HIGH",
        approxDurationMs = null,
        audioSampleRate = 48_000,
        audioChannels = 2,
        loudnessDb = null,
        lastModified = null,
        signatureCipher = null,
        cipher = null,
        audioTrack = null,
        targetDurationSec = targetDurationSec,
    )

    private fun response(
        status: String,
        isLive: Boolean? = null,
        isLiveContent: Boolean? = null,
        liveStreamability: Boolean = false,
        audio: List<PlayerResponse.StreamingData.Format>?,
        isUpcoming: Boolean? = null,
        isPostLiveDvr: Boolean? = null,
        lengthSeconds: String = "0",
    ) = PlayerResponse(
        responseContext = ResponseContext(visitorData = null, serviceTrackingParams = null),
        playabilityStatus =
            PlayerResponse.PlayabilityStatus(
                status = status,
                reason = null,
                liveStreamability = if (liveStreamability) JsonObject(emptyMap()) else null,
            ),
        playerConfig = null,
        streamingData = audio?.let { PlayerResponse.StreamingData(formats = null, adaptiveFormats = it) },
        videoDetails =
            PlayerResponse.VideoDetails(
                videoId = "SIYoSJ-KvHQ",
                title = null,
                author = null,
                channelId = "c",
                lengthSeconds = lengthSeconds,
                musicVideoType = null,
                viewCount = null,
                thumbnail = Thumbnails(emptyList()),
                isLive = isLive,
                isLiveContent = isLiveContent,
                isUpcoming = isUpcoming,
                isPostLiveDvr = isPostLiveDvr,
            ),
        playbackTracking = null,
    )
}
