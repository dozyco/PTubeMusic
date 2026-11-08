package com.metrolist.innertube

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** api.pipepipe.dev 요청만 짧은 시간 제한과 [PipePipeApiGuard] 의 건너뛰기로 감싼다. 응답 코드로 성공·실패를 센다. */
internal class PipePipeApiClient(
    base: OkHttpClient,
    dns: Dns = Dns.SYSTEM,
) {
    private val client =
        base
            .newBuilder()
            .dns(TimeLimitedDns(dns, PipePipeApiGuard.TIMEOUT_MS))
            .connectTimeout(PipePipeApiGuard.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PipePipeApiGuard.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(PipePipeApiGuard.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()

    @Throws(IOException::class)
    fun execute(request: Request): Response {
        if (PipePipeApiGuard.isSkipping()) throw IOException("PipePipe decoder skipped after repeated failures")
        val target =
            when (PipePipeApiGuard.debugFault()) {
                "error" -> {
                    PipePipeApiGuard.onFailure("debug fault")
                    throw IOException("PipePipe decoder debug fault")
                }
                "hang", "hang-decode" -> request.newBuilder().url(hangUrl(request.url)).build()
                else -> request
            }
        val response =
            try {
                client.newCall(target).execute()
            } catch (e: IOException) {
                PipePipeApiGuard.onFailure(e.javaClass.simpleName)
                throw e
            }
        if (response.isSuccessful) {
            PipePipeApiGuard.onSuccess(decodeVerified = request.url.encodedPath.startsWith(DECODE_PATH))
        } else {
            PipePipeApiGuard.onFailure("HTTP ${response.code}")
        }
        return response
    }

    private fun hangUrl(url: HttpUrl): HttpUrl {
        if (PipePipeApiGuard.debugFault() == "hang-decode" && !url.encodedPath.startsWith(DECODE_PATH)) return url
        val parts = PipePipeApiGuard.hangTarget.split(":")
        return url
            .newBuilder()
            .host(parts[0])
            .apply { parts.getOrNull(1)?.toIntOrNull()?.let { port(it) } }
            .build()
    }

    private companion object {
        // 서명·n 해독 요청. latest-player(STS) 응답이 성공해도 해독이 되는지는 알 수 없다.
        const val DECODE_PATH = "/decoder/decode"
    }
}

/**
 * OkHttp 의 callTimeout 은 이미 시작된 DNS 조회를 끊지 못한다(조회는 호출 스레드에서 끝날 때까지 막힌다). 해독 서버
 * 도메인의 DNS 가 늦게 실패하면 3초 제한이 무너지므로, 조회를 따로 돌리고 [timeoutMs] 가 지나면 포기한다.
 */
private class TimeLimitedDns(
    private val delegate: Dns,
    private val timeoutMs: Long,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val lookup = executor.submit<List<InetAddress>> { delegate.lookup(hostname) }
        return try {
            lookup.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            lookup.cancel(true)
            throw UnknownHostException("DNS lookup for $hostname timed out after ${timeoutMs}ms")
        } catch (e: ExecutionException) {
            throw e.cause as? UnknownHostException ?: UnknownHostException(hostname).apply { initCause(e.cause) }
        } catch (e: InterruptedException) {
            lookup.cancel(true)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("DNS lookup for $hostname interrupted")
        }
    }

    companion object {
        private val executor =
            Executors.newCachedThreadPool { runnable -> Thread(runnable, "pipepipe-dns").apply { isDaemon = true } }
    }
}

/**
 * PipePipe 해독 서버(api.pipepipe.dev) 안전장치. 1순위 해독기(PipePipe 추출기)는 STS·서명·n 을 이 서버에 물어 푸는데,
 * 서버가 느려지거나 응답 없이 매달리면 곡마다 OkHttp 기본 대기(최대 10~20초)만큼 소리가 늦어진다.
 * 그래서 한 번에 [TIMEOUT_MS] 까지만 기다리고, [FAILURE_THRESHOLD] 번 연속 실패하면 서버를 믿지 않는다([isDistrusted]):
 * [SKIP_MS] 동안은 부르지 않고, 그 뒤에도 곡과 상관없는 확인 호출([claimProbe])이 성공하기 전까지 곡은 자체 cipher
 * 해독을 쓴다. 확인이 실패하면 다시 [SKIP_MS] 를 건너뛴다. 확인은 latest-player 만 보므로 성공해도 '시험'
 * 상태([isOnTrial])로만 돌아가고(한 번 더 실패하면 바로 다시 건너뜀), 실제 해독 응답이 성공해야 처음 상태로 돌아간다.
 */
object PipePipeApiGuard {
    const val HOST = "api.pipepipe.dev"
    const val PROBE_URL = "https://$HOST/decoder/latest-player"
    const val TIMEOUT_MS = 3_000L
    const val FAILURE_THRESHOLD = 3
    const val SKIP_MS = 30 * 60_000L

    /** 건너뛰기를 시작하거나 서버가 돌아왔을 때 알린다(앱이 진단 기록에 남긴다). */
    @Volatile
    var onStateChange: ((String) -> Unit)? = null

    /**
     * 에뮬 시험용 장애 흉내(디버그 빌드에서만 앱이 연결한다). "hang" 이면 응답 없는 주소로 보내 시간 제한을 실제로 겪게
     * 하고, "hang-decode" 는 해독 요청만 그렇게 하며(부분 장애), "error" 면 연결 없이 바로 실패시킨다.
     */
    @Volatile
    var debugFault: () -> String? = { null }

    /** 에뮬 시험용으로 건너뛰는 시간을 줄일 수 있다(디버그 빌드에서만 앱이 연결한다). null 이면 [SKIP_MS]. */
    @Volatile
    var debugSkipMs: () -> Long? = { null }

    // 응답 없는 주소(RFC 5737 TEST-NET-1). 테스트는 연결만 받고 답하지 않는 로컬 서버로 바꾼다.
    @Volatile
    internal var hangTarget: String = "192.0.2.1"

    internal var clock: () -> Long = System::currentTimeMillis

    private var consecutiveFailures = 0
    private var skipUntilMs = 0L
    private var probing = false
    private var trial = false

    fun isPipePipeApi(host: String?): Boolean = host.equals(HOST, ignoreCase = true)

    @Synchronized
    fun isSkipping(): Boolean = clock() < skipUntilMs

    /** 연속 실패로 서버를 믿지 않는 중 — 건너뛰는 동안과, 그 뒤 확인 호출이 성공하기 전까지. */
    @Synchronized
    fun isDistrusted(): Boolean = consecutiveFailures >= FAILURE_THRESHOLD

    /** 건너뛰기가 끝났고 진행 중인 확인이 없으면 확인을 맡기고 true. 확인이 끝나면 [endProbe] 를 부른다. */
    @Synchronized
    fun claimProbe(): Boolean {
        if (consecutiveFailures < FAILURE_THRESHOLD || clock() < skipUntilMs || probing) return false
        probing = true
        return true
    }

    @Synchronized
    fun endProbe() {
        probing = false
    }

    /** 확인은 통과했지만 해독은 아직 안 해 본 상태. 앱은 이때 두 해독기 세대가 같은 곡에서만 서버 해독을 시험한다. */
    @Synchronized
    fun isOnTrial(): Boolean = trial

    /** [decodeVerified] 는 해독(decode) 응답이 성공했을 때만 true — latest-player 응답만으로는 해독이 되는지 모른다. */
    fun onSuccess(decodeVerified: Boolean = true) {
        val message =
            synchronized(this) {
                when {
                    decodeVerified -> {
                        val recovered = trial || consecutiveFailures >= FAILURE_THRESHOLD
                        consecutiveFailures = 0
                        skipUntilMs = 0L
                        trial = false
                        if (recovered) "해독 서버 복구: 다시 PipePipe 해독을 1순위로 씀" else null
                    }
                    consecutiveFailures >= FAILURE_THRESHOLD -> {
                        consecutiveFailures = FAILURE_THRESHOLD - 1
                        skipUntilMs = 0L
                        trial = true
                        "해독 서버 응답 확인: 다음 곡에서 해독 시험(한 번 더 실패하면 다시 건너뜀)"
                    }
                    else -> null
                }
            }
        message?.let(::report)
    }

    fun onFailure(reason: String) {
        val skipMs = debugSkipMs() ?: SKIP_MS
        val opened =
            synchronized(this) {
                consecutiveFailures++
                if (consecutiveFailures >= FAILURE_THRESHOLD) {
                    val now = clock()
                    // 건너뛰기 직전에 이미 나가 있던 호출들이 뒤늦게 실패해도 한 번만 알린다
                    val alreadySkipping = now < skipUntilMs
                    skipUntilMs = now + skipMs
                    trial = false
                    !alreadySkipping
                } else {
                    false
                }
            }
        Timber.tag(TAG).w("PipePipe decoder call failed: $reason")
        if (opened) report("해독 서버 건너뜀 ${formatDuration(skipMs)}: 연속 실패($reason) — 자체 해독기 사용")
    }

    @Synchronized
    internal fun resetForTest() {
        consecutiveFailures = 0
        skipUntilMs = 0L
        probing = false
        trial = false
        clock = System::currentTimeMillis
        debugFault = { null }
        debugSkipMs = { null }
        onStateChange = null
    }

    private fun formatDuration(ms: Long): String = if (ms >= 60_000L) "${ms / 60_000}분" else "${ms / 1_000}초"

    private fun report(message: String) {
        Timber.tag(TAG).w(message)
        onStateChange?.invoke(message)
    }

    private const val TAG = "PipePipeApiGuard"
}
