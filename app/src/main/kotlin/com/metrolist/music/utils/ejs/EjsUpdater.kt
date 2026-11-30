/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils.ejs

import android.content.Context
import com.metrolist.music.BuildConfig
import com.metrolist.music.utils.DebugProps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * EJS 해법 스크립트 자동 갱신(APK 재설치 없이). yt-dlp 최신 릴리즈가 고정한 EJS 판과 SHA3-512 를 따라간다:
 * 1) yt-dlp latest 태그 → 2) 그 태그의 `_info.py` 에서 VERSION·해시 → 3) 다르면 ejs 릴리즈에서 받아 해시 대조
 * → 4) 자체 시험([EjsDecoder.selfTest], 유튜브 요청 없음) → 5) 설치. 하루 한 번, 그리고 새 player 를 못 풀 때.
 * 요청은 GitHub 로만 간다(허용 호스트 밖으로의 리다이렉트는 거부).
 */
internal object EjsUpdater {
    private const val TAG = "PTubeEjsUpdate"
    private const val PREFS = "ejs_update"
    private const val KEY_NEXT_CHECK = "next_check"

    private const val FIRST_CHECK_DELAY_MS = 30_000L
    private const val LOOP_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
    private const val RETRY_AFTER_FAILURE_MS = 60 * 60 * 1000L
    private const val ON_DEMAND_COOLDOWN_MS = 60 * 60 * 1000L

