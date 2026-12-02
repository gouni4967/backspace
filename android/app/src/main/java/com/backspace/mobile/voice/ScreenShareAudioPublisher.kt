package com.backspace.mobile.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import com.backspace.mobile.net.BackspaceApi
import io.livekit.android.AudioOptions
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

internal class ScreenShareAudioUnsupportedServerException(message: String) : IllegalStateException(message)

internal class ScreenShareAudioPermissionException(message: String) : SecurityException(message)

/**
 * Dedicated secondary LiveKit room publisher for Android 10+ (API 29+) internal
 * playback audio (`Track.Source.SCREEN_SHARE_AUDIO`).
 *
 * Isolating this publisher into its own [Room] with [NoAudioHandler],
 * `disableCommunicationModeWorkaround = true`, `autoSubscribe = false`, and
 * `JavaAudioDeviceModule.setAudioRecordEnabled(false)` ensures:
 * - Hardware microphone capture, mute state, input gain, and audio routing on
 *   the primary voice [Room] remain 100% untouched.
 * - No voice audio leaks into `SCREEN_SHARE_AUDIO` and no device playback audio
 *   mixes into `MICROPHONE`.
 * - Stopping, revoking, or leaving voice tears down both [AudioRecord] and the
 *   dedicated [Room] cleanly.
 */
