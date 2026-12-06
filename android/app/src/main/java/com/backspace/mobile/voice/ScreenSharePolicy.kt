package com.backspace.mobile.voice

import android.content.pm.ServiceInfo
import android.os.Build
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoEncoding
import livekit.org.webrtc.RtpParameters
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

enum class DeviceAudioShareSupport {
    SUPPORTED_OPT_IN,
    UNSUPPORTED_ANDROID_VERSION,
}

data class ScreenShareAudioProfile(
    val sampleRateHz: Int,
    val channelCount: Int,
    val bitrateBps: Int,
) {
    val useStereoInput: Boolean get() = channelCount >= 2
}

enum class ScreenShareQualityPreset(
    val storageValue: String,
    val maxLongSidePx: Int,
    val maxFps: Int,
    val maxBitrateBps: Int,
    val degradationPreference: RtpParameters.DegradationPreference,
    val audioSampleRateHz: Int,
    val audioChannelCount: Int,
    val audioBitrateBps: Int,
) {
    LOW(
        storageValue = "low",
        maxLongSidePx = 640,
        maxFps = 20,
        maxBitrateBps = 500_000,
        degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
        audioSampleRateHz = 48_000,
        audioChannelCount = 1,
        audioBitrateBps = 40_000,
    ),
    SMOOTH(
        storageValue = "smooth",
        maxLongSidePx = 960,
        maxFps = 24,
        maxBitrateBps = 1_000_000,
        degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
        audioSampleRateHz = 48_000,
        audioChannelCount = 2,
        audioBitrateBps = 96_000,
    ),
    ORIGINAL(
        storageValue = "original",
        maxLongSidePx = 1280,
        maxFps = 30,
        maxBitrateBps = 2_500_000,
        degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION,
        audioSampleRateHz = 48_000,
        audioChannelCount = 2,
        audioBitrateBps = 96_000,
    );

    val audioProfile: ScreenShareAudioProfile
        get() = ScreenShareAudioProfile(
            sampleRateHz = audioSampleRateHz,
            channelCount = audioChannelCount,
            bitrateBps = audioBitrateBps,
        )

    companion object {
        val DEFAULT: ScreenShareQualityPreset = LOW

        fun fromStorageValueOrNull(value: String?): ScreenShareQualityPreset? {
            val normalized = value?.trim().orEmpty()
            if (normalized.isEmpty()) return null
            return entries.firstOrNull { it.storageValue.equals(normalized, ignoreCase = true) }
        }

        fun fromStorageValue(value: String?): ScreenShareQualityPreset =
            fromStorageValueOrNull(value) ?: DEFAULT
    }
}

object ScreenSharePolicy {
    val DEFAULT_QUALITY_PRESET: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT
    const val LOW_MAX_LONG_SIDE_PX = 640
    const val SMOOTH_MAX_LONG_SIDE_PX = 960
    const val ORIGINAL_MAX_LONG_SIDE_PX = 1280
    const val DEFAULT_MAX_LONG_SIDE_PX = LOW_MAX_LONG_SIDE_PX
    const val MIN_DIMENSION_PX = 64
    const val LOW_FPS = 20
    const val SMOOTH_FPS = 24
    const val ORIGINAL_FPS = 30
    const val DEFAULT_FPS = LOW_FPS
    const val LOW_MAX_BITRATE_BPS = 500_000
    const val SMOOTH_MAX_BITRATE_BPS = 1_000_000
    const val ORIGINAL_MAX_BITRATE_BPS = 2_500_000
    const val DEFAULT_MAX_BITRATE_BPS = LOW_MAX_BITRATE_BPS
    const val SCREEN_SHARE_AUDIO_SAMPLE_RATE_HZ = 48_000
    const val SCREEN_SHARE_AUDIO_MONO_CHANNELS = 1
    const val SCREEN_SHARE_AUDIO_STEREO_CHANNELS = 2
    const val SCREEN_SHARE_AUDIO_LOW_BITRATE_BPS = 40_000
    const val SCREEN_SHARE_AUDIO_BITRATE_BPS = 96_000
    const val SCREEN_SHARE_AUDIO_TOKEN_PURPOSE = "screen_share_audio"
    const val SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX = ":screen_share_audio"
    const val SCREEN_SHARE_AUDIO_METADATA_KIND = "screen_share_audio"

    fun computeCaptureDimensions(
        displayWidth: Int,
        displayHeight: Int,
        preset: ScreenShareQualityPreset,
    ): Pair<Int, Int> = computeCaptureDimensions(
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        maxLongSide = preset.maxLongSidePx,
    )

