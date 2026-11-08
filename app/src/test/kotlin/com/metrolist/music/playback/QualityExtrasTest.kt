package com.metrolist.music.playback

import android.os.Bundle
import com.metrolist.music.db.entities.FormatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class QualityExtrasTest {
    @Test
    fun codecName_mapsYouTubeCodecs() {
        assertEquals("AAC", QualityExtras.codecName("mp4a.40.2"))
        assertEquals("AAC", QualityExtras.codecName("mp4a.40.5"))
        assertEquals("Opus", QualityExtras.codecName("opus"))
        assertEquals("Opus", QualityExtras.codecName("\"opus\""))
        assertEquals("FLAC", QualityExtras.codecName("flac"))
        assertEquals("ec-3", QualityExtras.codecName("ec-3"))
        assertNull(QualityExtras.codecName(" "))
    }

    @Test
    fun codecName_muxedFormatUsesAudioCodecOnly() {
        assertEquals("AAC", QualityExtras.codecName("avc1.42001E, mp4a.40.2"))
        assertNull(QualityExtras.codecName("avc1.42001E, vp9"))
    }

    @Test
    fun from_muxedFormatDropsCombinedBitrate() {
        val quality =
            PlaybackQuality.from(
                format(bitrate = 512_000, sampleRate = 44100).copy(mimeType = "video/mp4", codecs = "avc1.42001E, mp4a.40.2"),
            )

        assertEquals("AAC", quality.codec)
        assertNull(quality.bitrateKbps)
        assertEquals(44100, quality.sampleRateHz)
    }

    @Test
    fun from_dropsUnknownBitrateAndSampleRate() {
        val quality = PlaybackQuality.from(format(bitrate = 0, sampleRate = null))

        assertNull(quality.bitrateKbps)
        assertNull(quality.sampleRateHz)
        assertEquals("Opus", quality.codec)
    }

    @Test
    fun merge_writesPLogKeysWithAgreedTypes() {
        val extras = QualityExtras.merge(Bundle(), PlaybackQuality.from(format()), nowMs = 1234L)

        assertEquals("abc123", extras.getString(QualityExtras.KEY_MEDIA_ID))
        assertEquals("Opus", extras.getString(QualityExtras.KEY_CODEC))
        assertEquals(256, extras.getInt(QualityExtras.KEY_BITRATE_KBPS))
        assertEquals(48000, extras.getInt(QualityExtras.KEY_SAMPLE_RATE_HZ))
        assertEquals(774, extras.getInt(QualityExtras.KEY_ITAG))
        assertEquals(1234L, extras.getLong(QualityExtras.KEY_UPDATED_AT))
    }

    @Test
    fun merge_omitsUnknownValues() {
        val extras = QualityExtras.merge(Bundle(), PlaybackQuality.from(format(bitrate = 0, sampleRate = null)), nowMs = 1L)

        assertFalse(extras.containsKey(QualityExtras.KEY_BITRATE_KBPS))
        assertFalse(extras.containsKey(QualityExtras.KEY_SAMPLE_RATE_HZ))
        assertTrue(extras.containsKey(QualityExtras.KEY_CODEC))
    }

    @Test
    fun merge_nullClearsOnlyQualityKeys() {
        val base =
            Bundle().apply {
                putString("other.key", "keep")
                putString(QualityExtras.KEY_MEDIA_ID, "old")
                putString(QualityExtras.KEY_CODEC, "AAC")
                putInt(QualityExtras.KEY_BITRATE_KBPS, 128)
            }

        val extras = QualityExtras.merge(base, null, nowMs = 1L)

        assertEquals("keep", extras.getString("other.key"))
        assertEquals(setOf("other.key"), extras.keySet())
        assertEquals("old", base.getString(QualityExtras.KEY_MEDIA_ID))
    }

    @Test
    fun merge_replacesPreviousSongValues() {
        val old = QualityExtras.merge(Bundle(), PlaybackQuality.from(format(id = "old", bitrate = 128_000)), nowMs = 1L)

        val extras = QualityExtras.merge(old, PlaybackQuality.from(format(id = "new", sampleRate = null)), nowMs = 2L)

        assertEquals("new", extras.getString(QualityExtras.KEY_MEDIA_ID))
        assertEquals(256, extras.getInt(QualityExtras.KEY_BITRATE_KBPS))
        assertFalse(extras.containsKey(QualityExtras.KEY_SAMPLE_RATE_HZ))
    }

    private fun format(
        id: String = "abc123",
        bitrate: Int = 256_000,
        sampleRate: Int? = 48000,
    ) = FormatEntity(
        id = id,
        itag = 774,
        mimeType = "audio/webm",
        codecs = "opus",
        bitrate = bitrate,
        sampleRate = sampleRate,
        contentLength = 1L,
        loudnessDb = null,
        playbackUrl = null,
    )
}
