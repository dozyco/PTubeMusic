package com.metrolist.music.ui.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class YouTubeUtilsTest {

    @Test
    fun `lh3 googleusercontent is rewritten to the requested size`() {
        val url = "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj"
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w544-h544-p-l90-rw",
            url.resize(544, 544),
        )
    }

    @Test
    fun `yt3 googleusercontent is rewritten too (YouTube migrated host - fixes the blurry player)`() {
        // YT moved album art to yt3.googleusercontent.com and serves a ~60px thumbnail; without
        // matching this host, resize() would no-op and the player upscales the 60px image → blur.
        val url = "https://yt3.googleusercontent.com/_zDuDZFnSKmuQwDX=w60-h60-l90-rj"
        assertEquals(
            "https://yt3.googleusercontent.com/_zDuDZFnSKmuQwDX=w544-h544-p-l90-rw",
            url.resize(544, 544),
        )
    }

    @Test
    fun `already resized url is rewritten idempotently`() {
        val url = "https://yt3.googleusercontent.com/abc=w1080-h1080-p-l90-rw"
        assertEquals("https://yt3.googleusercontent.com/abc=w1080-h1080-p-l90-rw", url.resize(1080, 1080))
    }

    @Test
    fun `i_ytimg url keeps the thumbnail variant provided by YouTube`() {
        // maxresdefault is optional and returns 404 for videos that do not publish one.
        val url = "https://i.ytimg.com/vi/jNQXAC9IVRw/hqdefault.jpg?sqp=-oaymwE"
        assertEquals(url, url.resize(1080, 1080))
        val maxres = "https://i.ytimg.com/vi/jNQXAC9IVRw/maxresdefault.jpg"
        assertEquals(maxres, maxres.resize(144, 144))
    }

    @Test
    fun `null dimensions return the url unchanged`() {
        val url = "https://yt3.googleusercontent.com/abc=w60-h60-l90-rj"
        assertEquals(url, url.resize())
    }

    @Test
    fun `single width on the stored 1080 square url keeps a non-zero height (h0 regression)`() {
        // DB 의 곡 썸네일은 resize(1080, 1080) 로 저장된다. 라이브러리 재생목록 커버는 폭만 넘겨서
        // 예전 정수 나눗셈이 '=w144-h0-p-…' 를 만들었고 CDN 이 HTTP 400 으로 거부했다.
        val stored = "https://yt3.googleusercontent.com/X=w1080-h1080-p-l90-rw"
        assertEquals("https://yt3.googleusercontent.com/X=w144-h144-p-l90-rw", stored.resize(144))
        assertEquals("https://yt3.googleusercontent.com/X=w72-h72-p-l90-rw", stored.resize(72))
        val remote = "https://lh3.googleusercontent.com/X=w544-h544-l90-rj"
        assertEquals("https://lh3.googleusercontent.com/X=w144-h144-p-l90-rw", remote.resize(144))
    }

    @Test
    fun `no requested size ever produces a zero dimension`() {
        val stored = "https://lh3.googleusercontent.com/X=w1080-h1080-p-l90-rw"
        for (px in 1..1200) {
            val resized = stored.resize(px)
            assertFalse(resized, resized.contains("-h0-") || resized.contains("=w0-"))
            val byHeight = stored.resize(height = px)
            assertFalse(byHeight, byHeight.contains("-h0-") || byHeight.contains("=w0-"))
        }
    }

    @Test
    fun `single dimension preserves googleusercontent aspect ratio`() {
        val url = "https://lh3.googleusercontent.com/abc=w120-h60-l90-rj"
        assertEquals("https://lh3.googleusercontent.com/abc=w300-h150-p-l90-rw", url.resize(width = 300))
        assertEquals("https://lh3.googleusercontent.com/abc=w60-h30-p-l90-rw", url.resize(height = 30))
    }

    @Test
    fun `zero original dimensions fall back to a square instead of crashing`() {
        val url = "https://lh3.googleusercontent.com/abc=w0-h0-l90-rj"
        assertEquals("https://lh3.googleusercontent.com/abc=w72-h72-p-l90-rw", url.resize(72))
    }

    @Test
    fun `googleusercontent resize preserves query parameters`() {
        val url = "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj?token=a=b"
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w544-h544-p-l90-rw?token=a=b",
            url.resize(544, 544),
        )
    }

    @Test
    fun `ggpht avatar uses w-h-p format when both dimensions requested`() {
        val url = "https://yt3.ggpht.com/abc=s88"
        assertEquals("https://yt3.ggpht.com/abc=w544-h544-p-l90-rj", url.resize(544, 544))
    }

    @Test
    fun `ggpht avatar in the real YouTube shape is rewritten`() {
        val url = "https://yt3.ggpht.com/abc=s88-c-k-c0x00ffffff-no-rj"
        assertEquals("https://yt3.ggpht.com/abc=w544-h544-p-l90-rj", url.resize(544, 544))
    }

    @Test
    fun `ggpht single dimension replaces the size instead of appending`() {
        // 예전 코드는 '=s88-s240' 처럼 이어 붙였다.
        assertEquals("https://yt3.ggpht.com/abc=s240", "https://yt3.ggpht.com/abc=s88".resize(240))
    }

    @Test
    fun `ggpht resize preserves query parameters`() {
        val url = "https://yt3.ggpht.com/abc=s88?token=a=b"
        assertEquals("https://yt3.ggpht.com/abc=w544-h544-p-l90-rj?token=a=b", url.resize(544, 544))
    }

    @Test
    fun `ggpht query without resize suffix remains unchanged`() {
        val url = "https://yt3.ggpht.com/abc?token=a=b"
        assertEquals(url, url.resize(544, 544))
    }

    @Test
    fun `other hosts are left alone`() {
        val url = "https://example.com/abc=w120-h120-l90-rj"
        assertEquals(url, url.resize(544, 544))
    }

    @Test
    fun `thumbnail bucket covers the displayed size`() {
        assertEquals(120, thumbnailBucketPx(1))
        assertEquals(120, thumbnailBucketPx(72)) // 48dp × 1.5 (차량 목록 행)
        assertEquals(120, thumbnailBucketPx(120))
        assertEquals(226, thumbnailBucketPx(121))
        assertEquals(226, thumbnailBucketPx(192)) // 128dp × 1.5 (차량 그리드)
        assertEquals(544, thumbnailBucketPx(384))
        assertEquals(1080, thumbnailBucketPx(545))
        assertEquals(1080, thumbnailBucketPx(4000))
    }
}
