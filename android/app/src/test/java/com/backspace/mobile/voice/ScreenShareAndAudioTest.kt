package com.backspace.mobile.voice

import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import com.backspace.mobile.data.AppSettings
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.data.ChannelItem
import io.livekit.android.room.track.Track
import livekit.org.webrtc.RtpParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class ScreenShareAndAudioTest {

    private class FakeSharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            if (key != null && data.containsKey(key)) data[key] as? MutableSet<String> else defValues

        override fun getInt(key: String?, defValue: Int): Int =
            if (key != null && data.containsKey(key)) (data[key] as? Int) ?: defValue else defValue

        override fun getLong(key: String?, defValue: Long): Long =
            if (key != null && data.containsKey(key)) (data[key] as? Long) ?: defValue else defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            if (key != null && data.containsKey(key)) (data[key] as? Float) ?: defValue else defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            if (key != null && data.containsKey(key)) (data[key] as? Boolean) ?: defValue else defValue

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = FakeEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) {
                    if (value == null) removals.add(key) else {
                        removals.remove(key)
                        pending[key] = value
                    }
                }
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) {
                    if (values == null) removals.add(key) else {
                        removals.remove(key)
                        pending[key] = LinkedHashSet(values)
                    }
                }
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) {
                    pending.remove(key)
                    removals.add(key)
                }
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                pending.clear()
                removals.clear()
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
    }

    private fun fakeJwt(payloadJson: String): String {
        val header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        return "$header.$payload.sig"
    }

    @Test
    fun remoteAudioMix_effectiveGainAndClamping() {
        assertEquals(1.0, RemoteAudioMix(100, false).effectiveGain(), 1e-6)
        assertEquals(2.0, RemoteAudioMix(200, false).effectiveGain(), 1e-6)
        assertEquals(2.0, RemoteAudioMix(350, false).effectiveGain(), 1e-6)
        assertEquals(0.0, RemoteAudioMix(0, false).effectiveGain(), 1e-6)
        assertEquals(0.0, RemoteAudioMix(150, true).effectiveGain(), 1e-6)
        assertTrue(RemoteAudioMix(0, false).isEffectivelyMuted)
        assertTrue(RemoteAudioMix(100, true).isEffectivelyMuted)
        assertFalse(RemoteAudioMix(100, false).isEffectivelyMuted)
    }

    @Test
    fun remoteAudioMix_toggleMuteRestoresVolumeFromZeroAndPreservesNonZeroVolume() {
        val unmutedFromZero = RemoteAudioMix(0, muted = false).toggleMute()
        assertFalse(unmutedFromZero.muted)
        assertEquals(RemoteAudioMix.DEFAULT_VOLUME_PERCENT, unmutedFromZero.volumePercent)

        val unmutedFromZeroMuted = RemoteAudioMix(0, muted = true).toggleMute()
        assertFalse(unmutedFromZeroMuted.muted)
        assertEquals(RemoteAudioMix.DEFAULT_VOLUME_PERCENT, unmutedFromZeroMuted.volumePercent)

        val mutedFrom140 = RemoteAudioMix(140, muted = false).toggleMute()
        assertTrue(mutedFrom140.muted)
        assertEquals(140, mutedFrom140.volumePercent)

        val unmutedFrom140 = mutedFrom140.toggleMute()
        assertFalse(unmutedFrom140.muted)
        assertEquals(140, unmutedFrom140.volumePercent)
    }

    @Test
    fun remoteAudioMix_effectiveOutputGain_mutesOnlyRemoteMicrophonesAndPreservesSavedMixes() {
        val aliceMic = RemoteAudioMix(volumePercent = 140, muted = false)
        val bobMicMuted = RemoteAudioMix(volumePercent = 85, muted = true)
        val lateMic = RemoteAudioMix(volumePercent = 100, muted = false)
        val aliceShareAudio = RemoteAudioMix(volumePercent = 75, muted = false)
        val mutedShareAudio = RemoteAudioMix(volumePercent = 120, muted = true)

        // When global remote-mic mute is OFF, saved per-participant volumes and mutes apply normally
        assertEquals(
            1.4,
            aliceMic.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.0, remoteMicsMuted = false),
            1e-6,
        )
        assertEquals(
            0.0,
            bobMicMuted.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.5, remoteMicsMuted = false),
            1e-6,
        )
        assertEquals(
            0.75,
            aliceShareAudio.effectiveOutputGain(RemoteAudioTrackType.SCREEN_SHARE_AUDIO, masterGain = 1.0, remoteMicsMuted = false),
            1e-6,
        )
        assertEquals(
            4.0,
            RemoteAudioMix(200, muted = false).effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 2.5, remoteMicsMuted = false),
            1e-6,
        )

        // When global remote-mic mute is ON, all remote MICROPHONE tracks (including late/reconnecting) are silenced
        // while SCREEN_SHARE_AUDIO and saved per-participant mixes remain intact
        assertEquals(
            0.0,
            aliceMic.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.5, remoteMicsMuted = true),
            1e-6,
        )
        assertEquals(
            0.0,
            bobMicMuted.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.5, remoteMicsMuted = true),
            1e-6,
        )
        assertEquals(
            0.0,
            lateMic.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 2.0, remoteMicsMuted = true),
            1e-6,
        )
        assertEquals(
            1.125,
            aliceShareAudio.effectiveOutputGain(RemoteAudioTrackType.SCREEN_SHARE_AUDIO, masterGain = 1.5, remoteMicsMuted = true),
            1e-6,
        )
        assertEquals(
            0.0,
            mutedShareAudio.effectiveOutputGain(RemoteAudioTrackType.SCREEN_SHARE_AUDIO, masterGain = 1.5, remoteMicsMuted = true),
            1e-6,
        )

        // Saved mixes are untouched and restore exact gains when global remote-mic mute is turned OFF
        assertEquals(140, aliceMic.volumePercent)
        assertFalse(aliceMic.muted)
        assertEquals(85, bobMicMuted.volumePercent)
        assertTrue(bobMicMuted.muted)
        assertEquals(
            2.1,
            aliceMic.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.5, remoteMicsMuted = false),
            1e-6,
        )
        assertEquals(
            0.0,
            bobMicMuted.effectiveOutputGain(RemoteAudioTrackType.MICROPHONE, masterGain = 1.5, remoteMicsMuted = false),
            1e-6,
        )
    }

    @Test
    fun voiceStateStore_remoteMicsMuted_preservesOtherStateAndResetsOnLeave() {
        VoiceStateStore.reset()
        try {
            assertFalse(VoiceStateStore.state.value.remoteMicsMuted)
            val remoteParticipant = VoiceParticipant(
                identity = "u2:alice",
                userId = "u2",
                volumeKey = "uid:u2",
                name = "Alice",
                isLocal = false,
                isMuted = false,
                isSpeaking = true,
                hasMicTrack = true,
                micVolumePercent = 135,
                micMutedLocally = true,
            )
            val shareTile = VoiceScreenShareTile(
                key = "video:v1",
                participantIdentity = "u2:alice",
                userId = "u2",
                volumeKey = "uid:u2",
                ownerName = "Alice",
                videoTrackSid = "v1",
                audioTrackSid = "a1",
                isWatching = true,
                videoState = ScreenShareVideoState.LIVE,
                hasAudioTrack = true,
                audioSubscribed = true,
                audioVolumePercent = 80,
                audioMutedLocally = false,
            )
            VoiceStateStore.update {
                VoiceUiState(
                    sessionId = 7L,
                    phase = VoicePhase.CONNECTED,
                    channelId = "vc1",
                    channelName = "General",
                    muted = false,
                    remoteMicsMuted = true,
                    participantTiles = listOf(remoteParticipant),
                    screenShareTiles = listOf(shareTile),
                )
            }
            val active = VoiceStateStore.state.value
            assertTrue(active.remoteMicsMuted)
            assertFalse(active.muted)
            assertEquals(135, active.participantTiles.single().micVolumePercent)
            assertTrue(active.participantTiles.single().micMutedLocally)
            assertEquals(80, active.screenShareTiles.single().audioVolumePercent)
            assertFalse(active.screenShareTiles.single().audioMutedLocally)

            VoiceStateStore.reset()
            val resetState = VoiceStateStore.state.value
            assertFalse(resetState.remoteMicsMuted)
            assertFalse(resetState.muted)
            assertEquals(VoicePhase.IDLE, resetState.phase)
        } finally {
            VoiceStateStore.reset()
        }
    }

    @Test
    fun computeCaptureDimensions_scalesPortraitAndLandscapeToEvenDimensions() {
        // Default Low bandwidth preset (640px long edge)
        val (lowPw, lowPh) = ScreenSharePolicy.computeCaptureDimensions(1080, 2400)
        assertEquals(288, lowPw)
        assertEquals(640, lowPh)
        assertEquals(0, lowPw % 2)
        assertEquals(0, lowPh % 2)

        // Rotation preserves aspect ratio symmetrically in Low mode
        val (lowRotW, lowRotH) = ScreenSharePolicy.computeCaptureDimensions(2400, 1080, ScreenShareQualityPreset.LOW)
        assertEquals(640, lowRotW)
        assertEquals(288, lowRotH)

        val (lowLw, lowLh) = ScreenSharePolicy.computeCaptureDimensions(2560, 1440, ScreenShareQualityPreset.LOW)
        assertEquals(640, lowLw)
        assertEquals(360, lowLh)

        // Smooth preset retains 960px long edge
        val (pw, ph) = ScreenSharePolicy.computeCaptureDimensions(1080, 2400, ScreenShareQualityPreset.SMOOTH)
        assertEquals(432, pw)
        assertEquals(960, ph)
        assertEquals(0, pw % 2)
        assertEquals(0, ph % 2)

        val (rotW, rotH) = ScreenSharePolicy.computeCaptureDimensions(2400, 1080, ScreenShareQualityPreset.SMOOTH)
        assertEquals(960, rotW)
        assertEquals(432, rotH)

        val (lw, lh) = ScreenSharePolicy.computeCaptureDimensions(2560, 1440, ScreenShareQualityPreset.SMOOTH)
        assertEquals(960, lw)
        assertEquals(540, lh)

        // Original preset retains 1280px long edge
        val (origPw, origPh) = ScreenSharePolicy.computeCaptureDimensions(1080, 2400, ScreenShareQualityPreset.ORIGINAL)
        assertEquals(576, origPw)
        assertEquals(1280, origPh)
        assertEquals(0, origPw % 2)
        assertEquals(0, origPh % 2)

        val (origLw, origLh) = ScreenSharePolicy.computeCaptureDimensions(2560, 1440, ScreenShareQualityPreset.ORIGINAL)
        assertEquals(1280, origLw)
        assertEquals(720, origLh)

        val (oddW, oddH) = ScreenSharePolicy.computeCaptureDimensions(721, 1081, ScreenShareQualityPreset.ORIGINAL)
        assertEquals(720, oddW)
        assertEquals(1080, oddH)

        val (smallW, smallH) = ScreenSharePolicy.computeCaptureDimensions(10, 20)
        assertEquals(64, smallW)
        assertEquals(64, smallH)
    }

    @Test
    fun screenShareQualityPresets_defaultsLimitsAndStorageNormalization() {
        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.DEFAULT)
        assertEquals(ScreenShareQualityPreset.LOW, ScreenSharePolicy.DEFAULT_QUALITY_PRESET)
        assertEquals("low", AppSettingsStore.DEFAULT_SCREEN_SHARE_QUALITY_PRESET)
        assertEquals("low", AppSettings().screenShareQualityPreset)

        assertEquals(640, ScreenShareQualityPreset.LOW.maxLongSidePx)
        assertEquals(20, ScreenShareQualityPreset.LOW.maxFps)
        assertEquals(500_000, ScreenShareQualityPreset.LOW.maxBitrateBps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
            ScreenShareQualityPreset.LOW.degradationPreference,
        )
        assertEquals(48_000, ScreenShareQualityPreset.LOW.audioSampleRateHz)
        assertEquals(1, ScreenShareQualityPreset.LOW.audioChannelCount)
        assertEquals(40_000, ScreenShareQualityPreset.LOW.audioBitrateBps)
        assertFalse(ScreenShareQualityPreset.LOW.audioProfile.useStereoInput)

        assertEquals(960, ScreenShareQualityPreset.SMOOTH.maxLongSidePx)
        assertEquals(24, ScreenShareQualityPreset.SMOOTH.maxFps)
        assertEquals(1_000_000, ScreenShareQualityPreset.SMOOTH.maxBitrateBps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
            ScreenShareQualityPreset.SMOOTH.degradationPreference,
        )
        assertEquals(48_000, ScreenShareQualityPreset.SMOOTH.audioSampleRateHz)
        assertEquals(2, ScreenShareQualityPreset.SMOOTH.audioChannelCount)
        assertEquals(96_000, ScreenShareQualityPreset.SMOOTH.audioBitrateBps)
        assertTrue(ScreenShareQualityPreset.SMOOTH.audioProfile.useStereoInput)

        assertEquals(1280, ScreenShareQualityPreset.ORIGINAL.maxLongSidePx)
        assertEquals(30, ScreenShareQualityPreset.ORIGINAL.maxFps)
        assertEquals(2_500_000, ScreenShareQualityPreset.ORIGINAL.maxBitrateBps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION,
            ScreenShareQualityPreset.ORIGINAL.degradationPreference,
        )
        assertEquals(48_000, ScreenShareQualityPreset.ORIGINAL.audioSampleRateHz)
        assertEquals(2, ScreenShareQualityPreset.ORIGINAL.audioChannelCount)
        assertEquals(96_000, ScreenShareQualityPreset.ORIGINAL.audioBitrateBps)
        assertTrue(ScreenShareQualityPreset.ORIGINAL.audioProfile.useStereoInput)

        assertNull(ScreenShareQualityPreset.fromStorageValueOrNull(null))
        assertNull(ScreenShareQualityPreset.fromStorageValueOrNull(""))
        assertNull(ScreenShareQualityPreset.fromStorageValueOrNull("unknown"))
        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.fromStorageValueOrNull("low"))
        assertEquals(ScreenShareQualityPreset.SMOOTH, ScreenShareQualityPreset.fromStorageValueOrNull("smooth"))
        assertEquals(ScreenShareQualityPreset.ORIGINAL, ScreenShareQualityPreset.fromStorageValueOrNull(" ORIGINAL "))

        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.fromStorageValue(null))
        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.fromStorageValue(""))
        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.fromStorageValue("unknown"))
        assertEquals(ScreenShareQualityPreset.LOW, ScreenShareQualityPreset.fromStorageValue("low"))
        assertEquals(ScreenShareQualityPreset.SMOOTH, ScreenShareQualityPreset.fromStorageValue("smooth"))
        assertEquals(ScreenShareQualityPreset.ORIGINAL, ScreenShareQualityPreset.fromStorageValue("original"))
        assertEquals(ScreenShareQualityPreset.ORIGINAL, ScreenShareQualityPreset.fromStorageValue(" ORIGINAL "))

        assertEquals("low", AppSettingsStore.normalizeScreenShareQualityPreset(null))
        assertEquals("low", AppSettingsStore.normalizeScreenShareQualityPreset("invalid"))
        assertEquals("low", AppSettingsStore.normalizeScreenShareQualityPreset("low"))
        assertEquals("smooth", AppSettingsStore.normalizeScreenShareQualityPreset("smooth"))
        assertEquals("original", AppSettingsStore.normalizeScreenShareQualityPreset("original"))
    }

    @Test
    fun appSettingsStore_defaultsToLowAndPreservesDeliberatelySavedPresets() {
        // Fresh preferences default to Low without writing an explicit preset override
        val freshPrefs = FakeSharedPreferences()
        val freshStore = AppSettingsStore(freshPrefs)
        assertFalse(freshStore.hasExplicitScreenShareQualityPreset())
        assertEquals("low", freshStore.load().screenShareQualityPreset)

        // Updating unrelated settings must not freeze or overwrite an unset screen share preset
        freshStore.update { it.copy(language = AppSettingsStore.LANG_EN, inputVolumePercent = 135, pipEnabled = false) }
        assertFalse(freshPrefs.contains(AppSettingsStore.KEY_SCREEN_SHARE_QUALITY_PRESET))
        assertFalse(freshStore.hasExplicitScreenShareQualityPreset())
        assertEquals("low", freshStore.load().screenShareQualityPreset)
        assertEquals(AppSettingsStore.LANG_EN, freshStore.load().language)
        assertEquals(135, freshStore.load().inputVolumePercent)

        // Deliberately saving Smooth persists it across reloads and unrelated setting edits
        freshStore.saveScreenShareQualityPreset(ScreenShareQualityPreset.SMOOTH)
        assertTrue(freshStore.hasExplicitScreenShareQualityPreset())
        assertEquals("smooth", freshStore.load().screenShareQualityPreset)
        freshStore.update { it.copy(outputVolumePercent = 150) }
        assertEquals("smooth", freshStore.load().screenShareQualityPreset)

        // Pre-existing saved Smooth or Original choices are preserved on upgrade
        val savedSmoothStore = AppSettingsStore(
            FakeSharedPreferences(mapOf(AppSettingsStore.KEY_SCREEN_SHARE_QUALITY_PRESET to "smooth")),
        )
        assertTrue(savedSmoothStore.hasExplicitScreenShareQualityPreset())
        assertEquals("smooth", savedSmoothStore.load().screenShareQualityPreset)
        savedSmoothStore.update { it.copy(language = AppSettingsStore.LANG_EN) }
        assertEquals("smooth", savedSmoothStore.load().screenShareQualityPreset)

        val savedOriginalStore = AppSettingsStore(
            FakeSharedPreferences(mapOf(AppSettingsStore.KEY_SCREEN_SHARE_QUALITY_PRESET to "original")),
        )
        assertTrue(savedOriginalStore.hasExplicitScreenShareQualityPreset())
        assertEquals("original", savedOriginalStore.load().screenShareQualityPreset)
        savedOriginalStore.update { it.copy(noiseSuppression = false) }
        assertEquals("original", savedOriginalStore.load().screenShareQualityPreset)

        // Invalid legacy value falls back to Low and does not count as a deliberate preset
        val invalidStore = AppSettingsStore(
            FakeSharedPreferences(mapOf(AppSettingsStore.KEY_SCREEN_SHARE_QUALITY_PRESET to "bogus")),
        )
        assertFalse(invalidStore.hasExplicitScreenShareQualityPreset())
        assertEquals("low", invalidStore.load().screenShareQualityPreset)
    }

    @Test
    fun screenShareSdkOptions_enforceCaptureAndPublishLimitsPerPreset() {
        val lowTrackOpts = ScreenSharePolicy.videoTrackOptionsFor(1080, 2400)
        assertTrue(lowTrackOpts.isScreencast)
        assertEquals(288, lowTrackOpts.captureParams.width)
        assertEquals(640, lowTrackOpts.captureParams.height)
        assertEquals(20, lowTrackOpts.captureParams.maxFps)
        assertFalse(lowTrackOpts.captureParams.adaptOutputToDimensions)

        val lowPubOpts = ScreenSharePolicy.videoPublishOptionsFor(ScreenShareQualityPreset.LOW)
        assertEquals("screen_share", lowPubOpts.name)
        assertFalse(lowPubOpts.simulcast)
        assertEquals(Track.Source.SCREEN_SHARE, lowPubOpts.source)
        assertNotNull(lowPubOpts.videoEncoding)
        assertEquals(500_000, lowPubOpts.videoEncoding?.maxBitrate)
        assertEquals(20, lowPubOpts.videoEncoding?.maxFps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
            lowPubOpts.degradationPreference,
        )

        val lowAudioProfile = ScreenSharePolicy.audioProfileFor(ScreenShareQualityPreset.LOW)
        assertEquals(48_000, lowAudioProfile.sampleRateHz)
        assertEquals(1, lowAudioProfile.channelCount)
        assertFalse(lowAudioProfile.useStereoInput)
        assertEquals(40_000, lowAudioProfile.bitrateBps)

        val lowAudioPubOpts = ScreenSharePolicy.audioPublishOptionsFor(ScreenShareQualityPreset.LOW)
        assertEquals("screen_share_audio", lowAudioPubOpts.name)
        assertEquals(40_000, lowAudioPubOpts.audioBitrate)
        assertFalse(lowAudioPubOpts.dtx)
        assertTrue(lowAudioPubOpts.red)
        assertEquals(Track.Source.SCREEN_SHARE_AUDIO, lowAudioPubOpts.source)

        val smoothTrackOpts = ScreenSharePolicy.videoTrackOptionsFor(1080, 2400, ScreenShareQualityPreset.SMOOTH)
        assertTrue(smoothTrackOpts.isScreencast)
        assertEquals(432, smoothTrackOpts.captureParams.width)
        assertEquals(960, smoothTrackOpts.captureParams.height)
        assertEquals(24, smoothTrackOpts.captureParams.maxFps)
        assertFalse(smoothTrackOpts.captureParams.adaptOutputToDimensions)

        val smoothPubOpts = ScreenSharePolicy.videoPublishOptionsFor(ScreenShareQualityPreset.SMOOTH)
        assertEquals("screen_share", smoothPubOpts.name)
        assertFalse(smoothPubOpts.simulcast)
        assertEquals(Track.Source.SCREEN_SHARE, smoothPubOpts.source)
        assertNotNull(smoothPubOpts.videoEncoding)
        assertEquals(1_000_000, smoothPubOpts.videoEncoding?.maxBitrate)
        assertEquals(24, smoothPubOpts.videoEncoding?.maxFps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE,
            smoothPubOpts.degradationPreference,
        )

        val smoothAudioProfile = ScreenSharePolicy.audioProfileFor(ScreenShareQualityPreset.SMOOTH)
        assertEquals(48_000, smoothAudioProfile.sampleRateHz)
        assertEquals(2, smoothAudioProfile.channelCount)
        assertTrue(smoothAudioProfile.useStereoInput)
        assertEquals(96_000, smoothAudioProfile.bitrateBps)
        assertEquals(96_000, ScreenSharePolicy.audioPublishOptionsFor(ScreenShareQualityPreset.SMOOTH).audioBitrate)

        val origTrackOpts = ScreenSharePolicy.videoTrackOptionsFor(2560, 1440, ScreenShareQualityPreset.ORIGINAL)
        assertTrue(origTrackOpts.isScreencast)
        assertEquals(1280, origTrackOpts.captureParams.width)
        assertEquals(720, origTrackOpts.captureParams.height)
        assertEquals(30, origTrackOpts.captureParams.maxFps)
        assertFalse(origTrackOpts.captureParams.adaptOutputToDimensions)

        val origPubOpts = ScreenSharePolicy.videoPublishOptionsFor(ScreenShareQualityPreset.ORIGINAL)
        assertEquals("screen_share", origPubOpts.name)
        assertFalse(origPubOpts.simulcast)
        assertEquals(Track.Source.SCREEN_SHARE, origPubOpts.source)
        assertEquals(2_500_000, origPubOpts.videoEncoding?.maxBitrate)
        assertEquals(30, origPubOpts.videoEncoding?.maxFps)
        assertEquals(
            RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION,
            origPubOpts.degradationPreference,
        )

        val origAudioProfile = ScreenSharePolicy.audioProfileFor(ScreenShareQualityPreset.ORIGINAL)
        assertEquals(48_000, origAudioProfile.sampleRateHz)
        assertEquals(2, origAudioProfile.channelCount)
        assertTrue(origAudioProfile.useStereoInput)
        assertEquals(96_000, origAudioProfile.bitrateBps)
        assertEquals(96_000, ScreenSharePolicy.audioPublishOptionsFor(ScreenShareQualityPreset.ORIGINAL).audioBitrate)
    }

    @Test
    fun screenShareAudioMonoRoute_channelMasksBytesAndPcmConversion() {
        assertEquals(AudioFormat.CHANNEL_IN_MONO, ScreenAudioPcmChannelRouter.channelMaskFor(1))
        assertEquals(AudioFormat.CHANNEL_IN_STEREO, ScreenAudioPcmChannelRouter.channelMaskFor(2))

        // Low mode (preferred=1) captures mono first, falling back to stereo if an OEM HAL rejects mono
        assertEquals(listOf(1, 2), ScreenAudioPcmChannelRouter.captureChannelCandidates(preferredChannelCount = 1, callbackChannelCount = 1))
        assertEquals(listOf(1, 2), ScreenAudioPcmChannelRouter.captureChannelCandidates(preferredChannelCount = 1, callbackChannelCount = 2))
        // Higher presets (preferred=2) capture stereo first, falling back to mono if needed
        assertEquals(listOf(2, 1), ScreenAudioPcmChannelRouter.captureChannelCandidates(preferredChannelCount = 2, callbackChannelCount = 2))
        assertEquals(listOf(1, 2), ScreenAudioPcmChannelRouter.captureChannelCandidates(preferredChannelCount = 2, callbackChannelCount = 1))

        // 48kHz 10ms PCM16 frame sizing: mono = 960 bytes, stereo = 1920 bytes
        assertEquals(960, ScreenAudioPcmChannelRouter.captureByteCount(outputBytes = 960, outputChannels = 1, captureChannels = 1))
        assertEquals(1920, ScreenAudioPcmChannelRouter.captureByteCount(outputBytes = 960, outputChannels = 1, captureChannels = 2))
        assertEquals(1920, ScreenAudioPcmChannelRouter.captureByteCount(outputBytes = 1920, outputChannels = 2, captureChannels = 2))
        assertEquals(960, ScreenAudioPcmChannelRouter.captureByteCount(outputBytes = 1920, outputChannels = 2, captureChannels = 1))

        // Direct mono -> mono pass-through
        val monoIn = ByteArray(8)
        val monoSamples = intArrayOf(0, 12345, -12345, Short.MIN_VALUE.toInt())
        monoSamples.forEachIndexed { idx, s -> ScreenAudioPcmChannelRouter.writePcm16Le(monoIn, idx * 2, s) }
        val monoOut = ByteArray(8)
        assertEquals(
            8,
            ScreenAudioPcmChannelRouter.convertPcm16Channels(monoIn, monoIn.size, 1, monoOut, monoOut.size, 1),
        )
        assertArrayEquals(monoIn, monoOut)

        // Stereo -> mono downmix (fallback when AudioPlaybackCapture only opens stereo while WebRTC expects mono)
        val stereoPairs = arrayOf(
            1000 to -1000,
            12000 to 4000,
            -10000 to -2000,
            Short.MAX_VALUE.toInt() to Short.MAX_VALUE.toInt(),
            Short.MIN_VALUE.toInt() to Short.MIN_VALUE.toInt(),
        )
        val stereoIn = ByteArray(stereoPairs.size * 4)
        stereoPairs.forEachIndexed { idx, (l, r) ->
            ScreenAudioPcmChannelRouter.writePcm16Le(stereoIn, idx * 4, l)
            ScreenAudioPcmChannelRouter.writePcm16Le(stereoIn, idx * 4 + 2, r)
        }
        val downmixedOut = ByteArray(stereoPairs.size * 2)
        assertEquals(
            downmixedOut.size,
            ScreenAudioPcmChannelRouter.convertPcm16Channels(stereoIn, stereoIn.size, 2, downmixedOut, downmixedOut.size, 1),
        )
        assertEquals(0, ScreenAudioPcmChannelRouter.readPcm16Le(downmixedOut, 0))
        assertEquals(8000, ScreenAudioPcmChannelRouter.readPcm16Le(downmixedOut, 2))
        assertEquals(-6000, ScreenAudioPcmChannelRouter.readPcm16Le(downmixedOut, 4))
        assertEquals(Short.MAX_VALUE.toInt(), ScreenAudioPcmChannelRouter.readPcm16Le(downmixedOut, 6))
        assertEquals(Short.MIN_VALUE.toInt(), ScreenAudioPcmChannelRouter.readPcm16Le(downmixedOut, 8))

        // Mono -> stereo dual-mono upmix (when capture is mono and WebRTC callback expects stereo)
        val upmixedOut = ByteArray(monoSamples.size * 4)
        assertEquals(
            upmixedOut.size,
            ScreenAudioPcmChannelRouter.convertPcm16Channels(monoIn, monoIn.size, 1, upmixedOut, upmixedOut.size, 2),
        )
        monoSamples.forEachIndexed { idx, expected ->
            assertEquals(expected, ScreenAudioPcmChannelRouter.readPcm16Le(upmixedOut, idx * 4))
            assertEquals(expected, ScreenAudioPcmChannelRouter.readPcm16Le(upmixedOut, idx * 4 + 2))
        }
    }

    @Test
    fun frameRateLimiter_enforces20_24And30FpsAcrossRefreshRatesAndIdleGaps() {
        // 60Hz input capped to 20fps (Low preset) over 2 seconds -> 40 frames
        val limiter60To20 = ScreenShareFrameRateLimiter(20)
        var accepted60To20 = 0
        for (i in 0 until 120) {
            val tsNs = (i * 1_000_000_000L) / 60L
            if (limiter60To20.shouldAccept(tsNs)) accepted60To20++
        }
        assertEquals(40, accepted60To20)

        // 90Hz input capped to 20fps over 2 seconds -> 40 frames
        val limiter90To20 = ScreenShareFrameRateLimiter(20)
        var accepted90To20 = 0
        for (i in 0 until 180) {
            val tsNs = (i * 1_000_000_000L) / 90L
            if (limiter90To20.shouldAccept(tsNs)) accepted90To20++
        }
        assertEquals(40, accepted90To20)

        // 120Hz input capped to 20fps over 2 seconds -> 40 frames
        val limiter120To20 = ScreenShareFrameRateLimiter(20)
        var accepted120To20 = 0
        for (i in 0 until 240) {
            val tsNs = (i * 1_000_000_000L) / 120L
            if (limiter120To20.shouldAccept(tsNs)) accepted120To20++
        }
        assertEquals(40, accepted120To20)

        // 60Hz input with +/-1ms vsync jitter capped to 20fps over 2 seconds -> 40 frames
        val limiter60JitterTo20 = ScreenShareFrameRateLimiter(20)
        var accepted60JitterTo20 = 0
        for (i in 0 until 120) {
            val jitterNs = if (i % 2 == 0) -1_000_000L else 1_000_000L
            val tsNs = ((i * 1_000_000_000L) / 60L + jitterNs).coerceAtLeast(0L)
            if (limiter60JitterTo20.shouldAccept(tsNs)) accepted60JitterTo20++
        }
        assertEquals(40, accepted60JitterTo20)

        // 60Hz input capped to 24fps over 2 seconds -> 48 frames
        val limiter60To24 = ScreenShareFrameRateLimiter(24)
        var accepted60To24 = 0
        for (i in 0 until 120) {
            val tsNs = (i * 1_000_000_000L) / 60L
            if (limiter60To24.shouldAccept(tsNs)) accepted60To24++
        }
        assertEquals(48, accepted60To24)

        // 120Hz input capped to 24fps over 2 seconds -> 48 frames
        val limiter120To24 = ScreenShareFrameRateLimiter(24)
        var accepted120To24 = 0
        for (i in 0 until 240) {
            val tsNs = (i * 1_000_000_000L) / 120L
            if (limiter120To24.shouldAccept(tsNs)) accepted120To24++
        }
        assertEquals(48, accepted120To24)

        // 90Hz input capped to 24fps over 2 seconds -> 48 frames
        val limiter90To24 = ScreenShareFrameRateLimiter(24)
        var accepted90To24 = 0
        for (i in 0 until 180) {
            val tsNs = (i * 1_000_000_000L) / 90L
            if (limiter90To24.shouldAccept(tsNs)) accepted90To24++
        }
        assertEquals(48, accepted90To24)

        // 60Hz input with +/-1ms vsync jitter capped to 30fps over 2 seconds -> 60 frames (no drop to 20fps)
        val limiter60To30 = ScreenShareFrameRateLimiter(30)
        var accepted60To30 = 0
        for (i in 0 until 120) {
            val jitterNs = if (i % 2 == 0) -1_000_000L else 1_000_000L
            val tsNs = ((i * 1_000_000_000L) / 60L + jitterNs).coerceAtLeast(0L)
            if (limiter60To30.shouldAccept(tsNs)) accepted60To30++
        }
        assertEquals(60, accepted60To30)

        // Static screen pause (3 seconds idle) -> immediate accept on resume, no catch-up burst
        val idleLimiter = ScreenShareFrameRateLimiter(20)
        assertTrue(idleLimiter.shouldAccept(1_000_000_000L))
        assertTrue(idleLimiter.shouldAccept(4_000_000_000L))
        assertFalse(idleLimiter.shouldAccept(4_016_666_666L))
        assertFalse(idleLimiter.shouldAccept(4_033_333_333L))
        assertTrue(idleLimiter.shouldAccept(4_050_000_000L))

        // Backwards clock jump recovers immediately instead of stalling
        val jumpLimiter = ScreenShareFrameRateLimiter(20)
        assertTrue(jumpLimiter.shouldAccept(10_000_000_000L))
        assertTrue(jumpLimiter.shouldAccept(1_000_000_000L))
        assertFalse(jumpLimiter.shouldAccept(1_016_000_000L))

        // Dynamic FPS update
        jumpLimiter.updateMaxFps(24)
        assertEquals(24, jumpLimiter.currentMaxFps())
        jumpLimiter.updateMaxFps(30)
        assertEquals(30, jumpLimiter.currentMaxFps())
    }

    @Test
    fun foregroundServiceTypeFor_matchesApi26Through35Requirements() {
        assertEquals(0, ScreenSharePolicy.foregroundServiceTypeFor(26, includeMediaProjection = false))
        assertEquals(0, ScreenSharePolicy.foregroundServiceTypeFor(28, includeMediaProjection = true))
        assertEquals(0, ScreenSharePolicy.foregroundServiceTypeFor(29, includeMediaProjection = false))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            ScreenSharePolicy.foregroundServiceTypeFor(29, includeMediaProjection = true),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            ScreenSharePolicy.foregroundServiceTypeFor(30, includeMediaProjection = false),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            ScreenSharePolicy.foregroundServiceTypeFor(30, includeMediaProjection = true),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            ScreenSharePolicy.foregroundServiceTypeFor(35, includeMediaProjection = true),
        )
    }

    @Test
    fun canPublishScreenShareAndAudio_enforcesChannelAndLiveKitPermissions() {
        assertFalse(
            ScreenSharePolicy.canPublishScreenShare(
                canPublish = true,
                canPublishSources = listOf(Track.Source.MICROPHONE, Track.Source.SCREEN_SHARE),
                channelAllowsStream = false,
            )
        )
        assertFalse(
            ScreenSharePolicy.canPublishScreenShare(
                canPublish = false,
                canPublishSources = listOf(Track.Source.SCREEN_SHARE),
                channelAllowsStream = true,
            )
        )
        assertFalse(
            ScreenSharePolicy.canPublishScreenShare(
                canPublish = true,
                canPublishSources = listOf(Track.Source.MICROPHONE, Track.Source.CAMERA),
                channelAllowsStream = true,
            )
        )
        assertTrue(
            ScreenSharePolicy.canPublishScreenShare(
                canPublish = true,
                canPublishSources = listOf(Track.Source.MICROPHONE, Track.Source.SCREEN_SHARE, Track.Source.SCREEN_SHARE_AUDIO),
                channelAllowsStream = true,
            )
        )
        assertFalse(
            ScreenSharePolicy.canPublishScreenShareAudio(
                canPublish = true,
                canPublishSources = listOf(Track.Source.MICROPHONE, Track.Source.SCREEN_SHARE),
                channelAllowsStream = true,
            )
        )
        assertTrue(
            ScreenSharePolicy.canPublishScreenShareAudio(
                canPublish = true,
                canPublishSources = listOf(Track.Source.SCREEN_SHARE_AUDIO),
                channelAllowsStream = true,
            )
        )
        assertFalse(
            ScreenSharePolicy.canPublishScreenShareAudio(
                canPublish = true,
                canPublishSources = listOf(Track.Source.SCREEN_SHARE_AUDIO),
                channelAllowsStream = false,
            )
        )
    }

    @Test
    fun deviceAudioShareSupport_enablesOptInOnApi29PlusOnly() {
        assertEquals(
            DeviceAudioShareSupport.UNSUPPORTED_ANDROID_VERSION,
            ScreenSharePolicy.deviceAudioShareSupport(26),
        )
        assertEquals(
            DeviceAudioShareSupport.UNSUPPORTED_ANDROID_VERSION,
            ScreenSharePolicy.deviceAudioShareSupport(28),
        )
        assertEquals(
            DeviceAudioShareSupport.SUPPORTED_OPT_IN,
            ScreenSharePolicy.deviceAudioShareSupport(29),
        )
        assertEquals(
            DeviceAudioShareSupport.SUPPORTED_OPT_IN,
            ScreenSharePolicy.deviceAudioShareSupport(35),
        )
    }

    @Test
    fun screenShareAudioCompanionIdentity_andMetadataResolution() {
        val owner = "u123:alice"
        val companion = ScreenSharePolicy.screenShareAudioPublisherIdentity(owner)
        assertEquals("u123:alice:screen_share_audio", companion)
        assertTrue(ScreenSharePolicy.isScreenShareAudioCompanionIdentity(companion))
        assertFalse(ScreenSharePolicy.isScreenShareAudioCompanionIdentity(owner))
        assertFalse(ScreenSharePolicy.isScreenShareAudioCompanionIdentity(":screen_share_audio"))
        assertFalse(ScreenSharePolicy.isScreenShareAudioCompanionIdentity(null))

        assertEquals(owner, ScreenSharePolicy.screenShareAudioOwnerIdentity(companion))
        assertEquals(
            owner,
            ScreenSharePolicy.screenShareAudioOwnerIdentity(
                companion,
                """{"kind":"screen_share_audio","ownerIdentity":"u123:alice","ownerUserId":"u123"}""",
            ),
        )
        // Mismatched metadata owner or wrong kind must be rejected
        assertNull(
            ScreenSharePolicy.screenShareAudioOwnerIdentity(
                companion,
                """{"kind":"screen_share_audio","ownerIdentity":"u999:mallory"}""",
            ),
        )
        assertNull(
            ScreenSharePolicy.screenShareAudioOwnerIdentity(
                companion,
                """{"kind":"other","ownerIdentity":"u123:alice"}""",
            ),
        )
        // Regular identity is never treated as a companion even with spoofed metadata
        assertNull(
            ScreenSharePolicy.screenShareAudioOwnerIdentity(
                owner,
                """{"kind":"screen_share_audio","ownerIdentity":"u123:alice"}""",
            ),
        )
    }

    @Test
    fun validateCompanionTokenSubject_rejectsPrimaryIdentityFromOlderServer() {
        val primary = "u123:alice"
        val validCompanionJwt = fakeJwt("""{"sub":"u123:alice:screen_share_audio","video":{"room":"vc1"}}""")
        val olderServerPrimaryJwt = fakeJwt("""{"sub":"u123:alice","video":{"room":"vc1"}}""")
        val wrongOwnerCompanionJwt = fakeJwt("""{"sub":"u999:bob:screen_share_audio","video":{"room":"vc1"}}""")

        assertEquals(
            "u123:alice:screen_share_audio",
            ScreenSharePolicy.validateCompanionTokenSubject(validCompanionJwt, primary),
        )
        assertNull(ScreenSharePolicy.validateCompanionTokenSubject(olderServerPrimaryJwt, primary))
        assertNull(ScreenSharePolicy.validateCompanionTokenSubject(wrongOwnerCompanionJwt, primary))
        assertNull(ScreenSharePolicy.validateCompanionTokenSubject("not-a-jwt", primary))
    }

    @Test
    fun selectPipScreenShareIndex_selectsOnlyWatchedSharesAndPrefersLiveVideo() {
        assertEquals(-1, ScreenSharePolicy.selectPipScreenShareIndex(emptyList()))
        assertFalse(ScreenSharePolicy.hasWatchedScreenShare(emptyList()))
        assertFalse(ScreenSharePolicy.hasWatchedVideoScreenShare(emptyList()))

        val unwatchedLive = VoiceScreenShareTile(
            key = "video:v0",
            participantIdentity = "u0:dave",
            userId = "u0",
            volumeKey = "uid:u0",
            ownerName = "Dave",
            videoTrackSid = "v0",
            audioTrackSid = "a0",
            isWatching = false,
            videoState = ScreenShareVideoState.NOT_WATCHING,
            hasAudioTrack = true,
        )
        val audioOnly = VoiceScreenShareTile(
            key = "audio:a1",
            participantIdentity = "u1:alice",
            userId = "u1",
            volumeKey = "uid:u1",
            ownerName = "Alice",
            videoTrackSid = null,
            audioTrackSid = "a1",
            isWatching = true,
            videoState = ScreenShareVideoState.UNSUPPORTED,
            hasAudioTrack = true,
        )
        val pausedVideo = VoiceScreenShareTile(
            key = "video:v1",
            participantIdentity = "u2:bob",
            userId = "u2",
            volumeKey = "uid:u2",
            ownerName = "Bob",
            videoTrackSid = "v1",
            audioTrackSid = null,
            isWatching = true,
            videoState = ScreenShareVideoState.PAUSED,
        )
        val liveVideo = VoiceScreenShareTile(
            key = "video:v2",
            participantIdentity = "u3:carol",
            userId = "u3",
            volumeKey = "uid:u3",
            ownerName = "Carol",
            videoTrackSid = "v2",
            audioTrackSid = "a2",
            isWatching = true,
            videoState = ScreenShareVideoState.LIVE,
            hasAudioTrack = true,
        )

        // Unwatched shares are never selected for PiP
        assertEquals(-1, ScreenSharePolicy.selectPipScreenShareIndex(listOf(unwatchedLive)))
        assertFalse(ScreenSharePolicy.hasWatchedScreenShare(listOf(unwatchedLive)))
        assertFalse(ScreenSharePolicy.hasWatchedVideoScreenShare(listOf(unwatchedLive)))

        // Watched shares prefer LIVE video > PAUSED video > audio-only, skipping unwatched tiles
        assertEquals(3, ScreenSharePolicy.selectPipScreenShareIndex(listOf(unwatchedLive, audioOnly, pausedVideo, liveVideo)))
        assertEquals(2, ScreenSharePolicy.selectPipScreenShareIndex(listOf(unwatchedLive, audioOnly, pausedVideo)))
        assertEquals(1, ScreenSharePolicy.selectPipScreenShareIndex(listOf(unwatchedLive, audioOnly)))
        assertTrue(ScreenSharePolicy.hasWatchedScreenShare(listOf(unwatchedLive, audioOnly)))
        assertFalse(ScreenSharePolicy.hasWatchedVideoScreenShare(listOf(unwatchedLive, audioOnly)))
        assertTrue(ScreenSharePolicy.hasWatchedVideoScreenShare(listOf(unwatchedLive, pausedVideo)))
    }

    @Test
    fun fullscreenScreenSharePolicy_allowsOnlyWatchedNonCameraVideoAndExitsOnLossLeaveOrPip() {
        val watchedShare = VoiceScreenShareTile(
            key = "video:v1",
            participantIdentity = "u1:alice",
            userId = "u1",
            volumeKey = "uid:u1",
            ownerName = "Alice",
            videoTrackSid = "v1",
            audioTrackSid = "a1",
            isWatching = true,
            videoState = ScreenShareVideoState.LIVE,
            isCamera = false,
            hasAudioTrack = true,
            audioSubscribed = true,
        )
        val secondShare = watchedShare.copy(
            key = "video:v2",
            participantIdentity = "u2:bob",
            userId = "u2",
            volumeKey = "uid:u2",
            ownerName = "Bob",
            videoTrackSid = "v2",
            audioTrackSid = null,
            hasAudioTrack = false,
            audioSubscribed = false,
        )
        val unwatchedShare = watchedShare.copy(
            key = "video:v3",
            isWatching = false,
            videoState = ScreenShareVideoState.NOT_WATCHING,
        )
        val watchedCamera = watchedShare.copy(
            key = "camera:c1",
            videoTrackSid = "c1",
            audioTrackSid = null,
            isCamera = true,
            hasAudioTrack = false,
            audioSubscribed = false,
        )
        val audioOnlyShare = watchedShare.copy(
            key = "audio:a1",
            videoTrackSid = null,
            videoState = ScreenShareVideoState.UNSUPPORTED,
        )
        val unsupportedVideoShare = watchedShare.copy(
            key = "video:v4",
            videoTrackSid = "v4",
            videoState = ScreenShareVideoState.UNSUPPORTED,
        )
        val pausedShare = watchedShare.copy(videoState = ScreenShareVideoState.PAUSED)

        // Only watched non-camera shares with playable video can enter fullscreen
        assertTrue(ScreenSharePolicy.canFullscreenScreenShare(watchedShare))
        assertTrue(ScreenSharePolicy.canFullscreenScreenShare(pausedShare))
        assertFalse(ScreenSharePolicy.canFullscreenScreenShare(watchedCamera))
        assertFalse(ScreenSharePolicy.canFullscreenScreenShare(unwatchedShare))
        assertFalse(ScreenSharePolicy.canFullscreenScreenShare(audioOnlyShare))
        assertFalse(ScreenSharePolicy.canFullscreenScreenShare(unsupportedVideoShare))

        val activeTiles = listOf(watchedCamera, unwatchedShare, watchedShare, secondShare)
        assertEquals(
            "video:v2",
            ScreenSharePolicy.resolveFullscreenShareKey("video:v2", VoicePhase.CONNECTED, inPipMode = false, tiles = activeTiles),
        )
        assertEquals(
            "video:v1",
            ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.RECONNECTING, inPipMode = false, tiles = activeTiles),
        )
        // Camera and unwatched shares cannot be resolved into fullscreen
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("camera:c1", VoicePhase.CONNECTED, inPipMode = false, tiles = activeTiles))
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v3", VoicePhase.CONNECTED, inPipMode = false, tiles = activeTiles))
        // Entering PiP exits fullscreen
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.CONNECTED, inPipMode = true, tiles = activeTiles))
        // Leaving or error exits fullscreen
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.IDLE, inPipMode = false, tiles = activeTiles))
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.ERROR, inPipMode = false, tiles = activeTiles))
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.CONNECTING, inPipMode = false, tiles = activeTiles))
        // Share loss exits fullscreen without switching to another remaining share
        assertNull(ScreenSharePolicy.resolveFullscreenShareKey("video:v1", VoicePhase.CONNECTED, inPipMode = false, tiles = listOf(secondShare)))
        // Stopping watch or losing video exits fullscreen
        assertNull(
            ScreenSharePolicy.resolveFullscreenShareKey(
                "video:v1",
                VoicePhase.CONNECTED,
                inPipMode = false,
                tiles = listOf(watchedShare.copy(isWatching = false, videoState = ScreenShareVideoState.NOT_WATCHING)),
            ),
        )
        assertNull(
            ScreenSharePolicy.resolveFullscreenShareKey(
                "video:v1",
                VoicePhase.CONNECTED,
                inPipMode = false,
                tiles = listOf(watchedShare.copy(videoState = ScreenShareVideoState.UNSUPPORTED)),
            ),
        )
    }

    @Test
    fun channelItem_streamSpeakConnectPermissions() {
        val connectOnly = ChannelItem(
            id = "vc1",
            name = "Voice",
            type = "voice",
            myPermissions = (1L shl ChannelItem.CONNECT).toString(),
        )
        assertTrue(connectOnly.can(ChannelItem.CONNECT))
        assertFalse(connectOnly.can(ChannelItem.SPEAK))
        assertFalse(connectOnly.can(ChannelItem.STREAM))

        val withStream = ChannelItem(
            id = "vc2",
            name = "Stage",
            type = "voice",
            myPermissions = ((1L shl ChannelItem.CONNECT) or (1L shl ChannelItem.SPEAK) or (1L shl ChannelItem.STREAM)).toString(),
        )
        assertTrue(withStream.can(ChannelItem.CONNECT))
        assertTrue(withStream.can(ChannelItem.SPEAK))
        assertTrue(withStream.can(ChannelItem.STREAM))

        val admin = ChannelItem(id = "vc3", name = "Admin", type = "voice", myPermissions = "1")
        assertTrue(admin.can(ChannelItem.STREAM))
    }
}
