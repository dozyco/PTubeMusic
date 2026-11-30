/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import com.metrolist.music.BuildConfig
import com.metrolist.music.update.PatchStager
import com.metrolist.music.update.ReleaseVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val description: String,
    val releaseDate: String,
    val assets: List<ReleaseAsset>
)

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: Long,
    val architecture: String,
    val variant: String, // "foss" or "gms"
    // GitHub 가 업로드 때 계산해 둔 SHA-256(소문자 16진수). 예비 경로로 찾은 릴리즈에는 없다.
    val sha256: String? = null,
    // 예비 경로가 이름 규칙으로 짐작한 첨부(정말 있는지 모른다 — 받기가 404 면 없는 것)
    val guessed: Boolean = false,
)

/**
 * PTubeMusic 공개 릴리즈(GitHub dozyco/PTubeMusic) 확인. 릴리즈마다 versionName·versionCode 가 그대로라
 * 태그(v0.172)와 이 빌드의 [BuildConfig.PTUBE_RELEASE] 를 소수로 비교한다([ReleaseVersion]).
 */
object Updater {
    private const val REPO = "dozyco/PTubeMusic"
    private const val DEFAULT_API_BASE = "https://api.github.com/repos/$REPO"
    private const val RELEASES_PAGE = "https://github.com/$REPO/releases"

    // API 는 저장소 이름이 바뀌면 301 로 옮겨 주므로 리다이렉트를 따라간다
    private val client =
        OkHttpClient
            .Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

    // /releases/latest 예비 경로는 리다이렉트의 Location 에서 태그를 읽으므로 따라가지 않는다
    private val pageClient = client.newBuilder().followRedirects(false).build()

    var lastCheckTime = -1L
        private set

    private var cachedReleaseInfo: ReleaseInfo? = null
    private var cachedAllReleases: List<ReleaseInfo> = emptyList()

    private const val CHECK_INTERVAL_MILLIS = 2 * 60 * 60 * 1000L // 2 hours

    /** 이 빌드의 공개 릴리즈 번호(예: "0.172"). 개발 빌드는 빈 값. */
    val currentRelease: String get() = BuildConfig.PTUBE_RELEASE

    // 에뮬 시험: adb shell setprop debug.ptube.update_api http://10.0.2.2:8765/repos/test (디버그 빌드만)
    private val apiBase: String
        get() =
            (if (BuildConfig.DEBUG) DebugProps.get("debug.ptube.update_api") else null)
                ?.trimEnd('/')
                ?: DEFAULT_API_BASE

    /**
     * Compares two release tags (v0.172 style) as decimals.
     * Returns: 1 if v1 > v2, -1 if v1 < v2, 0 if equal
     */
    fun compareVersions(v1: String, v2: String): Int = ReleaseVersion.compare(v1, v2).coerceIn(-1, 1)

    /** Returns true if [latestVersion] (a release tag) is newer than [currentVersion] (this build's release). */
    fun isUpdateAvailable(currentVersion: String, latestVersion: String): Boolean =
        ReleaseVersion.isNewer(latestVersion, currentVersion)

