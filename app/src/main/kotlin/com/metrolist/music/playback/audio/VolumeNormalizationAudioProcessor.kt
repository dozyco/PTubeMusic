package com.metrolist.music.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.music.automotive.AudioDiag
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tanh

@UnstableApi
@Suppress("DEPRECATION")
class VolumeNormalizationAudioProcessor : AudioProcessor {

    private var sampleRate = 0
    private var channelCount = 0
    private var encoding = C.ENCODING_INVALID
    private var bytesPerSample = 0
    private var isActive = false

    @Volatile
    var enabled = false
        set(value) {
            if (field != value) {
                field = value
                Timber.tag(TAG).d("Normalization processor enabled: $value")
            }
        }

    // 재사용하는 출력 버퍼. getOutput() 이 outputBuffer 만 비우고 이 버퍼는 남겨 두므로
    // 오디오 버퍼마다 direct 버퍼를 새로 할당하지 않는다(파이프라인은 출력이 다 소비된 뒤에만
    // 다음 입력을 넣는다).
    private var buffer: ByteBuffer = EMPTY_BUFFER
    private var outputBuffer: ByteBuffer = EMPTY_BUFFER
    private var inputEnded = false

    // 오디오 진단용 레벨 측정 (100 ms 창). 진단이 꺼져 있으면 누적하지 않는다.
    private var meterWindowSamples = 0
    private var meterSamples = 0
    private var meterInSq = 0.0
    private var meterOutSq = 0.0

    // 게인 변화를 RAMP_MS 동안 선형으로 옮겨 계단식 변화(덕킹 보상 ±10 dB 등)로 인한 클릭을 막는다.
    // 오디오 스레드에서만 쓴다.
    private var appliedLinear = 1.0
    private var rampTarget = 1.0
    private var rampStep = 0.0
    private var rampRemaining = 0
    private var snapGain = true

    private data class GainState(val targetGainMb: Int, val linearGain: Double)

    @Volatile
    private var currentGain: GainState = GainState(0, 1.0)

    companion object {
        private const val TAG = "VolumeNormalizationProcessor"
        private val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

        // 소프트 리미터: 풀스케일의 이 비율까지는 선형(원음 그대로),
        // 그 위로는 부드럽게 눌러서 최대치를 절대 넘지 않게 함 → 하드 클리핑(찢어짐) 방지
        private const val SOFT_KNEE = 0.8

        private const val RAMP_MS = 30
    }

    @Synchronized
    fun setTargetGain(gainMb: Int) {
        if (currentGain.targetGainMb != gainMb) {
            val linearGain = 10.0.pow(gainMb / 2000.0)
            currentGain = GainState(gainMb, linearGain)
            Timber.tag(TAG).d("Target gain set to $gainMb mB (Linear multiplier: $linearGain)")
        }
    }

    /**
     * 소프트 클리핑(소프트 리미터).
     * |value| 가 max * SOFT_KNEE 이하이면 그대로 통과(왜곡 없음).
     * 그 이상이면 tanh 로 부드럽게 압축해서 max 를 절대 넘지 않게 한다.
     * 예전 LoudnessEnhancer 의 내장 리미터와 같은 역할.
     */
    private fun softClip(value: Double, max: Double): Double {
        val threshold = max * SOFT_KNEE
        val magnitude = abs(value)
        if (magnitude <= threshold) return value
        val sign = if (value >= 0.0) 1.0 else -1.0
        val over = (magnitude - threshold) / (max - threshold)
        val shaped = threshold + (max - threshold) * tanh(over)
        return sign * shaped
    }

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding

        bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT -> 4
            C.ENCODING_PCM_FLOAT -> 4
            else -> throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }

        Timber.tag(TAG).d("Configured: sampleRate=$sampleRate, channels=$channelCount, encoding=$encoding")

        meterWindowSamples = (sampleRate / 10) * channelCount
        resetMeter()
        snapGain = true
        isActive = true
        return AudioProcessor.AudioFormat(sampleRate, channelCount, encoding)
    }

    override fun isActive(): Boolean = isActive

    override fun queueInput(inputBuffer: ByteBuffer) {
        val gain = currentGain
        val applyGain = enabled && gain.targetGainMb != 0
        val meter = AudioDiag.enabled && meterWindowSamples > 0
        val appliedGainMb = if (applyGain) gain.targetGainMb else 0

        val inputSize = inputBuffer.remaining()
        if (inputSize == 0) return

        prepareRamp(if (applyGain) gain.linearGain else 1.0)

        val sampleCount = inputSize / bytesPerSample
        val out = replaceOutputBuffer(sampleCount * bytesPerSample)

        inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.LITTLE_ENDIAN)

        // 게인은 프레임(채널 묶음) 단위로 갱신한다 — 램프 중에도 한 프레임의 채널끼리는 같은 게인
        var channelIndex = 0
        var g = appliedLinear

        when (encoding) {
            C.ENCODING_PCM_16BIT -> {
                repeat(sampleCount) {
                    if (channelIndex == 0) g = nextFrameGain()
                    if (++channelIndex == channelCount) channelIndex = 0
                    val sample = inputBuffer.getShort()
                    val processed = if (g != 1.0) {
                        softClip(sample * g, 32767.0)
                            .toInt()
                            .toShort()
                    } else {
                        sample
                    }
                    out.putShort(processed)
                    if (meter) accumulateMeter(sample / 32768.0, processed / 32768.0, appliedGainMb)
                }
            }

            C.ENCODING_PCM_24BIT -> {
                repeat(sampleCount) {
                    if (channelIndex == 0) g = nextFrameGain()
                    if (++channelIndex == channelCount) channelIndex = 0
                    val b0 = inputBuffer.get().toInt() and 0xFF
                    val b1 = inputBuffer.get().toInt() and 0xFF
                    val b2 = inputBuffer.get().toInt()
                    val sample = (b2 shl 16) or (b1 shl 8) or b0

                    val processed = if (g != 1.0) {
                        softClip(sample * g, 8388607.0).toInt()
                    } else {
                        sample
                    }
                    out.put((processed and 0xFF).toByte())
                    out.put(((processed shr 8) and 0xFF).toByte())
                    out.put(((processed shr 16) and 0xFF).toByte())
                    if (meter) accumulateMeter(sample / 8388608.0, processed / 8388608.0, appliedGainMb)
                }
            }

            C.ENCODING_PCM_32BIT -> {
                repeat(sampleCount) {
                    if (channelIndex == 0) g = nextFrameGain()
                    if (++channelIndex == channelCount) channelIndex = 0
                    val sample = inputBuffer.getInt()
                    val processed = if (g != 1.0) {
                        softClip(sample * g, 2147483647.0)
                            .toLong()
                            .toInt()
                    } else {
                        sample
                    }
                    out.putInt(processed)
                    if (meter) accumulateMeter(sample / 2147483648.0, processed / 2147483648.0, appliedGainMb)
                }
            }

            C.ENCODING_PCM_FLOAT -> {
                repeat(sampleCount) {
                    if (channelIndex == 0) g = nextFrameGain()
                    if (++channelIndex == channelCount) channelIndex = 0
                    val sample = inputBuffer.getFloat()
                    val processed = if (g != 1.0) {
                        softClip(sample.toDouble() * g, 1.0).toFloat()
                    } else {
                        sample
                    }
                    out.putFloat(processed)
                    if (meter) accumulateMeter(sample.toDouble(), processed.toDouble(), appliedGainMb)
                }
            }
        }

        out.flip()
    }

    /** 목표 게인이 바뀌었으면 RAMP_MS 동안 옮겨 갈 램프를 잡는다. 새 스트림·시크 직후에는 바로 맞춘다. */
    private fun prepareRamp(target: Double) {
        if (snapGain) {
            snapGain = false
            appliedLinear = target
            rampTarget = target
            rampRemaining = 0
            return
        }
        if (target != rampTarget) {
            rampTarget = target
            val frames = maxOf(1, sampleRate * RAMP_MS / 1000)
            rampStep = (target - appliedLinear) / frames
            rampRemaining = frames
        }
    }

    private fun nextFrameGain(): Double {
        if (rampRemaining > 0) {
            rampRemaining--
            appliedLinear = if (rampRemaining == 0) rampTarget else appliedLinear + rampStep
        }
        return appliedLinear
    }

    private fun accumulateMeter(input: Double, output: Double, gainMb: Int) {
        meterInSq += input * input
        meterOutSq += output * output
        if (++meterSamples >= meterWindowSamples) {
            val preDb = 10.0 * log10(meterInSq / meterSamples + 1e-12)
            val postDb = 10.0 * log10(meterOutSq / meterSamples + 1e-12)
            AudioDiag.onLevelFrame(preDb.toFloat(), postDb.toFloat(), gainMb)
            resetMeter()
        }
    }

    private fun resetMeter() {
        meterSamples = 0
        meterInSq = 0.0
        meterOutSq = 0.0
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val buffer = outputBuffer
        outputBuffer = EMPTY_BUFFER
        return buffer
    }

    override fun isEnded(): Boolean {
        return inputEnded && outputBuffer === EMPTY_BUFFER
    }

    @Deprecated("Deprecated in AudioProcessor")
    override fun flush() {
        outputBuffer = EMPTY_BUFFER
        inputEnded = false
        resetMeter()
        snapGain = true
    }

    @Deprecated("Deprecated in AudioProcessor")
    override fun reset() {
        flush()
        buffer = EMPTY_BUFFER
        meterWindowSamples = 0
        sampleRate = 0
        channelCount = 0
        encoding = C.ENCODING_INVALID
        bytesPerSample = 0
        isActive = false
        // DO NOT reset enabled or currentGain, as they are controlled by the service
    }

    private fun replaceOutputBuffer(size: Int): ByteBuffer {
        if (buffer.capacity() < size) {
            buffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        } else {
            buffer.clear()
        }
        outputBuffer = buffer
        return buffer
    }

    private fun read24Bit(buffer: ByteBuffer): Int {
        val b0 = buffer.get().toInt() and 0xFF
        val b1 = buffer.get().toInt() and 0xFF
        val b2 = buffer.get().toInt()
        return (b2 shl 16) or (b1 shl 8) or b0
    }
}