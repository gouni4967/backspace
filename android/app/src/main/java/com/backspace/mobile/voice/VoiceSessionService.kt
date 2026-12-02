package com.backspace.mobile.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.backspace.mobile.AppStrings
import com.backspace.mobile.MainActivity
import com.backspace.mobile.R
import com.backspace.mobile.data.AppSettings
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.net.BackspaceApi
import com.twilio.audioswitch.AudioDevice
import io.livekit.android.AudioOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioBufferCallback
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

class VoiceSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class BoundRenderer(
        val sessionId: Long,
        val trackSid: String?,
        val track: RemoteVideoTrack?,
        val initialized: Boolean,
    )

    private lateinit var volumeStore: VoiceVolumeStore
    private lateinit var settingsStore: AppSettingsStore

    private class WsAuthRejectedException(message: String) : IllegalStateException(message)

    private var sessionJob: Job? = null
    private var pingJob: Job? = null
    private var wsReconnectJob: Job? = null
    private var roomEventsJob: Job? = null
    private var webSocket: WebSocket? = null
    private var room: Room? = null
    private var audioSwitchHandler: AudioSwitchHandler? = null
    private var appliedAudioOptions: LocalAudioTrackOptions? = null
    @Volatile private var currentInputGain: Float = 1f
    private var activeSessionId: Long = 0L
    private var activeToken: String? = null
    private var activeChannelId: String? = null
    private var activeChannelName: String? = null
    private var wsReadyForSession: Boolean = false
    private var wsReconnectAttempt: Int = 0
    private var muted: Boolean = false

    private val remoteScreenVideoTracks = LinkedHashMap<String, RemoteVideoTrack>()
    private val remoteAudioTracksByKey = LinkedHashMap<Pair<String, RemoteAudioTrackType>, MutableMap<String, RemoteAudioTrack>>()
    private val appliedGainsByTrackSid = HashMap<String, Double>()
    private val failedTrackReasons = HashMap<String, String>()
    private val attachedRenderers = LinkedHashMap<TextureViewRenderer, BoundRenderer>()

    private val micAudioCallback = object : AudioBufferCallback {
        private var lastMeterUpdateMs = 0L

        override fun onBuffer(
            buffer: ByteBuffer,
            audioFormat: Int,
            channelCount: Int,
            sampleRate: Int,
            bytesRead: Int,
            captureTimeNs: Long,
        ): Long {
            val gain = currentInputGain
            val count = bytesRead.coerceIn(0, buffer.capacity())
            if (count <= 0) return captureTimeNs
            buffer.order(ByteOrder.nativeOrder()).position(0)
            var sumSq = 0.0
            var sampleCount = 0
            val applyGain = abs(gain - 1f) > 0.005f
            when (audioFormat) {
                AudioFormat.ENCODING_PCM_16BIT,
                AudioFormat.ENCODING_DEFAULT,
                -> {
                    val shorts = buffer.asShortBuffer()
                    val n = (count / 2).coerceAtMost(shorts.capacity())
                    for (i in 0 until n) {
                        val raw = shorts[i].toInt()
                        val scaled = if (applyGain) {
                            (raw * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        } else {
                            raw
                        }
                        if (applyGain) shorts.put(i, scaled.toShort())
                        val norm = scaled / 32768.0
                        sumSq += norm * norm
                    }
                    sampleCount = n
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val floats = buffer.asFloatBuffer()
                    val n = (count / 4).coerceAtMost(floats.capacity())
                    for (i in 0 until n) {
                        val raw = floats[i]
                        val scaled = if (applyGain) (raw * gain).coerceIn(-1f, 1f) else raw
                        if (applyGain) floats.put(i, scaled)
                        sumSq += scaled.toDouble() * scaled.toDouble()
                    }
                    sampleCount = n
                }
                AudioFormat.ENCODING_PCM_8BIT -> {
                    for (i in 0 until count) {
                        val centered = (buffer[i].toInt() and 0xFF) - 128
                        val scaled = if (applyGain) (centered * gain).toInt().coerceIn(-128, 127) else centered
                        if (applyGain) buffer.put(i, (scaled + 128).toByte())
                        val norm = scaled / 128.0
                        sumSq += norm * norm
                    }
                    sampleCount = count
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (sampleCount > 0 && now - lastMeterUpdateMs >= 60L) {
                lastMeterUpdateMs = now
                val rms = sqrt(sumSq / sampleCount).toFloat()
                VoiceStateStore.setMicLevel((rms * 4.5f).coerceIn(0f, 1f))
            }
            return captureTimeNs
        }
    }

    private fun loc(): Context = AppSettingsStore.localizedContext(this)
    private fun wsReconnectingMessage(): String = loc().getString(R.string.voice_service_ws_reconnecting)

    override fun attachBaseContext(newBase: Context) {
        val wrapped = AppSettingsStore.applyAppConfig(newBase)
        AppStrings.init(wrapped)
        super.attachBaseContext(wrapped)
    }

    override fun onCreate() {
        super.onCreate()
        AppStrings.init(applicationContext)
        volumeStore = VoiceVolumeStore(applicationContext)
        settingsStore = AppSettingsStore(applicationContext)
        currentInputGain = (settingsStore.load().inputVolumePercent / 100f).coerceIn(0f, 2f)
        activeInstance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_JOIN -> {
                val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                val channelId = intent.getStringExtra(EXTRA_CHANNEL_ID).orEmpty()
                val channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME).orEmpty().ifBlank { channelId }
                if (token.isBlank() || channelId.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startMicForeground(channelName, loc().getString(R.string.voice_service_connecting))
                sessionJob?.cancel()
                sessionJob = serviceScope.launch {
                    joinChannel(token, channelId, channelName, intent.getBooleanExtra(EXTRA_START_MUTED, false))
                }
            }

            ACTION_TOGGLE_MUTE -> {
                serviceScope.launch {
                    toggleMute()
                }
            }

            ACTION_LEAVE -> {
                val hadCall = room != null || activeSessionId != 0L
                sessionJob?.cancel()
                teardownSession(sendLeave = true)
                VoiceStateStore.reset()
                if (hadCall) {
                    AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.LEAVE, forceVoiceUsage = false)
                }
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        sessionJob?.cancel()
        teardownSession(sendLeave = true)
        if (activeInstance === this) activeInstance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun joinChannel(token: String, channelId: String, channelName: String, startMuted: Boolean) {
        teardownSession(sendLeave = true)
        val sessionId = ++sessionCounter
        activeSessionId = sessionId
        activeToken = token
        activeChannelId = channelId
        activeChannelName = channelName
        wsReadyForSession = false
        wsReconnectAttempt = 0
        muted = startMuted

        VoiceStateStore.update {
            VoiceUiState(
                sessionId = sessionId,
                phase = VoicePhase.CONNECTING,
                channelId = channelId,
                channelName = channelName,
                muted = startMuted,
                wsReady = false,
                message = loc().getString(R.string.active_voice_connecting_msg),
            )
        }

        try {
            val lk = BackspaceApi.getLiveKitToken(token, channelId)
            openAuthenticatedWebSocket(token, channelId, sessionId)

            val appSettings = settingsStore.load()
            currentInputGain = (appSettings.inputVolumePercent / 100f).coerceIn(0f, 2f)
            val captureDefaults = captureOptionsFor(appSettings)
            appliedAudioOptions = captureDefaults
            val handler = AudioSwitchHandler(applicationContext).apply {
                preferredDeviceList = preferredDevicesFor(appSettings.outputRoute)
                audioDeviceChangeListener = { _, selected ->
                    if (activeSessionId == sessionId) {
                        VoiceStateStore.update { it.copy(activeOutputDeviceName = formatAudioDeviceName(selected)) }
                    }
                }
            }
            audioSwitchHandler = handler

            val lkRoom = LiveKit.create(
                appContext = applicationContext,
                options = RoomOptions(
                    audioTrackCaptureDefaults = captureDefaults,
                    videoTrackCaptureDefaults = videoCaptureOptionsFor(appSettings),
                ),
                overrides = LiveKitOverrides(
                    audioOptions = AudioOptions(
                        audioHandler = handler,
                        javaAudioDeviceModuleCustomizer = { builder ->
                            val allowHw = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            builder.setUseHardwareAcousticEchoCanceler(allowHw && appSettings.echoCancellation)
                            builder.setUseHardwareNoiseSuppressor(allowHw && appSettings.noiseSuppression)
                        },
                    ),
                ),
            )
            room = lkRoom
            roomEventsJob = serviceScope.launch {
                lkRoom.events.collect { event ->
                    handleRoomEvent(lkRoom, event)
                }
            }

            lkRoom.connect(lk.url, lk.token)
            lkRoom.localParticipant.setMicrophoneEnabled(!startMuted)
            attachMicBufferCallback(lkRoom)
            refreshRoomState(lkRoom)

            VoiceStateStore.update {
                it.copy(
                    phase = VoicePhase.CONNECTED,
                    muted = startMuted,
                    message = if (wsReadyForSession) null else wsReconnectingMessage(),
                    activeOutputDeviceName = formatAudioDeviceName(handler.selectedAudioDevice),
                )
            }
            AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.JOIN, forceVoiceUsage = true)
            updateNotification(channelName, loc().getString(if (startMuted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            teardownSession(sendLeave = true)
            VoiceStateStore.update {
                VoiceUiState(
                    phase = VoicePhase.ERROR,
                    channelId = channelId,
                    channelName = channelName,
                    message = e.message ?: loc().getString(R.string.active_voice_failed_msg),
                )
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun openAuthenticatedWebSocket(token: String, channelId: String, sessionId: Long) {
        val readyDeferred = CompletableDeferred<Unit>()
        val request = Request.Builder().url(BackspaceApi.wsUrl()).build()
        val ws = BackspaceApi.httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val authMsg = JSONObject()
                    .put("type", "auth")
                    .put("token", token)
                    .put("client", "mobile")
                    .toString()
                webSocket.send(authMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (json.optString("type")) {
                    "ready" -> {
                        if (!readyDeferred.isCompleted) readyDeferred.complete(Unit)
                    }

                    "voice_disconnected" -> {
                        val disconnectedChannelId = json.optString("channelId")
                        serviceScope.launch {
                            if (activeSessionId == sessionId &&
                                this@VoiceSessionService.webSocket === webSocket &&
                                (disconnectedChannelId.isBlank() || disconnectedChannelId == activeChannelId)
                            ) {
                                handleServerVoiceDisconnected(sessionId)
                            }
                        }
                    }

                    "error" -> {
                        val err = json.optString("message").ifBlank { json.optString("error", loc().getString(R.string.voice_service_ws_auth_error)) }
                        if (!readyDeferred.isCompleted) {
                            val failure = if (isTerminalAuthError(err)) {
                                WsAuthRejectedException(err)
                            } else {
                                IllegalStateException(err)
                            }
                            readyDeferred.completeExceptionally(failure)
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(t)
                }
                serviceScope.launch {
                    handleVoiceWebSocketLost(webSocket, sessionId, wsReconnectingMessage())
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException(loc().getString(R.string.voice_service_ws_closed, code)))
                }
                serviceScope.launch {
                    handleVoiceWebSocketLost(webSocket, sessionId, wsReconnectingMessage())
                }
            }
        })
        val prevWs = webSocket
        webSocket = ws
        if (prevWs != null && prevWs !== ws) {
            runCatching { prevWs.close(1000, "replaced") }
        }

        try {
            withTimeout(10_000L) {
                readyDeferred.await()
            }
        } catch (t: Throwable) {
            if (webSocket === ws) {
                webSocket = null
            }
            runCatching { ws.cancel() }
            throw t
        }

        if (activeSessionId != sessionId || webSocket !== ws) {
            runCatching { ws.close(1000, "stale") }
            throw CancellationException("Voice session changed")
        }

        val joinMsg = JSONObject()
            .put("type", "voice_join")
            .put("channelId", channelId)
            .toString()
        if (!ws.send(joinMsg)) {
            if (webSocket === ws) {
                webSocket = null
            }
            runCatching { ws.cancel() }
            throw IllegalStateException(loc().getString(R.string.voice_service_join_send_failed))
        }
        wsReadyForSession = true
        wsReconnectAttempt = 0
        VoiceStateStore.update { current ->
            if (current.sessionId != sessionId) current
            else current.copy(
                wsReady = true,
                message = if (current.phase == VoicePhase.CONNECTED && !current.wsReady) null else current.message,
            )
        }

        startWebSocketPingLoop(ws, sessionId)
    }

    private fun startWebSocketPingLoop(ws: WebSocket, sessionId: Long) {
        pingJob?.cancel()
        pingJob = serviceScope.launch {
            val pingPayload = JSONObject().put("type", "ping").toString()
            while (isActive && activeSessionId == sessionId && webSocket === ws) {
                delay(20_000L)
                if (activeSessionId != sessionId || webSocket !== ws) break
                if (!runCatching { ws.send(pingPayload) }.getOrDefault(false)) {
                    handleVoiceWebSocketLost(ws, sessionId, wsReconnectingMessage())
                    break
                }
            }
        }
    }

    private fun handleVoiceWebSocketLost(lostWs: WebSocket, sessionId: Long, statusMessage: String?) {
        if (activeSessionId != sessionId || webSocket !== lostWs) return
        webSocket = null
        pingJob?.cancel()
        pingJob = null
        val shouldRecover = wsReadyForSession
        wsReadyForSession = false
        VoiceStateStore.update { current ->
            if (current.sessionId != sessionId) current
            else current.copy(
                wsReady = false,
                message = if (current.phase == VoicePhase.CONNECTED && !statusMessage.isNullOrBlank()) statusMessage else current.message,
            )
        }
        if (shouldRecover) {
            scheduleWebSocketReconnect(sessionId, immediate = false)
        }
    }

    private fun scheduleWebSocketReconnect(sessionId: Long, immediate: Boolean) {
        if (activeSessionId != sessionId) return
        val token = activeToken
        val channelId = activeChannelId
        if (token.isNullOrBlank() || channelId.isNullOrBlank()) return
        if (wsReconnectJob?.isActive == true) {
            if (!immediate) return
            wsReconnectJob?.cancel()
        }
        wsReconnectJob = serviceScope.launch {
            if (immediate) {
                wsReconnectAttempt = 0
            }
            while (isActive && activeSessionId == sessionId && activeChannelId == channelId) {
                val delayMs = if (immediate && wsReconnectAttempt == 0) 0L else nextWsReconnectDelayMs(wsReconnectAttempt)
                if (delayMs > 0L) {
                    delay(delayMs)
                }
                if (!isActive || activeSessionId != sessionId || activeChannelId != channelId) return@launch
                wsReconnectAttempt++
                try {
                    openAuthenticatedWebSocket(token, channelId, sessionId)
                    return@launch
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: WsAuthRejectedException) {
                    handleServerVoiceDisconnected(sessionId)
                    return@launch
                } catch (_: Exception) {
                    VoiceStateStore.update { current ->
                        if (current.sessionId != sessionId) current
                        else current.copy(
                            wsReady = false,
                            message = if (current.phase == VoicePhase.CONNECTED) wsReconnectingMessage() else current.message,
                        )
                    }
                }
            }
        }
    }

    private fun ensureVoiceWebSocketSynced(sessionId: Long) {
        if (activeSessionId != sessionId) return
        val channelId = activeChannelId ?: return
        val ws = webSocket
        if (ws != null && wsReadyForSession) {
            val joinMsg = JSONObject()
                .put("type", "voice_join")
                .put("channelId", channelId)
                .toString()
            if (!runCatching { ws.send(joinMsg) }.getOrDefault(false)) {
                handleVoiceWebSocketLost(ws, sessionId, wsReconnectingMessage())
            }
        } else {
            scheduleWebSocketReconnect(sessionId, immediate = true)
        }
    }

    private fun handleServerVoiceDisconnected(sessionId: Long) {
        if (activeSessionId != sessionId) return
        sessionJob?.cancel()
        teardownSession(sendLeave = false)
        VoiceStateStore.reset()
        AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.DISCONNECT, forceVoiceUsage = false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isTerminalAuthError(message: String): Boolean {
        return message.contains("Invalid token", ignoreCase = true) ||
            message.contains("revoked", ignoreCase = true) ||
            message.contains("deleted", ignoreCase = true)
    }

    private fun handleRoomEvent(lkRoom: Room, event: RoomEvent) {
        if (room !== lkRoom) return
        when (event) {
            is RoomEvent.Connected -> {
                refreshRoomState(lkRoom)
                VoiceStateStore.update {
                    it.copy(
                        phase = VoicePhase.CONNECTED,
                        message = if (wsReadyForSession) null else wsReconnectingMessage(),
                    )
                }
                updateNotification(activeChannelName.orEmpty(), loc().getString(if (muted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on))
            }

            is RoomEvent.Reconnecting -> {
                val msg = loc().getString(R.string.voice_service_reconnecting)
                VoiceStateStore.update { it.copy(phase = VoicePhase.RECONNECTING, message = msg) }
                updateNotification(activeChannelName.orEmpty(), msg)
            }

            is RoomEvent.Reconnected -> {
                appliedGainsByTrackSid.clear()
                refreshRoomState(lkRoom)
                ensureVoiceWebSocketSynced(activeSessionId)
                VoiceStateStore.update {
                    it.copy(
                        phase = VoicePhase.CONNECTED,
                        message = if (wsReadyForSession) null else wsReconnectingMessage(),
                    )
                }
                updateNotification(activeChannelName.orEmpty(), loc().getString(if (muted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on))
            }

            is RoomEvent.TrackSubscribed -> {
                failedTrackReasons.remove(event.publication.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackUnsubscribed -> {
                detachRenderersForTrack(event.publications.sid, event.track as? RemoteVideoTrack)
                appliedGainsByTrackSid.remove(event.publications.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackUnpublished -> {
                failedTrackReasons.remove(event.publication.sid)
                detachRenderersForTrack(event.publication.sid, event.publication.track as? RemoteVideoTrack)
                appliedGainsByTrackSid.remove(event.publication.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackSubscriptionFailed -> {
                failedTrackReasons[event.sid] = formatSubscriptionError(event.exception)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ParticipantDisconnected -> {
                event.participant.trackPublications.values.forEach { pub ->
                    failedTrackReasons.remove(pub.sid)
                    appliedGainsByTrackSid.remove(pub.sid)
                    detachRenderersForTrack(pub.sid, pub.track as? RemoteVideoTrack)
                }
                AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.PARTICIPANT_LEAVE, forceVoiceUsage = true)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ParticipantConnected -> {
                AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.PARTICIPANT_JOIN, forceVoiceUsage = true)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ActiveSpeakersChanged,
            is RoomEvent.TrackMuted,
            is RoomEvent.TrackUnmuted,
            is RoomEvent.TrackPublished,
            is RoomEvent.TrackStreamStateChanged,
            is RoomEvent.TrackSubscriptionPermissionChanged,
            is RoomEvent.ParticipantNameChanged -> {
                refreshRoomState(lkRoom)
            }

            is RoomEvent.Disconnected -> {
                val sendLeave = event.reason != DisconnectReason.DUPLICATE_IDENTITY
                teardownSession(sendLeave = sendLeave)
                VoiceStateStore.reset()
                AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.DISCONNECT, forceVoiceUsage = false)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            else -> Unit
        }
    }

    private fun refreshRoomState(lkRoom: Room) {
        val nextVideoTracks = LinkedHashMap<String, RemoteVideoTrack>()
        val nextAudioTracks = LinkedHashMap<Pair<String, RemoteAudioTrackType>, MutableMap<String, RemoteAudioTrack>>()
        val activeAudioSids = HashSet<String>()
        val shareTiles = mutableListOf<VoiceScreenShareTile>()

        val l = loc()
        val tiles = buildList {
            val local = lkRoom.localParticipant
            val localRawId = local.identity?.value.orEmpty()
            val (localUserId, localName) = parseIdentity(localRawId, local.name, l.getString(R.string.common_me))
            val localMuted = muted || !local.isMicrophoneEnabled()
            add(
                VoiceParticipant(
                    identity = localRawId.ifBlank { "local" },
                    userId = localUserId,
                    volumeKey = VoiceVolumeStore.volumeKeyFor(localUserId, localRawId, local.sid.value),
                    name = localName,
                    isLocal = true,
                    isMuted = localMuted,
                    isSpeaking = local.isSpeaking && !localMuted,
                    hasMicTrack = false,
                )
            )
            lkRoom.remoteParticipants.values.forEach { remote ->
                val rawId = remote.identity?.value.orEmpty()
                val (uid, label) = parseIdentity(rawId, remote.name, l.getString(R.string.voice_service_participant_fallback))
                val volumeKey = VoiceVolumeStore.volumeKeyFor(uid, rawId, remote.sid.value)
                val pubs = remote.trackPublications.values

                val micPubs = pubs.filter { it.kind == Track.Kind.AUDIO && it.source == Track.Source.MICROPHONE }
                val shareAudioPubs = pubs
                    .filter { it.kind == Track.Kind.AUDIO && it.source == Track.Source.SCREEN_SHARE_AUDIO }
                    .sortedBy { it.sid }
                val unknownAudioPubs = pubs.filter {
                    it.kind == Track.Kind.AUDIO &&
                        it.source != Track.Source.MICROPHONE &&
                        it.source != Track.Source.SCREEN_SHARE_AUDIO
                }
                val screenVideoPubs = pubs
                    .filter { it.kind == Track.Kind.VIDEO && it.source == Track.Source.SCREEN_SHARE }
                    .sortedBy { it.sid }

                val micMix = volumeStore.get(volumeKey, RemoteAudioTrackType.MICROPHONE)
                val shareMix = volumeStore.get(volumeKey, RemoteAudioTrackType.SCREEN_SHARE_AUDIO)

                micPubs.forEach { pub ->
                    val audioTrack = pub.track as? RemoteAudioTrack ?: return@forEach
                    if (pub.subscribed) {
                        activeAudioSids.add(pub.sid)
                        nextAudioTracks
                            .getOrPut(volumeKey to RemoteAudioTrackType.MICROPHONE) { LinkedHashMap() }[pub.sid] = audioTrack
                    }
                }

                shareAudioPubs.forEach { pub ->
                    val audioTrack = pub.track as? RemoteAudioTrack ?: return@forEach
                    if (pub.subscribed) {
                        activeAudioSids.add(pub.sid)
                        nextAudioTracks
                            .getOrPut(volumeKey to RemoteAudioTrackType.SCREEN_SHARE_AUDIO) { LinkedHashMap() }[pub.sid] = audioTrack
                    }
                }

                val remoteMuted = micPubs.isEmpty() || micPubs.all { it.muted }
                add(
                    VoiceParticipant(
                        identity = rawId.ifBlank { label },
                        userId = uid,
                        volumeKey = volumeKey,
                        name = label,
                        isLocal = false,
                        isMuted = remoteMuted,
                        isSpeaking = remote.isSpeaking && !remoteMuted,
                        hasMicTrack = micPubs.isNotEmpty(),
                        micVolumePercent = micMix.volumePercent,
                        micMutedLocally = micMix.muted,
                        hasUnsupportedAudioTrack = unknownAudioPubs.isNotEmpty(),
                    )
                )

                val ownerIdentity = rawId.ifBlank { label }
                if (screenVideoPubs.isNotEmpty()) {
                    screenVideoPubs.forEachIndexed { idx, videoPub ->
                        val remoteVideoPub = videoPub as? RemoteTrackPublication
                        val videoTrack = videoPub.track as? RemoteVideoTrack
                        val failure = failedTrackReasons[videoPub.sid]
                        val permissionDenied = remoteVideoPub != null && !remoteVideoPub.subscriptionAllowed
                        val (videoState, videoMsg) = when {
                            failure != null -> ScreenShareVideoState.UNSUPPORTED to l.getString(R.string.voice_service_share_play_failed, failure)
                            permissionDenied -> ScreenShareVideoState.UNSUPPORTED to l.getString(R.string.voice_service_share_no_permission)
                            videoPub.muted -> ScreenShareVideoState.MUTED to l.getString(R.string.voice_service_share_paused)
                            videoTrack == null || !videoPub.subscribed -> ScreenShareVideoState.CONNECTING to l.getString(R.string.voice_service_share_connecting)
                            videoTrack.streamState == Track.StreamState.PAUSED -> ScreenShareVideoState.PAUSED to l.getString(R.string.voice_service_share_video_paused)
                            else -> ScreenShareVideoState.LIVE to null
                        }
                        if (videoTrack != null && videoPub.subscribed && !videoPub.muted && !permissionDenied && failure == null) {
                            nextVideoTracks[videoPub.sid] = videoTrack
                        }

                        val pairedAudioPub = if (idx == 0) shareAudioPubs.firstOrNull() else shareAudioPubs.getOrNull(idx)
                        val audioStatus = pairedAudioPub?.let { audioPub ->
                            val remoteAudioPub = audioPub as? RemoteTrackPublication
                            when {
                                failedTrackReasons[audioPub.sid] != null -> l.getString(R.string.voice_service_share_audio_failed, failedTrackReasons[audioPub.sid])
                                remoteAudioPub != null && !remoteAudioPub.subscriptionAllowed -> l.getString(R.string.voice_service_share_audio_no_permission)
                                !audioPub.subscribed -> l.getString(R.string.voice_service_share_audio_connecting)
                                else -> null
                            }
                        }
                        shareTiles.add(
                            VoiceScreenShareTile(
                                key = "video:${videoPub.sid}",
                                participantIdentity = ownerIdentity,
                                userId = uid,
                                volumeKey = volumeKey,
                                ownerName = label,
                                videoTrackSid = videoPub.sid,
                                audioTrackSid = pairedAudioPub?.sid,
                                videoState = videoState,
                                videoStatusMessage = videoMsg,
                                hasAudioTrack = pairedAudioPub != null,
                                audioSubscribed = pairedAudioPub?.subscribed == true && pairedAudioPub.track is RemoteAudioTrack,
                                audioMutedByPublisher = pairedAudioPub?.muted == true,
                                audioVolumePercent = shareMix.volumePercent,
                                audioMutedLocally = shareMix.muted,
                                audioStatusMessage = audioStatus,
                            )
                        )
                    }
                } else if (shareAudioPubs.isNotEmpty()) {
                    shareAudioPubs.forEach { audioPub ->
                        val remoteAudioPub = audioPub as? RemoteTrackPublication
                        val audioStatus = when {
                            failedTrackReasons[audioPub.sid] != null -> l.getString(R.string.voice_service_share_audio_failed, failedTrackReasons[audioPub.sid])
                            remoteAudioPub != null && !remoteAudioPub.subscriptionAllowed -> l.getString(R.string.voice_service_share_audio_no_permission)
                            !audioPub.subscribed -> l.getString(R.string.voice_service_share_audio_connecting)
                            else -> null
                        }
                        shareTiles.add(
                            VoiceScreenShareTile(
                                key = "audio:${audioPub.sid}",
                                participantIdentity = ownerIdentity,
                                userId = uid,
                                volumeKey = volumeKey,
                                ownerName = label,
                                videoTrackSid = null,
                                audioTrackSid = audioPub.sid,
                                videoState = ScreenShareVideoState.UNSUPPORTED,
                                videoStatusMessage = l.getString(R.string.voice_service_share_audio_only),
                                hasAudioTrack = true,
                                audioSubscribed = audioPub.subscribed && audioPub.track is RemoteAudioTrack,
                                audioMutedByPublisher = audioPub.muted,
                                audioVolumePercent = shareMix.volumePercent,
                                audioMutedLocally = shareMix.muted,
                                audioStatusMessage = audioStatus,
                            )
                        )
                    }
                }
            }
        }

        remoteScreenVideoTracks.clear()
        remoteScreenVideoTracks.putAll(nextVideoTracks)
        reconcileAttachedRenderers(nextVideoTracks)

        remoteAudioTracksByKey.clear()
        remoteAudioTracksByKey.putAll(nextAudioTracks)
        appliedGainsByTrackSid.keys.retainAll(activeAudioSids)
        applyStoredAudioVolumes()

        val names = tiles.map { if (it.isLocal) l.getString(R.string.common_me_suffix, it.name) else it.name }
        VoiceStateStore.update {
            it.copy(
                sessionId = activeSessionId,
                participants = names,
                participantTiles = tiles,
                screenShareTiles = shareTiles,
            )
        }
    }

    private fun applyStoredAudioVolumes() {
        val masterGain = settingsStore.load().outputVolumePercent / 100.0
        remoteAudioTracksByKey.forEach { (keyPair, tracksBySid) ->
            val gain = effectiveOutputGain(volumeStore.get(keyPair.first, keyPair.second), masterGain)
            tracksBySid.forEach { (sid, track) ->
                applyTrackGain(sid, track, gain)
            }
        }
    }

    private fun effectiveOutputGain(mix: RemoteAudioMix, masterGain: Double): Double =
        (mix.effectiveGain() * masterGain).coerceIn(0.0, 4.0)

    private fun applyTrackGain(trackSid: String, track: RemoteAudioTrack, gain: Double) {
        if (appliedGainsByTrackSid[trackSid] == gain) return
        if (runCatching { track.setVolume(gain) }.isSuccess) {
            appliedGainsByTrackSid[trackSid] = gain
        }
    }

    private fun updateRemoteAudioMixInternal(
        volumeKey: String,
        trackType: RemoteAudioTrackType,
        volumePercent: Int,
        muted: Boolean,
    ) {
        val saved = volumeStore.set(volumeKey, trackType, RemoteAudioMix(volumePercent, muted))
        val gain = effectiveOutputGain(saved, settingsStore.load().outputVolumePercent / 100.0)
        remoteAudioTracksByKey[volumeKey to trackType]?.forEach { (sid, track) ->
            applyTrackGain(sid, track, gain)
        }
        VoiceStateStore.update { current ->
            when (trackType) {
                RemoteAudioTrackType.MICROPHONE -> current.copy(
                    participantTiles = current.participantTiles.map { p ->
                        if (!p.isLocal && p.volumeKey == volumeKey) {
                            p.copy(micVolumePercent = saved.volumePercent, micMutedLocally = saved.muted)
                        } else {
                            p
                        }
                    }
                )

                RemoteAudioTrackType.SCREEN_SHARE_AUDIO -> current.copy(
                    screenShareTiles = current.screenShareTiles.map { tile ->
                        if (tile.volumeKey == volumeKey) {
                            tile.copy(audioVolumePercent = saved.volumePercent, audioMutedLocally = saved.muted)
                        } else {
                            tile
                        }
                    }
                )
            }
        }
    }

    private fun attachRendererInternal(sessionId: Long, trackSid: String, renderer: TextureViewRenderer): Boolean {
        val lkRoom = room ?: return false
        if (activeSessionId == 0L || activeSessionId != sessionId) return false
        val track = remoteScreenVideoTracks[trackSid] ?: return false
        val existing = attachedRenderers[renderer]
        if (existing != null &&
            existing.initialized &&
            existing.sessionId == sessionId &&
            existing.trackSid == trackSid &&
            existing.track === track
        ) {
            return true
        }
        if (existing?.track != null) {
            runCatching { existing.track.removeRenderer(renderer) }
            runCatching { renderer.clearImage() }
        }
        var isInitialized = existing?.initialized == true
        if (isInitialized && existing?.sessionId != sessionId) {
            runCatching { renderer.release() }
            isInitialized = false
        }
        if (!isInitialized) {
            if (runCatching { lkRoom.initVideoRenderer(renderer) }.isFailure) {
                attachedRenderers.remove(renderer)
                return false
            }
            isInitialized = true
        }
        if (runCatching { track.addRenderer(renderer) }.isFailure) {
            runCatching { renderer.clearImage() }
            runCatching { renderer.release() }
            attachedRenderers.remove(renderer)
            return false
        }
        attachedRenderers[renderer] = BoundRenderer(
            sessionId = sessionId,
            trackSid = trackSid,
            track = track,
            initialized = isInitialized,
        )
        return true
    }

    private fun detachRendererInternal(renderer: TextureViewRenderer, releaseRenderer: Boolean) {
        val bound = attachedRenderers[renderer] ?: return
        if (bound.track != null) {
            runCatching { bound.track.removeRenderer(renderer) }
            runCatching { renderer.clearImage() }
        }
        if (releaseRenderer) {
            attachedRenderers.remove(renderer)
            if (bound.initialized) {
                runCatching { renderer.release() }
            }
        } else {
            attachedRenderers[renderer] = bound.copy(trackSid = null, track = null)
        }
    }

    private fun detachRenderersForTrack(trackSid: String, track: RemoteVideoTrack?) {
        attachedRenderers.entries.toList().forEach { (renderer, bound) ->
            if (bound.trackSid == trackSid || (track != null && bound.track === track)) {
                val targetTrack = bound.track ?: track
                if (targetTrack != null) {
                    runCatching { targetTrack.removeRenderer(renderer) }
                }
                runCatching { renderer.clearImage() }
                attachedRenderers[renderer] = bound.copy(track = null)
            }
        }
    }

    private fun reconcileAttachedRenderers(nextVideoTracks: Map<String, RemoteVideoTrack>) {
        attachedRenderers.entries.toList().forEach { (renderer, bound) ->
            if (bound.sessionId != activeSessionId) {
                if (bound.track != null) {
                    runCatching { bound.track.removeRenderer(renderer) }
                    runCatching { renderer.clearImage() }
                }
                if (bound.initialized) {
                    runCatching { renderer.release() }
                }
                attachedRenderers.remove(renderer)
                return@forEach
            }
            val sid = bound.trackSid ?: return@forEach
            val currentTrack = nextVideoTracks[sid]
            if (currentTrack == null) {
                if (bound.track != null) {
                    runCatching { bound.track.removeRenderer(renderer) }
                    runCatching { renderer.clearImage() }
                    attachedRenderers[renderer] = bound.copy(track = null)
                }
            } else if (bound.track !== currentTrack) {
                if (bound.track != null) {
                    runCatching { bound.track.removeRenderer(renderer) }
                    runCatching { renderer.clearImage() }
                }
                val attached = runCatching { currentTrack.addRenderer(renderer) }.isSuccess
                attachedRenderers[renderer] = bound.copy(track = if (attached) currentTrack else null)
            }
        }
    }

    private fun releaseAllRenderers() {
        attachedRenderers.entries.toList().forEach { (renderer, bound) ->
            if (bound.track != null) {
                runCatching { bound.track.removeRenderer(renderer) }
                runCatching { renderer.clearImage() }
            }
            if (bound.initialized) {
                runCatching { renderer.release() }
            }
        }
        attachedRenderers.clear()
    }

    private fun formatSubscriptionError(exception: Exception): String {
        val msg = exception.message?.trim().orEmpty()
        return when {
            msg.contains("codec", ignoreCase = true) -> loc().getString(R.string.voice_service_unsupported_codec)
            msg.isNotEmpty() -> msg.take(48)
            else -> loc().getString(R.string.voice_service_subscribe_failed)
        }
    }

    private fun parseIdentity(rawIdentity: String, explicitName: String?, fallback: String): Pair<String?, String> {
        val clean = rawIdentity.trim()
        val colon = clean.indexOf(':')
        val userId = if (colon > 0) clean.substring(0, colon).trim().ifEmpty { null } else null
        val identityName = if (colon >= 0) clean.substring(colon + 1).trim() else clean
        val displayName = explicitName?.trim()?.takeIf { it.isNotEmpty() } ?: identityName.ifEmpty { fallback }
        return userId to displayName
    }

    private suspend fun toggleMute() {
        val currentRoom = room ?: return
        val nextMuted = !muted
        runCatching {
            currentRoom.localParticipant.setMicrophoneEnabled(!nextMuted)
        }.onSuccess {
            muted = nextMuted
            attachMicBufferCallback(currentRoom)
            VoiceStateStore.update { it.copy(muted = nextMuted) }
            refreshRoomState(currentRoom)
            AppSoundPlayer.play(
                applicationContext,
                if (nextMuted) AppSoundPlayer.SoundEffect.MUTE else AppSoundPlayer.SoundEffect.UNMUTE,
                forceVoiceUsage = true,
            )
            updateNotification(activeChannelName.orEmpty(), loc().getString(if (nextMuted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on))
        }
    }

    private fun attachMicBufferCallback(lkRoom: Room) {
        val micTrack = lkRoom.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)
            ?.track as? LocalAudioTrack
        micTrack?.setAudioBufferCallback(if (muted) null else micAudioCallback)
        if (muted || micTrack == null) {
            VoiceStateStore.setMicLevel(0f)
        }
    }

    private fun applyVoiceSettingsInternal() {
        val settings = settingsStore.load()
        currentInputGain = (settings.inputVolumePercent / 100f).coerceIn(0f, 2f)
        applyStoredAudioVolumes()
        audioSwitchHandler?.let { applyOutputRoute(it, settings.outputRoute) }

        val currentRoom = room ?: return
        currentRoom.videoTrackCaptureDefaults = videoCaptureOptionsFor(settings)
        val nextOptions = captureOptionsFor(settings)
        if (appliedAudioOptions == nextOptions) return
        appliedAudioOptions = nextOptions
        currentRoom.audioTrackCaptureDefaults = nextOptions

        val existingTrack = currentRoom.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)
            ?.track ?: return
        val targetSessionId = activeSessionId
        serviceScope.launch {
            if (room !== currentRoom || activeSessionId != targetSessionId) return@launch
            runCatching {
                (existingTrack as? LocalAudioTrack)?.setAudioBufferCallback(null)
                currentRoom.localParticipant.unpublishTrack(existingTrack)
                if (!muted) {
                    currentRoom.localParticipant.setMicrophoneEnabled(true)
                }
                attachMicBufferCallback(currentRoom)
                refreshRoomState(currentRoom)
            }
        }
    }

    private fun applyOutputRoute(handler: AudioSwitchHandler, route: String) {
        val preferred = preferredDevicesFor(route)
        handler.preferredDeviceList = preferred
        val available = handler.availableAudioDevices
        if (available.isEmpty()) return
        val target = preferred.firstNotNullOfOrNull { cls ->
            available.firstOrNull { cls.isInstance(it) }
        } ?: available.first()
        handler.selectDevice(target)
        VoiceStateStore.update { it.copy(activeOutputDeviceName = formatAudioDeviceName(target)) }
    }

    private fun captureOptionsFor(settings: AppSettings) = LocalAudioTrackOptions(
        noiseSuppression = settings.noiseSuppression,
        echoCancellation = settings.echoCancellation,
        autoGainControl = settings.autoGainControl,
    )

    private fun videoCaptureOptionsFor(settings: AppSettings): LocalVideoTrackOptions {
        val deviceId = settings.cameraDeviceId
        val position = resolveCameraPosition(deviceId)
        return LocalVideoTrackOptions(
            deviceId = deviceId,
            position = position,
        )
    }

    private fun resolveCameraPosition(cameraId: String?): CameraPosition {
        if (cameraId.isNullOrBlank()) return CameraPosition.FRONT
        return runCatching {
            val manager = getSystemService(CameraManager::class.java)
            val facing = manager?.getCameraCharacteristics(cameraId)?.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) CameraPosition.BACK else CameraPosition.FRONT
        }.getOrDefault(CameraPosition.FRONT)
    }

    private fun preferredDevicesFor(route: String): List<Class<out AudioDevice>> = when (route) {
        AppSettingsStore.ROUTE_SPEAKER -> listOf(
            AudioDevice.Speakerphone::class.java,
            AudioDevice.BluetoothHeadset::class.java,
            AudioDevice.WiredHeadset::class.java,
            AudioDevice.Earpiece::class.java,
        )
        AppSettingsStore.ROUTE_EARPIECE -> listOf(
            AudioDevice.Earpiece::class.java,
            AudioDevice.WiredHeadset::class.java,
            AudioDevice.BluetoothHeadset::class.java,
            AudioDevice.Speakerphone::class.java,
        )
        else -> listOf(
            AudioDevice.BluetoothHeadset::class.java,
            AudioDevice.WiredHeadset::class.java,
            AudioDevice.Speakerphone::class.java,
            AudioDevice.Earpiece::class.java,
        )
    }

    private fun formatAudioDeviceName(device: AudioDevice?): String? {
        val l = loc()
        return when (device) {
            null -> null
            is AudioDevice.BluetoothHeadset -> device.name.takeIf { it.isNotBlank() }?.let { l.getString(R.string.voice_service_device_bluetooth_named, it) } ?: l.getString(R.string.voice_service_device_bluetooth)
            is AudioDevice.WiredHeadset -> l.getString(R.string.voice_service_device_wired)
            is AudioDevice.Speakerphone -> l.getString(R.string.voice_service_device_speaker)
            is AudioDevice.Earpiece -> l.getString(R.string.voice_service_device_earpiece)
            else -> device.name.takeIf { it.isNotBlank() }
        }
    }

    private fun teardownSession(sendLeave: Boolean) {
        wsReconnectJob?.cancel()
        wsReconnectJob = null
        pingJob?.cancel()
        pingJob = null
        roomEventsJob?.cancel()
        roomEventsJob = null

        releaseAllRenderers()
        remoteScreenVideoTracks.clear()
        remoteAudioTracksByKey.clear()
        appliedGainsByTrackSid.clear()
        failedTrackReasons.clear()
        activeSessionId = 0L
        VoiceStateStore.setMicLevel(0f)

        val prevChannelId = activeChannelId
        val ws = webSocket
        webSocket = null
        if (ws != null) {
            if (sendLeave && !prevChannelId.isNullOrBlank()) {
                val leaveMsg = JSONObject()
                    .put("type", "voice_leave")
                    .put("channelId", prevChannelId)
                    .toString()
                runCatching { ws.send(leaveMsg) }
            }
            runCatching { ws.close(1000, "leave") }
        }

        val lkRoom = room
        room = null
        if (lkRoom != null) {
            runCatching {
                (lkRoom.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack)
                    ?.setAudioBufferCallback(null)
            }
            runCatching { lkRoom.disconnect() }
            runCatching { lkRoom.release() }
        }
        audioSwitchHandler?.audioDeviceChangeListener = null
        audioSwitchHandler = null
        appliedAudioOptions = null
        activeToken = null
        activeChannelId = null
        activeChannelName = null
        wsReadyForSession = false
        wsReconnectAttempt = 0
        muted = false
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            loc().getString(R.string.voice_service_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun startMicForeground(channelName: String, statusText: String) {
        ensureNotificationChannel()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(channelName, statusText), type)
    }

    private fun updateNotification(channelName: String, statusText: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(channelName, statusText))
    }

    private fun buildNotification(channelName: String, statusText: String): Notification {
        val l = loc()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val mutePending = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceSessionService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val leavePending = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceSessionService::class.java).setAction(ACTION_LEAVE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val muteLabel = l.getString(if (muted) R.string.voice_unmute else R.string.voice_mute)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(l.getString(R.string.voice_service_notif_title, channelName.ifBlank { l.getString(R.string.app_name) }))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, muteLabel, mutePending)
            .addAction(0, l.getString(R.string.voice_leave), leavePending)
            .build()
    }

    private fun refreshLocalizationInternal() {
        ensureNotificationChannel()
        val currentRoom = room
        val state = VoiceStateStore.state.value
        if (currentRoom != null) {
            refreshRoomState(currentRoom)
        }
        VoiceStateStore.update { cur ->
            cur.copy(
                activeOutputDeviceName = formatAudioDeviceName(audioSwitchHandler?.selectedAudioDevice),
                message = when {
                    cur.phase == VoicePhase.RECONNECTING -> loc().getString(R.string.voice_service_reconnecting)
                    cur.phase == VoicePhase.CONNECTING -> loc().getString(R.string.active_voice_connecting_msg)
                    cur.phase == VoicePhase.CONNECTED && !cur.wsReady -> wsReconnectingMessage()
                    else -> cur.message
                },
            )
        }
        if (state.phase != VoicePhase.IDLE && state.phase != VoicePhase.ERROR) {
            val statusText = when (state.phase) {
                VoicePhase.CONNECTING -> loc().getString(R.string.voice_service_connecting)
                VoicePhase.RECONNECTING -> loc().getString(R.string.voice_service_reconnecting)
                else -> loc().getString(if (muted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on)
            }
            updateNotification(activeChannelName.orEmpty(), statusText)
        }
    }

    companion object {
        private const val CHANNEL_ID = "backspace_voice_channel"
        private const val NOTIFICATION_ID = 1001

        private fun nextWsReconnectDelayMs(attempt: Int): Long {
            val shift = attempt.coerceIn(0, 4)
            return (1_000L shl shift).coerceAtMost(15_000L)
        }

        private var sessionCounter: Long = 0L
        private var activeInstance: VoiceSessionService? = null

        const val ACTION_JOIN = "com.backspace.mobile.action.JOIN"
        const val ACTION_LEAVE = "com.backspace.mobile.action.LEAVE"
        const val ACTION_TOGGLE_MUTE = "com.backspace.mobile.action.TOGGLE_MUTE"

        const val EXTRA_TOKEN = "token"
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_CHANNEL_NAME = "channel_name"
        const val EXTRA_START_MUTED = "start_muted"

        fun join(context: Context, token: String, channelId: String, channelName: String, startMuted: Boolean = false) {
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_JOIN
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_CHANNEL_ID, channelId)
                putExtra(EXTRA_CHANNEL_NAME, channelName)
                putExtra(EXTRA_START_MUTED, startMuted)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun toggleMute(context: Context) {
            context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_TOGGLE_MUTE))
        }

        fun leave(context: Context) {
            context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_LEAVE))
        }

        fun attachScreenShareRenderer(
            sessionId: Long,
            trackSid: String,
            renderer: TextureViewRenderer,
        ): Boolean {
            if (Looper.myLooper() != Looper.getMainLooper()) return false
            return activeInstance?.attachRendererInternal(sessionId, trackSid, renderer) == true
        }

        fun detachScreenShareRenderer(
            renderer: TextureViewRenderer,
            releaseRenderer: Boolean = true,
        ) {
            if (Looper.myLooper() != Looper.getMainLooper()) return
            activeInstance?.detachRendererInternal(renderer, releaseRenderer)
        }

        fun setRemoteAudioMix(
            context: Context,
            volumeKey: String,
            trackType: RemoteAudioTrackType,
            volumePercent: Int,
            muted: Boolean,
        ) {
            val service = activeInstance
            if (service != null && Looper.myLooper() == Looper.getMainLooper()) {
                service.updateRemoteAudioMixInternal(volumeKey, trackType, volumePercent, muted)
            } else {
                VoiceVolumeStore(context.applicationContext)
                    .set(volumeKey, trackType, RemoteAudioMix(volumePercent, muted))
            }
        }

        fun onVoiceSettingsChanged(context: Context) {
            val service = activeInstance ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.applyVoiceSettingsInternal()
            } else {
                service.serviceScope.launch { service.applyVoiceSettingsInternal() }
            }
        }

        fun onLanguageChanged(context: Context) {
            val locCtx = AppSettingsStore.localizedContext(context)
            val manager = context.applicationContext.getSystemService(NotificationManager::class.java)
            if (manager != null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        locCtx.getString(R.string.voice_service_notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
            val service = activeInstance ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.refreshLocalizationInternal()
            } else {
                service.serviceScope.launch { service.refreshLocalizationInternal() }
            }
        }
    }
}
