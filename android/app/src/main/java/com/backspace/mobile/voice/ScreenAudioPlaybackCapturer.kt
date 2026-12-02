package com.backspace.mobile.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import io.livekit.android.audio.AudioBufferCallback
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure PCM16 channel-routing and conversion utilities shared between
 * [ScreenAudioPlaybackCapturer] and unit tests so mono (Low preset) and stereo
 * (Smooth/Original) internal audio always deliver channel-compatible PCM buffers
 * to WebRTC's [AudioBufferCallback].
 */
internal object ScreenAudioPcmChannelRouter {
    const val PCM16_BYTES_PER_SAMPLE = 2

    fun normalizeChannelCount(channelCount: Int): Int =
        if (channelCount >= 2) {
            ScreenSharePolicy.SCREEN_SHARE_AUDIO_STEREO_CHANNELS
        } else {
            ScreenSharePolicy.SCREEN_SHARE_AUDIO_MONO_CHANNELS
        }

    fun channelMaskFor(channelCount: Int): Int =
        if (normalizeChannelCount(channelCount) >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }

    /**
     * Ordered capture channel counts to try on [AudioRecord].
     * Prefers the smaller of [preferredChannelCount] and [callbackChannelCount]
     * (so Low mode captures mono directly when WebRTC expects mono, and never captures
     * redundant channels), falling back to the alternate layout if an OEM HAL rejects it.
     */
    fun captureChannelCandidates(
        preferredChannelCount: Int,
        callbackChannelCount: Int,
    ): List<Int> {
        val preferred = normalizeChannelCount(preferredChannelCount)
        val callback = normalizeChannelCount(callbackChannelCount)
        val primary = minOf(preferred, callback)
        val fallback = if (primary == ScreenSharePolicy.SCREEN_SHARE_AUDIO_MONO_CHANNELS) {
            ScreenSharePolicy.SCREEN_SHARE_AUDIO_STEREO_CHANNELS
        } else {
            ScreenSharePolicy.SCREEN_SHARE_AUDIO_MONO_CHANNELS
        }
        return listOf(primary, fallback)
    }

    fun captureByteCount(
        outputBytes: Int,
        outputChannels: Int,
        captureChannels: Int,
    ): Int {
        if (outputBytes <= 0) return 0
        val outCh = normalizeChannelCount(outputChannels)
        val capCh = normalizeChannelCount(captureChannels)
        val outputFrameBytes = outCh * PCM16_BYTES_PER_SAMPLE
        val frameCount = outputBytes / outputFrameBytes
        return frameCount * capCh * PCM16_BYTES_PER_SAMPLE
    }

    fun convertPcm16Channels(
        input: ByteArray,
        inputBytes: Int,
        inputChannels: Int,
        output: ByteArray,
        outputBytes: Int,
        outputChannels: Int,
    ): Int {
        val safeOutBytes = outputBytes.coerceIn(0, output.size)
        if (safeOutBytes == 0) return 0
        val safeInBytes = inputBytes.coerceIn(0, input.size)
        val inCh = normalizeChannelCount(inputChannels)
        val outCh = normalizeChannelCount(outputChannels)
        val inFrames = safeInBytes / (inCh * PCM16_BYTES_PER_SAMPLE)
        val outFrames = safeOutBytes / (outCh * PCM16_BYTES_PER_SAMPLE)
        val frames = minOf(inFrames, outFrames)
        val writtenBytes = frames * outCh * PCM16_BYTES_PER_SAMPLE

        when {
            frames == 0 -> Unit
            inCh == outCh -> {
                System.arraycopy(input, 0, output, 0, writtenBytes)
            }
            inCh == 2 && outCh == 1 -> {
                var inPos = 0
                var outPos = 0
                for (i in 0 until frames) {
                    val left = readPcm16Le(input, inPos)
                    val right = readPcm16Le(input, inPos + 2)
                    writePcm16Le(output, outPos, (left + right) / 2)
                    inPos += 4
                    outPos += 2
                }
            }
            inCh == 1 && outCh == 2 -> {
                var inPos = 0
                var outPos = 0
                for (i in 0 until frames) {
                    val lo = input[inPos]
                    val hi = input[inPos + 1]
                    output[outPos] = lo
                    output[outPos + 1] = hi
                    output[outPos + 2] = lo
                    output[outPos + 3] = hi
                    inPos += 2
                    outPos += 4
                }
            }
        }

        if (writtenBytes < safeOutBytes) {
            Arrays.fill(output, writtenBytes, safeOutBytes, 0.toByte())
        }
        return writtenBytes
    }

