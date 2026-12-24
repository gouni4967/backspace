package com.backspace.mobile.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import cn.enaium.rnnoise.Jni
import com.kaleyra.noise_filter.DeepFilterNet
import com.rikorose.deepfilternet.NativeDeepFilterNet
import io.livekit.android.audio.AudioProcessorInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Abstraction over a 48 kHz mono 10 ms (480-sample) neural noise suppressor so
 * the processing pipeline can be unit-tested on the JVM without loading Android JNI.
 */
internal interface FrameNoiseEngine {
    val isReady: Boolean
    val hasFailed: Boolean

    /**
     * Process exactly [FRAME_SAMPLES_48K] normalized mono samples in [-1f, 1f] in-place.
     * Returns speech probability in [0f, 1f], or -1f when the engine does not report VAD.
     */
    fun process48kFrame(samples: FloatArray): Float

    fun release()
}

internal interface FrameNoiseEngineFactory {
    fun createRnnoise(): FrameNoiseEngine
    fun createDeepFilterNet(): FrameNoiseEngine
}

internal class AndroidFrameNoiseEngineFactory(
    private val appContext: Context,
) : FrameNoiseEngineFactory {
    override fun createRnnoise(): FrameNoiseEngine = RnnoiseFrameEngine()
    override fun createDeepFilterNet(): FrameNoiseEngine = DeepFilterNetFrameEngine(appContext)
}

private class RnnoiseFrameEngine : FrameNoiseEngine {
    private val lock = Any()
    private var statePtr: Long = 0L
    private val outputScratch = FloatArray(CaptureNoisePostProcessor.FRAME_SAMPLES_48K)

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    override var hasFailed: Boolean = false
        private set

    init {
        runCatching {
            val ptr = Jni.create(0L)
            check(ptr != 0L) { "rnnoise_create returned null" }
            statePtr = ptr
            isReady = true
        }.onFailure { err ->
            hasFailed = true
            Log.e(TAG, "Failed to initialize RNNoise engine", err)
        }
    }

    override fun process48kFrame(samples: FloatArray): Float {
        synchronized(lock) {
            val ptr = statePtr
            if (ptr == 0L || samples.size < CaptureNoisePostProcessor.FRAME_SAMPLES_48K) return -1f
            val vad = Jni.processFrame(ptr, samples, outputScratch)
            System.arraycopy(outputScratch, 0, samples, 0, CaptureNoisePostProcessor.FRAME_SAMPLES_48K)
            return vad
        }
    }

    override fun release() {
        synchronized(lock) {
            isReady = false
            val ptr = statePtr
            statePtr = 0L
            if (ptr != 0L) {
                runCatching { Jni.destroy(ptr) }
            }
        }
    }

    private companion object {
        const val TAG = "RnnoiseFrameEngine"
    }
}

private class DeepFilterNetFrameEngine(
    context: Context,
    private val attenuationLimitDb: Float = DEFAULT_ATTENUATION_LIMIT_DB,
) : FrameNoiseEngine {
    private val lock = Any()
    private var native: DeepFilterNet? = null
    private var released = false
    private var frameBytes = CaptureNoisePostProcessor.FRAME_SAMPLES_48K * 2
    private var directPcmBuffer: ByteBuffer? = null

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    override var hasFailed: Boolean = false
        private set

    init {
        runCatching {
            val instance = NativeDeepFilterNet(context.applicationContext, attenuationLimitDb)
            synchronized(lock) {
                if (released) {
                    runCatching { instance.release() }
                    return@runCatching
                }
                native = instance
            }
            instance.onModelLoaded { loaded ->
                synchronized(lock) {
                    if (released || native !== loaded) {
                        runCatching { loaded.release() }
                        return@synchronized
                    }
                    val reportedBytes = loaded.frameLength.toInt()
                    if (reportedBytes == CaptureNoisePostProcessor.FRAME_SAMPLES_48K * 2) {
                        frameBytes = reportedBytes
                        loaded.setAttenuationLimit(attenuationLimitDb)
                        directPcmBuffer = ByteBuffer.allocateDirect(frameBytes).order(ByteOrder.LITTLE_ENDIAN)
                        isReady = true
                    } else {
                        Log.e(TAG, "Unexpected DeepFilterNet frameLength=$reportedBytes")
                        hasFailed = true
                        native = null
                        runCatching { loaded.release() }
                    }
                }
            }
        }.onFailure { err ->
            hasFailed = true
            Log.e(TAG, "Failed to initialize DeepFilterNet engine", err)
        }
    }

    override fun process48kFrame(samples: FloatArray): Float {
        synchronized(lock) {
            val engine = native
            val pcm = directPcmBuffer
            if (!isReady || released || engine == null || pcm == null) return -1f
            if (samples.size < CaptureNoisePostProcessor.FRAME_SAMPLES_48K) return -1f

            pcm.clear()
            for (i in 0 until CaptureNoisePostProcessor.FRAME_SAMPLES_48K) {
                val scaled = (samples[i] * PCM16_SCALE).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm.putShort(i * 2, scaled.toShort())
            }
            pcm.position(0)
            pcm.limit(frameBytes)
            engine.processFrame(pcm)

            for (i in 0 until CaptureNoisePostProcessor.FRAME_SAMPLES_48K) {
                samples[i] = pcm.getShort(i * 2) / PCM16_SCALE
            }
            return -1f
        }
    }

    override fun release() {
        synchronized(lock) {
            released = true
            isReady = false
            directPcmBuffer = null
            val engine = native
            native = null
            if (engine != null) {
                runCatching { engine.release() }
            }
        }
    }

    private companion object {
        const val TAG = "DeepFilterNetEngine"
        const val DEFAULT_ATTENUATION_LIMIT_DB = 60f
        const val PCM16_SCALE = 32768f
    }
}

