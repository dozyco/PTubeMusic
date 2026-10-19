/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * AudioTrack 재생 파라미터(배속)를 켜 두면 Media3 는 최대 배속 8.0 을 감당하려고 AudioTrack 버퍼를 1배속 기준의
 * 8배(~3.08초)로 잡는다. Android 12 AudioTrack 은 버퍼가 다 차야 소리를 내므로 곡 시작·스킵·복구 때마다 3초 분량을
 * 먼저 받아야 하고, 정규화 게인도 그만큼 늦게 들린다. 배속 상한을 [MAX_SPEED_FOR_BUFFER](2배)로 잡아 버퍼를
 * ~0.77초로 줄인다. 배속 기능은 그대로 동작한다(2배 넘는 배속에서만 버퍼 여유가 줄어든다).
 */
@OptIn(UnstableApi::class)
internal object CappedSpeedAudioTrackBufferSizeProvider : DefaultAudioSink.AudioTrackBufferSizeProvider {
    const val MAX_SPEED_FOR_BUFFER = 2.0

    override fun getBufferSizeInBytes(
        minBufferSizeInBytes: Int,
        encoding: Int,
        outputMode: Int,
        pcmFrameSize: Int,
        sampleRate: Int,
        bitrate: Int,
        maxAudioTrackPlaybackSpeed: Double,
    ): Int =
        DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(
            minBufferSizeInBytes,
            encoding,
            outputMode,
            pcmFrameSize,
            sampleRate,
            bitrate,
            cappedSpeed(maxAudioTrackPlaybackSpeed),
        )

    fun cappedSpeed(maxAudioTrackPlaybackSpeed: Double): Double = maxAudioTrackPlaybackSpeed.coerceAtMost(MAX_SPEED_FOR_BUFFER)
}
