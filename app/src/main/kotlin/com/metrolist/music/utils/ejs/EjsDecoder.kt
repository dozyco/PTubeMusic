/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.metrolist.music.BuildConfig
import com.metrolist.music.utils.DebugProps
import com.metrolist.music.utils.StreamUrlParams
import com.metrolist.music.utils.cipher.PlayerJsFetcher
import com.metrolist.music.utils.cipher.RendererRecoveryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 1순위 서명·n 해독기. yt-dlp EJS 를 앱 안 WebView 에서 돌려, 자체 cipher 와 같은 player 의 TV판(PlayerJsFetcher.getTvPlayerJs)을 푼다.
 * 함수 이름표가 필요 없고 서버에 묻지 않는다. 실패하면 null 을 돌려줘 다음 해독기(자체 cipher → PipePipe 원격)로 넘긴다.
 *
 * 새 player 의 전처리는 렌더러(앱의 모든 WebView 가 함께 씀)를 수 초 붙잡아 PoToken 생성까지 멈추게 하므로,
 * 앱 시작 직후·곡 준비 중에는 하지 않고 곡 준비가 끝난 뒤 뒤에서 한다(그동안은 다음 해독기). 전처리본은
 * [EjsPlayerCache] 에 저장해 다음 시작부터는 가볍게 올린다. 재생 경로는 [PLAYBACK_WAIT_MS] 까지만 기다린다.
 */
object EjsDecoder {
    private const val TAG = "PTubeEjs"
    private const val PLAYBACK_WAIT_MS = 3_000L
    private const val STARTUP_DEFER_MS = 30_000L
    private const val AFTER_RESOLVE_DEFER_MS = 5_000L
    private const val RESULT_CACHE_SIZE = 256
    private const val MAX_LOAD_FAILURES_PER_PLAYER = 2
    private const val DISTRUST_MS = 30 * 60 * 1000L
    private const val RECENT_USE_MS = 10 * 60 * 1000L

    private val N_RESULT = Regex("^[A-Za-z0-9_-]{8,64}$")
    private const val N_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"
    private const val SIG_ALPHABET = N_ALPHABET + "="

    private lateinit var appContext: Context

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var runtime: EjsRuntime? = null // mutex 아래에서만 바꾼다
    private var scripts: EjsScriptSet? = null // mutex
    private val recovery = RendererRecoveryPolicy() // mutex
    private val loadFailures = HashMap<String, Int>() // mutex

    @Volatile
    private var warming: Pair<String, Deferred<Boolean>>? = null