    private const val LATEST_RELEASE_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
    private const val INFO_URL = "https://raw.githubusercontent.com/yt-dlp/yt-dlp/%s/yt_dlp/extractor/youtube/jsc/_builtin/vendor/_info.py"
    private const val ASSET_URL = "https://github.com/yt-dlp/ejs/releases/download/%s/%s"
    private val ALLOWED_HOSTS =
        setOf("api.github.com", "raw.githubusercontent.com", "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

    private const val MAX_RELEASE_JSON_BYTES = 1024 * 1024
    private const val MAX_INFO_BYTES = 16 * 1024
    private const val MAX_LIB_BYTES = 4 * 1024 * 1024
    private const val MAX_CORE_BYTES = 512 * 1024

    private val TAG_NAME = Regex("""^[0-9][0-9A-Za-z._-]{0,40}$""")
    private val INFO_VERSION = Regex("""VERSION\s*=\s*['"](\d+\.\d+\.\d+)['"]""")
    private val INFO_HASH = Regex("""['"]yt\.solver\.(core|lib)\.min\.js['"]\s*:\s*['"]([0-9a-f]{128})['"]""")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastOnDemandAt = 0L

    // 에뮬 시험: setprop debug.ptube.ejs_info_url http://10.0.2.2:18765/_info.py,
    //            setprop debug.ptube.ejs_asset_base http://10.0.2.2:18765/ejs (디버그 빌드만)
    private fun debugProp(key: String): String? = if (BuildConfig.DEBUG) DebugProps.get(key) else null

    private val http by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val host = chain.request().url.host
                val debugHosts =
                    listOfNotNull(debugProp("debug.ptube.ejs_info_url"), debugProp("debug.ptube.ejs_asset_base"))
                        .mapNotNull { runCatching { java.net.URI(it).host }.getOrNull() }
                if (host !in ALLOWED_HOSTS && host !in debugHosts) throw IOException("host not allowed: $host")
                chain.proceed(chain.request())
            }.build()
    }

    fun schedule(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            delay(FIRST_CHECK_DELAY_MS)
            while (true) {
                if (System.currentTimeMillis() >= prefs(appContext).getLong(KEY_NEXT_CHECK, 0L)) runCheck(appContext)
                delay(LOOP_INTERVAL_MS)
            }
        }
    }

    /** 지금 판이 새 player 를 못 풀 때: 고친 판이 나왔는지 바로 본다(1시간에 한 번). */
    fun requestCheck(
        context: Context,
        reason: String,
    ) {
        val now = System.currentTimeMillis()
        if (now - lastOnDemandAt < ON_DEMAND_COOLDOWN_MS) return
        lastOnDemandAt = now
        Timber.tag(TAG).i("EJS update check requested: %s", reason)
        scope.launch { runCheck(context.applicationContext) }
    }

    private suspend fun runCheck(context: Context) {
        if (!running.compareAndSet(false, true)) return
        try {
            check(context)
            prefs(context).edit().putLong(KEY_NEXT_CHECK, System.currentTimeMillis() + CHECK_INTERVAL_MS).apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "EJS update check failed")
            prefs(context).edit().putLong(KEY_NEXT_CHECK, System.currentTimeMillis() + RETRY_AFTER_FAILURE_MS).apply()
        } finally {
            running.set(false)
        }
    }

    private suspend fun check(context: Context) {
        val info = fetchText(infoUrl(), MAX_INFO_BYTES)
        val version = INFO_VERSION.find(info)?.groupValues?.get(1) ?: throw IOException("no VERSION in _info.py")
        val hashes = INFO_HASH.findAll(info).associate { it.groupValues[1] to it.groupValues[2] }
        val libSha3 = hashes["lib"] ?: throw IOException("no lib hash in _info.py")
        val coreSha3 = hashes["core"] ?: throw IOException("no core hash in _info.py")

        val active = EjsScriptStore.activeVersion(context)
        if (version == active) {
            Timber.tag(TAG).d("EJS up to date: %s", version)
            return
        }
        if (version == EjsScriptStore.BUNDLED_VERSION &&
            libSha3 == EjsScriptStore.BUNDLED_LIB_SHA3 &&
            coreSha3 == EjsScriptStore.BUNDLED_CORE_SHA3
        ) {
            Timber.tag(TAG).i("yt-dlp pins the bundled EJS %s again — dropping installed %s", version, active)
            EjsScriptStore.uninstall(context, block = false)
            EjsDecoder.onScriptsChanged()
            return
        }
        if (EjsScriptStore.isBlocked(context, version)) {
            Timber.tag(TAG).d("EJS %s is blocked for now", version)
            return
        }

        val lib = fetchBytes(assetUrl(version, EjsScriptStore.LIB_FILE), MAX_LIB_BYTES)
        val core = fetchBytes(assetUrl(version, EjsScriptStore.CORE_FILE), MAX_CORE_BYTES)
        if (Sha3.sha3_512Hex(lib) != libSha3 || Sha3.sha3_512Hex(core) != coreSha3) {
            Timber.tag(TAG).e("EJS %s files do not match yt-dlp's SHA3-512 — rejected", version)
            EjsScriptStore.block(context, version)
            return
        }
        val candidate = EjsScriptSet(version, lib.decodeToString(), core.decodeToString(), installed = true)
        if (!EjsDecoder.selfTest(candidate)) {
            EjsScriptStore.block(context, version)
            return
        }
        EjsScriptStore.install(context, version, lib, core)
        EjsDecoder.onScriptsChanged()
        Timber.tag(TAG).i("EJS updated %s -> %s", active, version)
    }

    private fun infoUrl(): String {
        debugProp("debug.ptube.ejs_info_url")?.let { return it }
        val release = JSONObject(fetchText(LATEST_RELEASE_API, MAX_RELEASE_JSON_BYTES))
        val tag = release.optString("tag_name")
        if (!TAG_NAME.matches(tag)) throw IOException("unexpected yt-dlp tag: $tag")
        return INFO_URL.format(tag)
    }

    private fun assetUrl(
        version: String,
        file: String,
    ): String {
        require(EjsScriptStore.VERSION_REGEX.matches(version))
        return debugProp("debug.ptube.ejs_asset_base")?.let { "${it.trimEnd('/')}/$version/$file" }
            ?: ASSET_URL.format(version, file)
    }

    private fun fetchText(
        url: String,
        maxBytes: Int,
    ): String = fetchBytes(url, maxBytes).decodeToString()

    /** 통신이 끝부분에서 끊기는 일이 있어(차 LTE·에뮬) 작은 파일이라 처음부터 3번까지 다시 받는다. */
    private fun fetchBytes(
        url: String,
        maxBytes: Int,
    ): ByteArray {
        var lastError: IOException? = null
        repeat(3) { attempt ->
            try {
                return fetchOnce(url, maxBytes)
            } catch (e: IOException) {
                lastError = e
                if (e.message?.startsWith("HTTP 4") == true || e.message?.startsWith("too large") == true) throw e
                Timber.tag(TAG).w("download attempt %d failed for %s: %s", attempt + 1, url, e.message)
                Thread.sleep(1_000L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("download failed: $url")
    }

    private fun fetchOnce(
        url: String,
        maxBytes: Int,
    ): ByteArray {
        val request =
            Request
                .Builder()
                .url(url)
                .header("User-Agent", "PTubeMusic-EjsUpdater")
                .header("Accept", if (url.startsWith("https://api.github.com/")) "application/vnd.github+json" else "*/*")
                .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            val body = response.body ?: throw IOException("empty body for $url")
            val bytes = body.source().use { source ->
                source.request(maxBytes + 1L)
                source.buffer.let { buffer ->
                    if (buffer.size > maxBytes) throw IOException("too large: $url")
                    buffer.readByteArray()
                }
            }
            return bytes
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
