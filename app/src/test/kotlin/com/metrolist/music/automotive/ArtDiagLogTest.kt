package com.metrolist.music.automotive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtDiagLogTest {

    @Test
    fun `report has the thumbnail section with counters`() {
        val log = ArtDiagLog(wallClock = { 0L })
        log.recordCoilSuccess(ArtDiagLog.CoilSource.NETWORK)
        log.recordCoilSuccess(ArtDiagLog.CoilSource.MEMORY)
        log.recordCoilCancel()
        log.recordOpen(ArtDiagLog.OpenKind.HIT, elapsedMs = 2, bytes = 0, fallbackUsed = false)
        log.recordOpen(ArtDiagLog.OpenKind.DOWNLOADED, elapsedMs = 400, bytes = 20 * 1024, fallbackUsed = true)
        log.recordOpen(ArtDiagLog.OpenKind.DOWNLOADED, elapsedMs = 200, bytes = 10 * 1024, fallbackUsed = false)

        val report = log.render()

        assertTrue(report, report.startsWith("[썸네일]\n"))
        assertTrue(report, report.contains("성공 2 (네트워크 1 · 디스크 0 · 메모리 1), 실패 0, 취소 1"))
        assertTrue(report, report.contains("요청 3 — 캐시 1, 새로 받음 2"))
        assertTrue(report, report.contains("대체 주소 사용 1"))
        assertTrue(report, report.contains("평균 300ms, 최대 400ms, 평균 15KB"))
        assertTrue(report, report.contains("(없음)"))
    }

    @Test
    fun `only the most recent failures are kept, newest first`() {
        val log = ArtDiagLog(capacity = 3, wallClock = { 0L })
        for (i in 1..5) {
            log.recordCoilFailure("https://lh3.googleusercontent.com/x=w144-h0-p-l90-rw", "HTTP 400", elapsedMs = i.toLong())
        }
        log.recordOpenFailure("https://i.ytimg.com/vi/a/maxresdefault.jpg", 512, "HTTP 404", 90)

        val recent = log.recentFailures()
        assertEquals(3, recent.size)
        assertTrue(recent.last(), recent.last().contains("미디어센터 i.ytimg.com 512px HTTP 404 90ms"))
        assertTrue(recent.first(), recent.first().contains("앱 lh3.googleusercontent.com 144x0 HTTP 400 4ms"))

        val report = log.render()
        assertTrue(report.indexOf("HTTP 404") < report.indexOf("HTTP 400"))
        assertTrue(report, report.contains("실패 5"))
    }

    @Test
    fun `size labels and hosts are read from the url`() {
        assertEquals("144x144", ArtDiagLog.sizeLabelOf("https://yt3.googleusercontent.com/a=w144-h144-p-l90-rw"))
        assertEquals("s88", ArtDiagLog.sizeLabelOf("https://yt3.ggpht.com/a=s88-c-k"))
        assertEquals("hqdefault", ArtDiagLog.sizeLabelOf("https://i.ytimg.com/vi/a/hqdefault.jpg?sqp=x"))
        assertEquals("-", ArtDiagLog.sizeLabelOf("content://x.albumart/a2/0/256/abc"))
        assertEquals("yt3.ggpht.com", ArtDiagLog.hostOf("https://yt3.ggpht.com/a=s88"))
        assertEquals("x.albumart", ArtDiagLog.hostOf("content://x.albumart/a2/0/256/abc"))
    }
}