    fun computeCaptureDimensions(
        displayWidth: Int,
        displayHeight: Int,
        maxLongSide: Int = DEFAULT_MAX_LONG_SIDE_PX,
    ): Pair<Int, Int> {
        val safeW = displayWidth.coerceAtLeast(MIN_DIMENSION_PX)
        val safeH = displayHeight.coerceAtLeast(MIN_DIMENSION_PX)
        val cap = maxLongSide.coerceAtLeast(MIN_DIMENSION_PX)
        val longSide = max(safeW, safeH)
        val scale = if (longSide > cap) cap.toDouble() / longSide.toDouble() else 1.0
        val scaledW = makeEven((safeW * scale).roundToInt().coerceAtLeast(MIN_DIMENSION_PX))
        val scaledH = makeEven((safeH * scale).roundToInt().coerceAtLeast(MIN_DIMENSION_PX))
        return scaledW to scaledH
    }

    fun captureParameterFor(
        displayWidth: Int,
        displayHeight: Int,
        preset: ScreenShareQualityPreset = DEFAULT_QUALITY_PRESET,
    ): VideoCaptureParameter {
        val (captureW, captureH) = computeCaptureDimensions(displayWidth, displayHeight, preset)
        return VideoCaptureParameter(
            width = captureW,
            height = captureH,
            maxFps = preset.maxFps,
            // ScreenCapturerAndroid renders VirtualDisplay directly at (captureW, captureH)
            // and updates it on rotation via changeCaptureFormat; disabling SDK aspect-ratio
            // crop avoids portrait/rotation cropping while RateLimitedScreenCapturer caps FPS.
            adaptOutputToDimensions = false,
        )
    }

    fun videoTrackOptionsFor(
        displayWidth: Int,
        displayHeight: Int,
        preset: ScreenShareQualityPreset = DEFAULT_QUALITY_PRESET,
    ): LocalVideoTrackOptions = LocalVideoTrackOptions(
        isScreencast = true,
        captureParams = captureParameterFor(displayWidth, displayHeight, preset),
    )

    fun videoPublishOptionsFor(
        preset: ScreenShareQualityPreset = DEFAULT_QUALITY_PRESET,
    ): VideoTrackPublishOptions = VideoTrackPublishOptions(
        name = "screen_share",
        videoEncoding = VideoEncoding(
            maxBitrate = preset.maxBitrateBps,
            maxFps = preset.maxFps,
        ),
        simulcast = false,
        source = Track.Source.SCREEN_SHARE,
        degradationPreference = preset.degradationPreference,
    )

    fun audioProfileFor(
        preset: ScreenShareQualityPreset = DEFAULT_QUALITY_PRESET,
    ): ScreenShareAudioProfile = preset.audioProfile

    fun audioPublishOptionsFor(
        preset: ScreenShareQualityPreset = DEFAULT_QUALITY_PRESET,
    ): AudioTrackPublishOptions = AudioTrackPublishOptions(
        name = "screen_share_audio",
        audioBitrate = preset.audioBitrateBps,
        dtx = false,
        red = true,
        source = Track.Source.SCREEN_SHARE_AUDIO,
    )

    private fun makeEven(value: Int): Int {
        val aligned = value and 1.inv()
        return aligned.coerceAtLeast(MIN_DIMENSION_PX)
    }

