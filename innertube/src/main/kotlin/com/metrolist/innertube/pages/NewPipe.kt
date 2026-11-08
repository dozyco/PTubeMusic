package com.metrolist.innertube

import com.metrolist.innertube.models.YouTubeClient
import com.metrolist.innertube.models.response.PlayerResponse
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.CancellableCall
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.Executors

private class NewPipeDownloaderImpl(
    proxy: Proxy?,
    proxyAuth: String?,
) : Downloader() {
    private fun normalizeResponseBody(
        url: String,
        body: String?,
    ): String? {
        if (!url.contains("returnyoutubedislikeapi.com", ignoreCase = true)) {
            return body
        }

        val trimmed = body?.trimStart().orEmpty()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return body
        }

        return "{\"likes\":0,\"dislikes\":0,\"viewCount\":0}"
    }

    private val client =
        OkHttpClient
            .Builder()
            .proxy(proxy)
            .proxyAuthenticator { _, response ->
                proxyAuth?.let { auth ->
                    response.request
                        .newBuilder()
                        .header("Proxy-Authorization", auth)
                        .build()
                } ?: response.request
            }.build()

    private val pipePipeApi = PipePipeApiClient(client)

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBuilder =
            okhttp3.Request
                .Builder()
                .method(httpMethod, dataToSend?.toRequestBody())
                .url(url)
                .addHeader("User-Agent", YouTubeClient.USER_AGENT_WEB)

        headers.forEach { (headerName, headerValueList) ->
            if (headerValueList.size > 1) {
                requestBuilder.removeHeader(headerName)
                headerValueList.forEach { headerValue ->
                    requestBuilder.addHeader(headerName, headerValue)
                }
            } else if (headerValueList.size == 1) {
                requestBuilder.header(headerName, headerValueList[0])
            }
        }

        val okRequest = requestBuilder.build()
        val response =
            if (PipePipeApiGuard.isPipePipeApi(okRequest.url.host)) {
                pipePipeApi.execute(okRequest)
            } else {
                client.newCall(okRequest).execute()
            }

        if (response.code == 429) {
            response.close()

            throw ReCaptchaException("reCaptcha Challenge requested", url)
        }

        val latestUrl = response.request.url.toString()
        val responseBodyToReturn = normalizeResponseBody(latestUrl, response.body.string())
        return Response(
            response.code,
            response.message,
            response.headers.toMultimap(),
            responseBodyToReturn,
            responseBodyToReturn?.toByteArray(),
            latestUrl,
        )
    }

    override fun executeAsync(request: Request, callback: AsyncCallback?): CancellableCall {
        TODO("Placeholder")
    }
}

// NewPipe requires a Downloader before any extractor call; both NewPipeUtils and
// NewPipeExtractor must go through this or the first call NPEs with a null Downloader.
private object NewPipeInitializer {
    fun ensureInit() {
        if (NewPipe.getDownloader() == null) {
            NewPipe.init(NewPipeDownloaderImpl(YouTube.proxy, YouTube.proxyAuth))
        }
    }
}

object NewPipeUtils {
    init {
        NewPipeInitializer.ensureInit()
    }

    fun getSignatureTimestamp(videoId: String): Result<Int> = runCatching {
        YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)
    }

    fun getStreamUrl(format: PlayerResponse.StreamingData.Format, videoId: String): Result<String> =
        runCatching {
            val url =
                format.url ?: format.signatureCipher?.let { signatureCipher ->
                    val params = parseQueryString(signatureCipher)
                    val obfuscatedSignature =
                        params["s"]
                            ?: throw ParsingException("Could not parse cipher signature")
                    val signatureParam =
                        params["sp"]
                            ?: throw ParsingException("Could not parse cipher signature parameter")
                    val url =
                        params["url"]?.let { URLBuilder(it) }
                            ?: throw ParsingException("Could not parse cipher url")
                    url.parameters[signatureParam] =
                        YoutubeJavaScriptPlayerManager.deobfuscateSignature(
                            videoId,
                            obfuscatedSignature,
                        )
                    url.toString()
                } ?: throw ParsingException("Could not find format url")

            return@runCatching YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(
                videoId,
                url,
            )
        }
}

object NewPipeExtractor {
    init {
        NewPipeInitializer.ensureInit()
    }

