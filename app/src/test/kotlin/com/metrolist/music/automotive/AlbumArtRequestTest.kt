package com.metrolist.music.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumArtRequestTest {

    @Test
    fun `request round-trips through content uri path segments`() {
        val request = AlbumArtRequest.create("https://yt3.googleusercontent.com/abc=w1080-h1080-p-l90-rw?x=1", 256, crop = true)!!
        val restored = AlbumArtRequest.fromPathSegments(request.pathSegments())
        assertEquals(request, restored)
        assertEquals(AlbumArtRequest.PATH_PREFIX, request.pathSegments().first())
        // base64url 이라 경로 조각 하나에 안전하게 들어간다
        assertTrue(request.pathSegments().last().matches(Regex("[A-Za-z0-9_-]+")))
    }

    @Test
    fun `only youtube image hosts are accepted`() {
        assertNull(AlbumArtRequest.create("https://example.com/a.jpg", 256, crop = false))
        assertNull(AlbumArtRequest.create("content://foo/bar", 256, crop = false))
        assertNull(AlbumArtRequest.create("https://googleusercontent.com.evil.net/a", 256, crop = false))
        val upgraded = AlbumArtRequest.create("http://i.ytimg.com/vi/abc/hqdefault.jpg", 256, crop = false)!!
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", upgraded.sourceUrl)
    }

    @Test
    fun `forged or malformed paths are rejected`() {
        val evil = AlbumArtRequest.encodeUrl("https://evil.example/x.png")
        val good = AlbumArtRequest.encodeUrl("https://lh3.googleusercontent.com/abc=w60-h60")
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a2", "0", "256", evil)))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a1", "0", "256", good)))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a2", "2", "256", good)))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a2", "0", "99999", good)))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a2", "0", "256", "%%%")))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("a2", "0", "256")))
        assertNull(AlbumArtRequest.fromPathSegments(listOf("abc=w544-h544-l90-rw")))
    }

    @Test
    fun `size is clamped`() {
        assertEquals(AlbumArtRequest.MAX_SIZE_PX, AlbumArtRequest.create("https://i.ytimg.com/vi/a/hqdefault.jpg", 5000, false)!!.sizePx)
        assertEquals(AlbumArtRequest.MIN_SIZE_PX, AlbumArtRequest.create("https://i.ytimg.com/vi/a/hqdefault.jpg", 1, false)!!.sizePx)
    }

    @Test
    fun `cache key is a stable hash that depends on url size and crop`() {
        val base = AlbumArtRequest("https://i.ytimg.com/vi/a/hqdefault.jpg", 256, false)
        assertEquals(64, base.cacheKey.length)
        assertEquals(base.cacheKey, base.copy().cacheKey)
        assertNotEquals(base.cacheKey, base.copy(sizePx = 512).cacheKey)
        assertNotEquals(base.cacheKey, base.copy(crop = true).cacheKey)
        assertNotEquals(base.cacheKey, base.copy(sourceUrl = "https://i.ytimg.com/vi/b/hqdefault.jpg").cacheKey)
    }

    @Test
    fun `fife urls get the requested square jpeg options whatever their original options`() {
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w256-h256-l90-rj",
            AlbumArtRequest.sizedUrl("https://lh3.googleusercontent.com/abc=w60-h60-l90-rj", 256, crop = false),
        )
        assertEquals(
            "https://yt3.googleusercontent.com/abc=w512-h512-p-l90-rj",
            AlbumArtRequest.sizedUrl("https://yt3.googleusercontent.com/abc=w1080-h1080-p-l90-rw", 512, crop = true),
        )
        assertEquals(
            "https://yt3.ggpht.com/abc=w256-h256-l90-rj",
            AlbumArtRequest.sizedUrl("https://yt3.ggpht.com/abc=s88-c-k-c0x00ffffff-no-rj", 256, crop = false),
        )
        assertEquals(
            "https://yt3.googleusercontent.com/abc=w256-h256-p-l90-rj",
            AlbumArtRequest.sizedUrl("https://yt3.googleusercontent.com/abc=w120-c-h120-k-c0x00ffffff-no-l90-rj", 256, crop = true),
        )
        assertEquals(
            "https://yt3.googleusercontent.com/ytc/AIdro_x=w256-h256-l90-rj?a=b",
            AlbumArtRequest.sizedUrl("https://yt3.googleusercontent.com/ytc/AIdro_x=s88-c-k?a=b", 256, crop = false),
        )
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w256-h256-l90-rj",
            AlbumArtRequest.sizedUrl("https://lh3.googleusercontent.com/abc", 256, crop = false),
        )
    }

    @Test
    fun `ytimg urls are not resized`() {
        val url = "https://i.ytimg.com/vi/abc/hqdefault.jpg?sqp=-oaymwE"
        assertEquals(url, AlbumArtRequest.sizedUrl(url, 256, crop = true))
    }

    @Test
    fun `candidate urls fall back from sized to original and from maxres to hq`() {
        val fife = AlbumArtRequest("https://lh3.googleusercontent.com/abc=w60-h60-l90-rj", 256, false)
        assertEquals(
            listOf("https://lh3.googleusercontent.com/abc=w256-h256-l90-rj", "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj"),
            fife.candidateUrls(),
        )
        val maxres = AlbumArtRequest("https://i.ytimg.com/vi/abc/maxresdefault.jpg", 512, false)
        assertEquals(
            listOf("https://i.ytimg.com/vi/abc/maxresdefault.jpg", "https://i.ytimg.com/vi/abc/hqdefault.jpg"),
            maxres.candidateUrls(),
        )
        val hq = AlbumArtRequest("https://i.ytimg.com/vi/abc/hqdefault.jpg", 512, false)
        assertEquals(listOf("https://i.ytimg.com/vi/abc/hqdefault.jpg"), hq.candidateUrls())
    }

    @Test
    fun `legacy paths are mapped back to plausible source urls`() {
        assertEquals(
            listOf("https://i.ytimg.com/vi/abc/hqdefault.jpg"),
            AlbumArtRequest.legacySourceCandidates("/vi:abc:hqdefault.jpg"),
        )
        assertEquals(
            listOf(
                "https://yt3.googleusercontent.com/abc=w544-h544-l90-rw",
                "https://lh3.googleusercontent.com/abc=w544-h544-l90-rw",
            ),
            AlbumArtRequest.legacySourceCandidates("/abc=w544-h544-l90-rw"),
        )
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates("/..:etc:passwd"))
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates("/plainname"))
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates(""))
        // 경로가 루트뿐이면(File(cacheDir, "") == cacheDir) 아무것도 열지 않는다
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates("/"))
    }

    @Test
    fun `legacy uri path must be decoded before mapping`() {
        // 실제 차량이 들고 있는 예전 URI 는 ':' '=' 가 인코딩돼 있다 → provider 는 uri.path(디코드)를 넘겨야 한다
        val vi = java.net.URI("content://com.metrolist.music.debug.albumart/vi%3Aabc%3Amaxresdefault.jpg").path
        assertEquals(listOf("https://i.ytimg.com/vi/abc/maxresdefault.jpg"), AlbumArtRequest.legacySourceCandidates(vi))
        val fife = java.net.URI("content://com.metrolist.music.debug.albumart/abc%3Dw1080-h1080-l90-rw").path
        assertEquals(
            listOf("https://yt3.googleusercontent.com/abc=w1080-h1080-l90-rw", "https://lh3.googleusercontent.com/abc=w1080-h1080-l90-rw"),
            AlbumArtRequest.legacySourceCandidates(fife),
        )
        // 인코딩된 그대로 넘기면 아무 후보도 못 찾는다(이전 버그)
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates("/vi%3Aabc%3Amaxresdefault.jpg"))
        // 디코드 후 '..' 은 여전히 거부
        assertEquals(emptyList<String>(), AlbumArtRequest.legacySourceCandidates(java.net.URI("content://a/vi%3A..%2F..%2Fx").path))
    }

    @Test
    fun `failure ttl depends on whether the http error is permanent`() {
        listOf(400, 403, 404, 410).forEach { assertEquals(5 * 60_000L, AlbumArtRequest.negativeTtlMs(it)) }
        listOf(500, 502, 503).forEach { assertEquals(20_000L, AlbumArtRequest.negativeTtlMs(it)) }
        assertEquals(60_000L, AlbumArtRequest.negativeTtlMs(429))
        assertEquals(20_000L, AlbumArtRequest.negativeTtlMs(null))
        assertTrue(AlbumArtRequest.shouldTryNextCandidate(404))
        assertEquals(false, AlbumArtRequest.shouldTryNextCandidate(429))
    }

    @Test
    fun `cache key follows the sized url so differently sized sources share one file`() {
        val small = AlbumArtRequest.create("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj", 256, false)!!
        val big = AlbumArtRequest.create("https://lh3.googleusercontent.com/abc=w1080-h1080-p-l90-rw", 256, false)!!
        assertEquals(small.cacheKey, big.cacheKey)
        // 크기·크롭이 다르면 출력이 다르다
        assertNotEquals(small.cacheKey, small.copy(sizePx = 512).cacheKey)
        assertNotEquals(small.cacheKey, small.copy(crop = true).cacheKey)
        // i.ytimg 는 고정 변형이라 원본이 다르면 다른 파일, 같은 원본이라도 크기가 다르면 다른 키
        val hq = AlbumArtRequest("https://i.ytimg.com/vi/a/hqdefault.jpg", 256, false)
        val mq = AlbumArtRequest("https://i.ytimg.com/vi/a/mqdefault.jpg", 256, false)
        assertNotEquals(hq.cacheKey, mq.cacheKey)
        assertNotEquals(hq.cacheKey, hq.copy(sizePx = 512).cacheKey)
        // 호스트가 다르면(lh3/yt3) 정규화하지 않는다
        val yt3 = AlbumArtRequest.create("https://yt3.googleusercontent.com/abc=w120-h120-l90-rj", 256, false)!!
        assertNotEquals(small.cacheKey, yt3.cacheKey)
    }

    @Test
    fun `sample size keeps at least the target size`() {
        assertEquals(1, AlbumArtRequest.sampleSizeFor(480, 512))
        assertEquals(1, AlbumArtRequest.sampleSizeFor(480, 256))
        assertEquals(4, AlbumArtRequest.sampleSizeFor(1080, 256))
        assertEquals(2, AlbumArtRequest.sampleSizeFor(1280, 512))
    }

    @Test
    fun `only reasonably sized squares pass through without re-encoding`() {
        assertTrue(AlbumArtRequest.canPassThrough(256, 256, 256))
        assertTrue(AlbumArtRequest.canPassThrough(512, 512, 256))
        assertEquals(false, AlbumArtRequest.canPassThrough(1080, 1080, 256))
        assertEquals(false, AlbumArtRequest.canPassThrough(480, 360, 512))
        assertEquals(false, AlbumArtRequest.canPassThrough(0, 0, 256))
    }
}