internal class ScreenShareAudioPublisher(
    private val appContext: Context,
    private val scope: CoroutineScope,
) {
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var audioRoom: Room? = null

    @Volatile
    private var audioTrack: LocalAudioTrack? = null

    @Volatile
    private var playbackCapturer: ScreenAudioPlaybackCapturer? = null

    @Volatile
    private var eventsJob: Job? = null

    @Volatile
    var publishedTrackSid: String? = null
        private set

    suspend fun start(
        authToken: String,
        channelId: String,
        primaryIdentity: String?,
        mediaProjection: MediaProjection,
        onUnexpectedStop: (reason: String?, isPermissionRevoked: Boolean) -> Unit,
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Android 10 (API 29) or higher is required for internal audio capture")
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw ScreenShareAudioPermissionException("RECORD_AUDIO permission is required for internal audio capture")
        }
        if (stopped.get()) {
            throw CancellationException("ScreenShareAudioPublisher already stopped")
        }

        val tokenResp = BackspaceApi.getLiveKitToken(
            token = authToken,
            channelId = channelId,
            purpose = ScreenSharePolicy.SCREEN_SHARE_AUDIO_TOKEN_PURPOSE,
        )
        if (stopped.get()) {
            throw CancellationException("ScreenShareAudioPublisher stopped during token fetch")
        }

        val validatedSubject = ScreenSharePolicy.validateCompanionTokenSubject(
            jwt = tokenResp.token,
            primaryIdentity = primaryIdentity,
        ) ?: throw ScreenShareAudioUnsupportedServerException(
            "Server did not issue a dedicated screen_share_audio publisher token",
        )

        val dedicatedRoom = LiveKit.create(
            appContext = appContext,
            options = RoomOptions(
                audioTrackCaptureDefaults = LocalAudioTrackOptions(
                    noiseSuppression = false,
                    echoCancellation = false,
                    autoGainControl = false,
                    highPassFilter = false,
                    typingNoiseDetection = false,
                ),
            ),
            overrides = LiveKitOverrides(
                audioOptions = AudioOptions(
                    audioHandler = NoAudioHandler(),
                    disableCommunicationModeWorkaround = true,
                    javaAudioDeviceModuleCustomizer = { builder ->
                        builder.setUseHardwareAcousticEchoCanceler(false)
                        builder.setUseHardwareNoiseSuppressor(false)
                        builder.setUseStereoInput(true)
                        builder.setUseStereoOutput(false)
                        builder.setInputSampleRate(CAPTURE_SAMPLE_RATE_HZ)
                    },
                ),
            ),
        )
        audioRoom = dedicatedRoom

        try {
            val javaAdm = dedicatedRoom.lkObjects.audioDeviceModule as? JavaAudioDeviceModule
                ?: throw IllegalStateException("Dedicated audio publisher lacks JavaAudioDeviceModule")
            // Prevent opening the hardware microphone on the dedicated publisher room;
            // WebRtcAudioRecord runs its callback loop and reads PCM solely from our
            // AudioPlaybackCapture callback.
            javaAdm.setAudioRecordEnabled(false)

            if (stopped.get()) {
                throw CancellationException("ScreenShareAudioPublisher stopped before connect")
            }

            dedicatedRoom.connect(
                url = tokenResp.url,
                token = tokenResp.token,
                options = ConnectOptions(
                    autoSubscribe = false,
                    audio = false,
                    video = false,
                ),
            )
            if (stopped.get()) {
                throw CancellationException("ScreenShareAudioPublisher stopped after connect")
            }

            val perms = dedicatedRoom.localParticipant.permissions
            if (!ScreenSharePolicy.canPublishScreenShareAudio(
                    canPublish = perms?.canPublish,
                    canPublishSources = perms?.canPublishSources,
                    channelAllowsStream = true,
                )
            ) {
                throw ScreenShareAudioPermissionException("LiveKit grant does not allow SCREEN_SHARE_AUDIO")
            }

            val capturer = ScreenAudioPlaybackCapturer(
                mediaProjection = mediaProjection,
                onCaptureError = { errorDetail ->
                    if (!stopped.get()) {
                        onUnexpectedStop(errorDetail, false)
                    }
                },
            )
            playbackCapturer = capturer

            val track = dedicatedRoom.localParticipant.createAudioTrack(
                name = "screen_share_audio",
                options = LocalAudioTrackOptions(
                    noiseSuppression = false,
                    echoCancellation = false,
                    autoGainControl = false,
                    highPassFilter = false,
                    typingNoiseDetection = false,
                ),
            )
            audioTrack = track
            track.setAudioBufferCallback(capturer)

            dedicatedRoom.localParticipant.publishAudioTrack(
                track = track,
                options = AudioTrackPublishOptions(
                    name = "screen_share_audio",
                    audioBitrate = ScreenSharePolicy.SCREEN_SHARE_AUDIO_BITRATE_BPS,
                    dtx = false,
                    red = true,
                    source = Track.Source.SCREEN_SHARE_AUDIO,
                ),
            )

            if (stopped.get()) {
                throw CancellationException("ScreenShareAudioPublisher stopped after publish")
            }

            val publication = dedicatedRoom.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE_AUDIO)
                ?: throw IllegalStateException("SCREEN_SHARE_AUDIO publication missing after publish ($validatedSubject)")
            publishedTrackSid = publication.sid

            eventsJob = scope.launch {
                dedicatedRoom.events.collect { event ->
                    if (stopped.get()) return@collect
                    when (event) {
                        is RoomEvent.ParticipantPermissionsChanged -> {
                            if (event.participant === dedicatedRoom.localParticipant) {
                                val updated = dedicatedRoom.localParticipant.permissions
                                if (!ScreenSharePolicy.canPublishScreenShareAudio(
                                        canPublish = updated?.canPublish,
                                        canPublishSources = updated?.canPublishSources,
                                        channelAllowsStream = true,
                                    )
                                ) {
                                    onUnexpectedStop(null, true)
                                }
                            }
                        }

                        is RoomEvent.TrackUnpublished -> {
                            if (event.participant === dedicatedRoom.localParticipant &&
                                event.publication.source == Track.Source.SCREEN_SHARE_AUDIO
                            ) {
                                onUnexpectedStop(null, false)
                            }
                        }

                        is RoomEvent.Disconnected -> {
                            onUnexpectedStop(event.reason?.name, false)
                        }

                        else -> Unit
                    }
                }
            }

            return publication.sid
        } catch (t: Throwable) {
            stop()
            throw t
        }
    }

    fun stop() {
        stopped.set(true)
        publishedTrackSid = null

        val job = eventsJob
        eventsJob = null
        job?.cancel()

        val capturer = playbackCapturer
        playbackCapturer = null
        runCatching { capturer?.stop() }

        val track = audioTrack
        audioTrack = null
        val lkRoom = audioRoom
        audioRoom = null

        if (track != null) {
            runCatching { track.setAudioBufferCallback(null) }
            if (lkRoom != null) {
                runCatching { lkRoom.localParticipant.unpublishTrack(track, stopOnUnpublish = true) }
            }
            runCatching { track.stop() }
            runCatching { track.dispose() }
        }
        if (lkRoom != null) {
            runCatching { lkRoom.disconnect() }
            runCatching { lkRoom.release() }
        }
    }

    companion object {
        private const val CAPTURE_SAMPLE_RATE_HZ = 48_000
    }
}
