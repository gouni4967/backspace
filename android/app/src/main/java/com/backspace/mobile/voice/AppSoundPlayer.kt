package com.backspace.mobile.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.backspace.mobile.data.AppSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object AppSoundPlayer {
    enum class SoundEffect {
        JOIN,
        LEAVE,
        DISCONNECT,
        MUTE,
        UNMUTE,
        PARTICIPANT_JOIN,
        PARTICIPANT_LEAVE,
        MESSAGE,
    }

    private data class ToneStep(
        val freqHz: Double,
        val durationMs: Int,
        val gain: Double = 1.0,
    )

    private const val SAMPLE_RATE = 44_100
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastEffectPlayedMs = 0L

    @Volatile
    private var lastEffect: SoundEffect? = null

    fun play(context: Context, effect: SoundEffect, forceVoiceUsage: Boolean? = null): Boolean {
        val volPercent = AppSettingsStore(context.applicationContext).load().soundEffectVolumePercent
        if (volPercent <= 0) return false

        val now = SystemClock.elapsedRealtime()
        if (lastEffect == effect && now - lastEffectPlayedMs < 140L) return true
        lastEffect = effect
        lastEffectPlayedMs = now

        val inCall = forceVoiceUsage ?: VoiceStateStore.state.value.let {
            it.phase == VoicePhase.CONNECTED || it.phase == VoicePhase.RECONNECTING
        }
        val steps = tonePatternFor(effect)
        scope.launch {
            playSteps(steps, volPercent, inCall)
        }
        return true
    }

    private fun tonePatternFor(effect: SoundEffect): List<ToneStep> = when (effect) {
        SoundEffect.JOIN -> listOf(
            ToneStep(523.25, 90, 0.85),
            ToneStep(659.25, 115, 0.95),
            ToneStep(783.99, 130, 0.90),
        )
        SoundEffect.LEAVE -> listOf(
            ToneStep(659.25, 95, 0.85),
            ToneStep(493.88, 135, 0.85),
        )
        SoundEffect.DISCONNECT -> listOf(
            ToneStep(587.33, 80, 0.85),
            ToneStep(440.00, 90, 0.85),
            ToneStep(349.23, 130, 0.80),
        )
        SoundEffect.MUTE -> listOf(
            ToneStep(420.0, 75, 0.70),
        )
        SoundEffect.UNMUTE -> listOf(
            ToneStep(620.0, 75, 0.75),
        )
        SoundEffect.PARTICIPANT_JOIN -> listOf(
            ToneStep(587.33, 70, 0.65),
            ToneStep(783.99, 95, 0.70),
        )
        SoundEffect.PARTICIPANT_LEAVE -> listOf(
            ToneStep(587.33, 70, 0.65),
            ToneStep(440.00, 95, 0.65),
        )
        SoundEffect.MESSAGE -> listOf(
            ToneStep(740.0, 65, 0.70),
            ToneStep(987.77, 105, 0.75),
        )
    }

    private suspend fun playSteps(steps: List<ToneStep>, volPercent: Int, inCall: Boolean) {
        val totalMs = steps.sumOf { it.durationMs }
        val totalSamples = ((SAMPLE_RATE.toLong() * totalMs) / 1000L).toInt().coerceAtLeast(1)
        val pcm = ShortArray(totalSamples)
        val masterAmp = (0.20 * (volPercent / 100.0)).coerceIn(0.0, 0.92)
        val fadeSamples = (SAMPLE_RATE * 0.010).toInt().coerceAtLeast(1)

        var cursor = 0
        for (step in steps) {
            val len = ((SAMPLE_RATE.toLong() * step.durationMs) / 1000L).toInt().coerceAtLeast(1)
            val amp = masterAmp * step.gain
            for (i in 0 until len) {
                val idx = cursor + i
                if (idx >= totalSamples) break
                val envIn = min(1.0, i.toDouble() / fadeSamples)
                val envOut = min(1.0, (len - 1 - i).coerceAtLeast(0).toDouble() / fadeSamples)
                val env = min(envIn, envOut)
                val fundamental = sin(2.0 * PI * step.freqHz * i / SAMPLE_RATE)
                val harmonic = 0.14 * sin(2.0 * PI * step.freqHz * 2.0 * i / SAMPLE_RATE)
                val sample = (fundamental + harmonic) * amp * env
                pcm[idx] = (sample * Short.MAX_VALUE)
                    .roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            cursor += len
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(if (inCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(if (inCall) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return

        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            delay(totalMs.toLong() + 60L)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }
}
