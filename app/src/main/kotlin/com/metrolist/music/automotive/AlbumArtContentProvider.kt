/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Google 공식 UAMP 예제(AlbumArtContentProvider.kt, Apache-2.0)를 기반으로 한 ContentProvider.
 *
 * 동작 원리:
 *  1. mapUri(웹URL) → 원본 URL·크기·크롭 여부를 경로에 담은 content:// URI 생성 (상태 없음)
 *  2. 차량 미디어 시스템(car.media, 런처, 위젯)이 content:// URI 의 openFile() 요청
 *  3. openFile() 은 디스크 캐시를 먼저 보고, 없으면 같은 아트의 동시 요청을 하나로 합쳐 받은 뒤
 *     임시 파일 → rename 으로 원자적으로 저장해 파일 디스크립터를 돌려준다.
 */

package com.metrolist.music.automotive

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.metrolist.music.BuildConfig
import com.metrolist.music.utils.ImageHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class AlbumArtContentProvider : ContentProvider() {

    companion object {
        private const val TAG = "PTUBE_ART"

        // AndroidManifest.xml 의 provider authorities(${applicationId}.albumart)와 같아야 한다.
        // 예전엔 debug 패키지명이 하드코딩돼 있어 release 빌드에서는 차량 아트가 전부 실패했다.
        private const val AUTHORITY = "${BuildConfig.APPLICATION_ID}.albumart"

        /** 지금 재생 중 아트. 차량 재생 화면(car.media 는 256 상한)·런처 위젯에 충분하고 1080 의 1/4 전송량. */
        const val NOW_PLAYING_ART_PX = 512

        private const val ROOT_HINT_MIN_PX = 128
        private const val ROOT_HINT_MAX_PX = 512
        private const val DEFAULT_BROWSE_ART_PX = 320

        // openFile 은 차량 쪽 binder 스레드에서 동기로 불린다. 차량 이미지 풀(보통 3개)을 오래 붙잡지 않게
        // 기다리는 시간을 제한하고, 그 사이 못 받아도 다운로드는 끝까지 진행해 다음 요청은 캐시로 받게 한다.
        private const val WAIT_FOR_ART_MS = 10_000L
        private const val CACHE_DIR_NAME = "albumart"
        private const val CACHE_MAX_BYTES = 48L * 1024 * 1024
        private const val CACHE_TRIM_TO_BYTES = 32L * 1024 * 1024
        private const val STALE_TMP_AGE_MS = 60_000L
        private const val JPEG_QUALITY = 90

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

        // 차량이 onGetLibraryRoot 힌트로 알려준 아트 크기(MEDIA_ART_SIZE_HINT_PIXELS). 0 = 아직 못 받음.
        @Volatile
        private var hintedBrowseArtPx = 0

        /** 브라우즈 목록 카드 아트 크기. 차량 힌트(폴스타4 = 256)를 따르고, 힌트가 없으면 320. */
        val browseArtSizePx: Int
            get() = hintedBrowseArtPx.takeIf { it > 0 } ?: DEFAULT_BROWSE_ART_PX

        /** 여러 브라우저가 서로 다른 힌트를 주면 가장 큰 쪽에 맞춘다(작은 화면은 축소해서 쓰면 된다). */
        fun onBrowseRootHint(sizePx: Int) {
            if (sizePx <= 0) return
            val clamped = sizePx.coerceIn(ROOT_HINT_MIN_PX, ROOT_HINT_MAX_PX)
            synchronized(this) {
                if (clamped > hintedBrowseArtPx) hintedBrowseArtPx = clamped
            }
        }

        /**
         * 웹 이미지 URL 을 content:// URI 로 바꾼다. 차량 시스템에는 이 URI 를 넘긴다.
         * [size]: 브라우즈 목록은 [browseArtSizePx], 지금 재생 중은 [NOW_PLAYING_ART_PX].
         * 유튜브 이미지 호스트가 아니면 원래 URI 를 그대로 돌려준다.
         */
        fun mapUri(uri: Uri, size: Int = NOW_PLAYING_ART_PX): Uri = buildContentUri(uri, size, crop = false)

        /** ARTIST 카드 등 정사각형으로 꽉 채워야 하는 경우(letterbox 대신 center-crop). */
        fun mapUriCrop(uri: Uri, size: Int = NOW_PLAYING_ART_PX): Uri = buildContentUri(uri, size, crop = true)

        private fun buildContentUri(uri: Uri, size: Int, crop: Boolean): Uri {
            val request = AlbumArtRequest.create(uri.toString(), size, crop) ?: return uri
            return Uri
                .Builder()
                .scheme(ContentResolver.SCHEME_CONTENT)
                .authority(AUTHORITY)
                .apply { request.pathSegments().forEach { appendPath(it) } }
                .build()
        }

        private val inflight = ConcurrentHashMap<String, CompletableFuture<Produced>>()
        private val recentFailures = ConcurrentHashMap<String, Long>()

        private val worker: ExecutorService by lazy {
            val counter = AtomicInteger()
            Executors.newFixedThreadPool(3) { runnable ->
                Thread(runnable, "AlbumArt-${counter.incrementAndGet()}").apply { isDaemon = true }
            }
        }

        // Coil 과 연결 풀을 같이 쓰되, binder 를 기다리게 하는 경로라 타임아웃은 더 짧게.
        private val http: OkHttpClient by lazy {
            ImageHttpClient.client
                .newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(9, TimeUnit.SECONDS)
                .build()
        }

        @Volatile
        private var cacheDir: File? = null
    }

    private class Produced(
        val file: File,
        val bytes: Int,
        val fallbackUsed: Boolean,
    )

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = this.context ?: throw FileNotFoundException(uri.toString())
        val startMs = SystemClock.elapsedRealtime()
        val request = AlbumArtRequest.fromPathSegments(uri.pathSegments)
        return if (request != null) {
            openRequest(context, request, request.candidateUrls(), startMs)
        } else {
            openLegacy(context, uri, startMs)
        }
    }

    /** 예전 형식 URI(업데이트 전에 차량이 받아 둔 것). 옛 캐시 파일이 있으면 그대로, 없으면 URL 을 추정해 받는다. */
    private fun openLegacy(context: Context, uri: Uri, startMs: Long): ParcelFileDescriptor {
        // 디코드된 경로를 쓴다(예전 URI 에는 ':' '=' 가 %3A %3D 로 인코딩돼 있어 인코딩된 경로로는 후보를 못 찾는다).
        val path = uri.path ?: throw FileNotFoundException(uri.toString())
        // 옛 mapUri 가 만든 모양(vi:… 또는 '=' 포함 FIFE 경로)이 아니면 아무 파일도 열지 않는다. 빈 경로면
        // File(cacheDir, "") == cacheDir 라 exported provider 가 디렉터리 fd 나 cacheDir 루트의 다른 파일을 내주게 된다.
        val sources = AlbumArtRequest.legacySourceCandidates(path)
        if (sources.isEmpty()) throw FileNotFoundException(uri.toString())
        val legacyFile = File(context.cacheDir, path.replace('/', '_').replace(':', '_'))
        if (legacyFile.isFile && legacyFile.length() > 0L) {
            ArtDiag.onProviderOpen(ArtDiagLog.OpenKind.LEGACY_FILE, SystemClock.elapsedRealtime() - startMs)
            return ParcelFileDescriptor.open(legacyFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val request =
            AlbumArtRequest.create(sources.first(), NOW_PLAYING_ART_PX, crop = false)
                ?: throw FileNotFoundException(uri.toString())
        val candidates = (request.candidateUrls() + sources.drop(1)).distinct()
        return openRequest(context, request, candidates, startMs)
    }

    private fun openRequest(
        context: Context,
        request: AlbumArtRequest,
        candidates: List<String>,
        startMs: Long,
    ): ParcelFileDescriptor {
        val key = request.cacheKey
        val file = File(artDir(context), key)
        if (file.length() > 0L) {
            ArtDiag.onProviderOpen(ArtDiagLog.OpenKind.HIT, SystemClock.elapsedRealtime() - startMs)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        val blockedUntil = recentFailures[key]
        if (blockedUntil != null) {
            if (SystemClock.elapsedRealtime() < blockedUntil) {
                ArtDiag.onProviderOpen(ArtDiagLog.OpenKind.SKIPPED_RECENT_FAILURE, SystemClock.elapsedRealtime() - startMs)
                throw FileNotFoundException("최근 실패: ${request.sourceUrl}")
            }
            recentFailures.remove(key, blockedUntil)
        }

        // 같은 아트를 car.media·런처·위젯·앱 세션이 거의 동시에 연다. 다운로드는 키마다 한 번만.
        val mine = CompletableFuture<Produced>()
        val shared = inflight.putIfAbsent(key, mine)
        val future = shared ?: mine
        if (shared == null) {
            // 위 확인과 putIfAbsent 사이에 앞선 작업이 끝났을 수 있다(파일 기록 또는 실패 기록 후 inflight 에서 빠짐).
            // 그 결과를 다시 확인해 같은 아트를 또 받지 않는다. 그 사이 합류한 호출자가 있을 수 있어 mine 을 먼저 끝낸 뒤 뺀다.
            if (file.length() > 0L) {
                mine.complete(Produced(file, file.length().toInt(), fallbackUsed = false))
                inflight.remove(key, mine)
                ArtDiag.onProviderOpen(ArtDiagLog.OpenKind.HIT, SystemClock.elapsedRealtime() - startMs)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            val failedUntil = recentFailures[key]
            if (failedUntil != null && SystemClock.elapsedRealtime() < failedUntil) {
                mine.completeExceptionally(FileNotFoundException("최근 실패: ${request.sourceUrl}"))
                inflight.remove(key, mine)
                ArtDiag.onProviderOpen(ArtDiagLog.OpenKind.SKIPPED_RECENT_FAILURE, SystemClock.elapsedRealtime() - startMs)
                throw FileNotFoundException("최근 실패: ${request.sourceUrl}")
            }
            worker.execute {
                try {
                    mine.complete(produce(request, candidates, file))
                } catch (e: Throwable) {
                    // 없는·거부된 URL 은 오래, 429 는 1분, 5xx·타임아웃 등 일시 오류는 짧게 막는다
                    val ttl = AlbumArtRequest.negativeTtlMs((e as? ArtHttpException)?.code)
                    recentFailures[key] = SystemClock.elapsedRealtime() + ttl
                    mine.completeExceptionally(e)
                } finally {
                    inflight.remove(key, mine)
                }
            }
        }

        val produced =
            try {
                future.get(WAIT_FOR_ART_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                fail(request, "대기 초과", startMs)
            } catch (e: ExecutionException) {
                fail(request, ArtDiag.errorLabel(e.cause), startMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                fail(request, "중단됨", startMs)
            }

        ArtDiag.onProviderOpen(
            kind = if (shared == null) ArtDiagLog.OpenKind.DOWNLOADED else ArtDiagLog.OpenKind.JOINED,
            elapsedMs = SystemClock.elapsedRealtime() - startMs,
            bytes = produced.bytes,
            fallbackUsed = produced.fallbackUsed,
        )
        return ParcelFileDescriptor.open(produced.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun fail(request: AlbumArtRequest, reason: String, startMs: Long): Nothing {
        val elapsed = SystemClock.elapsedRealtime() - startMs
        ArtDiag.onProviderFailure(request.sourceUrl, request.sizePx, reason, elapsed)
        android.util.Log.w(TAG, "openFile 실패($reason, ${elapsed}ms): ${request.sourceUrl}")
        throw FileNotFoundException("앨범아트 실패($reason): ${request.sourceUrl}")
    }

    /**
     * 후보 URL 을 차례로 받는다. HTTP 오류일 때만 다음 후보로 넘어가고, 타임아웃이면 바로 포기한다(대기 시간 제한).
     * 429 는 같은 CDN 이 속도를 제한한 것이라 남은 후보를 더 두드리지 않는다.
     */
    private fun produce(request: AlbumArtRequest, candidates: List<String>, target: File): Produced {
        var lastError: IOException = IOException("후보 URL 없음")
        for ((index, url) in candidates.withIndex()) {
            val bytes =
                try {
                    download(url)
                } catch (e: ArtHttpException) {
                    lastError = e
                    if (!AlbumArtRequest.shouldTryNextCandidate(e.code)) break
                    continue
                }
            val output = squareImage(bytes, request)
            writeAtomically(target, output)
            return Produced(target, output.size, fallbackUsed = index > 0)
        }
        throw lastError
    }

    private fun download(url: String): ByteArray {
        val call =
            http.newCall(
                Request
                    .Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "image/*,*/*")
                    .build(),
            )
        call.execute().use { response ->
            if (!response.isSuccessful) throw ArtHttpException(response.code, url)
            val bytes = response.body?.bytes()
            if (bytes == null || bytes.isEmpty()) throw IOException("빈 응답: $url")
            return bytes
        }
    }

    /**
     * 차량은 정사각형 아트를 기대한다. 이미 정사각형이면(lh3/yt3 앨범아트·-p 크롭 대부분) 받은 바이트를 그대로 쓴다.
     * 아니면 crop 이면 center-crop, 아니면 검은 letterbox 후 목표 크기로 줄여 JPEG 로 저장한다(예전 PNG 100 은
     * 1080² 에서 수 MB·인코딩 수백 ms 였다).
     */
    private fun squareImage(bytes: ByteArray, request: AlbumArtRequest): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) throw IOException("디코드 불가 이미지")
        if (AlbumArtRequest.canPassThrough(width, height, request.sizePx)) return bytes

        val options =
            BitmapFactory.Options().apply {
                inSampleSize = AlbumArtRequest.sampleSizeFor(maxOf(width, height), request.sizePx)
            }
        val decoded =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw IOException("디코드 실패")
        val squared = if (request.crop) centerCrop(decoded) else letterbox(decoded)
        val scaled =
            if (squared.width > request.sizePx) {
                Bitmap.createScaledBitmap(squared, request.sizePx, request.sizePx, true)
            } else {
                squared
            }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }.also {
            listOf(decoded, squared, scaled).distinct().forEach { bitmap -> bitmap.recycle() }
        }
    }

    /** 임시 파일에 끝까지 쓰고 fsync 한 뒤 rename → 다른 요청자가 반쯤 쓰인 파일을 받을 일이 없다(전원 차단 포함). */
    private fun writeAtomically(target: File, data: ByteArray) {
        val dir = target.parentFile ?: throw IOException("캐시 폴더 없음")
        dir.mkdirs()
        val tmp = File.createTempFile(target.name, ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (!tmp.renameTo(target) && target.length() <= 0L) throw IOException("rename 실패")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 전용 하위 폴더만 쓴다(cacheDir 루트에는 크래시 로그·위젯 아트 등 다른 파일이 있다). */
    private fun artDir(context: Context): File {
        cacheDir?.let { return it }
        return synchronized(AlbumArtContentProvider::class.java) {
            cacheDir ?: File(context.cacheDir, CACHE_DIR_NAME).also { dir ->
                dir.mkdirs()
                cacheDir = dir
                worker.execute { trimCache(dir) }
            }
        }
    }

    /** 프로세스마다 한 번: 남은 임시 파일 정리, 크기 상한을 넘으면 오래된 것부터 지운다. */
    private fun trimCache(dir: File) {
        try {
            val now = System.currentTimeMillis()
            val files = dir.listFiles() ?: return
            files
                .filter { it.name.endsWith(".tmp") && now - it.lastModified() > STALE_TMP_AGE_MS }
                .forEach { it.delete() }
            val art = files.filter { !it.name.endsWith(".tmp") && it.isFile }
            var total = art.sumOf { it.length() }
            if (total <= CACHE_MAX_BYTES) return
            for (file in art.sortedBy { it.lastModified() }) {
                if (total <= CACHE_TRIM_TO_BYTES) break
                val length = file.length()
                if (file.delete()) total -= length
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "캐시 정리 실패: ${e.message}")
        }
    }

    /** 작은 변 기준 정사각형으로 가운데를 잘라낸다 (ARTIST 카드 등). */
    private fun centerCrop(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w == h) return src
        val s = minOf(w, h)
        return Bitmap.createBitmap(src, (w - s) / 2, (h - s) / 2, s, s)
    }

    /** 큰 변 기준 정사각형 캔버스를 검은색으로 채우고 원본을 가운데 둔다(letterbox). */
    private fun letterbox(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w == h) return src
        val s = maxOf(w, h)
        val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(0xFF000000.toInt())
            drawBitmap(src, (s - w) / 2f, (s - h) / 2f, null)
        }
        return out
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?
    ) = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0

    override fun getType(uri: Uri): String? = null
}