    fun foregroundServiceTypeFor(sdkInt: Int, includeMediaProjection: Boolean): Int = when {
        sdkInt >= Build.VERSION_CODES.R -> {
            if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        sdkInt >= Build.VERSION_CODES.Q -> {
            if (includeMediaProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        }
        else -> 0
    }

    fun canPublishScreenShare(
        canPublish: Boolean?,
        canPublishSources: List<Track.Source>?,
        channelAllowsStream: Boolean?,
    ): Boolean {
        if (channelAllowsStream == false) return false
        if (canPublish == false) return false
        if (canPublishSources != null && canPublishSources.isNotEmpty()) {
            return Track.Source.SCREEN_SHARE in canPublishSources
        }
        return true
    }

    fun canPublishScreenShareAudio(
        canPublish: Boolean?,
        canPublishSources: List<Track.Source>?,
        channelAllowsStream: Boolean?,
    ): Boolean {
        if (channelAllowsStream == false) return false
        if (canPublish == false) return false
        if (canPublishSources != null && canPublishSources.isNotEmpty()) {
            return Track.Source.SCREEN_SHARE_AUDIO in canPublishSources
        }
        return true
    }

    fun deviceAudioShareSupport(sdkInt: Int): DeviceAudioShareSupport =
        if (sdkInt >= Build.VERSION_CODES.Q) {
            DeviceAudioShareSupport.SUPPORTED_OPT_IN
        } else {
            DeviceAudioShareSupport.UNSUPPORTED_ANDROID_VERSION
        }

    fun screenShareAudioPublisherIdentity(ownerIdentity: String): String =
        "$ownerIdentity$SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX"

    fun isScreenShareAudioCompanionIdentity(identity: String?): Boolean {
        val value = identity?.trim().orEmpty()
        return value.length > SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX.length &&
            value.endsWith(SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX)
    }

    /**
     * Resolve the owner's primary LiveKit identity for a dedicated screen-share-audio
     * publisher participant, or null for any regular participant.
     */
    fun screenShareAudioOwnerIdentity(identity: String?, metadata: String? = null): String? {
        val value = identity?.trim().orEmpty()
        if (!isScreenShareAudioCompanionIdentity(value)) return null
        val derivedOwner = value.removeSuffix(SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX)
        if (derivedOwner.isBlank()) return null

        val rawMeta = metadata?.trim()
        if (!rawMeta.isNullOrEmpty()) {
            val kind = extractJsonStringField(rawMeta, "kind")
            if (kind != null) {
                if (kind != SCREEN_SHARE_AUDIO_METADATA_KIND) return null
                val metaOwner = extractJsonStringField(rawMeta, "ownerIdentity")
                if (!metaOwner.isNullOrEmpty() && metaOwner != derivedOwner) return null
            } else if (rawMeta.startsWith("{") && rawMeta.endsWith("}")) {
                // Valid JSON object missing expected kind -> reject
                return null
            }
        }

        return derivedOwner
    }

    /**
     * Extract the `sub` claim (LiveKit participant identity) from a JWT payload without
     * verifying the signature (signature is verified by LiveKit SFU; this check only guards
     * against older servers that ignore `purpose` and return the primary identity).
     */
    fun extractJwtSubject(jwt: String): String? {
        val parts = jwt.trim().split('.')
        if (parts.size < 2) return null
        return runCatching {
            val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
            val payloadText = String(payloadBytes, StandardCharsets.UTF_8)
            extractJsonStringField(payloadText, "sub")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    internal fun extractJsonStringField(json: String, fieldName: String): String? {
        val pattern = Regex(""""${Regex.escape(fieldName)}"\s*:\s*"((?:\\.|[^"\\])*)"""")
        val match = pattern.find(json) ?: return null
        val raw = match.groupValues[1]
        if (!raw.contains('\\')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"', '\\', '/' -> { sb.append(next); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append(c); i++
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Confirm that a token fetched for the dedicated screen-share-audio publisher carries
     * a distinct companion identity owned by [primaryIdentity] (when known).
     */
    fun validateCompanionTokenSubject(jwt: String, primaryIdentity: String?): String? {
        val subject = extractJwtSubject(jwt) ?: return null
        val owner = screenShareAudioOwnerIdentity(subject) ?: return null
        val expectedOwner = primaryIdentity?.trim().orEmpty()
        if (expectedOwner.isNotEmpty() && (subject == expectedOwner || owner != expectedOwner)) {
            return null
        }
        return subject
    }

    fun selectPipScreenShareIndex(tiles: List<VoiceScreenShareTile>): Int {
        if (tiles.isEmpty()) return -1
        val liveVideo = tiles.indexOfFirst {
            it.isWatching && it.videoTrackSid != null && it.videoState == ScreenShareVideoState.LIVE
        }
        if (liveVideo >= 0) return liveVideo
        val anyVideo = tiles.indexOfFirst { it.isWatching && it.videoTrackSid != null }
        if (anyVideo >= 0) return anyVideo
        return tiles.indexOfFirst { it.isWatching }
    }

    fun hasWatchedScreenShare(tiles: List<VoiceScreenShareTile>): Boolean =
        tiles.any { it.isWatching }

    fun hasWatchedVideoScreenShare(tiles: List<VoiceScreenShareTile>): Boolean =
        tiles.any { it.isWatching && it.videoTrackSid != null }

    fun canFullscreenScreenShare(tile: VoiceScreenShareTile): Boolean =
        !tile.isCamera &&
            tile.isWatching &&
            !tile.videoTrackSid.isNullOrBlank() &&
            tile.videoState != ScreenShareVideoState.NOT_WATCHING &&
            tile.videoState != ScreenShareVideoState.UNSUPPORTED

    fun resolveFullscreenShareKey(
        activeFullscreenKey: String?,
        phase: VoicePhase,
        inPipMode: Boolean,
        tiles: List<VoiceScreenShareTile>,
    ): String? {
        val key = activeFullscreenKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (inPipMode) return null
        if (phase != VoicePhase.CONNECTED && phase != VoicePhase.RECONNECTING) return null
        val match = tiles.firstOrNull { it.key == key } ?: return null
        return if (canFullscreenScreenShare(match)) match.key else null
    }
}
