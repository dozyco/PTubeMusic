package com.metrolist.music.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {
    @Test
    fun `tags compare as decimals like the release history`() {
        val history = listOf("v0.15", "v0.151", "v0.16", "v0.161", "v0.17", "v0.171", "v0.172", "v0.18")
        history.zipWithNext().forEach { (older, newer) ->
            assertTrue("$newer > $older", ReleaseVersion.isNewer(newer, older.removePrefix("v")))
            assertFalse("$older < $newer", ReleaseVersion.isNewer(older, newer.removePrefix("v")))
        }
    }

    @Test
    fun `same release is not an update`() {
        assertFalse(ReleaseVersion.isNewer("v0.172", "0.172"))
        assertEquals(0, ReleaseVersion.compare("v0.17", "0.170"))
    }

    @Test
    fun `a development build sees any public release as newer`() {
        assertTrue(ReleaseVersion.isNewer("v0.172", ""))
        assertEquals("개발 빌드", ReleaseVersion.label(""))
        assertEquals("v0.172", ReleaseVersion.label("0.172"))
    }

    @Test
    fun `unparseable tags are never offered`() {
        assertFalse(ReleaseVersion.isNewer("nightly", "0.171"))
        assertNull(ReleaseVersion.parse("13.6.1"))
        assertNull(ReleaseVersion.parse("PTubeMusic.test.v0.172"))
    }
}