    internal fun readPcm16Le(src: ByteArray, offset: Int): Int {
        val lo = src[offset].toInt() and 0xFF
        val hi = src[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    internal fun writePcm16Le(dst: ByteArray, offset: Int, sample: Int) {
        val clamped = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        dst[offset] = (clamped and 0xFF).toByte()
        dst[offset + 1] = ((clamped ushr 8) and 0xFF).toByte()
    }
}

/**
 * Android 10+ (API 29+) internal playback audio capturer feeding a dedicated
 * LiveKit [io.livekit.android.room.Room] whose [livekit.org.webrtc.audio.JavaAudioDeviceModule]
 * has hardware microphone capture disabled (`setAudioRecordEnabled(false)`).
 *
 * Excludes Backspace's own UID so remote voice audio and app SFX are never echoed
 * back into `Track.Source.SCREEN_SHARE_AUDIO`.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class ScreenAudioPlaybackCapturer(
    private val mediaProjection: MediaProjection,
    private val preferredChannelCount: Int = ScreenSharePolicy.SCREEN_SHARE_AUDIO_STEREO_CHANNELS,
    private val excludeUid: Int = Process.myUid(),
    private val onCaptureError: ((String) -> Unit)? = null,
) : AudioBufferCallback {

    private val lock = Any()
    private val errorReported = AtomicBoolean(false)

    private var stopped = false
    private var reading = false
    private var audioRecord: AudioRecord? = null
    private var pendingReleaseRecord: AudioRecord? = null
    private var configuredSampleRate = 0
    private var configuredCallbackChannelCount = 0
    private var configuredCaptureChannelCount = 0
    private var configuredAudioFormat = 0
    private var scratchBuffer = ByteArray(0)
    private var outputBuffer = ByteArray(0)
    private val audioTimestamp = AudioTimestamp()

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        val outputBytes = buffer.capacity()
        if (outputBytes <= 0) {
            paceIdleFrame()
            return System.nanoTime()
        }

        val safeOutputChannels = ScreenAudioPcmChannelRouter.normalizeChannelCount(channelCount)
        val acquired = acquireRecordForRead(sampleRate, safeOutputChannels, audioFormat, outputBytes)
        if (acquired == null) {
            writeSilence(buffer, outputBytes)
            paceIdleFrame()
            return System.nanoTime()
        }
        val (record, captureChannels) = acquired
        val captureBytes = ScreenAudioPcmChannelRouter.captureByteCount(
            outputBytes = outputBytes,
            outputChannels = safeOutputChannels,
            captureChannels = captureChannels,
        )
        if (captureBytes <= 0) {
            finishRead(record)
            writeSilence(buffer, outputBytes)
            paceIdleFrame()
            return System.nanoTime()
        }

        val localScratch = ensureScratchBuffer(captureBytes)
        var readResult = 0
        var resolvedTimestampNs = 0L
        var fatalError: String? = null

        try {
            readResult = record.read(localScratch, 0, captureBytes, AudioRecord.READ_BLOCKING)
            if (readResult > 0) {
                if (readResult < captureBytes) {
                    Arrays.fill(localScratch, readResult, captureBytes, 0.toByte())
                }
                if (captureChannels == safeOutputChannels && captureBytes == outputBytes) {
                    buffer.clear()
                    buffer.put(localScratch, 0, outputBytes)
                } else {
                    val converted = ensureOutputBuffer(outputBytes)
                    ScreenAudioPcmChannelRouter.convertPcm16Channels(
                        input = localScratch,
                        inputBytes = captureBytes,
                        inputChannels = captureChannels,
                        output = converted,
                        outputBytes = outputBytes,
                        outputChannels = safeOutputChannels,
                    )
                    buffer.clear()
                    buffer.put(converted, 0, outputBytes)
                }
                if (record.getTimestamp(audioTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS &&
                    audioTimestamp.nanoTime > 0L
                ) {
                    resolvedTimestampNs = audioTimestamp.nanoTime
                }
            } else {
                writeSilence(buffer, outputBytes)
                if (readResult == AudioRecord.ERROR_INVALID_OPERATION ||
                    readResult == AudioRecord.ERROR_DEAD_OBJECT
                ) {
                    fatalError = "AudioPlaybackCapture read failed ($readResult)"
                }
            }
        } catch (t: Throwable) {
            writeSilence(buffer, outputBytes)
            fatalError = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
        } finally {
            finishRead(record)
        }

        if (fatalError != null && !isStopped()) {
            stop()
            reportErrorOnce(fatalError)
            paceIdleFrame()
        } else if (readResult <= 0) {
            paceIdleFrame()
        }

        return if (resolvedTimestampNs > 0L) resolvedTimestampNs else System.nanoTime()
    }

    fun stop() {
        val toStop: AudioRecord?
        val releaseImmediately: Boolean
        synchronized(lock) {
            stopped = true
            toStop = audioRecord
            audioRecord = null
            configuredSampleRate = 0
            configuredCallbackChannelCount = 0
            configuredCaptureChannelCount = 0
            configuredAudioFormat = 0
            if (toStop != null) {
                if (reading) {
                    pendingReleaseRecord = toStop
                    releaseImmediately = false
                } else {
                    releaseImmediately = true
                }
            } else {
                releaseImmediately = false
            }
        }
        if (toStop != null) {
            runCatching { toStop.stop() }
            if (releaseImmediately) {
                runCatching { toStop.release() }
            }
        }
    }

    private fun isStopped(): Boolean = synchronized(lock) { stopped }

    private fun acquireRecordForRead(
        sampleRate: Int,
        callbackChannelCount: Int,
        audioFormat: Int,
        outputBytes: Int,
    ): Pair<AudioRecord, Int>? {
        var oldToRelease: AudioRecord? = null
        var creationError: String? = null
        val selected: Pair<AudioRecord, Int>? = synchronized(lock) {
            if (stopped) return null
            val existing = audioRecord
            if (existing != null &&
                configuredSampleRate == sampleRate &&
                configuredCallbackChannelCount == callbackChannelCount &&
                configuredAudioFormat == audioFormat
            ) {
                reading = true
                return existing to configuredCaptureChannelCount
            }
            oldToRelease = existing
            audioRecord = null
            configuredSampleRate = 0
            configuredCallbackChannelCount = 0
            configuredCaptureChannelCount = 0
            configuredAudioFormat = 0

            val candidates = ScreenAudioPcmChannelRouter.captureChannelCandidates(
                preferredChannelCount = preferredChannelCount,
                callbackChannelCount = callbackChannelCount,
            )
            var created: Pair<AudioRecord, Int>? = null
            var lastError: Throwable? = null
            for (captureCh in candidates) {
                val captureFrameBytes = ScreenAudioPcmChannelRouter.captureByteCount(
                    outputBytes = outputBytes,
                    outputChannels = callbackChannelCount,
                    captureChannels = captureCh,
                )
                if (captureFrameBytes <= 0) continue
                try {
                    val rec = createAndStartAudioRecord(
                        sampleRate = sampleRate,
                        channelCount = captureCh,
                        audioFormat = audioFormat,
                        frameBytes = captureFrameBytes,
                    )
                    created = rec to captureCh
                    break
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            if (created != null) {
                audioRecord = created.first
                configuredSampleRate = sampleRate
                configuredCallbackChannelCount = callbackChannelCount
                configuredCaptureChannelCount = created.second
                configuredAudioFormat = audioFormat
                reading = true
            } else {
                creationError = lastError?.message?.takeIf { it.isNotBlank() }
                    ?: lastError?.javaClass?.simpleName
                    ?: "AudioRecord failed to initialize for AudioPlaybackCapture"
                stopped = true
            }
            created
        }

        if (oldToRelease != null) {
            runCatching { oldToRelease.stop() }
            runCatching { oldToRelease.release() }
        }
        if (creationError != null) {
            reportErrorOnce(creationError)
        }
        return selected
    }

    private fun finishRead(record: AudioRecord) {
        val toRelease: AudioRecord? = synchronized(lock) {
            reading = false
            if (pendingReleaseRecord === record) {
                pendingReleaseRecord = null
                record
            } else {
                null
            }
        }
        if (toRelease != null) {
            runCatching { toRelease.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAndStartAudioRecord(
        sampleRate: Int,
        channelCount: Int,
        audioFormat: Int,
        frameBytes: Int,
    ): AudioRecord {
        val effectiveEncoding = if (audioFormat == AudioFormat.ENCODING_PCM_16BIT) {
            AudioFormat.ENCODING_PCM_16BIT
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val channelMask = ScreenAudioPcmChannelRouter.channelMaskFor(channelCount)
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(excludeUid)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(effectiveEncoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, effectiveEncoding)
        val bufferSize = maxOf(
            if (minBuf > 0) minBuf * 2 else frameBytes * 4,
            frameBytes * 4,
        )

        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            throw IllegalStateException("AudioRecord failed to initialize for AudioPlaybackCapture")
        }

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord failed to enter recording state")
            }
        } catch (t: Throwable) {
            runCatching { record.stop() }
            runCatching { record.release() }
            throw t
        }

        return record
    }

    private fun ensureScratchBuffer(size: Int): ByteArray {
        if (scratchBuffer.size < size) {
            scratchBuffer = ByteArray(size)
        }
        return scratchBuffer
    }

    private fun ensureOutputBuffer(size: Int): ByteArray {
        if (outputBuffer.size < size) {
            outputBuffer = ByteArray(size)
        }
        return outputBuffer
    }

    private fun writeSilence(buffer: ByteBuffer, targetBytes: Int) {
        val zeros = ensureScratchBuffer(targetBytes)
        Arrays.fill(zeros, 0, targetBytes, 0.toByte())
        buffer.clear()
        buffer.put(zeros, 0, targetBytes)
    }

    private fun paceIdleFrame() {
        runCatching { Thread.sleep(IDLE_FRAME_SLEEP_MS) }
    }

    private fun reportErrorOnce(reason: String) {
        if (errorReported.compareAndSet(false, true)) {
            onCaptureError?.invoke(reason)
        }
    }

    companion object {
        private const val IDLE_FRAME_SLEEP_MS = 10L
    }
}