    // 뒤로 미룬 전처리(player 해시, 시작 시각, 작업)
    private var deferredLoad: Triple<String, Long, Job>? = null
    private val distrustedUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastUse: Pair<String, Long>? = null
    private val results =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > RESULT_CACHE_SIZE
        }

    /** 디버그 빌드에서 `adb shell setprop debug.ptube.ejs disabled` 로 끌 수 있다(비교 시험용). */
    val isEnabled: Boolean
        get() = ::appContext.isInitialized && !(BuildConfig.DEBUG && DebugProps.get("debug.ptube.ejs") == "disabled")

    fun initialize(context: Context) {
        appContext = context.applicationContext
        EjsUpdater.schedule(appContext)
    }

    /**
     * 앱 시작 때: 저장해 둔 전처리본이 있으면 바로 올린다(가볍다). 새 player 면 전처리를 시작 직후가 아니라 나중으로
     * 미루고 false 를 돌려줘, 첫 곡은 자체 cipher 로 풀게 한다. 준비됐으면 true.
     */
    suspend fun prewarm(): Boolean {
        if (!isEnabled) return false
        val (js, hash) = PlayerJsFetcher.getTvPlayerJs() ?: return false
        if (!hasPreprocessed(hash)) {
            scheduleDeferredLoad(hash, js, STARTUP_DEFER_MS)
            return false
        }
        return warmUp(hash, js).await()
    }

    /** signatureCipher(s·sp·url)의 서명을 풀어 완성 URL 을 돌려준다. 못 풀면 null. */
    suspend fun deobfuscateStreamUrl(
        signatureCipher: String,
        expectedPlayerHash: String?,
    ): String? {
        val params =
            signatureCipher.split('&').mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else Uri.decode(part.substring(0, eq)) to Uri.decode(part.substring(eq + 1))
            }.toMap()
        val challenge = params["s"] ?: return null
        val baseUrl = params["url"] ?: return null
        val sigParam = params["sp"] ?: "signature"
        val signature = solve("sig", challenge, expectedPlayerHash) ?: return null
        return "$baseUrl${if ('?' in baseUrl) "&" else "?"}$sigParam=${Uri.encode(signature)}"
    }

    /** URL 의 n 을 한 번 변환한 URL. n 이 없거나 못 풀면 null. */
    suspend fun transformNParamInUrl(
        url: String,
        expectedPlayerHash: String?,
    ): String? {
        val encoded = StreamUrlParams.get(url, "n") ?: return null
        val solved = solve("n", Uri.decode(encoded), expectedPlayerHash) ?: return null
        return url.replaceFirst(N_PARAM, "$1n=${Regex.escapeReplacement(Uri.encode(solved))}")
    }

    /**
     * EJS 로 만든 URL 이 CDN 에서 거부됐을 수 있다. 최근에 EJS 로 푼 player 를 잠시 쓰지 않아 자체 cipher 로
     * 넘어가게 한다(다른 원인의 거부여도 같은 player 를 푸는 cipher 로 바뀔 뿐이라 손해가 없다).
     */
    fun onStreamRejected() {
        val (hash, at) = lastUse ?: return
        if (SystemClock.elapsedRealtime() - at > RECENT_USE_MS) return
        distrustedUntil[hash] = SystemClock.elapsedRealtime() + DISTRUST_MS
        synchronized(results) { results.keys.removeAll { it.startsWith("$hash|") } }
        Timber.tag(TAG).w("stream rejected — not using EJS for player %s for %d min", hash, DISTRUST_MS / 60_000)
    }

    private val N_PARAM = Regex("([?&])n=[^&#]*")

    private suspend fun solve(
        type: String,
        challenge: String,
        expectedPlayerHash: String?,
    ): String? {
        if (!isEnabled) return null
        if (expectedPlayerHash != null && !isDistrusted(expectedPlayerHash)) {
            synchronized(results) { results["$expectedPlayerHash|$type|$challenge"] }?.let { return it }
        }
        val hash =
            if (expectedPlayerHash != null && isReadyFor(expectedPlayerHash)) {
                expectedPlayerHash
            } else {
                val (js, fetchedHash) = PlayerJsFetcher.getTvPlayerJs() ?: return null
                // 보낸 STS 의 player 로만 푼다(다른 세대로 풀면 첫 요청부터 403)
                if (expectedPlayerHash != null && fetchedHash != expectedPlayerHash) return null
                if (isDistrusted(fetchedHash)) return null
                if (!hasPreprocessed(fetchedHash) && warming?.let { (h, job) -> h == fetchedHash && job.isActive } != true) {
                    // 새 player: 이번 곡은 다음 해독기로 풀고, 무거운 전처리는 곡 준비가 끝난 뒤 뒤에서 한다
                    scheduleDeferredLoad(fetchedHash, js, AFTER_RESOLVE_DEFER_MS)
                    return null
                }
                val ready = withTimeoutOrNull(PLAYBACK_WAIT_MS) { warmUp(fetchedHash, js).await() }
                if (ready != true) {
                    Timber.tag(TAG).w("EJS not ready for player %s (%s) — using the next decoder", fetchedHash, if (ready == null) "still preparing" else "failed")
                    return null
                }
                fetchedHash
            }
        val key = "$hash|$type|$challenge"
        synchronized(results) { results[key] }?.let { return it }

        val started = SystemClock.elapsedRealtime()
        val solved = mutex.withLock { solveLocked(hash, type, challenge) } ?: return null
        val plausible = if (type == "n") isPlausibleN(challenge, solved) else isPlausibleSig(challenge, solved)
        if (!plausible) {
            Timber.tag(TAG).w("EJS %s result looks wrong for player %s — using the next decoder", type, hash)
            return null
        }
        synchronized(results) { results[key] = solved }
        lastUse = hash to SystemClock.elapsedRealtime()
        Timber.tag(TAG).d("EJS %s solved in %d ms (player %s)", type, SystemClock.elapsedRealtime() - started, hash)
        return solved
    }

    private fun isReadyFor(hash: String): Boolean =
        runtime?.let { !it.isDead && it.loadedPlayerId == hash } == true && !isDistrusted(hash)

    private fun isDistrusted(hash: String): Boolean = (distrustedUntil[hash] ?: 0L) > SystemClock.elapsedRealtime()

    private fun hasPreprocessed(hash: String): Boolean =
        EjsPlayerCache.has(appContext, EjsScriptStore.activeVersion(appContext), hash)

    /** [delayMs] 뒤에 이 player 를 뒤에서 전처리한다. 같은 player 가 더 일찍 잡혀 있으면 그대로 둔다. */
    @Synchronized
    private fun scheduleDeferredLoad(
        hash: String,
        js: String,
        delayMs: Long,
    ) {
        val startAt = SystemClock.elapsedRealtime() + delayMs
        deferredLoad?.let { (scheduledHash, scheduledAt, job) ->
            if (scheduledHash == hash && job.isActive && scheduledAt <= startAt) return
            job.cancel()
        }
        val job =
            scope.launch {
                delay(delayMs)
                if (isEnabled) warmUp(hash, js).await()
            }
        deferredLoad = Triple(hash, startAt, job)
        Timber.tag(TAG).d("EJS will preprocess new player %s in %d s", hash, delayMs / 1000)
    }

    /** 이 player 의 전처리를 시작하거나 진행 중인 것에 합류한다. 호출한 쪽이 기다리다 그만둬도 뒤에서 끝까지 한다. */
    private fun warmUp(
        hash: String,
        js: String,
    ): Deferred<Boolean> {
        if (isReadyFor(hash)) return CompletableDeferred(true)
        synchronized(this) {
            warming?.let { (warmingHash, job) -> if (warmingHash == hash && job.isActive) return job }
            val job = scope.async { mutex.withLock { loadLocked(hash, js) } }
            warming = hash to job
            return job
        }
    }

    private suspend fun loadLocked(
        hash: String,
        js: String,
    ): Boolean {
        runtime?.takeIf { !it.isDead && it.loadedPlayerId == hash }?.let { return true }
        val now = SystemClock.elapsedRealtime()
        if (!recovery.shouldAttempt(now)) return false
        if ((loadFailures[hash] ?: 0) >= MAX_LOAD_FAILURES_PER_PLAYER) return false
        val started = now
        return try {
            val active = runtime?.takeIf { !it.isDead } ?: createRuntimeLocked()
            val version = scripts?.version ?: return false
            val how = loadIntoLocked(active, version, hash, js)
            recovery.onSuccess()
            loadFailures.remove(hash)
            Timber.tag(TAG).i("EJS %s ready for player %s in %d ms (%s)", version, hash, SystemClock.elapsedRealtime() - started, how)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: EjsRuntimeGoneException) {
            Timber.tag(TAG).w(e, "EJS renderer lost while loading player %s", hash)
            recovery.onFailure(SystemClock.elapsedRealtime())
            dropRuntimeLocked()
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "EJS %s could not load player %s", scripts?.version, hash)
            onLoadFailureLocked(hash, js)
        }
    }

    /** 저장해 둔 전처리본이 있으면 그것으로(가볍다), 없으면 원본을 전처리하고(무겁다) 저장한다. */
    private suspend fun loadIntoLocked(
        active: EjsRuntime,
        version: String,
        hash: String,
        js: String,
    ): String {
        EjsPlayerCache.read(appContext, version, hash)?.let { cached ->
            try {
                active.loadPreprocessed(hash, cached)
                return "cached"
            } catch (e: EjsScriptException) {
                Timber.tag(TAG).w(e, "cached preprocessed player %s unusable — preprocessing again", hash)
                EjsPlayerCache.delete(appContext, version, hash)
            }
        }
        val preprocessed = active.loadPlayer(hash, js)
        runCatching { EjsPlayerCache.write(appContext, version, hash, preprocessed) }
            .onFailure { Timber.tag(TAG).w(it, "could not cache preprocessed player %s", hash) }
        return "preprocessed ${preprocessed.length / 1024} KB"
    }

    /** 해법이 이 player 를 못 풀었다. 설치본이었다면 내장판으로 다시 해 보고, 내장판이 풀면 설치본을 7일 막는다. */
    private suspend fun onLoadFailureLocked(
        hash: String,
        js: String,
    ): Boolean {
        loadFailures[hash] = (loadFailures[hash] ?: 0) + 1
        val failed = scripts
        if (failed?.installed == true) {
            dropRuntimeLocked()
            scripts = EjsScriptStore.bundled(appContext)
            val bundledWorks =
                try {
                    loadIntoLocked(createRuntimeLocked(), EjsScriptStore.BUNDLED_VERSION, hash, js)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "bundled EJS could not load player %s either", hash)
                    false
                }
            if (bundledWorks) {
                EjsScriptStore.uninstall(appContext, block = true)
                loadFailures.remove(hash)
                Timber.tag(TAG).w("rolled back EJS %s to bundled %s", failed.version, EjsScriptStore.BUNDLED_VERSION)
                return true
            }
            dropRuntimeLocked()
            scripts = null
        }
        // 새 player 를 지금 판이 못 푼다 — yt-dlp 가 고친 판을 냈는지 바로 확인한다(1시간에 한 번)
        EjsUpdater.requestCheck(appContext, "player $hash not solvable")
        return false
    }

    private suspend fun solveLocked(
        hash: String,
        type: String,
        challenge: String,
    ): String? {
        val active = runtime?.takeIf { !it.isDead && it.loadedPlayerId == hash } ?: return null
        return try {
            active.solve(hash, type, listOf(challenge))[challenge]
        } catch (e: CancellationException) {
            throw e
        } catch (e: EjsRuntimeGoneException) {
            Timber.tag(TAG).w(e, "EJS renderer lost while solving %s", type)
            recovery.onFailure(SystemClock.elapsedRealtime())
            dropRuntimeLocked()
            null
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "EJS %s failed for player %s", type, hash)
            null
        }
    }

    private suspend fun createRuntimeLocked(): EjsRuntime {
        dropRuntimeLocked()
        val set = scripts ?: EjsScriptStore.load(appContext).also { scripts = it }
        return EjsRuntime.create(appContext, set, EjsScriptStore.glue(appContext)).also { runtime = it }
    }

    private suspend fun dropRuntimeLocked() {
        runtime?.close()
        runtime = null
    }

    /** [EjsUpdater] 가 새 판을 설치·제거했다. 다음 호출부터 새 판으로 다시 만든다. */
    internal suspend fun onScriptsChanged() {
        mutex.withLock {
            dropRuntimeLocked()
            scripts = null
            loadFailures.clear()
        }
        synchronized(results) { results.clear() }
        warming = null
    }

    /**
     * 새 판 [candidate] 자체 시험(유튜브 요청 없음). 캐시된 player 로 합성 challenge 를 풀어, 지금 판이 이 player 를
     * 풀면 답이 같아야 통과, 지금 판이 못 풀면 답 모양만 맞아도 통과다.
     */
    internal suspend fun selfTest(candidate: EjsScriptSet): Boolean {
        val (js, hash) = PlayerJsFetcher.getTvPlayerJs() ?: return false
        val n = randomChallenge(19, N_ALPHABET)
        val sig = randomChallenge(110, SIG_ALPHABET)
        val candidateAnswers =
            try {
                val test = EjsRuntime.create(appContext, candidate, EjsScriptStore.glue(appContext))
                try {
                    test.loadPlayer(hash, js)
                    test.solve(hash, "n", listOf(n)).getValue(n) to test.solve(hash, "sig", listOf(sig)).getValue(sig)
                } finally {
                    test.close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "EJS %s self-test failed on player %s", candidate.version, hash)
                return false
            }
        val currentAnswers =
            mutex.withLock {
                if (!loadLocked(hash, js)) return@withLock null
                val currentN = solveLocked(hash, "n", n) ?: return@withLock null
                val currentSig = solveLocked(hash, "sig", sig) ?: return@withLock null
                currentN to currentSig
            }
        val passed =
            if (currentAnswers != null) {
                candidateAnswers == currentAnswers
            } else {
                isPlausibleN(n, candidateAnswers.first) && isPlausibleSig(sig, candidateAnswers.second)
            }
        Timber.tag(TAG).i("EJS %s self-test on player %s: %s (compared=%s)", candidate.version, hash, passed, currentAnswers != null)
        return passed
    }

    private fun randomChallenge(
        length: Int,
        alphabet: String,
    ): String = String(CharArray(length) { alphabet[Random.nextInt(alphabet.length)] })

    /** n 답 모양: 비어 있지 않고 입력과 다르며, URL 안전 문자 8~64자(실패 표식 enhanced_except 아님). */
    internal fun isPlausibleN(
        input: String,
        output: String,
    ): Boolean = output != input && N_RESULT.matches(output) && !output.startsWith("enhanced_except")

    /** 서명 답 모양: 입력과 다르고, 입력보다 16자 넘게 짧지 않으며, 입력 문자들의 부분 멀티셋(섞고 자르기만 한다). */
    internal fun isPlausibleSig(
        input: String,
        output: String,
    ): Boolean {
        if (output.isEmpty() || output == input || output.length > input.length || output.length < input.length - 16) return false
        val counts = IntArray(128)
        for (c in input) {
            if (c.code >= 128) return false
            counts[c.code]++
        }
        for (c in output) {
            if (c.code >= 128 || --counts[c.code] < 0) return false
        }
        return true
    }
}
