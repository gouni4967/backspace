package com.backspace.mobile.voice

import android.content.pm.ServiceInfo
import com.backspace.mobile.data.ChannelItem
import io.livekit.android.room.track.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class ScreenShareAndAudioTest {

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
    fun computeCaptureDimensions_scalesPortraitAndLandscapeToEvenDimensions() {
        val (pw, ph) = ScreenSharePolicy.computeCaptureDimensions(1080, 2400)
        assertEquals(576, pw)
        assertEquals(1280, ph)
        assertEquals(0, pw % 2)
        assertEquals(0, ph % 2)

        val (lw, lh) = ScreenSharePolicy.computeCaptureDimensions(2560, 1440)
        assertEquals(1280, lw)
        assertEquals(720, lh)

        val (oddW, oddH) = ScreenSharePolicy.computeCaptureDimensions(721, 1081)
        assertEquals(720, oddW)
        assertEquals(1080, oddH)

        val (smallW, smallH) = ScreenSharePolicy.computeCaptureDimensions(10, 20)
        assertEquals(64, smallW)
        assertEquals(64, smallH)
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
    fun selectPipScreenShareIndex_prefersLiveVideoOverAudioOnlyOrPaused() {
        assertEquals(-1, ScreenSharePolicy.selectPipScreenShareIndex(emptyList()))

        val audioOnly = VoiceScreenShareTile(
            key = "audio:a1",
            participantIdentity = "u1:alice",
            userId = "u1",
            volumeKey = "uid:u1",
            ownerName = "Alice",
            videoTrackSid = null,
            audioTrackSid = "a1",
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
            videoState = ScreenShareVideoState.LIVE,
            hasAudioTrack = true,
        )

        assertEquals(2, ScreenSharePolicy.selectPipScreenShareIndex(listOf(audioOnly, pausedVideo, liveVideo)))
        assertEquals(1, ScreenSharePolicy.selectPipScreenShareIndex(listOf(audioOnly, pausedVideo)))
        assertEquals(0, ScreenSharePolicy.selectPipScreenShareIndex(listOf(audioOnly)))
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
