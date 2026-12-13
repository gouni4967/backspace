package com.backspace.mobile.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** One instance per microphone capture. All state belongs to the capture thread. */
internal class MicPcmProcessor(private val suppressNoise: Boolean) {
    enum class Encoding(val bytes: Int) { PCM8(1), PCM16(2), FLOAT(4) }

    private var noiseFloor = 0.003f
    private var envelope = 1f
    private var holdMs = 0f

    /** Process complete interleaved frames in place. Return the output RMS when requested. */
    fun process(
        buffer: ByteBuffer,
        encoding: Encoding,
        bytesRead: Int,
        channels: Int,
        sampleRate: Int,
        gain: Float,
        meter: Boolean,
    ): Float {
        if (channels <= 0 || sampleRate <= 0 || bytesRead <= 0) return 0f
        if (!suppressNoise && gain == 1f && !meter) return 0f
        val frames = minOf(bytesRead, buffer.limit()) / encoding.bytes / channels
        if (frames == 0) return 0f
        val samples = frames * channels
        val originalOrder = buffer.order()
        buffer.order(ByteOrder.nativeOrder())
        val start = envelope
        if (suppressNoise || gain == 1f) {
            var energy = 0.0
            for (i in 0 until samples) {
                val value = read(buffer, encoding, i)
                energy += value * value
            }
            val rms = sqrt(energy / samples).toFloat()
            if (suppressNoise) updateEnvelope(rms, frames * 1000f / sampleRate)
            if (start == 1f && envelope == 1f && gain == 1f) {
                buffer.order(originalOrder)
                return if (meter) rms else 0f
            }
        }

        // Open within 1 ms of the current buffer. Release gradually between words.
        val rampFrames = if (envelope > start) minOf(frames, maxOf(1, sampleRate / 1000)) else frames
        val step = (envelope - start) / rampFrames
        var outputEnergy = 0.0
        var index = 0
        for (frame in 0 until frames) {
            val scale = gain * (if (frame + 1 >= rampFrames) envelope else start + step * (frame + 1))
            for (channel in 0 until channels) {
                val value = read(buffer, encoding, index)
                val output = if (scale == 1f) value else write(buffer, encoding, index, value * scale)
                if (meter) outputEnergy += output * output
                index++
            }
        }
        buffer.order(originalOrder)
        return if (meter) sqrt(outputEnergy / samples).toFloat() else 0f
    }

    // Measure before user gain so moving the volume slider cannot open the gate.
    // Keep WebRTC in charge of separating speech and noise during active speech.
    private fun updateEnvelope(rms: Float, durationMs: Float) {
        val open = (noiseFloor * 2.5f).coerceIn(0.004f, 0.012f)
        if (rms >= open) {
            holdMs = 140f
            envelope = 1f
            return
        }
        if (holdMs > 0f) {
            holdMs = (holdMs - durationMs).coerceAtLeast(0f)
            return
        }
        // Learn only quiet frames. Never fully mute the mic, even at the noise floor.
        val timeMs = if (rms < noiseFloor) 120f else 600f
        noiseFloor += (rms - noiseFloor) * durationMs / (timeMs + durationMs)
        val fraction = ((rms - open * 0.5f) / (open * 0.5f)).coerceIn(0f, 1f)
        val target = 0.16f + 0.84f * fraction
        val smoothingMs = if (target > envelope) 5f else 80f
        envelope += (target - envelope) * durationMs / (smoothingMs + durationMs)
    }

    private fun read(buffer: ByteBuffer, encoding: Encoding, index: Int): Float = when (encoding) {
        Encoding.PCM8 -> ((buffer[index].toInt() and 255) - 128) / 128f
        Encoding.PCM16 -> buffer.getShort(index * 2) / 32768f
        Encoding.FLOAT -> buffer.getFloat(index * 4).let { if (it.isFinite()) it else 0f }
    }

    private fun write(buffer: ByteBuffer, encoding: Encoding, index: Int, value: Float): Float {
        return when (encoding) {
            Encoding.PCM8 -> {
                val scaled = (value * 128f).toInt().coerceIn(-128, 127)
                buffer.put(index, (scaled + 128).toByte())
                scaled / 128f
            }
            Encoding.PCM16 -> {
                val scaled = (value * 32768f).toInt().coerceIn(-32768, 32767)
                buffer.putShort(index * 2, scaled.toShort())
                scaled / 32768f
            }
            Encoding.FLOAT -> value.coerceIn(-1f, 1f).also { buffer.putFloat(index * 4, it) }
        }
    }
}
