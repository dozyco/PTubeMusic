/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.os.Bundle
import com.metrolist.music.db.entities.FormatEntity

/** 지금 곡의 음질 — P.Log 재생 화면의 "Opus 256 kbps · 48 kHz" 한 줄. 모르는 값은 null 이고 키를 넣지 않는다. */
internal data class PlaybackQuality(
    val mediaId: String,
    val codec: String?,
    val bitrateKbps: Int?,
    val sampleRateHz: Int?,
    val itag: Int,
) {
    companion object {
        fun from(format: FormatEntity): PlaybackQuality =
            PlaybackQuality(
                mediaId = format.id,
                codec = QualityExtras.codecName(format.codecs),
                // 합본(영상+음성) 폴백 포맷의 bitrate 는 영상까지 합친 값이라 음질로 내보내지 않는다
                bitrateKbps = (format.bitrate / 1000).takeIf { it > 0 && !format.mimeType.startsWith("video/") },
                sampleRateHz = format.sampleRate?.takeIf { it > 0 },
                itag = format.itag,
            )
    }
}

/**
 * P.Log(com.p4log.car)가 플랫폼 MediaController.getExtras() 로 읽는 세션 extras 의 음질 키.
 * 키 이름·타입은 P.Log 와의 약속(p4log docs/wip/HANDOFF_PTUBE_QUALITY.md)이라 바꾸면 P.Log 줄이 사라진다.
 * P.Log 는 mediaId 가 지금 곡과 다르면 무시하고, 코덱·kbps 가 둘 다 없으면 줄을 숨긴다.
 */
internal object QualityExtras {
    const val KEY_MEDIA_ID = "com.p4log.quality.mediaId"
    const val KEY_CODEC = "com.p4log.quality.codec"
    const val KEY_BITRATE_KBPS = "com.p4log.quality.bitrateKbps"
    const val KEY_SAMPLE_RATE_HZ = "com.p4log.quality.sampleRateHz"
    const val KEY_ITAG = "com.p4log.quality.itag"
    const val KEY_UPDATED_AT = "com.p4log.quality.updatedAt"

    private val KEYS =
        listOf(KEY_MEDIA_ID, KEY_CODEC, KEY_BITRATE_KBPS, KEY_SAMPLE_RATE_HZ, KEY_ITAG, KEY_UPDATED_AT)

    /**
     * FormatEntity.codecs("mp4a.40.2", "opus")를 사람이 읽는 이름으로. 비어 있으면 null, 모르는 코덱은 원문.
     * 합본 포맷("avc1.42001E, mp4a.40.2")은 음성 코덱만 보고, 음성 코덱을 못 찾으면 null 이다.
     */
    fun codecName(codecs: String): String? {
        val parts =
            codecs
                .trim()
                .removeSurrounding("\"")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        val codec = parts.firstOrNull(::isAudioCodec) ?: parts.singleOrNull() ?: return null
        return when {
            codec.startsWith("mp4a.40", ignoreCase = true) -> "AAC"
            codec.contains("opus", ignoreCase = true) -> "Opus"
            codec.contains("flac", ignoreCase = true) -> "FLAC"
            else -> codec
        }
    }

    private fun isAudioCodec(codec: String): Boolean =
        AUDIO_CODEC_PREFIXES.any { codec.startsWith(it, ignoreCase = true) }

    private val AUDIO_CODEC_PREFIXES = listOf("mp4a", "opus", "flac", "vorbis", "ac-3", "ec-3", "alac")

    /** [base] 를 복사해 음질 키만 지우고 [quality] 가 있으면 다시 채운다. 다른 용도의 키는 건드리지 않는다. */
    fun merge(
        base: Bundle,
        quality: PlaybackQuality?,
        nowMs: Long,
    ): Bundle =
        Bundle(base).apply {
            KEYS.forEach(::remove)
            if (quality == null) return@apply
            putString(KEY_MEDIA_ID, quality.mediaId)
            quality.codec?.let { putString(KEY_CODEC, it) }
            quality.bitrateKbps?.let { putInt(KEY_BITRATE_KBPS, it) }
            quality.sampleRateHz?.let { putInt(KEY_SAMPLE_RATE_HZ, it) }
            putInt(KEY_ITAG, quality.itag)
            putLong(KEY_UPDATED_AT, nowMs)
        }
}
