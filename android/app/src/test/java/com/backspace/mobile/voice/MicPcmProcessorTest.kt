package com.backspace.mobile.voice

import com.backspace.mobile.voice.MicPcmProcessor.Encoding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class MicPcmProcessorTest {
    private val input = ByteBuffer.allocateDirect(480 * 2).order(ByteOrder.nativeOrder())
    private val processor = MicPcmProcessor(suppressNoise = true)
    private val random = Random(42)

    private fun frame(peak: Int, gain: Float = 1f): Float {
        for (i in 0 until 480) {
            val signal = if (peak == 0) random.nextInt(-100, 101) else (peak * sin(2 * PI * i / 48)).toInt()
            input.putShort(2 * i, signal.toShort())
        }
        return processor.process(input, Encoding.PCM16, 960, 1, 48000, gain, true)
    }

    @Test fun quietBackgroundFallsAndSpeechOpensWithinTheSameFrame() {
        val initial = frame(0)
        repeat(80) { frame(0) }
        assertTrue(frame(0) < initial * 0.22f)
        // A quiet voice after the processor has learned the room.
        val onset = frame(360)
        val sustained = frame(360)
        assertTrue(sustained > 0.0075f)
        assertTrue(onset > sustained * 0.94f)
        repeat(12) { assertTrue(frame(0) > 0.0014f) }
        repeat(80) { frame(0) }
        assertTrue(frame(0) < 0.0004f)
    }

    @Test fun volumeChangesDoNotOpenTheGateAndNoAudioLeaksAtZeroGain() {
        repeat(90) { frame(0, 2f) }
        assertTrue(frame(0, 2f) < 0.0008f)
        assertEquals(0f, frame(20000, 0f), 0f)
        for (i in 0 until 480) assertEquals(0, input.getShort(i * 2).toInt())
    }

    @Test fun disabledPreservesSamplesAndHonorsGainAndClipping() {
        val bypass = MicPcmProcessor(false)
        input.putShort(0, 12).putShort(2, -24000).putShort(4, 24000)
        bypass.process(input, Encoding.PCM16, 6, 1, 48000, 1f, false)
        assertEquals(12, input.getShort(0).toInt())
        assertEquals(-24000, input.getShort(2).toInt())
        val rms = bypass.process(input, Encoding.PCM16, 6, 1, 48000, 2f, true)
        assertEquals(24, input.getShort(0).toInt())
        assertEquals(-32768, input.getShort(2).toInt())
        assertEquals(32767, input.getShort(4).toInt())
        assertEquals(0.8165f, rms, 0.001f)
    }

    @Test fun stereoUsesOneEnvelopeAndLeavesPartialFramesAndBufferStateAlone() {
        val data = ByteBuffer.allocate(322).order(ByteOrder.nativeOrder())
        data.position(8)
        data.putShort(320, 1000)
        repeat(60) {
            for (i in 0 until 80) data.putShort(4 * i, 64).putShort(4 * i + 2, -64)
            processor.process(data, Encoding.PCM16, 400, 2, 8000, 1f, false)
        }
        assertEquals(8, data.position())
        assertEquals(322, data.limit())
        assertEquals(1000, data.getShort(320).toInt())
        assertTrue(data.getShort(0).toInt() in 1..14)
        for (i in 0 until 80) assertEquals(data.getShort(4 * i).toInt(), -data.getShort(4 * i + 2).toInt())
    }

    @Test fun eightBitSilenceAndFloatGainRespectBytesRead() {
        val bypass = MicPcmProcessor(false)
        input.put(0, 128.toByte()).put(1, 200.toByte()).put(2, 31)
        bypass.process(input, Encoding.PCM8, 2, 1, 16000, 2f, false)
        assertEquals(128, input[0].toInt() and 255)
        assertEquals(255, input[1].toInt() and 255)
        assertEquals(31, input[2].toInt())
        input.putFloat(0, -0.75f).putFloat(4, 0.25f)
        input.order(ByteOrder.BIG_ENDIAN)
        assertEquals(1f, bypass.process(input, Encoding.FLOAT, 7, 1, 48000, 2f, true), 0f)
        assertEquals(ByteOrder.BIG_ENDIAN, input.order())
        input.order(ByteOrder.nativeOrder())
        assertEquals(-1f, input.getFloat(0), 0f)
        assertEquals(0.25f, input.getFloat(4), 0f)
    }
}
