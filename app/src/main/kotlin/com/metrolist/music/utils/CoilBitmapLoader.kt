/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import coil3.imageLoader
import coil3.network.HttpException
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import timber.log.Timber
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Media3 세션(알림·레거시 세션 아트)용 비트맵 로더. 실패하면 future 를 실패시킨다 — 예전처럼 빈 64x64 비트맵을
 * '성공'으로 돌려주면 세션 메타데이터에 투명 아트가 실려 URI 아트 대신 빈 아트가 보일 수 있다.
 */
@OptIn(UnstableApi::class)
class CoilBitmapLoader(
    private val context: Context,
    private val scope: CoroutineScope,
) : BitmapLoader {
    // 세션이 어차피 이 크기로 줄이므로(SizeLimitedBitmapLoader) 디코드부터 이 크기로 한다(1080² 원본 디코드 방지).
    private val bitmapDimensionLimit: Int by lazy { MediaSession.getBitmapDimensionLimit(context) }

    override fun supportsMimeType(mimeType: String): Boolean = mimeType.startsWith("image/")

    private fun Bitmap.createIndependentCopy(): Bitmap {
        if (isRecycled) throw IOException("Recycled bitmap")
        val copy = createBitmap(width, height)
        android.graphics.Canvas(copy).drawBitmap(this, 0f, 0f, null)
        return copy
    }

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
        scope.future(Dispatchers.IO) {
            val bitmap =
                BitmapFactory.decodeByteArray(data, 0, data.size)
                    ?: throw IOException("Failed to decode bitmap data")
            bitmap.createIndependentCopy()
        }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
        scope.future(Dispatchers.IO) {
            // 일시적 네트워크 오류는 짧은 백오프로 몇 번 재시도한다. 4xx·파일 없음(provider 실패)은 다시 해도
            // 같은 결과라 바로 실패시킨다.
            var lastError: Throwable? = null
            for (attempt in 0 until MAX_ATTEMPTS) {
                try {
                    val request =
                        ImageRequest
                            .Builder(context)
                            .data(uri)
                            .size(bitmapDimensionLimit)
                            .allowHardware(false)
                            .build()

                    when (val result = context.imageLoader.execute(request)) {
                        is SuccessResult -> return@future result.image.toBitmap().createIndependentCopy()
                        is ErrorResult -> {
                            lastError = result.throwable
                            if (!isRetryable(result.throwable)) break
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
                if (attempt < MAX_ATTEMPTS - 1) {
                    Timber.tag(TAG).d("Artwork load failed (attempt ${attempt + 1}/$MAX_ATTEMPTS), retrying: $uri")
                    delay(RETRY_BASE_DELAY_MS * (attempt + 1))
                }
            }
            Timber.tag(TAG).w(lastError, "Artwork load failed: $uri")
            throw IOException("Artwork load failed: $uri", lastError)
        }

    private fun isRetryable(error: Throwable): Boolean =
        when (error) {
            is HttpException -> error.response.code !in 400..499
            is FileNotFoundException -> false
            else -> true
        }

    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        metadata.artworkData?.let { return decodeBitmap(it) }
        // 앱 안에서는 https 원본을 Coil(디스크 캐시·연결 풀)로 직접 받는다. content:// 로 가면 차량 미디어센터와
        // 같은 provider 파일을 두고 경쟁하고, 앱 화면이 이미 받아 둔 Coil 캐시도 못 쓴다.
        val httpsArtwork =
            metadata.extras
                ?.getString("artwork_uri")
                ?.takeIf { it.startsWith("https://") }
                ?.toUri()
        val artworkUri = httpsArtwork ?: metadata.artworkUri ?: return null
        return loadBitmap(artworkUri)
    }

    companion object {
        private const val TAG = "CoilBitmapLoader"
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_BASE_DELAY_MS = 400L
    }
}
