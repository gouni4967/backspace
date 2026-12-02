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
    private var configuredChannelCount = 0
    private var configuredAudioFormat = 0
    private var scratchBuffer = ByteArray(0)
    private val audioTimestamp = AudioTimestamp()

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long,
    ): Long {
        val targetBytes = buffer.capacity()
        if (targetBytes <= 0) {
            paceIdleFrame()
            return System.nanoTime()
        }

        val record = acquireRecordForRead(sampleRate, channelCount, audioFormat, targetBytes)
        if (record == null) {
            writeSilence(buffer, targetBytes)
            paceIdleFrame()
            return System.nanoTime()
        }

        val localScratch = ensureScratchBuffer(targetBytes)
        var readResult = 0
        var resolvedTimestampNs = 0L
        var fatalError: String? = null

        try {
            readResult = record.read(localScratch, 0, targetBytes, AudioRecord.READ_BLOCKING)
            if (readResult > 0) {
                if (readResult < targetBytes) {
                    Arrays.fill(localScratch, readResult, targetBytes, 0.toByte())
                }
                buffer.clear()
                buffer.put(localScratch, 0, targetBytes)
                if (record.getTimestamp(audioTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS &&
                    audioTimestamp.nanoTime > 0L
                ) {
                    resolvedTimestampNs = audioTimestamp.nanoTime
                }
            } else {
                writeSilence(buffer, targetBytes)
                if (readResult == AudioRecord.ERROR_INVALID_OPERATION ||
                    readResult == AudioRecord.ERROR_DEAD_OBJECT
                ) {
                    fatalError = "AudioPlaybackCapture read failed ($readResult)"
                }
            }
        } catch (t: Throwable) {
            writeSilence(buffer, targetBytes)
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
            configuredChannelCount = 0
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
        channelCount: Int,
        audioFormat: Int,
        frameBytes: Int,
    ): AudioRecord? {
        var oldToRelease: AudioRecord? = null
        var creationError: String? = null
        val selected: AudioRecord? = synchronized(lock) {
            if (stopped) return null
            val existing = audioRecord
            if (existing != null &&
                configuredSampleRate == sampleRate &&
                configuredChannelCount == channelCount &&
                configuredAudioFormat == audioFormat
            ) {
                reading = true
                return existing
            }
            oldToRelease = existing
            audioRecord = null
            configuredSampleRate = 0
            configuredChannelCount = 0
            configuredAudioFormat = 0

            val created = try {
                createAndStartAudioRecord(sampleRate, channelCount, audioFormat, frameBytes)
            } catch (t: Throwable) {
                creationError = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
                stopped = true
                null
            }
            if (created != null) {
                audioRecord = created
                configuredSampleRate = sampleRate
                configuredChannelCount = channelCount
                configuredAudioFormat = audioFormat
                reading = true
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
        val channelMask = if (channelCount >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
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
