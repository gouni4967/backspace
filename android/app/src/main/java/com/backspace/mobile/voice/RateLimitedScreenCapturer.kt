package com.backspace.mobile.voice

import android.content.Context
import android.media.projection.MediaProjection
import livekit.org.webrtc.CapturerObserver
import livekit.org.webrtc.ScreenCapturerAndroid
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoFrame

/**
 * Deterministic frame-rate limiter for Android screen capture.
 *
 * WebRTC's [ScreenCapturerAndroid] explicitly ignores the `framerate` parameter in both
 * `startCapture(width, height, ignoredFramerate)` and `changeCaptureFormat(...)`, allowing
 * 60/90/120 Hz `VirtualDisplay` surfaces to push frames at full display refresh rate.
 * Using a deadline accumulator with small vsync jitter tolerance enforces the configured
 * capture FPS ceiling steadily (e.g., 24fps or 30fps on 60/90/120Hz screens) without
 * starving vsync-aligned frames or bursting after static-screen idle periods.
 */
internal class ScreenShareFrameRateLimiter(initialMaxFps: Int) {
    private val lock = Any()
    private var maxFps: Int = normalizeFps(initialMaxFps)
    private var intervalNs: Long = intervalNsFor(maxFps)
    private var jitterToleranceNs: Long = jitterNsFor(intervalNs)
    private var nextFrameTimestampNs: Long = Long.MIN_VALUE

    fun currentMaxFps(): Int = synchronized(lock) { maxFps }

    fun updateMaxFps(fps: Int) {
        synchronized(lock) {
            val normalized = normalizeFps(fps)
            if (normalized == maxFps) return
            maxFps = normalized
            intervalNs = intervalNsFor(normalized)
            jitterToleranceNs = jitterNsFor(intervalNs)
            nextFrameTimestampNs = Long.MIN_VALUE
        }
    }

    fun reset() {
        synchronized(lock) {
            nextFrameTimestampNs = Long.MIN_VALUE
        }
    }

    fun shouldAccept(timestampNs: Long): Boolean {
        synchronized(lock) {
            if (nextFrameTimestampNs == Long.MIN_VALUE) {
                nextFrameTimestampNs = timestampNs + intervalNs
                return true
            }
            if (timestampNs + MAX_BACKWARD_CLOCK_JUMP_NS < nextFrameTimestampNs - intervalNs) {
                nextFrameTimestampNs = timestampNs + intervalNs
                return true
            }
            if (timestampNs + jitterToleranceNs < nextFrameTimestampNs) {
                return false
            }
            val advanced = nextFrameTimestampNs + intervalNs
            nextFrameTimestampNs = if (timestampNs >= advanced) {
                timestampNs + intervalNs
            } else {
                advanced
            }
            return true
        }
    }

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val MAX_JITTER_NS = 2_000_000L
        private const val MAX_BACKWARD_CLOCK_JUMP_NS = 500_000_000L

        private fun normalizeFps(fps: Int): Int = fps.coerceIn(1, 120)

        private fun intervalNsFor(fps: Int): Long = NANOS_PER_SECOND / fps.toLong()

        private fun jitterNsFor(intervalNs: Long): Long =
            (intervalNs / 16L).coerceAtMost(MAX_JITTER_NS)
    }
}

/**
 * Thin [VideoCapturer] decorator around [ScreenCapturerAndroid] that enforces the requested
 * capture FPS ceiling at the [CapturerObserver] boundary while delegating VirtualDisplay
 * dimensions, rotation updates, and [MediaProjection] lifecycle unchanged.
 */
internal class RateLimitedScreenCapturer(
    private val delegate: ScreenCapturerAndroid,
    initialMaxFps: Int,
) : VideoCapturer {
    private val limiter = ScreenShareFrameRateLimiter(initialMaxFps)

    fun getMediaProjection(): MediaProjection? = delegate.getMediaProjection()

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?,
    ) {
        val wrappedObserver = capturerObserver?.let { target ->
            object : CapturerObserver {
                override fun onCapturerStarted(success: Boolean) {
                    limiter.reset()
                    target.onCapturerStarted(success)
                }

                override fun onCapturerStopped() {
                    limiter.reset()
                    target.onCapturerStopped()
                }

                override fun onFrameCaptured(frame: VideoFrame?) {
                    if (frame == null) return
                    val ts = frame.timestampNs.takeIf { it > 0L } ?: System.nanoTime()
                    if (limiter.shouldAccept(ts)) {
                        target.onFrameCaptured(frame)
                    }
                }
            }
        }
        delegate.initialize(surfaceTextureHelper, applicationContext, wrappedObserver)
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        limiter.updateMaxFps(framerate)
        limiter.reset()
        delegate.startCapture(width, height, framerate)
    }

    @Throws(InterruptedException::class)
    override fun stopCapture() {
        limiter.reset()
        delegate.stopCapture()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        limiter.updateMaxFps(framerate)
        delegate.changeCaptureFormat(width, height, framerate)
    }

    override fun dispose() {
        limiter.reset()
        delegate.dispose()
    }

    override fun isScreencast(): Boolean = delegate.isScreencast()
}
