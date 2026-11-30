/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import coil3.annotation.ExperimentalCoilApi
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.metrolist.music.utils.ImageHttpClient
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.ArtistConjunctions
import com.metrolist.innertube.models.YouTubeLocale
import com.metrolist.kugou.KuGou
import com.metrolist.lastfm.LastFM
import com.metrolist.music.BuildConfig
import com.metrolist.music.boot.PatchApp
import com.metrolist.music.constants.*
import com.metrolist.music.di.ApplicationScope
import com.metrolist.music.extensions.toEnum
import com.metrolist.music.extensions.toInetSocketAddress
import com.metrolist.music.utils.CrashHandler
import com.metrolist.music.utils.YTPlayerUtils
import com.metrolist.music.utils.cipher.CipherDeobfuscator
import com.metrolist.music.utils.ejs.EjsDecoder
import com.yausername.youtubedl_android.YoutubeDL
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.safeDataStoreEdit
import com.metrolist.music.utils.reportException
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.Locale
import javax.inject.Inject
import com.metrolist.music.utils.YtdlpDroidExtractor

// PatchApp: 받아 둔 패치의 리소스를 가장 먼저 붙인다(boot/PatchBoot) — 바탕 클래스를 바꾸지 말 것
@HiltAndroidApp
class App :
    PatchApp(),
    SingletonImageLoader.Factory {
    @Inject
    @ApplicationScope
    lateinit var applicationScope: CoroutineScope

    override fun onCreate() {
        // 예외 처리기를 Hilt 주입(super.onCreate)보다 먼저 — 주입 중 오류도 오류 화면과 패치 안전장치(CrashHandler)로 간다
        CrashHandler.install(this)
        super.onCreate()

        // preferencesDataStore uses filesDir/datastore; proactive mkdir reduces failures on odd ROM states
        try {
            val datastoreDir = File(filesDir, "datastore")
            if (!datastoreDir.isDirectory && !datastoreDir.mkdirs()) {
                Timber.w("Could not create DataStore directory at ${datastoreDir.path}")
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to ensure DataStore directory")
        }

        // Plant logging BEFORE cipher init so the synchronous config-store load
        // (bundled asset + cached overlay) is captured, not just the async remote refresh.
        Timber.plant(Timber.DebugTree())

        // Initialize cipher deobfuscator for WEB_REMIX streaming
        CipherDeobfuscator.initialize(this)
        // 1순위 해독기(yt-dlp EJS). 하루 한 번 해법 스크립트 갱신도 확인한다.
        EjsDecoder.initialize(this)

        // 이미 설치된 릴리즈의 업데이트 파일(앱 전용 사본·다운로드 폴더 저장본)을 지운다
        com.metrolist.music.update.AppUpdater.cleanup(this)

        // 없앤 기능(진단 기록·티맵 보정)이 예전 빌드에서 남긴 파일·설정을 지운다
        applicationScope.launch(Dispatchers.IO) { deleteRemovedFeatureData() }

        // Pre-read Coil cache size on background to avoid runBlocking in newImageLoader
        applicationScope.launch(Dispatchers.IO) {
            cachedCoilCacheSize = dataStore.data.map { it[MaxImageCacheSizeKey] ?: 512 }.first()
        }

        // تهيئة إعدادات التطبيق عند الإقلاع
        applicationScope.launch {
            // Apply settings (incl. YouTube.proxy) FIRST: the cipher/PoToken OkHttpClients are built
            // once and cached, so warming them before the proxy is set would snapshot a null proxy and
            // bypass a configured proxy for the whole session. Warm-up is launched only after this.
            initializeSettings()

            // Warm the decoder off the first-play critical path. It needs no session, so kick it as soon
            // as settings settle (don't gate it behind visitorData — that's the bigger cold cost).
            // EJS is the primary decoder; the cipher WebView is only warmed when EJS could not be.
            launch(Dispatchers.IO) {
                delay(1500)
                val ejsReady = runCatching { EjsDecoder.prewarm() }.getOrDefault(false)
                if (!ejsReady) runCatching { CipherDeobfuscator.prewarm() }
            }

            // Warm the PoToken/BotGuard generator (the ~2-5s cold cost) once a session (visitorData) is
            // available; gate only this half on it. Best-effort and delayed so it never competes with startup.
            launch(Dispatchers.IO) {
                delay(2500)
                var waitedMs = 0
                while (!YouTube.isValidVisitorData(YouTube.visitorData) && waitedMs < 12_000) {
                    delay(500)
                    waitedMs += 500
                }
                runCatching { YTPlayerUtils.prewarmPoToken() }
            }

            observeSettingsChanges()
        }

        // yt-dlp 컨텍스트 저장 (가벼움 - 즉시 실행, 재생 시 바로 쓸 수 있게)
        com.metrolist.music.utils.YtdlpStreamExtractor.init(this@App)
        YtdlpDroidExtractor.init(this@App)

        // yt-dlp 초기화 + 최신 업데이트 (고음질 itag 774 추출용)
        // 무거운 작업이라 백그라운드(IO)에서 1회만 실행
        applicationScope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().init(this@App)
                Timber.tag("YtdlpInit").d("yt-dlp 초기화 성공")
                try {
                    val status = YoutubeDL.getInstance()
                        .updateYoutubeDL(this@App, YoutubeDL.UpdateChannel.NIGHTLY)
                    Timber.tag("YtdlpInit").d("yt-dlp 업데이트 결과: $status")
                } catch (e: Exception) {
                    Timber.tag("YtdlpInit").e(e, "yt-dlp 업데이트 실패 (초기화는 성공)")
                }
            } catch (e: Exception) {
                Timber.tag("YtdlpInit").e(e, "yt-dlp 초기화 실패")
            }
        }

        CrashHandler.markAppStarted()
    }

    /** 없앤 기능(오디오 진단 기록, 서라운드 인식 실험, 티맵 보정)이 예전 빌드에서 남긴 파일·설정을 지운다. */
    private fun deleteRemovedFeatureData() {
        runCatching { File(filesDir, "audio_diag").deleteRecursively() }
        runCatching { deleteSharedPreferences("audio_diag") }
        runCatching { deleteSharedPreferences("nav_comp") }
    }

    private suspend fun initializeSettings() {
        val settings = dataStore.data.first()
        val locale = Locale.getDefault()
        val languageTag = locale.language

        ArtistConjunctions.conjunctions = listOf(
            R.string.and,
        ).mapNotNull { id ->
            runCatching { getString(id) }.getOrNull()
        }

        YouTube.locale =
            YouTubeLocale(
                gl =
                    settings[ContentCountryKey]?.takeIf { it != SYSTEM_DEFAULT }
                        ?: locale.country.takeIf { it in CountryCodeToName }
                        ?: "US",
                hl =
                    settings[ContentLanguageKey]?.takeIf { it != SYSTEM_DEFAULT }
                        ?: locale.language.takeIf { it in LanguageCodeToName }
                        ?: languageTag.takeIf { it in LanguageCodeToName }
                        ?: "en",
            )

        if (languageTag == "zh-TW") {
            KuGou.useTraditionalChinese = true
        }

        // Initialize LastFM with API keys from BuildConfig (GitHub Secrets)
        LastFM.initialize(
            apiKey = BuildConfig.LASTFM_API_KEY.takeIf { it.isNotEmpty() } ?: "",
            secret = BuildConfig.LASTFM_SECRET.takeIf { it.isNotEmpty() } ?: "",
        )

        if (settings[ProxyEnabledKey] == true) {
            val username = settings[ProxyUsernameKey].orEmpty()
            val password = settings[ProxyPasswordKey].orEmpty()
            val type = settings[ProxyTypeKey].toEnum(defaultValue = Proxy.Type.HTTP)

            if (username.isNotEmpty() || password.isNotEmpty()) {
                if (type == Proxy.Type.HTTP) {
                    YouTube.proxyAuth = Credentials.basic(username, password)
                } else {
                    Authenticator.setDefault(
                        object : Authenticator() {
                            override fun getPasswordAuthentication(): PasswordAuthentication =
                                PasswordAuthentication(username, password.toCharArray())
                        },
                    )
                }
            }
            try {
                settings[ProxyUrlKey]?.let {
                    YouTube.proxy = Proxy(type, it.toInetSocketAddress())
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@App, getString(R.string.failed_to_parse_proxy), Toast.LENGTH_SHORT).show()
                }
                reportException(e)
            }
        }

        YouTube.useLoginForBrowse = settings[UseLoginForBrowse] ?: true

        val channel =
            NotificationChannel(
                "updates",
                getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.update_channel_desc)
            }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun observeSettingsChanges() {
        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[VisitorDataKey] }
                .distinctUntilChanged()
                .collect { visitorData ->
                    val stored = visitorData?.takeIf { YouTube.isValidVisitorData(it) }
                    if (stored != null) {
                        YouTube.visitorData = stored
                        return@collect
                    }
                    // 빈 문자열 등 손상된 값이 저장돼 있으면 쓰지 않고 새로 발급받는다. 예전에는 ""가
                    // 그대로 세션이 되어 다시 발급받지 않았고, PoToken·Premium 포맷이 계속 어긋났다.
                    if (!YouTube.isValidVisitorData(YouTube.visitorData)) YouTube.visitorData = null
                    // 저장된 visitorData가 없다(첫 설치/로그아웃 후). 네트워크로 발급받아야 하는데,
                    // 이 호출이 첫 부팅 콜드 네트워크/일시적 throttle로 실패하면 세션 내내 null로 남아
                    // PoToken 생성·재생이 계속 실패했다(앱을 다시 켜야 복구). → 성공할 때까지 재시도한다.
                    launch(Dispatchers.IO) {
                        var attempt = 0
                        while (!YouTube.isValidVisitorData(YouTube.visitorData)) {
                            val fetched = runCatching { YouTube.visitorData().getOrNull() }.getOrNull()
                            if (fetched != null && YouTube.isValidVisitorData(fetched)) {
                                YouTube.visitorData = fetched
                                try {
                                    safeDataStoreEdit { settings -> settings[VisitorDataKey] = fetched }
                                } catch (e: IOException) {
                                    Timber.e(e, "DataStore write failed for visitor data")
                                    reportException(e)
                                }
                                Timber.tag("App").d("visitorData 발급 성공 (시도 ${attempt + 1})")
                                // 세션이 준비됐으니 PoToken도 미리 데워둔다(첫 재생 지연 감소)
                                runCatching { YTPlayerUtils.prewarmPoToken() }
                                break
                            }
                            attempt++
                            // 지수 백오프: 2s, 4s, 8s ... 최대 30s. 성공할 때까지 계속 시도.
                            val delayMs = minOf(2000L * (1L shl minOf(attempt, 4)), 30_000L)
                            Timber.tag("App").d("visitorData 발급 실패 → ${delayMs}ms 후 재시도 (시도 $attempt)")
                            delay(delayMs)
                        }
                    }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[DataSyncIdKey] }
                .distinctUntilChanged()
                .collect { dataSyncId ->
                    YouTube.dataSyncId =
                        dataSyncId?.let {
                            it.takeIf { !it.contains("||") }
                                ?: it.takeIf { it.endsWith("||") }?.substringBefore("||")
                                ?: it.substringAfter("||")
                        }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[InnerTubeCookieKey] }
                .distinctUntilChanged()
                .collect { cookie ->
                    try {
                        YouTube.cookie = cookie
                    } catch (e: Exception) {
                        Timber.e(e, "Could not parse cookie. Clearing existing cookie.")
                        forgetAccount(this@App)
                    }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { it[LastFMSessionKey] }
                .distinctUntilChanged()
                .collect { session ->
                    try {
                        LastFM.sessionKey = session
                    } catch (e: Exception) {
                        Timber.e("Error while loading last.fm session key. %s", e.message)
                    }
                }
        }

        applicationScope.launch(Dispatchers.IO) {
            dataStore.data
                .map { Triple(it[ContentCountryKey], it[ContentLanguageKey], it[AppLanguageKey]) }
                .distinctUntilChanged()
                .collect { (contentCountry, contentLanguage, appLanguage) ->
                    val systemLocale = Locale.getDefault()
                    val effectiveAppLocale =
                        appLanguage
                            ?.takeUnless { it == SYSTEM_DEFAULT }
                            ?.let { Locale.forLanguageTag(it) }
                            ?: systemLocale

                    YouTube.locale =
                        YouTubeLocale(
                            gl =
                                contentCountry?.takeIf { it != SYSTEM_DEFAULT }
                                    ?: effectiveAppLocale.country.takeIf { it in CountryCodeToName }
                                    ?: systemLocale.country.takeIf { it in CountryCodeToName }
                                    ?: "US",
                            hl =
                                contentLanguage?.takeIf { it != SYSTEM_DEFAULT }
                                    ?: effectiveAppLocale.toLanguageTag().takeIf { it in LanguageCodeToName }
                                    ?: effectiveAppLocale.language.takeIf { it in LanguageCodeToName }
                                    ?: "en",
                        )
                }
        }
    }

    @Volatile
    private var cachedCoilCacheSize: Int? = null

    @OptIn(ExperimentalCoilApi::class)
    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val cacheSize = cachedCoilCacheSize ?: runBlocking {
            dataStore.data.map { it[MaxImageCacheSizeKey] ?: 512 }.first()
        }
        // 차량(AAOS)은 가로로 넓은 화면에 이미지가 많이 깔려 스크롤 부하가 크다.
        // crossfade(페이드인) 애니메이션을 끄면 이미지가 즉시 표시돼 스크롤 중 프레임 부담이 줄고,
        // 메모리 캐시를 키우면 스크롤을 되돌릴 때 재디코딩이 줄어 렉이 완화된다.
        val isAutomotive = packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
        return ImageLoader
            .Builder(this)
            .apply {
                crossfade(!isAutomotive)
                allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                // 썸네일 전용 OkHttp(호스트당 8, 타임아웃 명시)를 차량 아트 provider 와 같이 쓰고,
                // 같은 URL 을 동시에 요청하면(목록·미니플레이어 등) 한 번만 받는다.
                components {
                    add(
                        OkHttpNetworkFetcherFactory(
                            callFactory = { ImageHttpClient.client },
                            concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                        ),
                    )
                }
                // 차량: RGB_565(픽셀당 2바이트)로 디코딩 → 기본 ARGB_8888(4바이트) 대비
                // 비트맵 메모리·GPU 업로드 대역폭 절반. 앨범아트는 알파가 없어 화질 차이 미미하고
                // 스크롤 중 디코딩 부하가 크게 줄어 렉이 완화된다.
                if (isAutomotive) {
                    bitmapConfig(android.graphics.Bitmap.Config.RGB_565)
                }
                // Memory cache for fast image loading (prevents network requests on recomposition)
                memoryCache {
                    MemoryCache
                        .Builder()
                        .maxSizePercent(context, if (isAutomotive) 0.30 else 0.15)
                        .build()
                }
                if (cacheSize == 0) {
                    diskCachePolicy(CachePolicy.DISABLED)
                } else {
                    diskCache(
                        DiskCache
                            .Builder()
                            .directory(cacheDir.resolve("coil"))
                            .maxSizeBytes(cacheSize * 1024 * 1024L)
                            .build(),
                    )
                    // Allow reading from disk cache as fallback when network is unavailable
                    networkCachePolicy(CachePolicy.ENABLED)
                }
            }.build()
    }

    companion object {
        suspend fun forgetAccount(context: Context) {
            Timber.d("forgetAccount: Starting logout process")

            // Clear DataStore preferences
            Timber.d("forgetAccount: Clearing DataStore preferences")
            val cleared = context.safeDataStoreEdit { settings ->
                settings.remove(InnerTubeCookieKey)
                settings.remove(VisitorDataKey)
                settings.remove(DataSyncIdKey)
                settings.remove(AccountNameKey)
                settings.remove(AccountEmailKey)
                settings.remove(AccountChannelHandleKey)
            }
            if (!cleared) {
                Timber.e("forgetAccount: Failed to clear DataStore preferences — proceeding with in-memory cleanup only")
            } else {
                Timber.d("forgetAccount: DataStore preferences cleared")
            }

            // Immediately clear YouTube object's auth state
            Timber.d("forgetAccount: Clearing YouTube object auth state")
            Timber.d(
                "forgetAccount: Before - cookie=${YouTube.cookie?.take(
                    50,
                )}, visitorData=${YouTube.visitorData?.take(20)}, dataSyncId=${YouTube.dataSyncId?.take(20)}",
            )
            YouTube.cookie = null
            YouTube.visitorData = null
            YouTube.dataSyncId = null
            Timber.d(
                "forgetAccount: After - cookie=${YouTube.cookie}, visitorData=${YouTube.visitorData}, dataSyncId=${YouTube.dataSyncId}",
            )

            // Clear WebView cookies to prevent auto-relogin
            Timber.d("forgetAccount: Clearing WebView CookieManager")
            withContext(Dispatchers.Main) {
                android.webkit.CookieManager.getInstance().apply {
                    removeAllCookies { removed ->
                        Timber.d("forgetAccount: CookieManager.removeAllCookies callback: removed=$removed")
                    }
                    flush()
                }
            }
            Timber.d("forgetAccount: Logout process complete")
        }
    }
}