    fun newPipePlayer(videoId: String): List<Pair<Int, String>> {
        return try {
            val streamInfo =
                StreamInfo.getInfo(
                    NewPipe.getService(0),
                    "https://www.youtube.com/watch?v=$videoId",
                )
            val streamsList = streamInfo.audioStreams + streamInfo.videoStreams + streamInfo.videoOnlyStreams
            streamsList.mapNotNull {
                (it.itagItem?.id ?: return@mapNotNull null) to it.content
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun getSignatureTimestamp(videoId: String): Result<Int> = runCatching {
        // 해독 서버를 믿지 못하는 동안엔 캐시된 STS 도 내지 않는다. NewPipe STS 를 보내면 서명을 이 해독기로만 풀 수 있어
        // 자체 cipher 로 넘어가지 못한다(StsPlan) — 실패로 돌려 cipher STS·cipher 해독을 쓰게 한다. 서버가 돌아왔는지는
        // 곡과 상관없이 뒤에서 확인한다(곡으로 시험하면 그 곡이 기다리거나 yt-dlp 로 떨어진다).
        if (PipePipeApiGuard.isDistrusted()) {
            if (PipePipeApiGuard.claimProbe()) probeDecoderServer()
            throw IOException("PipePipe decoder distrusted after repeated failures")
        }
        YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)
    }

    private val probeExecutor =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pipepipe-probe").apply { isDaemon = true } }

    /** latest-player 를 한 번 물어 서버가 돌아왔는지 본다(유튜브 요청 아님). 돌아왔으면 묵은 STS 캐시를 비워 새로 받게 한다. */
    private fun probeDecoderServer() {
        probeExecutor.execute {
            try {
                val recovered = runCatching { NewPipe.getDownloader().get(PipePipeApiGuard.PROBE_URL).responseCode() in 200..299 }
                if (recovered.getOrDefault(false)) YoutubeJavaScriptPlayerManager.clearAllCaches()
            } finally {
                PipePipeApiGuard.endProbe()
            }
        }
    }

    /**
     * Applies the throttling (n-parameter) deobfuscation to a stream URL using
     * the NewPipe extractor's player.js interpreter. Returns null on failure.
     */
    fun getUrlWithNTransformed(videoId: String, url: String): String? {
        return try {
            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 서명 해독 결과. [nTransformed] 는 n 값이 실제로 바뀌었을 때만 true 다(n 변환이 실패하면 서명만 푼
     * URL 을 그대로 돌려줘 호출한 쪽이 n 을 한 번만 변환할 수 있게 한다).
     */
    data class DecipheredUrl(
        val url: String,
        val nTransformed: Boolean,
    )

    /**
     * [getStreamUrl] 과 같지만 서명 해독과 n 변환을 나눠서 본다. 서명 해독이 실패하면 null.
     */
    fun getDecipheredStreamUrl(format: PlayerResponse.StreamingData.Format, videoId: String): DecipheredUrl? {
        val signedUrl = try {
            format.url ?: format.signatureCipher?.let { signatureCipher ->
                val params = parseQueryString(signatureCipher)
                val obfuscatedSignature = params["s"]
                    ?: throw ParsingException("Could not parse cipher signature")
                val signatureParam = params["sp"]
                    ?: throw ParsingException("Could not parse cipher signature parameter")
                val url = params["url"]?.let { URLBuilder(it) }
                    ?: throw ParsingException("Could not parse cipher url")
                url.parameters[signatureParam] =
                    YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, obfuscatedSignature)
                url.toString()
            } ?: return null
        } catch (e: Exception) {
            return null
        }
        val nBefore = nParam(signedUrl) ?: return DecipheredUrl(signedUrl, nTransformed = false)
        val transformed = try {
            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, signedUrl)
        } catch (e: Exception) {
            null
        }
        val nAfter = transformed?.let(::nParam)
        return if (transformed != null && nAfter != null && nAfter != nBefore) {
            DecipheredUrl(transformed, nTransformed = true)
        } else {
            DecipheredUrl(signedUrl, nTransformed = false)
        }
    }

    private val nParamRegex = Regex("[?&]n=([^&]*)")

    private fun nParam(url: String): String? = nParamRegex.find(url)?.groupValues?.get(1)

    fun getStreamUrl(format: PlayerResponse.StreamingData.Format, videoId: String): String? {
        return try {
            val url = format.url ?: format.signatureCipher?.let { signatureCipher ->
                val params = parseQueryString(signatureCipher)
                val obfuscatedSignature = params["s"]
                    ?: throw ParsingException("Could not parse cipher signature")
                val signatureParam = params["sp"]
                    ?: throw ParsingException("Could not parse cipher signature parameter")
                val url = params["url"]?.let { URLBuilder(it) }
                    ?: throw ParsingException("Could not parse cipher url")
                url.parameters[signatureParam] =
                    YoutubeJavaScriptPlayerManager.deobfuscateSignature(
                        videoId,
                        obfuscatedSignature
                    )
                url.toString()
            } ?: throw ParsingException("Could not find format url")

            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(
                videoId,
                url,
            )
        } catch (e: Exception) {
            null
        }
    }
}