/**
 * LiveKit Android [AudioProcessorInterface] running in WebRTC's capture post-processing slot
 * (AFTER AEC and AGC, BEFORE Opus encoding).
 *
 * WebRTC delivers 10 ms mono float frames scaled to [-32768f, 32767f] in native byte order.
 * Only the currently selected engine is instantiated; switching away or releasing frees all
 * native memory immediately so low-RAM phones using RNNoise or Off hold 0 bytes of DeepFilterNet.
 */
internal class CaptureNoisePostProcessor(
    private val engineFactory: FrameNoiseEngineFactory,
    initialMode: NoiseSuppressionMode,
    private val onMeterRms: ((Float) -> Unit)? = null,
    private val nowMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : AudioProcessorInterface {

    private val lock = Any()
    private var desiredMode: NoiseSuppressionMode = initialMode
    private var activeEngineMode: NoiseSuppressionMode = NoiseSuppressionMode.OFF
    private var activeEngine: FrameNoiseEngine? = null
    private var released = false

    private var sampleRateHz: Int = TARGET_SAMPLE_RATE_HZ
    private var numChannels: Int = 1

    // Pre-allocated scratch buffers so the real-time 10 ms audio callback never allocates.
    private val frame48k = FloatArray(FRAME_SAMPLES_48K)
    private var inputScratch = FloatArray(FRAME_SAMPLES_48K)
    private var outputScratch = FloatArray(FRAME_SAMPLES_48K)

    // Gentle VAD-guided residual attenuation used only with RNNoise (never cuts speech onset).
    private var vadHoldMs: Float = 0f
    private var vadEnvelope: Float = 1f
    private var lastMeterUpdateMs: Long = 0L

    init {
        if (initialMode.usesAiSuppressor) {
            ensureEngineLocked(initialMode)
        }
    }

    fun currentMode(): NoiseSuppressionMode = synchronized(lock) { desiredMode }

    fun setMode(mode: NoiseSuppressionMode) {
        synchronized(lock) {
            if (released) return
            if (desiredMode == mode && (mode == NoiseSuppressionMode.OFF || activeEngine != null)) {
                return
            }
            desiredMode = mode
            resetVadStateLocked()
            if (mode == NoiseSuppressionMode.OFF) {
                releaseEngineLocked()
            } else {
                ensureEngineLocked(mode)
            }
        }
    }

    fun release() {
        synchronized(lock) {
            released = true
            desiredMode = NoiseSuppressionMode.OFF
            releaseEngineLocked()
        }
    }

    override fun isEnabled(): Boolean = synchronized(lock) {
        !released && desiredMode.usesAiSuppressor
    }

    override fun getName(): String = "BackspaceNeuralNoiseSuppressor"

    override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) {
        synchronized(lock) {
            this.sampleRateHz = sampleRateHz.coerceAtLeast(8000)
            this.numChannels = numChannels.coerceAtLeast(1)
        }
    }

    override fun resetAudioProcessing(newRate: Int) {
        synchronized(lock) {
            this.sampleRateHz = newRate.coerceAtLeast(8000)
            resetVadStateLocked()
        }
    }

    override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
        if (numFrames <= 0) return

        val originalOrder = buffer.order()
        val originalPos = buffer.position()
        val originalLimit = buffer.limit()
        buffer.position(0)
        buffer.order(ByteOrder.nativeOrder())
        val floatBuffer = buffer.asFloatBuffer()
        val count = minOf(numFrames, floatBuffer.capacity())
        if (count <= 0) {
            buffer.order(originalOrder)
            buffer.position(originalPos)
            buffer.limit(originalLimit)
            return
        }

        var meterRms: Float? = null
        synchronized(lock) {
            if (released || !desiredMode.usesAiSuppressor) {
                buffer.order(originalOrder)
                buffer.position(originalPos)
                buffer.limit(originalLimit)
                return
            }

            // If DeepFilterNet failed to initialize on this device, automatically fall back to RNNoise
            // so the user still gets real neural noise suppression rather than raw audio.
            val engine = resolveRunnableEngineLocked()
            if (engine == null || !engine.isReady) {
                buffer.order(originalOrder)
                buffer.position(originalPos)
                buffer.limit(originalLimit)
                return
            }

            if (count == FRAME_SAMPLES_48K) {
                for (i in 0 until FRAME_SAMPLES_48K) {
                    frame48k[i] = (floatBuffer.get(i) / PCM16_SCALE).coerceIn(-1f, 1f)
                }
                val vad = engine.process48kFrame(frame48k)
                val postGain = computePostGainLocked(vad)
                var energy = 0.0
                for (i in 0 until FRAME_SAMPLES_48K) {
                    val sample = (frame48k[i] * postGain).coerceIn(-1f, 1f)
                    energy += sample * sample
                    floatBuffer.put(i, (sample * PCM16_SCALE).coerceIn(-PCM16_SCALE, PCM16_MAX))
                }
                meterRms = maybeSampleMeterLocked(energy, FRAME_SAMPLES_48K)
            } else {
                ensureScratchCapacityLocked(count)
                for (i in 0 until count) {
                    inputScratch[i] = (floatBuffer.get(i) / PCM16_SCALE).coerceIn(-1f, 1f)
                }
                resampleLinear(inputScratch, count, frame48k, FRAME_SAMPLES_48K)
                val vad = engine.process48kFrame(frame48k)
                val postGain = computePostGainLocked(vad)
                if (postGain != 1f) {
                    for (i in 0 until FRAME_SAMPLES_48K) {
                        frame48k[i] = (frame48k[i] * postGain).coerceIn(-1f, 1f)
                    }
                }
                resampleDownsample(frame48k, FRAME_SAMPLES_48K, outputScratch, count)
                var energy = 0.0
                for (i in 0 until count) {
                    val sample = outputScratch[i].coerceIn(-1f, 1f)
                    energy += sample * sample
                    floatBuffer.put(i, (sample * PCM16_SCALE).coerceIn(-PCM16_SCALE, PCM16_MAX))
                }
                meterRms = maybeSampleMeterLocked(energy, count)
            }
        }

        buffer.order(originalOrder)
        buffer.position(originalPos)
        buffer.limit(originalLimit)

        meterRms?.let { rms -> onMeterRms?.invoke(rms) }
    }

    private fun resolveRunnableEngineLocked(): FrameNoiseEngine? {
        if (activeEngine == null && desiredMode.usesAiSuppressor) {
            ensureEngineLocked(desiredMode)
        }
        val current = activeEngine
        if (current != null && current.hasFailed) {
            if (activeEngineMode == NoiseSuppressionMode.DEEPFILTER) {
                releaseEngineLocked()
                ensureEngineLocked(NoiseSuppressionMode.RNNOISE)
                return activeEngine
            }
            return null
        }
        return current
    }

    private fun ensureEngineLocked(mode: NoiseSuppressionMode) {
        if (activeEngine != null && activeEngineMode == mode) return
        releaseEngineLocked()
        activeEngine = when (mode) {
            NoiseSuppressionMode.OFF -> null
            NoiseSuppressionMode.RNNOISE -> engineFactory.createRnnoise()
            NoiseSuppressionMode.DEEPFILTER -> engineFactory.createDeepFilterNet()
        }
        activeEngineMode = if (activeEngine != null) mode else NoiseSuppressionMode.OFF
    }

    private fun releaseEngineLocked() {
        val old = activeEngine
        activeEngine = null
        activeEngineMode = NoiseSuppressionMode.OFF
        old?.release()
    }

    private fun resetVadStateLocked() {
        vadHoldMs = 0f
        vadEnvelope = 1f
    }

    /**
     * RNNoise provides a neural speech probability [vad] in [0, 1] per 10 ms frame.
     * DeepFilterNet returns -1f (no extra gating needed).
     */
    private fun computePostGainLocked(vad: Float): Float {
        if (vad < 0f || activeEngineMode != NoiseSuppressionMode.RNNOISE) {
            vadEnvelope = 1f
            return 1f
        }
        if (vad >= RNNOISE_VAD_OPEN_THRESHOLD) {
            vadHoldMs = RNNOISE_VAD_HOLD_MS
            vadEnvelope = 1f
            return 1f
        }
        if (vadHoldMs > 0f) {
            vadHoldMs = (vadHoldMs - FRAME_DURATION_MS).coerceAtLeast(0f)
            return vadEnvelope
        }
        val target = if (vad <= RNNOISE_VAD_FLOOR_THRESHOLD) {
            RNNOISE_SILENCE_FLOOR_GAIN
        } else {
            val t = (vad - RNNOISE_VAD_FLOOR_THRESHOLD) / (RNNOISE_VAD_OPEN_THRESHOLD - RNNOISE_VAD_FLOOR_THRESHOLD)
            RNNOISE_SILENCE_FLOOR_GAIN + (1f - RNNOISE_SILENCE_FLOOR_GAIN) * t.coerceIn(0f, 1f)
        }
        val smoothingMs = if (target > vadEnvelope) 10f else 90f
        vadEnvelope += (target - vadEnvelope) * FRAME_DURATION_MS / (smoothingMs + FRAME_DURATION_MS)
        return vadEnvelope
    }

    private fun ensureScratchCapacityLocked(required: Int) {
        if (inputScratch.size < required) inputScratch = FloatArray(required)
        if (outputScratch.size < required) outputScratch = FloatArray(required)
    }

    private fun maybeSampleMeterLocked(energySum: Double, count: Int): Float? {
        if (onMeterRms == null || count <= 0) return null
        val now = nowMsProvider()
        if (now - lastMeterUpdateMs < METER_UPDATE_INTERVAL_MS) return null
        lastMeterUpdateMs = now
        return sqrt(energySum / count).toFloat()
    }

    internal companion object {
        const val TARGET_SAMPLE_RATE_HZ = 48_000
        const val FRAME_SAMPLES_48K = 480
        const val FRAME_DURATION_MS = 10f
        const val PCM16_SCALE = 32768f
        const val PCM16_MAX = 32767f
        const val METER_UPDATE_INTERVAL_MS = 60L

        const val RNNOISE_VAD_OPEN_THRESHOLD = 0.35f
        const val RNNOISE_VAD_FLOOR_THRESHOLD = 0.12f
        const val RNNOISE_VAD_HOLD_MS = 180f
        const val RNNOISE_SILENCE_FLOOR_GAIN = 0.18f

        internal fun resampleLinear(src: FloatArray, srcLen: Int, dst: FloatArray, dstLen: Int) {
            if (srcLen <= 0 || dstLen <= 0) return
            if (srcLen == dstLen) {
                System.arraycopy(src, 0, dst, 0, dstLen)
                return
            }
            if (srcLen == 1) {
                dst.fill(src[0], 0, dstLen)
                return
            }
            val scale = (srcLen - 1).toFloat() / (dstLen - 1).coerceAtLeast(1)
            for (i in 0 until dstLen) {
                val pos = i * scale
                val idx = pos.toInt().coerceIn(0, srcLen - 1)
                val next = (idx + 1).coerceAtMost(srcLen - 1)
                val frac = pos - idx
                dst[i] = src[idx] + (src[next] - src[idx]) * frac
            }
        }

        /**
         * Box-averaged downsampling (simple low-pass anti-aliasing) for integer ratios like 48 kHz -> 16 kHz (3x)
         * or 48 kHz -> 8 kHz (6x), falling back to linear interpolation for non-integer ratios.
         */
        internal fun resampleDownsample(src: FloatArray, srcLen: Int, dst: FloatArray, dstLen: Int) {
            if (srcLen <= 0 || dstLen <= 0) return
            if (srcLen == dstLen) {
                System.arraycopy(src, 0, dst, 0, dstLen)
                return
            }
            if (srcLen > dstLen && srcLen % dstLen == 0) {
                val factor = srcLen / dstLen
                val inv = 1f / factor
                for (i in 0 until dstLen) {
                    var sum = 0f
                    val base = i * factor
                    for (k in 0 until factor) {
                        sum += src[base + k]
                    }
                    dst[i] = sum * inv
                }
                return
            }
            resampleLinear(src, srcLen, dst, dstLen)
        }
    }
}