    private fun parseAssets(assetsArray: JSONArray): List<ReleaseAsset> {
        val assets = mutableListOf<ReleaseAsset>()
        for (i in 0 until assetsArray.length()) {
            val asset = assetsArray.getJSONObject(i)
            val name = asset.getString("name")
            if (!name.endsWith(".apk") && !PatchStager.isPatchAssetName(name)) continue
            val digest = asset.text("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
            assets.add(
                ReleaseAsset(
                    name = name,
                    downloadUrl = asset.getString("browser_download_url"),
                    size = asset.optLong("size", -1L),
                    architecture = BuildConfig.ARCHITECTURE,
                    variant = if (BuildConfig.CAST_AVAILABLE) "gms" else "foss",
                    sha256 = digest?.lowercase(),
                ),
            )
        }
        return assets
    }

    // GitHub 는 비운 제목·본문을 null 로 준다 — optString 은 그걸 "null" 글자로 돌려준다
    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    private fun parseRelease(json: JSONObject): ReleaseInfo =
        ReleaseInfo(
            tagName = json.getString("tag_name"),
            versionName = json.text("name").ifBlank { json.getString("tag_name") },
            description = json.text("body"),
            releaseDate = json.text("published_at"),
            assets = parseAssets(json.getJSONArray("assets")),
        )

    private fun getText(url: String): String {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "PTubeMusic-Updater")
                .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} ($url)")
            return response.body?.string() ?: throw IOException("빈 응답 ($url)")
        }
    }

    /**
     * API 한도(IP 당 시간당 60회, 차량 LTE 는 공유 IP 일 수 있다)에 걸렸을 때의 예비 경로: 릴리즈 페이지의
     * /releases/latest 리다이렉트로 태그만 알아내고 받을 주소는 릴리즈 관례(PTubeMusic.test.<태그>.apk)로 만든다.
     * 지문(SHA-256)은 없으므로 받은 뒤 서명 검사만 한다.
     */
    private fun latestFromReleasePage(): ReleaseInfo {
        val request = Request.Builder().url("$RELEASES_PAGE/latest").header("User-Agent", "PTubeMusic-Updater").build()
        val location =
            pageClient.newCall(request).execute().use { response ->
                response.header("Location") ?: throw IOException("HTTP ${response.code} (releases/latest)")
            }
        val tag = location.substringAfterLast("/tag/", "").substringBefore('?').ifBlank { throw IOException("태그를 찾지 못함: $location") }
        val apkName = "PTubeMusic.test.$tag.apk"
        val patchName = PatchStager.assetName(tag)
        return ReleaseInfo(
            tagName = tag,
            versionName = "PTubeMusic.test.$tag",
            description = "",
            releaseDate = "",
            assets =
                listOf(apkName, patchName).map { name ->
                    ReleaseAsset(
                        name = name,
                        downloadUrl = "$RELEASES_PAGE/download/$tag/$name",
                        size = -1L,
                        architecture = BuildConfig.ARCHITECTURE,
                        variant = if (BuildConfig.CAST_AVAILABLE) "gms" else "foss",
                        guessed = true,
                    )
                },
        )
    }

    /**
     * Fetch latest release from GitHub API
     */
    suspend fun getLatestRelease(forceRefresh: Boolean = false): Result<ReleaseInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (cachedReleaseInfo != null && !forceRefresh) {
                    return@runCatching cachedReleaseInfo!!
                }
                val releaseInfo =
                    runCatching { parseRelease(JSONObject(getText("$apiBase/releases/latest"))) }
                        .recoverCatching { apiError ->
                            if (apiBase != DEFAULT_API_BASE) throw apiError
                            latestFromReleasePage()
                        }.getOrThrow()
                cachedReleaseInfo = releaseInfo
                lastCheckTime = System.currentTimeMillis()
                releaseInfo
            }
        }

    /**
     * Fetch all releases from GitHub API (paginated)
     */
    suspend fun getAllReleases(forceRefresh: Boolean = false): Result<List<ReleaseInfo>> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (cachedAllReleases.isNotEmpty() && !forceRefresh) {
                    return@runCatching cachedAllReleases
                }
                val releases = mutableListOf<ReleaseInfo>()
                var page = 1
                while (page <= 10) { // Limit to 10 pages
                    val json = JSONArray(getText("$apiBase/releases?page=$page&per_page=30"))
                    if (json.length() == 0) break
                    for (i in 0 until json.length()) releases.add(parseRelease(json.getJSONObject(i)))
                    page++
                }
                cachedAllReleases = releases
                releases
            }
        }

    /** 설치할 APK. 릴리즈에는 차량용(arm64) APK 하나와 앱 안 패치를 올린다. */
    fun findApkAsset(releaseInfo: ReleaseInfo): ReleaseAsset? {
        val apks = releaseInfo.assets.filter { it.name.endsWith(".apk") }
        return apks.firstOrNull { it.name.startsWith("PTubeMusic", ignoreCase = true) } ?: apks.firstOrNull()
    }

    /** 이 설치본(부트 코드)에 맞는 앱 안 패치. 없으면 null — 그 릴리즈는 설치로만 받는다. */
    fun findPatchAsset(releaseInfo: ReleaseInfo): ReleaseAsset? {
        val name = PatchStager.assetName(releaseInfo.tagName)
        return releaseInfo.assets.firstOrNull { it.name == name }
    }

    /**
     * Get the download URL for the correct app variant
     */
    fun getDownloadUrlForCurrentVariant(releaseInfo: ReleaseInfo): String? = findApkAsset(releaseInfo)?.downloadUrl

    /**
     * Get all available download URLs for a release
     */
    fun getAllDownloadUrls(releaseInfo: ReleaseInfo): Map<String, String> = releaseInfo.assets.associate { it.name to it.downloadUrl }

    /**
     * Check if update is needed (respects 2-hour cache)
     */
    suspend fun checkForUpdate(forceRefresh: Boolean = false): Result<Pair<ReleaseInfo?, Boolean>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val shouldFetch = forceRefresh || (System.currentTimeMillis() - lastCheckTime) > CHECK_INTERVAL_MILLIS
                val releaseInfo =
                    if (!shouldFetch && cachedReleaseInfo != null) {
                        cachedReleaseInfo!!
                    } else {
                        getLatestRelease(forceRefresh = true).getOrThrow()
                    }
                releaseInfo to isUpdateAvailable(currentRelease, releaseInfo.tagName)
            }
        }

    /**
     * Get the download URL for the correct app variant
     * Returns null if no matching asset is found
     */
    fun getLatestDownloadUrl(): String? = cachedReleaseInfo?.let { getDownloadUrlForCurrentVariant(it) }

    /**
     * Get the latest release info (cached)
     */
    fun getCachedLatestRelease(): ReleaseInfo? = cachedReleaseInfo
}
