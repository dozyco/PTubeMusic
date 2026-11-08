package com.metrolist.innertube

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class PipePipeApiGuardTest {
    private var now = 1_000_000L
    private val messages = mutableListOf<String>()

    @Before
    fun setUp() {
        PipePipeApiGuard.resetForTest()
        PipePipeApiGuard.clock = { now }
        PipePipeApiGuard.onStateChange = { messages += it }
    }

    @After
    fun tearDown() {
        PipePipeApiGuard.resetForTest()
        PipePipeApiGuard.hangTarget = "192.0.2.1"
    }

    @Test
    fun `skips only after consecutive failures and for thirty minutes`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD - 1) { PipePipeApiGuard.onFailure("timeout") }
        assertFalse(PipePipeApiGuard.isSkipping())

        PipePipeApiGuard.onFailure("timeout")
        assertTrue(PipePipeApiGuard.isSkipping())
        assertEquals(1, messages.size)

        now += PipePipeApiGuard.SKIP_MS - 1
        assertTrue(PipePipeApiGuard.isSkipping())
        now += 1
        assertFalse(PipePipeApiGuard.isSkipping())
    }

    @Test
    fun `a success in between resets the count`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD - 1) { PipePipeApiGuard.onFailure("timeout") }
        PipePipeApiGuard.onSuccess()
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD - 1) { PipePipeApiGuard.onFailure("timeout") }

        assertFalse(PipePipeApiGuard.isSkipping())
        assertTrue(messages.isEmpty())
    }

    @Test
    fun `first failure after the skip window skips again and a success recovers`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) { PipePipeApiGuard.onFailure("timeout") }
        now += PipePipeApiGuard.SKIP_MS

        PipePipeApiGuard.onFailure("timeout")
        assertTrue(PipePipeApiGuard.isSkipping())

        now += PipePipeApiGuard.SKIP_MS
        PipePipeApiGuard.onSuccess()
        assertFalse(PipePipeApiGuard.isSkipping())
        assertEquals(3, messages.size)
        assertTrue(messages.last().contains("복구"))
    }

    @Test
    fun `stays distrusted after the window until a probe succeeds`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) { PipePipeApiGuard.onFailure("timeout") }
        assertTrue(PipePipeApiGuard.isDistrusted())
        assertFalse("no probe while skipping", PipePipeApiGuard.claimProbe())

        now += PipePipeApiGuard.SKIP_MS
        assertFalse(PipePipeApiGuard.isSkipping())
        assertTrue("songs keep using cipher until the server is confirmed", PipePipeApiGuard.isDistrusted())
        assertTrue(PipePipeApiGuard.claimProbe())
        assertFalse("only one probe at a time", PipePipeApiGuard.claimProbe())

        PipePipeApiGuard.onSuccess(decodeVerified = false)
        PipePipeApiGuard.endProbe()
        assertFalse(PipePipeApiGuard.isDistrusted())
        assertTrue(PipePipeApiGuard.isOnTrial())
        assertFalse(PipePipeApiGuard.claimProbe())

        PipePipeApiGuard.onSuccess(decodeVerified = true)
        assertFalse(PipePipeApiGuard.isOnTrial())
        assertTrue(messages.last().contains("복구"))
    }

    @Test
    fun `a decode failure during the trial skips again at once`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) { PipePipeApiGuard.onFailure("timeout") }
        now += PipePipeApiGuard.SKIP_MS
        PipePipeApiGuard.onSuccess(decodeVerified = false)
        // 시험 곡이 STS 를 다시 받아도(성공) 시험 상태는 그대로다
        PipePipeApiGuard.onSuccess(decodeVerified = false)
        assertTrue(PipePipeApiGuard.isOnTrial())

        PipePipeApiGuard.onFailure("HTTP 503")
        assertTrue(PipePipeApiGuard.isSkipping())
        assertTrue(PipePipeApiGuard.isDistrusted())
        assertFalse(PipePipeApiGuard.isOnTrial())
    }

    @Test
    fun `a metadata success alone does not clear decode failures`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD - 1) { PipePipeApiGuard.onFailure("timeout") }
        PipePipeApiGuard.onSuccess(decodeVerified = false)
        PipePipeApiGuard.onFailure("timeout")

        assertTrue(PipePipeApiGuard.isSkipping())
    }

    @Test
    fun `a failed probe skips again and allows the next probe after that window`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) { PipePipeApiGuard.onFailure("timeout") }
        now += PipePipeApiGuard.SKIP_MS
        assertTrue(PipePipeApiGuard.claimProbe())

        PipePipeApiGuard.onFailure("timeout")
        PipePipeApiGuard.endProbe()
        assertTrue(PipePipeApiGuard.isSkipping())
        assertFalse(PipePipeApiGuard.claimProbe())

        now += PipePipeApiGuard.SKIP_MS
        assertTrue(PipePipeApiGuard.claimProbe())
    }

    @Test
    fun `debug skip time shortens the window`() {
        PipePipeApiGuard.debugSkipMs = { 60_000L }
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) { PipePipeApiGuard.onFailure("timeout") }

        now += 60_000L
        assertFalse(PipePipeApiGuard.isSkipping())
        assertTrue(messages.single().contains("1분"))
    }

    @Test
    fun `a stalled dns lookup gives up within the timeout`() {
        PipePipeApiGuard.clock = System::currentTimeMillis
        val stalledDns = Dns { Thread.sleep(10_000L); Dns.SYSTEM.lookup(it) }
        val api = PipePipeApiClient(OkHttpClient(), stalledDns)
        val request = Request.Builder().url(PipePipeApiGuard.PROBE_URL).build()

        val elapsed = timeFailure { api.execute(request) }

        assertTrue("dns waited ${elapsed}ms", elapsed in 2_500L..5_000L)
    }

    @Test
    fun `late failures of calls already in flight report the skip once`() {
        repeat(PipePipeApiGuard.FAILURE_THRESHOLD + 2) { PipePipeApiGuard.onFailure("timeout") }

        assertEquals(1, messages.size)
    }

    @Test
    fun `a hanging decoder server gives up within the timeout and then is skipped without waiting`() {
        PipePipeApiGuard.clock = System::currentTimeMillis
        val sockets = mutableListOf<Socket>()
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            // 연결만 받고 아무것도 보내지 않는다(TLS 응답 없음) — 매달린 서버
            val acceptor =
                Thread {
                    runCatching { while (true) synchronized(sockets) { sockets += server.accept() } }
                }.apply {
                    isDaemon = true
                    start()
                }
            PipePipeApiGuard.hangTarget = "127.0.0.1:${server.localPort}"
            PipePipeApiGuard.debugFault = { "hang" }
            val api = PipePipeApiClient(OkHttpClient())
            val request = Request.Builder().url("https://${PipePipeApiGuard.HOST}/decoder/latest-player").build()

            repeat(PipePipeApiGuard.FAILURE_THRESHOLD) {
                val elapsed = timeFailure { api.execute(request) }
                assertTrue("call waited ${elapsed}ms", elapsed in 2_500L..6_000L)
            }
            assertTrue(PipePipeApiGuard.isSkipping())

            val skipped = timeFailure { api.execute(request) }
            assertTrue("skipped call waited ${skipped}ms", skipped < 500L)

            acceptor.interrupt()
        }
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }

    @Test
    fun `an error fault fails at once and counts`() {
        PipePipeApiGuard.debugFault = { "error" }
        val api = PipePipeApiClient(OkHttpClient())
        val request = Request.Builder().url("https://${PipePipeApiGuard.HOST}/decoder/decode?player=x&n=y").build()

        repeat(PipePipeApiGuard.FAILURE_THRESHOLD) {
            val elapsed = timeFailure { api.execute(request) }
            assertTrue(elapsed < 500L)
        }
        assertTrue(PipePipeApiGuard.isSkipping())
    }

    private fun timeFailure(block: () -> Unit): Long {
        val start = System.nanoTime()
        try {
            block()
            fail("expected an IOException")
        } catch (_: IOException) {
        }
        return (System.nanoTime() - start) / 1_000_000
    }
}
