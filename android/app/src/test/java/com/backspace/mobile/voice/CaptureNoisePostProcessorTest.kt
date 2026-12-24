package com.backspace.mobile.voice

import android.content.SharedPreferences
import com.backspace.mobile.data.AppSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class CaptureNoisePostProcessorTest {

    private class FakeEngine(
        private val scaleOutput: Float = 0.5f,
        var vadResult: Float = -1f,
        override var isReady: Boolean = true,
        override var hasFailed: Boolean = false,
    ) : FrameNoiseEngine {
        var processedFrames = 0
        var released = false
        var lastInputPeak = 0f

        override fun process48kFrame(samples: FloatArray): Float {
            assertEquals(CaptureNoisePostProcessor.FRAME_SAMPLES_48K, samples.size)
            processedFrames++
            var peak = 0f
            for (i in samples.indices) {
                peak = maxOf(peak, abs(samples[i]))
                samples[i] = (samples[i] * scaleOutput).coerceIn(-1f, 1f)
            }
            lastInputPeak = peak
            return vadResult
        }

        override fun release() {
            released = true
            isReady = false
        }
    }

    private class FakeFactory(
        private val rnnoiseBuilder: () -> FakeEngine = { FakeEngine(scaleOutput = 0.5f, vadResult = 0.9f) },
        private val dfBuilder: () -> FakeEngine = { FakeEngine(scaleOutput = 0.25f, vadResult = -1f) },
    ) : FrameNoiseEngineFactory {
        val rnnoiseCreated = mutableListOf<FakeEngine>()
        val dfCreated = mutableListOf<FakeEngine>()

        override fun createRnnoise(): FrameNoiseEngine = rnnoiseBuilder().also { rnnoiseCreated += it }
        override fun createDeepFilterNet(): FrameNoiseEngine = dfBuilder().also { dfCreated += it }
    }

    private class MemoryPrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>(initial)
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            override fun putString(k: String?, v: String?) = apply { if (k != null) { if (v == null) removed += k else updates[k] = v } }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) { if (v == null) removed += k else updates[k] = v } }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) updates[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) updates[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) updates[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) updates[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removed += k }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { map.remove(it) }
                map.putAll(updates)
            }
        }
    }

    private fun floatBufferFor(numFrames: Int, amplitude: Float): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(numFrames * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        for (i in 0 until numFrames) {
            fb.put(i, (amplitude * sin(2.0 * PI * 4.0 * i / numFrames)).toFloat())
        }
        return buf
    }

    @Test
    fun lowRamDevicesDefaultToRnnoiseAndHigherRamDefaultToDeepFilter() {
        assertEquals(NoiseSuppressionMode.RNNOISE, NoiseSuppressionMode.defaultForDevice(3_000_000_000L, false))
        assertEquals(NoiseSuppressionMode.RNNOISE, NoiseSuppressionMode.defaultForDevice(4_000_000_000L, false))
        assertEquals(NoiseSuppressionMode.RNNOISE, NoiseSuppressionMode.defaultForDevice(8_000_000_000L, true))
        assertEquals(NoiseSuppressionMode.DEEPFILTER, NoiseSuppressionMode.defaultForDevice(6_000_000_000L, false))
        assertEquals(NoiseSuppressionMode.DEEPFILTER, NoiseSuppressionMode.defaultForDevice(8_000_000_000L, false))
    }

    @Test
    fun settingsStoreMigratesLegacyBooleanAndRespectsExplicitMode() {
        val legacyDisabled = AppSettingsStore(
            MemoryPrefs(mapOf("voice_noise_suppression" to false)),
            defaultNoiseSuppressionMode = NoiseSuppressionMode.DEEPFILTER,
        )
        assertEquals(NoiseSuppressionMode.OFF, legacyDisabled.load().noiseSuppressionMode)
        assertFalse(legacyDisabled.load().noiseSuppression)

        val lowRamDefault = AppSettingsStore(
            MemoryPrefs(),
            defaultNoiseSuppressionMode = NoiseSuppressionMode.RNNOISE,
        )
        assertEquals(NoiseSuppressionMode.RNNOISE, lowRamDefault.load().noiseSuppressionMode)
        assertTrue(lowRamDefault.load().noiseSuppression)

        lowRamDefault.update { it.copy(noiseSuppressionMode = NoiseSuppressionMode.DEEPFILTER) }
        assertTrue(lowRamDefault.hasExplicitNoiseSuppressionMode())
        assertEquals(NoiseSuppressionMode.DEEPFILTER, lowRamDefault.load().noiseSuppressionMode)
        assertTrue(lowRamDefault.load().noiseSuppression)

        lowRamDefault.update { it.copy(noiseSuppression = false) }
        assertEquals(NoiseSuppressionMode.OFF, lowRamDefault.load().noiseSuppressionMode)
        assertFalse(lowRamDefault.load().noiseSuppression)
    }

    @Test
    fun lazyLoadsOnlySelectedEngineAndReleasesOnSwitchOrTeardown() {
        val factory = FakeFactory()
        val off = CaptureNoisePostProcessor(factory, NoiseSuppressionMode.OFF)
        assertEquals(0, factory.rnnoiseCreated.size)
        assertEquals(0, factory.dfCreated.size)
        assertFalse(off.isEnabled())

        off.setMode(NoiseSuppressionMode.RNNOISE)
        assertEquals(1, factory.rnnoiseCreated.size)
        assertEquals(0, factory.dfCreated.size)
        assertFalse(factory.rnnoiseCreated[0].released)

        off.setMode(NoiseSuppressionMode.DEEPFILTER)
        assertTrue(factory.rnnoiseCreated[0].released)
        assertEquals(1, factory.dfCreated.size)
        assertFalse(factory.dfCreated[0].released)

        off.setMode(NoiseSuppressionMode.OFF)
        assertTrue(factory.dfCreated[0].released)

        off.setMode(NoiseSuppressionMode.RNNOISE)
        assertEquals(2, factory.rnnoiseCreated.size)
        off.release()
        assertTrue(factory.rnnoiseCreated[1].released)
        assertFalse(off.isEnabled())
    }

    @Test
    fun processes48kWebRtcFloatBufferAndPreservesBufferState() {
        val factory = FakeFactory(dfBuilder = { FakeEngine(scaleOutput = 0.5f, vadResult = -1f) })
        var meteredRms = 0f
        var nowMs = 100L
        val processor = CaptureNoisePostProcessor(
            engineFactory = factory,
            initialMode = NoiseSuppressionMode.DEEPFILTER,
            onMeterRms = { meteredRms = it },
            nowMsProvider = { nowMs },
        )
        val buffer = floatBufferFor(480, amplitude = 16384f)
        buffer.order(ByteOrder.BIG_ENDIAN)
        buffer.position(12)

        processor.processAudio(numBands = 3, numFrames = 480, buffer = buffer)

        assertEquals(1, factory.dfCreated[0].processedFrames)
        assertEquals(0.5f, factory.dfCreated[0].lastInputPeak, 0.01f)
        assertEquals(ByteOrder.BIG_ENDIAN, buffer.order())
        assertEquals(12, buffer.position())
        assertTrue(meteredRms > 0.1f)

        buffer.position(0)
        buffer.order(ByteOrder.nativeOrder())
        val peakOut = (0 until 480).maxOf { abs(buffer.asFloatBuffer().get(it)) }
        assertEquals(8192f, peakOut, 20f)
    }

    @Test
    fun resamples16kBluetoothFramesCleanlyThrough48kEngine() {
        val factory = FakeFactory(rnnoiseBuilder = { FakeEngine(scaleOutput = 1f, vadResult = 0.9f) })
        val processor = CaptureNoisePostProcessor(factory, NoiseSuppressionMode.RNNOISE)
        val buffer = floatBufferFor(160, amplitude = 12000f)

        processor.processAudio(numBands = 1, numFrames = 160, buffer = buffer)

        assertEquals(1, factory.rnnoiseCreated[0].processedFrames)
        val peakOut = (0 until 160).maxOf { abs(buffer.asFloatBuffer().get(it)) }
        assertTrue("Expected preserved 16k signal after round-trip resample, got $peakOut", peakOut > 10500f)
    }

    @Test
    fun rnnoiseVadQuietFramesAttenuateAndSpeechOpensImmediately() {
        val engine = FakeEngine(scaleOutput = 1f, vadResult = 0.05f)
        val factory = FakeFactory(rnnoiseBuilder = { engine })
        val processor = CaptureNoisePostProcessor(factory, NoiseSuppressionMode.RNNOISE)

        // Feed 40 silent frames (400 ms > 180 ms hold) -> should attenuate down toward silence floor.
        var lastPeak = 0f
        repeat(40) {
            val buf = floatBufferFor(480, amplitude = 10000f)
            processor.processAudio(3, 480, buf)
            lastPeak = (0 until 480).maxOf { abs(buf.asFloatBuffer().get(it)) }
        }
        assertTrue("Expected attenuated quiet floor < 3500, got $lastPeak", lastPeak < 3500f)

        // Speech returns -> must open immediately within the same frame.
        engine.vadResult = 0.85f
        val speechBuf = floatBufferFor(480, amplitude = 10000f)
        processor.processAudio(3, 480, speechBuf)
        val speechPeak = (0 until 480).maxOf { abs(speechBuf.asFloatBuffer().get(it)) }
        assertEquals(10000f, speechPeak, 50f)
    }

    @Test
    fun deepFilterFailureFallsBackAutomaticallyToRnnoise() {
        val failingDf = FakeEngine(isReady = false, hasFailed = true)
        val fallbackRn = FakeEngine(scaleOutput = 0.5f, vadResult = 0.9f)
        val factory = FakeFactory(
            rnnoiseBuilder = { fallbackRn },
            dfBuilder = { failingDf },
        )
        val processor = CaptureNoisePostProcessor(factory, NoiseSuppressionMode.DEEPFILTER)
        val buf = floatBufferFor(480, amplitude = 16000f)

        processor.processAudio(3, 480, buf)

        assertTrue(failingDf.released)
        assertEquals(1, factory.rnnoiseCreated.size)
        assertEquals(1, fallbackRn.processedFrames)
    }
}
