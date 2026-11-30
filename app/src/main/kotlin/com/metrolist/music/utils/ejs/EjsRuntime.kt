/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 렌더러가 죽었거나 응답이 없어 이 WebView 를 버려야 한다. */
internal class EjsRuntimeGoneException(
    message: String,
) : Exception(message)

/** 해법 스크립트가 JS 예외를 냈다(이 player 를 못 품 등). */
internal class EjsScriptException(
    message: String,
) : Exception(message)

/**
 * EJS 를 돌리는 WebView 하나. 네트워크·파일 접근·페이지 이동을 모두 막고(EJS 준비 코드가 location 을 바꾸려 한다),
 * 결과는 evaluateJavascript 반환값으로만 받는다. 호출은 [EjsDecoder] 가 한 번에 하나씩만 한다.
 */
internal class EjsRuntime private constructor(
    private val webView: WebView,
) {
    @Volatile
    var isDead = false
        private set

    @Volatile
    var loadedPlayerId: String? = null
        private set

    @Volatile
    private var pending: CancellableContinuation<String>? = null

    private val pageLoaded = CompletableDeferred<Unit>()

    private fun configure() {
        webView.settings.apply {
            @Suppress("SetJavaScriptEnabled")
            javaScriptEnabled = true
            domStorageEnabled = false
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webView.webChromeClient =
            object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Timber.tag(TAG).v("JS: %s", message.message())
                    return true
                }
            }
        webView.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = true

                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse =
                    WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

                override fun onPageFinished(
                    view: WebView,
                    url: String?,
                ) {
                    pageLoaded.complete(Unit)
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    Timber.tag(TAG).e("EJS renderer gone (crash=%s)", detail.didCrash())
                    isDead = true
                    pending?.let { continuation ->
                        pending = null
                        if (continuation.isActive) continuation.resumeWithException(EjsRuntimeGoneException("renderer gone"))
                    }
                    return true
                }
            }
    }

    /**
     * player.js 원문을 전처리해 해법 함수를 붙잡고, 디스크에 저장할 전처리본을 돌려준다. 렌더러를 수 초 붙잡으므로
     * (같은 앱의 다른 WebView 도 그동안 멈춘다) player 하나당 한 번만, 재생 준비와 겹치지 않을 때 한다.
     */
    suspend fun loadPlayer(
        id: String,
        source: String,
    ): String {
        loadedPlayerId = null
        upload("__p", source)
        val info =
            try {
                call("globalThis.__ptubeEjs.loadPlayer(${JSONObject.quote(id)}, globalThis.__p)", LOAD_PLAYER_TIMEOUT_MS) as? JSONObject
                    ?: throw EjsScriptException("loadPlayer returned nothing")
            } finally {
                if (!isDead) runCatching { call("(globalThis.__p = null, 0)", SOLVE_TIMEOUT_MS) }
            }
        loadedPlayerId = id
        val length = info.optInt("preLength", -1)
        val preprocessed = StringBuilder(maxOf(length, 0))
        try {
            while (preprocessed.length < length) {
                val chunk =
                    call("globalThis.__ptubeEjs.readPreprocessed(${preprocessed.length}, $CHUNK_CHARS)", UPLOAD_TIMEOUT_MS) as? String
                if (chunk.isNullOrEmpty()) throw EjsScriptException("preprocessed read stalled at ${preprocessed.length}/$length")
                preprocessed.append(chunk)
            }
        } finally {
            if (!isDead) runCatching { call("globalThis.__ptubeEjs.dropPreprocessed()", SOLVE_TIMEOUT_MS) }
        }
        return preprocessed.toString()
    }

    /** 저장해 둔 전처리본으로 해법 함수를 만든다(전처리를 건너뛰어 가볍다). */
    suspend fun loadPreprocessed(
        id: String,
        preprocessed: String,
    ) {
        loadedPlayerId = null
        upload("__p", preprocessed)
        try {
            call("globalThis.__ptubeEjs.loadPreprocessed(${JSONObject.quote(id)}, globalThis.__p)", LOAD_PLAYER_TIMEOUT_MS)
        } finally {
            if (!isDead) runCatching { call("(globalThis.__p = null, 0)", SOLVE_TIMEOUT_MS) }
        }
        loadedPlayerId = id
    }

    /** [type] = "n" 또는 "sig". challenge 와 답은 URL 디코드된 원문이다. */
    suspend fun solve(
        id: String,
        type: String,
        challenges: List<String>,
    ): Map<String, String> {
        val result =
            call(
                "globalThis.__ptubeEjs.solve(${JSONObject.quote(id)}, ${JSONObject.quote(type)}, ${JSONArray(challenges)})",
                SOLVE_TIMEOUT_MS,
            ) as? JSONObject ?: throw EjsScriptException("no result")
        return challenges.associateWith { result.getString(it) }
    }

    suspend fun close() {
        isDead = true
        withContext(Dispatchers.Main + NonCancellable) {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private suspend fun runScript(script: String) {
        upload("__s", script)
        // 간접 eval: 스크립트의 최상위 var(lib, jsc)가 전역이 된다
        call("((0, eval)(globalThis.__s), globalThis.__s = null, 0)", INIT_TIMEOUT_MS)
    }

    /** 큰 문자열을 JS 전역 변수로 옮긴다. evaluateJavascript 한 번에 수 MB 를 넘기면 IPC 한도에 걸린다. */
    private suspend fun upload(
        variable: String,
        text: String,
    ) {
        call("(globalThis.$variable = '', 0)", UPLOAD_TIMEOUT_MS)
        var start = 0
        while (start < text.length) {
            var end = minOf(text.length, start + CHUNK_CHARS)
            // 서로게이트 쌍을 가르면 깨진 문자가 된다
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
            call("(globalThis.$variable += ${JSONObject.quote(text.substring(start, end))}, 0)", UPLOAD_TIMEOUT_MS)
            start = end
        }
        val length = call("globalThis.$variable.length", UPLOAD_TIMEOUT_MS)
        if ((length as? Number)?.toInt() != text.length) throw EjsScriptException("upload length mismatch: $length != ${text.length}")
    }

    /** [expression] 의 값을 JSON 으로 받는다. JS 예외는 [EjsScriptException], 응답 없음·렌더러 죽음은 [EjsRuntimeGoneException]. */
    private suspend fun call(
        expression: String,
        timeoutMs: Long,
    ): Any? {
        val raw =
            evaluate(
                "(function(){try{return {ok:true,v:($expression)};}catch(e){return {ok:false,e:String((e&&e.stack)||e)};}})()",
                timeoutMs,
            )
        val result = JSONObject(raw)
        if (!result.optBoolean("ok")) throw EjsScriptException(result.optString("e").take(600))
        return result.opt("v")
    }

    private suspend fun evaluate(
        script: String,
        timeoutMs: Long,
    ): String {
        if (isDead) throw EjsRuntimeGoneException("dead")
        try {
            return withTimeout(timeoutMs) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { continuation ->
                        pending = continuation
                        webView.evaluateJavascript(script) { value ->
                            if (pending === continuation) pending = null
                            if (continuation.isActive) continuation.resume(value ?: "null")
                        }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            // 굳은 렌더러와 구별할 수 없으므로 버리고 다시 만든다
            isDead = true
            throw EjsRuntimeGoneException("no response in ${timeoutMs}ms")
        }
    }

    companion object {
        private const val TAG = "PTubeEjs"
        private const val BASE_URL = "https://appassets.androidplatform.net/"
        private const val PAGE_HTML = "<!doctype html><meta charset=utf-8><title>ejs</title>"
        private const val CHUNK_CHARS = 128 * 1024
        private const val INIT_TIMEOUT_MS = 10_000L
        private const val UPLOAD_TIMEOUT_MS = 5_000L
        private const val LOAD_PLAYER_TIMEOUT_MS = 30_000L
        private const val SOLVE_TIMEOUT_MS = 2_000L

        // 0.8.0 은 lib 가 { meriyah, astring } 이고, 다음 판은 { lib: { meriyah, astring } } 로 바뀔 수 있다
        private const val EXPORT_LIB =
            "(function(){var l=globalThis.lib;if(!l)throw new Error('no lib');Object.assign(globalThis,l);" +
                "if(!globalThis.meriyah&&l.lib)Object.assign(globalThis,l.lib);" +
                "if(!globalThis.meriyah||!globalThis.astring)throw new Error('unexpected lib shape');return 0;})()"

        /** WebView 를 만들고 lib → core → glue 를 올린다. 실패하면 정리하고 예외를 던진다. */
        suspend fun create(
            context: Context,
            scripts: EjsScriptSet,
            glue: String,
        ): EjsRuntime {
            val runtime =
                withContext(Dispatchers.Main) {
                    EjsRuntime(WebView(context.applicationContext)).also {
                        it.configure()
                        it.webView.loadDataWithBaseURL(BASE_URL, PAGE_HTML, "text/html", "utf-8", null)
                    }
                }
            try {
                // withTimeout 의 시간 초과는 취소로 번지므로 OrNull 로 받아 일반 예외로 바꾼다
                withTimeoutOrNull(INIT_TIMEOUT_MS) { runtime.pageLoaded.await() }
                    ?: throw EjsRuntimeGoneException("page did not load")
                runtime.runScript(scripts.lib)
                runtime.call(EXPORT_LIB, INIT_TIMEOUT_MS)
                runtime.runScript(scripts.core)
                runtime.runScript(glue)
                if (runtime.call("!!(globalThis.__ptubeEjs && globalThis.__ptubeEjs.ok)", INIT_TIMEOUT_MS) != true) {
                    throw EjsScriptException("EJS ${scripts.version}: jsc entry point not found")
                }
            } catch (e: Throwable) {
                runtime.close()
                throw e
            }
            return runtime
        }
    }
}
