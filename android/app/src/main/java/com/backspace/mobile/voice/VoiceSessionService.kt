package com.backspace.mobile.voice

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.OrientationEventListener
import android.view.WindowManager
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
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.AudioBufferCallback
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.ScreenCapturerAndroid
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
    private var screenShareJob: Job? = null
    private var pingJob: Job? = null
    private var wsReconnectJob: Job? = null
    private var roomEventsJob: Job? = null
    private var webSocket: WebSocket? = null
    private var room: Room? = null
    private var audioSwitchHandler: AudioSwitchHandler? = null
    private var noisePostProcessor: CaptureNoisePostProcessor? = null
    private var appliedAudioOptions: LocalAudioTrackOptions? = null
    @Volatile private var appliedNoiseMode: NoiseSuppressionMode = NoiseSuppressionMode.OFF
    @Volatile private var currentInputGain: Float = 1f
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var activeSessionId: Long = 0L
    private var activeToken: String? = null
    private var activeChannelId: String? = null
    private var activeChannelName: String? = null
    private var wsReadyForSession: Boolean = false
    private var wsReconnectAttempt: Int = 0
    private var muted: Boolean = false
    private var remoteMicsMuted: Boolean = false
    private var channelAllowsStream: Boolean = true
    private var mediaProjectionForegroundActive: Boolean = false

    private var localScreenShareTrack: LocalVideoTrack? = null
    private var localScreenCapturer: RateLimitedScreenCapturer? = null
    private var localScreenShareTrackSid: String? = null
    private var localScreenSharePhase: LocalScreenSharePhase = LocalScreenSharePhase.IDLE
    private var localScreenSharePreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT
    private var localScreenShareStatusMessage: String? = null
    private var localScreenShareIsError: Boolean = false
    private var localScreenShareGeneration: Long = 0L
    private var localScreenShareAudioPublisher: ScreenShareAudioPublisher? = null
    private var localScreenShareAudioJob: Job? = null
    private var localScreenShareAudioPhase: LocalScreenShareAudioPhase = LocalScreenShareAudioPhase.OFF
    private var localScreenShareAudioTrackSid: String? = null
    private var localScreenShareAudioStatusMessage: String? = null
    private var localScreenShareAudioGeneration: Long = 0L
    private var screenOrientationListener: OrientationEventListener? = null
    private var lastCaptureDims: Pair<Int, Int>? = null

    private val remoteScreenVideoTracks = LinkedHashMap<String, RemoteVideoTrack>()
    private val remoteAudioTracksByKey = LinkedHashMap<Pair<String, RemoteAudioTrackType>, MutableMap<String, RemoteAudioTrack>>()
    private val appliedGainsByTrackSid = HashMap<String, Double>()
    private val failedTrackReasons = HashMap<String, String>()
    private val attachedRenderers = LinkedHashMap<TextureViewRenderer, BoundRenderer>()
    private val watchController = ScreenShareWatchController()
    private var cameraForeground = false
    private var cameraWanted = false
    private val watchedCameras = HashSet<String>()
    private val cameraSubscriptions = HashMap<String, Boolean>()

    private fun micAudioCallback() = object : AudioBufferCallback {
        // Noise suppression runs AFTER WebRTC AEC/AGC via CaptureNoisePostProcessor so AGC
        // never re-amplifies gated noise. This callback handles user input volume gain and
        // provides fallback metering when AI noise suppression is OFF.
        private val processor = MicPcmProcessor(suppressNoise = false)
        private var lastMeterUpdateMs = 0L

        override fun onBuffer(
            buffer: ByteBuffer,
            audioFormat: Int,
            channelCount: Int,
            sampleRate: Int,
            bytesRead: Int,
            captureTimeNs: Long,
        ): Long {
            val encoding = when (audioFormat) {
                AudioFormat.ENCODING_DEFAULT, AudioFormat.ENCODING_PCM_16BIT -> MicPcmProcessor.Encoding.PCM16
                AudioFormat.ENCODING_PCM_FLOAT -> MicPcmProcessor.Encoding.FLOAT
                AudioFormat.ENCODING_PCM_8BIT -> MicPcmProcessor.Encoding.PCM8
                else -> return captureTimeNs
            }
            val now = SystemClock.elapsedRealtime()
            val updateMeter = !appliedNoiseMode.usesAiSuppressor && (now - lastMeterUpdateMs >= 60L)
            val rms = processor.process(buffer, encoding, bytesRead, channelCount, sampleRate, currentInputGain, updateMeter)
            if (updateMeter) {
                lastMeterUpdateMs = now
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
                val canStream = intent.getBooleanExtra(EXTRA_CAN_STREAM, true)
                startMicForeground(channelName, loc().getString(R.string.voice_service_connecting))
                sessionJob?.cancel()
                sessionJob = serviceScope.launch {
                    joinChannel(
                        token = token,
                        channelId = channelId,
                        channelName = channelName,
                        startMuted = intent.getBooleanExtra(EXTRA_START_MUTED, false),
                        canStream = canStream,
                    )
                }
            }

            ACTION_TOGGLE_MUTE -> {
                serviceScope.launch {
                    toggleMute()
                }
            }

            ACTION_SET_CAMERA -> {
                cameraWanted = intent.getBooleanExtra(EXTRA_CAMERA_ENABLED, false)
                serviceScope.launch { updateCameraCapture() }
            }

            ACTION_TOGGLE_REMOTE_MICS_MUTE -> {
                if (room == null && activeSessionId == 0L) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                toggleRemoteMicsMutedInternal()
            }

            ACTION_START_SCREEN_SHARE -> {
                val resultCode = intent.getIntExtra(EXTRA_MEDIA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                val requestedSessionId = intent.getLongExtra(EXTRA_SESSION_ID, 0L)
                val includeDeviceAudio = intent.getBooleanExtra(EXTRA_INCLUDE_DEVICE_AUDIO, false)
                val qualityPreset = ScreenShareQualityPreset.fromStorageValue(
                    intent.getStringExtra(EXTRA_QUALITY_PRESET),
                )
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_MEDIA_PROJECTION_DATA)
                }
                if (resultCode == Activity.RESULT_OK && data != null) {
                    startLocalScreenShare(resultCode, data, requestedSessionId, includeDeviceAudio, qualityPreset)
                }
            }

            ACTION_SET_SCREEN_SHARE_AUDIO -> {
                val enabled = intent.getBooleanExtra(EXTRA_INCLUDE_DEVICE_AUDIO, false)
                serviceScope.launch {
                    setLocalScreenShareDeviceAudioInternal(enabled)
                }
            }

            ACTION_STOP_SCREEN_SHARE -> {
                serviceScope.launch {
                    stopLocalScreenShareInternal(
                        reasonMessage = null,
                        isError = false,
                        cancelStartJob = true,
                    )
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
        releaseCallLocks()
        if (activeInstance === this) activeInstance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        BackspaceApi.trimMemoryCaches(level)
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        BackspaceApi.clearAvatarCache()
    }

    private fun acquireCallLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null) {
                val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Backspace:VoiceSession").apply {
                    setReferenceCounted(false)
                }.also { wakeLock = it }
                if (!wl.isHeld) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val lock = wifiLock ?: wm.createWifiLock(mode, "Backspace:VoiceWifi").apply {
                    setReferenceCounted(false)
                }.also { wifiLock = it }
                if (!lock.isHeld) {
                    lock.acquire()
                }
            }
        }
    }

    private fun releaseCallLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private suspend fun joinChannel(
        token: String,
        channelId: String,
        channelName: String,
        startMuted: Boolean,
        canStream: Boolean,
    ) {
        teardownSession(sendLeave = true)
        val sessionId = ++sessionCounter
        activeSessionId = sessionId
        activeToken = token
        activeChannelId = channelId
        activeChannelName = channelName
        wsReadyForSession = false
        wsReconnectAttempt = 0
        muted = startMuted
        remoteMicsMuted = false
        channelAllowsStream = canStream

        VoiceStateStore.update {
            VoiceUiState(
                sessionId = sessionId,
                phase = VoicePhase.CONNECTING,
                channelId = channelId,
                channelName = channelName,
                muted = startMuted,
                remoteMicsMuted = false,
                wsReady = false,
                localScreenShare = LocalScreenShareState(canShare = canStream),
                message = loc().getString(R.string.active_voice_connecting_msg),
            )
        }

        try {
            acquireCallLocks()
            val lk = BackspaceApi.getLiveKitToken(token, channelId)
            openAuthenticatedWebSocket(token, channelId, sessionId)

            val appSettings = settingsStore.load()
            currentInputGain = (appSettings.inputVolumePercent / 100f).coerceIn(0f, 2f)
            val captureDefaults = captureOptionsFor(appSettings)
            appliedAudioOptions = captureDefaults
            appliedNoiseMode = appSettings.noiseSuppressionMode
            val postProcessor = CaptureNoisePostProcessor(
                engineFactory = AndroidFrameNoiseEngineFactory(applicationContext),
                initialMode = appSettings.noiseSuppressionMode,
                onMeterRms = { rms ->
                    if (!muted) {
                        VoiceStateStore.setMicLevel((rms * 4.5f).coerceIn(0f, 1f))
                    }
                },
            )
            noisePostProcessor = postProcessor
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
                        audioProcessorOptions = AudioProcessorOptions(
                            capturePostProcessor = postProcessor,
                            capturePostBypass = !appSettings.noiseSuppressionMode.usesAiSuppressor,
                        ),
                        javaAudioDeviceModuleCustomizer = { builder ->
                            val allowHw = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            builder.setUseHardwareAcousticEchoCanceler(allowHw && appSettings.echoCancellation)
                            // Disable OEM hardware noise suppressor so it never degrades or double-filters
                            // audio fed into RNNoise / DeepFilterNet3 (and truly disables NS in OFF mode).
                            builder.setUseHardwareNoiseSuppressor(false)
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

            lkRoom.connect(
                url = lk.url,
                token = lk.token,
                options = ConnectOptions(
                    autoSubscribe = false,
                ),
            )
            lkRoom.localParticipant.setMicrophoneEnabled(!startMuted)
            attachMicBufferCallback(lkRoom)
            refreshRoomState(lkRoom)

            VoiceStateStore.update {
                it.copy(
                    phase = VoicePhase.CONNECTED,
                    muted = startMuted,
                    remoteMicsMuted = remoteMicsMuted,
                    message = if (wsReadyForSession) null else wsReconnectingMessage(),
                    activeOutputDeviceName = formatAudioDeviceName(handler.selectedAudioDevice),
                )
            }
            AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.JOIN, forceVoiceUsage = true)
            sendVoiceStatus()
            updateNotification(channelName, currentNotificationStatusText())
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
        sendVoiceStatus()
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
            } else {
                sendVoiceStatus()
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
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
            }

            is RoomEvent.Reconnecting -> {
                watchController.onReconnecting()
                val msg = loc().getString(R.string.voice_service_reconnecting)
                VoiceStateStore.update { it.copy(phase = VoicePhase.RECONNECTING, message = msg) }
                updateNotification(activeChannelName.orEmpty(), msg)
            }

            is RoomEvent.Reconnected -> {
                appliedGainsByTrackSid.clear()
                failedTrackReasons.clear()
                watchController.onReconnected()
                cameraSubscriptions.clear()
                if (localScreenSharePhase == LocalScreenSharePhase.ACTIVE &&
                    lkRoom.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE)?.track == null
                ) {
                    stopLocalScreenShareInternal(
                        reasonMessage = loc().getString(R.string.voice_service_screen_share_stopped_reconnect),
                        isError = false,
                        cancelStartJob = true,
                    )
                }
                refreshRoomState(lkRoom)
                ensureVoiceWebSocketSynced(activeSessionId)
                VoiceStateStore.update {
                    it.copy(
                        phase = VoicePhase.CONNECTED,
                        message = if (wsReadyForSession) null else wsReconnectingMessage(),
                    )
                }
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
            }

            is RoomEvent.TrackSubscribed -> {
                if (isOwnScreenShareAudioCompanion(lkRoom, event.participant)) {
                    (event.track as? RemoteAudioTrack)?.let { runCatching { it.setVolume(0.0) } }
                    (event.publication as? RemoteTrackPublication)?.let { runCatching { it.setSubscribed(false) } }
                    return
                }
                if (remoteMicsMuted && event.publication.source == Track.Source.MICROPHONE) {
                    (event.track as? RemoteAudioTrack)?.let { runCatching { it.setVolume(0.0) } }
                }
                failedTrackReasons.remove(event.publication.sid)
                appliedGainsByTrackSid.remove(event.publication.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackUnsubscribed -> {
                detachRenderersForTrack(event.publications.sid, event.track as? RemoteVideoTrack)
                appliedGainsByTrackSid.remove(event.publications.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackUnpublished -> {
                failedTrackReasons.remove(event.publication.sid)
                watchController.onTrackUnpublished(event.publication.sid)
                detachRenderersForTrack(event.publication.sid, event.publication.track as? RemoteVideoTrack)
                appliedGainsByTrackSid.remove(event.publication.sid)
                if (event.participant === lkRoom.localParticipant &&
                    event.publication.source == Track.Source.SCREEN_SHARE &&
                    localScreenSharePhase == LocalScreenSharePhase.ACTIVE
                ) {
                    stopLocalScreenShareInternal(
                        reasonMessage = loc().getString(R.string.voice_service_screen_share_stopped_by_system),
                        isError = false,
                        cancelStartJob = false,
                    )
                } else {
                    refreshRoomState(lkRoom)
                }
            }

            is RoomEvent.ParticipantPermissionsChanged -> {
                if (event.participant === lkRoom.localParticipant &&
                    !isLocalScreenShareAllowed(lkRoom) &&
                    (localScreenSharePhase != LocalScreenSharePhase.IDLE || localScreenShareTrack != null)
                ) {
                    stopLocalScreenShareInternal(
                        reasonMessage = loc().getString(R.string.voice_service_screen_share_revoked),
                        isError = true,
                        cancelStartJob = true,
                    )
                } else if (event.participant === lkRoom.localParticipant &&
                    !isLocalScreenShareAudioAllowed(lkRoom) &&
                    (localScreenShareAudioPhase == LocalScreenShareAudioPhase.ACTIVE ||
                        localScreenShareAudioPhase == LocalScreenShareAudioPhase.STARTING ||
                        localScreenShareAudioPublisher != null)
                ) {
                    stopLocalScreenShareAudioInternal(
                        nextPhase = LocalScreenShareAudioPhase.UNAVAILABLE,
                        statusMessage = loc().getString(R.string.voice_service_screen_share_audio_revoked),
                        refreshRoom = true,
                    )
                } else {
                    refreshRoomState(lkRoom)
                }
            }

            is RoomEvent.TrackSubscriptionFailed -> {
                failedTrackReasons[event.sid] = formatSubscriptionError(event.exception)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ParticipantDisconnected -> {
                event.participant.trackPublications.values.forEach { pub ->
                    failedTrackReasons.remove(pub.sid)
                    appliedGainsByTrackSid.remove(pub.sid)
                    watchController.onTrackUnpublished(pub.sid)
                    detachRenderersForTrack(pub.sid, pub.track as? RemoteVideoTrack)
                }
                if (!ScreenSharePolicy.isScreenShareAudioCompanionIdentity(event.participant.identity?.value)) {
                    AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.PARTICIPANT_LEAVE, forceVoiceUsage = true)
                }
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ParticipantConnected -> {
                if (!ScreenSharePolicy.isScreenShareAudioCompanionIdentity(event.participant.identity?.value)) {
                    AppSoundPlayer.play(applicationContext, AppSoundPlayer.SoundEffect.PARTICIPANT_JOIN, forceVoiceUsage = true)
                }
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackPublished -> {
                if (isOwnScreenShareAudioCompanion(lkRoom, event.participant)) {
                    (event.publication as? RemoteTrackPublication)?.let {
                        if (it.subscribed) runCatching { it.setSubscribed(false) }
                    }
                    return
                }
                failedTrackReasons.remove(event.publication.sid)
                watchController.onTrackPublished(event.publication.sid)
                refreshRoomState(lkRoom)
            }

            is RoomEvent.TrackUnmuted -> {
                if (event.publication.kind == Track.Kind.AUDIO) {
                    appliedGainsByTrackSid.remove(event.publication.sid)
                    if (remoteMicsMuted && event.publication.source == Track.Source.MICROPHONE) {
                        (event.publication.track as? RemoteAudioTrack)?.let { runCatching { it.setVolume(0.0) } }
                    }
                }
                refreshRoomState(lkRoom)
            }

            is RoomEvent.ActiveSpeakersChanged,
            is RoomEvent.TrackMuted,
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
        val availableCameraSids = HashSet<String>()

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
            val remotePubsBySid = LinkedHashMap<String, io.livekit.android.room.track.TrackPublication>()
            val participantDescriptors = ArrayList<RemoteParticipantDescriptor>()
            val primaryRemotes = ArrayList<io.livekit.android.room.participant.RemoteParticipant>()
            lkRoom.remoteParticipants.values.forEach { remote ->
                val rawId = remote.identity?.value?.trim().orEmpty()
                val descriptorId = rawId.ifBlank { remote.sid.value }
                val trackDescriptors = remote.trackPublications.values.filter { it.source != Track.Source.CAMERA }.map { pub ->
                    remotePubsBySid[pub.sid] = pub
                    val remotePub = pub as? RemoteTrackPublication
                    RemoteTrackDescriptor(
                        sid = pub.sid,
                        kind = pub.kind,
                        source = pub.source,
                        subscribed = pub.subscribed,
                        subscriptionAllowed = remotePub?.subscriptionAllowed ?: true,
                        muted = pub.muted,
                    )
                }
                participantDescriptors.add(
                    RemoteParticipantDescriptor(
                        identity = descriptorId,
                        metadata = remote.metadata,
                        tracks = trackDescriptors,
                    )
                )
                val companionOwner = ScreenSharePolicy.screenShareAudioOwnerIdentity(rawId, remote.metadata)
                if (companionOwner == null) {
                    primaryRemotes.add(remote)
                }
            }

            val reconcile = watchController.reconcile(
                localIdentity = localRawId,
                participants = participantDescriptors,
            )

            // Silence any audio track that is not desired (unwatched share audio or own companion)
            // immediately while unsubscription completes.
            reconcile.undesiredSubscribedAudioSids.forEach { sid ->
                val pub = remotePubsBySid[sid]
                (pub?.track as? RemoteAudioTrack)?.let { runCatching { it.setVolume(0.0) } }
                appliedGainsByTrackSid.remove(sid)
            }

            reconcile.subscriptionChanges.forEach { decision ->
                val remotePub = remotePubsBySid[decision.sid] as? RemoteTrackPublication ?: return@forEach
                runCatching { remotePub.setSubscribed(decision.shouldSubscribe) }
            }

            primaryRemotes.forEach { remote ->
                val rawId = remote.identity?.value?.trim().orEmpty()
                val ownerKey = rawId.ifBlank { remote.sid.value }
                val (uid, label) = parseIdentity(rawId, remote.name, l.getString(R.string.voice_service_participant_fallback))
                val volumeKey = VoiceVolumeStore.volumeKeyFor(uid, rawId, remote.sid.value)
                val pubs = remote.trackPublications.values
                for (pub in pubs.filterIsInstance<RemoteTrackPublication>()) {
                    if (pub.source != Track.Source.CAMERA || pub.kind != Track.Kind.VIDEO) continue
                    val sid = pub.sid
                    val watching = sid in watchedCameras
                    val subscribe = watching && pub.subscriptionAllowed && !pub.muted
                    if (!pub.muted) availableCameraSids.add(sid)
                    if (cameraSubscriptions[sid] != subscribe &&
                        runCatching { pub.setSubscribed(subscribe) }.isSuccess
                    ) cameraSubscriptions[sid] = subscribe
                    if (pub.muted) continue
                    val video = pub.track as? RemoteVideoTrack
                    if (subscribe && video != null) nextVideoTracks[sid] = video
                    shareTiles.add(VoiceScreenShareTile(
                        key = "camera:" + sid, participantIdentity = ownerKey, userId = uid,
                        volumeKey = volumeKey, ownerName = label, videoTrackSid = sid, audioTrackSid = null,
                        isWatching = watching, isCamera = true,
                        videoState = when {
                            !watching -> ScreenShareVideoState.NOT_WATCHING
                            !pub.subscriptionAllowed -> ScreenShareVideoState.UNSUPPORTED
                            video == null -> ScreenShareVideoState.CONNECTING
                            else -> ScreenShareVideoState.LIVE
                        },
                    ))
                }

                val micPubs = pubs.filter { it.kind == Track.Kind.AUDIO && it.source == Track.Source.MICROPHONE }
                val unknownAudioPubs = pubs.filter {
                    it.kind == Track.Kind.AUDIO &&
                        it.source != Track.Source.MICROPHONE &&
                        it.source != Track.Source.SCREEN_SHARE_AUDIO
                }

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

                val ownerShares = reconcile.sharesByOwner[ownerKey].orEmpty()
                ownerShares.forEach { pairedShare ->
                    val videoPub = pairedShare.videoTrackSid?.let(remotePubsBySid::get)
                    val audioPub = pairedShare.audioTrackSid?.let(remotePubsBySid::get)
                    val watching = pairedShare.isWatching

                    if (watching && audioPub != null && audioPub.subscribed && audioPub.sid in reconcile.desiredSubscribedSids) {
                        val audioTrack = audioPub.track as? RemoteAudioTrack
                        if (audioTrack != null) {
                            activeAudioSids.add(audioPub.sid)
                            nextAudioTracks
                                .getOrPut(volumeKey to RemoteAudioTrackType.SCREEN_SHARE_AUDIO) { LinkedHashMap() }[audioPub.sid] = audioTrack
                        }
                    }

                    if (videoPub != null) {
                        val remoteVideoPub = videoPub as? RemoteTrackPublication
                        val videoTrack = videoPub.track as? RemoteVideoTrack
                        val failure = failedTrackReasons[videoPub.sid]
                        val permissionDenied = remoteVideoPub != null && !remoteVideoPub.subscriptionAllowed
                        val (videoState, videoMsg) = if (!watching) {
                            ScreenShareVideoState.NOT_WATCHING to l.getString(
                                if (audioPub != null) R.string.voice_service_share_not_watching_with_audio
                                else R.string.voice_service_share_not_watching,
                            )
                        } else {
                            when {
                                failure != null -> ScreenShareVideoState.UNSUPPORTED to l.getString(R.string.voice_service_share_play_failed, failure)
                                permissionDenied -> ScreenShareVideoState.UNSUPPORTED to l.getString(R.string.voice_service_share_no_permission)
                                videoPub.muted -> ScreenShareVideoState.MUTED to l.getString(R.string.voice_service_share_paused)
                                videoTrack == null || !videoPub.subscribed -> ScreenShareVideoState.CONNECTING to l.getString(R.string.voice_service_share_connecting)
                                videoTrack.streamState == Track.StreamState.PAUSED -> ScreenShareVideoState.PAUSED to l.getString(R.string.voice_service_share_video_paused)
                                else -> ScreenShareVideoState.LIVE to null
                            }
                        }
                        if (watching && videoTrack != null && videoPub.subscribed && !videoPub.muted && !permissionDenied && failure == null) {
                            nextVideoTracks[videoPub.sid] = videoTrack
                        }

                        val audioStatus = if (!watching) {
                            null
                        } else {
                            audioPub?.let { pub ->
                                val remoteAudioPub = pub as? RemoteTrackPublication
                                when {
                                    failedTrackReasons[pub.sid] != null -> l.getString(R.string.voice_service_share_audio_failed, failedTrackReasons[pub.sid])
                                    remoteAudioPub != null && !remoteAudioPub.subscriptionAllowed -> l.getString(R.string.voice_service_share_audio_no_permission)
                                    !pub.subscribed -> l.getString(R.string.voice_service_share_audio_connecting)
                                    else -> null
                                }
                            }
                        }
                        shareTiles.add(
                            VoiceScreenShareTile(
                                key = pairedShare.key,
                                participantIdentity = ownerKey,
                                userId = uid,
                                volumeKey = volumeKey,
                                ownerName = label,
                                videoTrackSid = videoPub.sid,
                                audioTrackSid = audioPub?.sid,
                                isWatching = watching,
                                videoState = videoState,
                                videoStatusMessage = videoMsg,
                                hasAudioTrack = audioPub != null,
                                audioSubscribed = watching && audioPub?.subscribed == true && audioPub.track is RemoteAudioTrack,
                                audioMutedByPublisher = audioPub?.muted == true,
                                audioVolumePercent = shareMix.volumePercent,
                                audioMutedLocally = shareMix.muted,
                                audioStatusMessage = audioStatus,
                            )
                        )
                    } else if (audioPub != null) {
                        val remoteAudioPub = audioPub as? RemoteTrackPublication
                        val (videoState, videoMsg, audioStatus) = if (!watching) {
                            Triple(
                                ScreenShareVideoState.NOT_WATCHING,
                                l.getString(R.string.voice_service_share_audio_only_not_watching),
                                null,
                            )
                        } else {
                            val status = when {
                                failedTrackReasons[audioPub.sid] != null -> l.getString(R.string.voice_service_share_audio_failed, failedTrackReasons[audioPub.sid])
                                remoteAudioPub != null && !remoteAudioPub.subscriptionAllowed -> l.getString(R.string.voice_service_share_audio_no_permission)
                                !audioPub.subscribed -> l.getString(R.string.voice_service_share_audio_connecting)
                                else -> null
                            }
                            Triple(
                                ScreenShareVideoState.UNSUPPORTED,
                                l.getString(R.string.voice_service_share_audio_only),
                                status,
                            )
                        }
                        shareTiles.add(
                            VoiceScreenShareTile(
                                key = pairedShare.key,
                                participantIdentity = ownerKey,
                                userId = uid,
                                volumeKey = volumeKey,
                                ownerName = label,
                                videoTrackSid = null,
                                audioTrackSid = audioPub.sid,
                                isWatching = watching,
                                videoState = videoState,
                                videoStatusMessage = videoMsg,
                                hasAudioTrack = true,
                                audioSubscribed = watching && audioPub.subscribed && audioPub.track is RemoteAudioTrack,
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
        watchedCameras.retainAll(availableCameraSids)
        cameraSubscriptions.keys.retainAll(availableCameraSids)
        reconcileAttachedRenderers(nextVideoTracks)

        remoteAudioTracksByKey.clear()
        remoteAudioTracksByKey.putAll(nextAudioTracks)
        appliedGainsByTrackSid.keys.retainAll(activeAudioSids)
        applyStoredAudioVolumes()

        val names = tiles.map { if (it.isLocal) l.getString(R.string.common_me_suffix, it.name) else it.name }
        val localShareState = currentLocalScreenShareState(lkRoom)
        VoiceStateStore.update {
            it.copy(
                sessionId = activeSessionId,
                remoteMicsMuted = remoteMicsMuted,
                participants = names,
                participantTiles = tiles,
                screenShareTiles = shareTiles,
                localScreenShare = localShareState,
            )
        }
    }

    private fun applyStoredAudioVolumes() {
        val masterGain = settingsStore.load().outputVolumePercent / 100.0
        remoteAudioTracksByKey.forEach { (keyPair, tracksBySid) ->
            val (volumeKey, trackType) = keyPair
            val gain = effectiveOutputGain(volumeStore.get(volumeKey, trackType), trackType, masterGain)
            tracksBySid.forEach { (sid, track) ->
                applyTrackGain(sid, track, gain)
            }
        }
    }

    private fun effectiveOutputGain(
        mix: RemoteAudioMix,
        trackType: RemoteAudioTrackType,
        masterGain: Double,
    ): Double = mix.effectiveOutputGain(
        trackType = trackType,
        masterGain = masterGain,
        remoteMicsMuted = remoteMicsMuted,
    )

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
        val gain = effectiveOutputGain(saved, trackType, settingsStore.load().outputVolumePercent / 100.0)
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

    private fun setScreenShareWatchInternal(sessionId: Long, shareKey: String, watch: Boolean) {
        val lkRoom = room ?: return
        if (activeSessionId == 0L || (sessionId != 0L && activeSessionId != sessionId)) return
        val currentTile = VoiceStateStore.state.value.screenShareTiles.firstOrNull { it.key == shareKey }
        if (currentTile?.isCamera == true) {
            val sid = currentTile.videoTrackSid ?: return
            if (watch) watchedCameras.add(sid) else watchedCameras.remove(sid)
            cameraSubscriptions.remove(sid)
            refreshRoomState(lkRoom)
            return
        }
        if (watch) {
            val tile = currentTile ?: return
            tile.videoTrackSid?.let {
                failedTrackReasons.remove(it)
                watchController.clearSubscriptionRequest(it)
            }
            tile.audioTrackSid?.let {
                failedTrackReasons.remove(it)
                watchController.clearSubscriptionRequest(it)
            }
            watchController.setWatching(
                tileKey = tile.key,
                ownerIdentity = tile.participantIdentity,
                audioTrackSid = tile.audioTrackSid,
                watch = true,
            )
        } else {
            currentTile?.videoTrackSid?.let {
                failedTrackReasons.remove(it)
                detachRenderersForTrack(it, remoteScreenVideoTracks[it])
            }
            currentTile?.audioTrackSid?.let {
                failedTrackReasons.remove(it)
            }
            watchController.setWatching(
                tileKey = shareKey,
                ownerIdentity = currentTile?.participantIdentity.orEmpty(),
                audioTrackSid = currentTile?.audioTrackSid,
                watch = false,
            )
        }
        refreshRoomState(lkRoom)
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
            runCatching { renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT) }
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

    private suspend fun updateCameraCapture() {
        val current = room ?: return
        val state = VoiceStateStore.state.value
        if (state.cameraChanging || state.cameraEnabled == cameraWanted) return
        val enabled = cameraWanted
        if (enabled && (state.phase != VoicePhase.CONNECTED ||
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        ) return
        VoiceStateStore.update { it.copy(cameraChanging = true) }
        if (enabled) cameraForeground = true
        val result = runCatching {
            if (enabled) updateForegroundService(mediaProjectionForegroundActive, currentNotificationStatusText())
            current.localParticipant.setCameraEnabled(enabled)
        }
        if (room !== current) return
        val active = current.localParticipant.getTrackPublication(Track.Source.CAMERA)?.let {
            it.track != null && !it.muted
        } == true
        cameraForeground = active
        if (!active) runCatching { updateForegroundService(mediaProjectionForegroundActive, currentNotificationStatusText()) }
        VoiceStateStore.update { it.copy(cameraEnabled = active, cameraChanging = false,
            message = if (result.isFailure || enabled != active) loc().getString(R.string.voice_camera_failed) else it.message) }
        if (cameraWanted != enabled) updateCameraCapture()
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
            sendVoiceStatus()
            AppSoundPlayer.play(
                applicationContext,
                if (nextMuted) AppSoundPlayer.SoundEffect.MUTE else AppSoundPlayer.SoundEffect.UNMUTE,
                forceVoiceUsage = true,
            )
            updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
        }
    }

    private fun toggleRemoteMicsMutedInternal() {
        if (room == null || activeSessionId == 0L) return
        val nextMuted = !remoteMicsMuted
        remoteMicsMuted = nextMuted
        applyStoredAudioVolumes()
        VoiceStateStore.update { it.copy(remoteMicsMuted = nextMuted) }
        AppSoundPlayer.play(
            applicationContext,
            if (nextMuted) AppSoundPlayer.SoundEffect.MUTE else AppSoundPlayer.SoundEffect.UNMUTE,
            forceVoiceUsage = true,
        )
    }

    private fun isOwnScreenShareAudioCompanion(
        lkRoom: Room,
        participant: io.livekit.android.room.participant.Participant,
    ): Boolean {
        val localRawId = lkRoom.localParticipant.identity?.value?.trim().orEmpty()
        if (localRawId.isEmpty()) return false
        val owner = ScreenSharePolicy.screenShareAudioOwnerIdentity(
            participant.identity?.value,
            participant.metadata,
        )
        return owner == localRawId
    }

    private fun isLocalScreenShareAllowed(lkRoom: Room?): Boolean {
        val perms = lkRoom?.localParticipant?.permissions
        return ScreenSharePolicy.canPublishScreenShare(
            canPublish = perms?.canPublish,
            canPublishSources = perms?.canPublishSources,
            channelAllowsStream = channelAllowsStream,
        )
    }

    private fun isLocalScreenShareAudioAllowed(lkRoom: Room?): Boolean {
        val perms = lkRoom?.localParticipant?.permissions
        return ScreenSharePolicy.canPublishScreenShareAudio(
            canPublish = perms?.canPublish,
            canPublishSources = perms?.canPublishSources,
            channelAllowsStream = channelAllowsStream,
        )
    }

    private fun currentLocalScreenShareState(lkRoom: Room?): LocalScreenShareState = LocalScreenShareState(
        phase = localScreenSharePhase,
        trackSid = localScreenShareTrackSid,
        canShare = isLocalScreenShareAllowed(lkRoom),
        statusMessage = localScreenShareStatusMessage,
        isError = localScreenShareIsError,
        qualityPreset = localScreenSharePreset,
        audioPhase = localScreenShareAudioPhase,
        audioTrackSid = localScreenShareAudioTrackSid,
        audioStatusMessage = localScreenShareAudioStatusMessage,
    )

    private fun publishLocalScreenShareState(lkRoom: Room? = room) {
        val next = currentLocalScreenShareState(lkRoom)
        VoiceStateStore.update { it.copy(localScreenShare = next) }
    }

    private fun sendVoiceStatus() {
        val ws = webSocket ?: return
        if (!wsReadyForSession) return
        val payload = JSONObject()
            .put("type", "voice_status")
            .put("isMuted", muted)
            .put("isDeafened", false)
            .put("isCameraOn", false)
            .put("isScreenSharing", localScreenSharePhase == LocalScreenSharePhase.ACTIVE)
            .toString()
        runCatching { ws.send(payload) }
    }

    private fun readCurrentDisplayDimensions(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
                val bounds = wm.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else if (wm != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                metrics.widthPixels to metrics.heightPixels
            } else {
                resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
            }
        }.getOrElse {
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    private fun readCurrentCaptureDimensions(preset: ScreenShareQualityPreset): Pair<Int, Int> {
        val raw = readCurrentDisplayDimensions()
        return ScreenSharePolicy.computeCaptureDimensions(raw.first, raw.second, preset)
    }

    private fun startScreenOrientationObserver(gen: Long, preset: ScreenShareQualityPreset) {
        stopScreenOrientationObserver()
        val listener = object : OrientationEventListener(applicationContext) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                if (localScreenShareGeneration != gen || localScreenSharePhase != LocalScreenSharePhase.ACTIVE) return
                val capturer = localScreenCapturer ?: return
                val nextDims = readCurrentCaptureDimensions(preset)
                if (nextDims == lastCaptureDims) return
                lastCaptureDims = nextDims
                runCatching {
                    capturer.changeCaptureFormat(nextDims.first, nextDims.second, preset.maxFps)
                }
            }
        }
        if (listener.canDetectOrientation()) {
            listener.enable()
            screenOrientationListener = listener
        }
    }

    private fun stopScreenOrientationObserver() {
        screenOrientationListener?.disable()
        screenOrientationListener = null
    }

    private fun startLocalScreenShare(
        resultCode: Int,
        permissionData: Intent,
        requestedSessionId: Long,
        includeDeviceAudio: Boolean = false,
        qualityPreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT,
    ) {
        val lkRoom = room ?: return
        val sessionId = activeSessionId
        if (sessionId == 0L || (requestedSessionId != 0L && requestedSessionId != sessionId)) return
        if (resultCode != Activity.RESULT_OK) return

        if (!isLocalScreenShareAllowed(lkRoom)) {
            localScreenSharePhase = LocalScreenSharePhase.IDLE
            localScreenShareStatusMessage = loc().getString(R.string.voice_service_screen_share_no_permission)
            localScreenShareIsError = true
            publishLocalScreenShareState(lkRoom)
            return
        }

        screenShareJob?.cancel()
        stopLocalScreenShareInternal(
            reasonMessage = null,
            isError = false,
            demoteForeground = false,
            syncServerStatus = false,
            cancelStartJob = false,
        )

        val wantDeviceAudio = includeDeviceAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val gen = ++localScreenShareGeneration
        localScreenSharePhase = LocalScreenSharePhase.STARTING
        localScreenSharePreset = qualityPreset
        localScreenShareStatusMessage = null
        localScreenShareIsError = false
        localScreenShareAudioPhase = if (wantDeviceAudio) {
            LocalScreenShareAudioPhase.STARTING
        } else {
            LocalScreenShareAudioPhase.OFF
        }
        localScreenShareAudioTrackSid = null
        localScreenShareAudioStatusMessage = null
        publishLocalScreenShareState(lkRoom)

        screenShareJob = serviceScope.launch {
            var createdTrack: LocalVideoTrack? = null
            var createdCapturer: RateLimitedScreenCapturer? = null
            try {
                if (room !== lkRoom || activeSessionId != sessionId || localScreenShareGeneration != gen) {
                    return@launch
                }

                // Android 10-15 (API 29-35): mediaProjection foreground service type MUST be
                // active AFTER explicit MediaProjection consent and BEFORE getMediaProjection().
                updateForegroundService(
                    includeMediaProjection = true,
                    statusText = loc().getString(R.string.voice_service_screen_share_starting),
                )

                val projectionCallback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        serviceScope.launch {
                            if (localScreenShareGeneration == gen && activeSessionId == sessionId) {
                                stopLocalScreenShareInternal(
                                    reasonMessage = loc().getString(R.string.voice_service_screen_share_stopped_by_system),
                                    isError = false,
                                    cancelStartJob = true,
                                )
                            }
                        }
                    }
                }

                val rawCapturer = ScreenCapturerAndroid(permissionData, projectionCallback)
                val capturer = RateLimitedScreenCapturer(rawCapturer, qualityPreset.maxFps)
                createdCapturer = capturer
                val (displayW, displayH) = readCurrentDisplayDimensions()
                val trackOptions = ScreenSharePolicy.videoTrackOptionsFor(displayW, displayH, qualityPreset)
                val captureW = trackOptions.captureParams.width
                val captureH = trackOptions.captureParams.height
                val track = lkRoom.localParticipant.createVideoTrack(
                    name = "screen_share",
                    capturer = capturer,
                    options = trackOptions,
                    videoProcessor = null,
                )
                createdTrack = track
                localScreenCapturer = capturer
                localScreenShareTrack = track
                lastCaptureDims = captureW to captureH

                track.startCapture()
                lkRoom.localParticipant.publishVideoTrack(
                    track = track,
                    options = ScreenSharePolicy.videoPublishOptionsFor(qualityPreset),
                )

                if (room !== lkRoom || activeSessionId != sessionId || localScreenShareGeneration != gen) {
                    runCatching { lkRoom.localParticipant.unpublishTrack(track, stopOnUnpublish = true) }
                    runCatching { track.stop() }
                    runCatching { track.dispose() }
                    return@launch
                }

                val publication = lkRoom.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE)
                    ?: throw IllegalStateException(loc().getString(R.string.voice_service_screen_share_publish_failed))

                localScreenShareTrackSid = publication.sid
                localScreenSharePhase = LocalScreenSharePhase.ACTIVE
                localScreenShareStatusMessage = null
                localScreenShareIsError = false
                startScreenOrientationObserver(gen, qualityPreset)
                sendVoiceStatus()
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
                refreshRoomState(lkRoom)

                if (wantDeviceAudio) {
                    startLocalScreenShareAudioInternal(
                        lkRoom = lkRoom,
                        sessionId = sessionId,
                        shareGen = gen,
                        capturer = capturer,
                        qualityPreset = qualityPreset,
                    )
                }
            } catch (ce: CancellationException) {
                if (localScreenShareGeneration == gen) {
                    stopLocalScreenShareAudioInternal(
                        nextPhase = LocalScreenShareAudioPhase.OFF,
                        statusMessage = null,
                        refreshRoom = false,
                    )
                    cleanupLocalScreenShareTrack(lkRoom, createdTrack, createdCapturer)
                    demoteMediaProjectionForegroundIfNeeded()
                }
                throw ce
            } catch (e: Exception) {
                if (localScreenShareGeneration == gen) {
                    stopLocalScreenShareAudioInternal(
                        nextPhase = LocalScreenShareAudioPhase.OFF,
                        statusMessage = null,
                        refreshRoom = false,
                    )
                    cleanupLocalScreenShareTrack(lkRoom, createdTrack, createdCapturer)
                    localScreenShareTrack = null
                    localScreenCapturer = null
                    localScreenShareTrackSid = null
                    lastCaptureDims = null
                    stopScreenOrientationObserver()
                    localScreenSharePhase = LocalScreenSharePhase.IDLE
                    localScreenSharePreset = ScreenShareQualityPreset.DEFAULT
                    localScreenShareIsError = true
                    localScreenShareStatusMessage = formatScreenShareStartError(e)
                    demoteMediaProjectionForegroundIfNeeded()
                    sendVoiceStatus()
                    if (room === lkRoom && activeSessionId == sessionId) {
                        refreshRoomState(lkRoom)
                    } else {
                        publishLocalScreenShareState(room)
                    }
                }
            }
        }
    }

    private fun setLocalScreenShareDeviceAudioInternal(enabled: Boolean) {
        val lkRoom = room ?: return
        val sessionId = activeSessionId
        if (sessionId == 0L || localScreenSharePhase != LocalScreenSharePhase.ACTIVE) return
        if (!enabled) {
            stopLocalScreenShareAudioInternal(
                nextPhase = LocalScreenShareAudioPhase.OFF,
                statusMessage = null,
                refreshRoom = true,
            )
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            localScreenShareAudioPhase = LocalScreenShareAudioPhase.UNAVAILABLE
            localScreenShareAudioStatusMessage = loc().getString(R.string.screen_share_audio_limit_old_android)
            publishLocalScreenShareState(lkRoom)
            return
        }
        if (localScreenShareAudioPhase == LocalScreenShareAudioPhase.ACTIVE ||
            localScreenShareAudioPhase == LocalScreenShareAudioPhase.STARTING
        ) {
            return
        }
        val capturer = localScreenCapturer ?: return
        startLocalScreenShareAudioInternal(
            lkRoom = lkRoom,
            sessionId = sessionId,
            shareGen = localScreenShareGeneration,
            capturer = capturer,
            qualityPreset = localScreenSharePreset,
        )
    }

    private fun startLocalScreenShareAudioInternal(
        lkRoom: Room,
        sessionId: Long,
        shareGen: Long,
        capturer: RateLimitedScreenCapturer,
        qualityPreset: ScreenShareQualityPreset,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val token = activeToken
        val channelId = activeChannelId
        if (token.isNullOrBlank() || channelId.isNullOrBlank()) {
            stopLocalScreenShareAudioInternal(
                nextPhase = LocalScreenShareAudioPhase.UNAVAILABLE,
                statusMessage = loc().getString(R.string.voice_service_screen_share_audio_failed),
                refreshRoom = true,
            )
            return
        }
        if (!isLocalScreenShareAudioAllowed(lkRoom)) {
            stopLocalScreenShareAudioInternal(
                nextPhase = LocalScreenShareAudioPhase.UNAVAILABLE,
                statusMessage = loc().getString(R.string.voice_service_screen_share_audio_revoked),
                refreshRoom = true,
            )
            return
        }
        val projection = capturer.getMediaProjection()
        if (projection == null) {
            stopLocalScreenShareAudioInternal(
                nextPhase = LocalScreenShareAudioPhase.UNAVAILABLE,
                statusMessage = loc().getString(R.string.voice_service_screen_share_audio_failed),
                refreshRoom = true,
            )
            return
        }

        stopLocalScreenShareAudioInternal(
            nextPhase = LocalScreenShareAudioPhase.STARTING,
            statusMessage = null,
            refreshRoom = true,
        )
        val audioGen = ++localScreenShareAudioGeneration
        val publisher = ScreenShareAudioPublisher(applicationContext, serviceScope)
        localScreenShareAudioPublisher = publisher

        localScreenShareAudioJob = serviceScope.launch {
            try {
                val trackSid = publisher.start(
                    authToken = token,
                    channelId = channelId,
                    primaryIdentity = lkRoom.localParticipant.identity?.value,
                    mediaProjection = projection,
                    qualityPreset = qualityPreset,
                    onUnexpectedStop = { reason, isPermissionRevoked ->
                        serviceScope.launch {
                            if (localScreenShareAudioGeneration == audioGen &&
                                localScreenShareGeneration == shareGen &&
                                activeSessionId == sessionId
                            ) {
                                val msg = when {
                                    isPermissionRevoked -> loc().getString(R.string.voice_service_screen_share_audio_revoked)
                                    !reason.isNullOrBlank() -> loc().getString(
                                        R.string.voice_service_screen_share_audio_failed_detail,
                                        reason.take(48),
                                    )
                                    else -> loc().getString(R.string.voice_service_screen_share_audio_stopped)
                                }
                                stopLocalScreenShareAudioInternal(
                                    nextPhase = LocalScreenShareAudioPhase.UNAVAILABLE,
                                    statusMessage = msg,
                                    refreshRoom = true,
                                )
                            }
                        }
                    },
                )

                if (room !== lkRoom ||
                    activeSessionId != sessionId ||
                    localScreenShareGeneration != shareGen ||
                    localScreenShareAudioGeneration != audioGen
                ) {
                    publisher.stop()
                    return@launch
                }

                localScreenShareAudioTrackSid = trackSid
                localScreenShareAudioPhase = LocalScreenShareAudioPhase.ACTIVE
                localScreenShareAudioStatusMessage = null
                refreshRoomState(lkRoom)
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
            } catch (ce: CancellationException) {
                publisher.stop()
                throw ce
            } catch (e: Exception) {
                publisher.stop()
                if (localScreenShareAudioGeneration == audioGen &&
                    localScreenShareGeneration == shareGen &&
                    activeSessionId == sessionId
                ) {
                    if (localScreenShareAudioPublisher === publisher) {
                        localScreenShareAudioPublisher = null
                    }
                    localScreenShareAudioTrackSid = null
                    localScreenShareAudioPhase = LocalScreenShareAudioPhase.UNAVAILABLE
                    localScreenShareAudioStatusMessage = formatScreenShareAudioError(e)
                    if (room === lkRoom) {
                        refreshRoomState(lkRoom)
                        updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
                    } else {
                        publishLocalScreenShareState(room)
                    }
                }
            }
        }
    }

    private fun stopLocalScreenShareAudioInternal(
        nextPhase: LocalScreenShareAudioPhase,
        statusMessage: String?,
        refreshRoom: Boolean,
    ) {
        localScreenShareAudioGeneration++
        localScreenShareAudioJob?.cancel()
        localScreenShareAudioJob = null
        val publisher = localScreenShareAudioPublisher
        localScreenShareAudioPublisher = null
        runCatching { publisher?.stop() }

        localScreenShareAudioPhase = nextPhase
        localScreenShareAudioTrackSid = null
        localScreenShareAudioStatusMessage = statusMessage

        if (refreshRoom) {
            val currentRoom = room
            if (currentRoom != null && activeSessionId != 0L) {
                refreshRoomState(currentRoom)
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
            } else {
                publishLocalScreenShareState(currentRoom)
            }
        }
    }

    private fun formatScreenShareAudioError(error: Exception): String {
        val l = loc()
        val msg = error.message?.trim().orEmpty()
        return when {
            error is ScreenShareAudioUnsupportedServerException ->
                l.getString(R.string.voice_service_screen_share_audio_server_unsupported)
            error is ScreenShareAudioPermissionException ||
                error is SecurityException ||
                msg.contains("permission", ignoreCase = true) ||
                msg.contains("STREAM", ignoreCase = true) ->
                l.getString(R.string.voice_service_screen_share_audio_revoked)
            msg.isNotEmpty() ->
                l.getString(R.string.voice_service_screen_share_audio_failed_detail, msg.take(64))
            else ->
                l.getString(R.string.voice_service_screen_share_audio_failed)
        }
    }

    private fun cleanupLocalScreenShareTrack(
        lkRoom: Room?,
        track: LocalVideoTrack?,
        capturer: RateLimitedScreenCapturer?,
    ) {
        if (track != null) {
            if (lkRoom != null) {
                runCatching { lkRoom.localParticipant.unpublishTrack(track, stopOnUnpublish = true) }
            }
            runCatching { track.stop() }
            runCatching { track.dispose() }
        } else if (capturer != null) {
            runCatching { capturer.stopCapture() }
            runCatching { capturer.dispose() }
        }
    }

    private fun demoteMediaProjectionForegroundIfNeeded() {
        if (!mediaProjectionForegroundActive) return
        mediaProjectionForegroundActive = false
        if (room != null || activeSessionId != 0L) {
            updateForegroundService(
                includeMediaProjection = false,
                statusText = currentNotificationStatusText(),
            )
        }
    }

    private fun formatScreenShareStartError(error: Exception): String {
        val l = loc()
        val msg = error.message?.trim().orEmpty()
        return when {
            error is SecurityException -> l.getString(R.string.voice_service_screen_share_consent_error)
            msg.contains("permission", ignoreCase = true) ||
                msg.contains("not allowed", ignoreCase = true) ||
                msg.contains("insufficient", ignoreCase = true) ->
                l.getString(R.string.voice_service_screen_share_no_permission)
            msg.isNotEmpty() -> l.getString(R.string.voice_service_screen_share_failed_detail, msg.take(64))
            else -> l.getString(R.string.voice_service_screen_share_failed)
        }
    }

    private fun stopLocalScreenShareInternal(
        reasonMessage: String? = null,
        isError: Boolean = false,
        demoteForeground: Boolean = true,
        syncServerStatus: Boolean = true,
        cancelStartJob: Boolean = true,
    ) {
        localScreenShareGeneration++
        if (cancelStartJob) {
            screenShareJob?.cancel()
            screenShareJob = null
        }
        // Stop internal audio capture & dedicated audio publisher BEFORE stopping MediaProjection.
        stopLocalScreenShareAudioInternal(
            nextPhase = LocalScreenShareAudioPhase.OFF,
            statusMessage = null,
            refreshRoom = false,
        )
        stopScreenOrientationObserver()

        val track = localScreenShareTrack
        val capturer = localScreenCapturer
        localScreenShareTrack = null
        localScreenCapturer = null
        localScreenShareTrackSid = null
        lastCaptureDims = null

        val currentRoom = room
        val wasActiveOrStarting = localScreenSharePhase != LocalScreenSharePhase.IDLE || track != null || capturer != null
        localScreenSharePhase = LocalScreenSharePhase.IDLE
        localScreenSharePreset = ScreenShareQualityPreset.DEFAULT
        localScreenShareStatusMessage = reasonMessage
        localScreenShareIsError = isError

        cleanupLocalScreenShareTrack(currentRoom, track, capturer)

        if (demoteForeground) {
            demoteMediaProjectionForegroundIfNeeded()
        } else {
            mediaProjectionForegroundActive = false
        }

        if (syncServerStatus && wasActiveOrStarting) {
            sendVoiceStatus()
        }

        if (currentRoom != null && activeSessionId != 0L) {
            refreshRoomState(currentRoom)
            if (wasActiveOrStarting) {
                updateNotification(activeChannelName.orEmpty(), currentNotificationStatusText())
            }
        } else if (wasActiveOrStarting || reasonMessage != null) {
            publishLocalScreenShareState(currentRoom)
        }
    }

    private fun attachMicBufferCallback(lkRoom: Room) {
        val micTrack = lkRoom.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)
            ?.track as? LocalAudioTrack
        micTrack?.setAudioBufferCallback(
            if (muted) null else micAudioCallback(),
        )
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

        // Switch neural noise suppression mode live without tearing down the mic track.
        appliedNoiseMode = settings.noiseSuppressionMode
        noisePostProcessor?.setMode(settings.noiseSuppressionMode)
        runCatching {
            currentRoom.audioProcessingController.bypassCapturePostProcessing =
                !settings.noiseSuppressionMode.usesAiSuppressor
        }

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
        // Noise suppression runs in CaptureNoisePostProcessor (RNNoise / DeepFilterNet3)
        // after WebRTC AEC & AGC; keep WebRTC NS off to avoid double-filtering.
        noiseSuppression = false,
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
        stopLocalScreenShareInternal(
            reasonMessage = null,
            isError = false,
            demoteForeground = false,
            syncServerStatus = false,
            cancelStartJob = true,
        )
        wsReconnectJob?.cancel()
        wsReconnectJob = null
        pingJob?.cancel()
        pingJob = null
        roomEventsJob?.cancel()
        roomEventsJob = null

        releaseAllRenderers()
        watchController.reset()
        watchedCameras.clear()
        cameraSubscriptions.clear()
        cameraWanted = false
        cameraForeground = false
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
        val processor = noisePostProcessor
        noisePostProcessor = null
        appliedNoiseMode = NoiseSuppressionMode.OFF
        if (lkRoom != null) {
            runCatching {
                lkRoom.audioProcessingController.bypassCapturePostProcessing = true
                lkRoom.audioProcessingController.capturePostProcessor = null
            }
            runCatching {
                (lkRoom.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack)
                    ?.setAudioBufferCallback(null)
            }
            runCatching { lkRoom.disconnect() }
            runCatching { lkRoom.release() }
        }
        runCatching { processor?.release() }
        releaseCallLocks()
        audioSwitchHandler?.audioDeviceChangeListener = null
        audioSwitchHandler = null
        appliedAudioOptions = null
        activeToken = null
        activeChannelId = null
        activeChannelName = null
        wsReadyForSession = false
        wsReconnectAttempt = 0
        muted = false
        remoteMicsMuted = false
        channelAllowsStream = true
        mediaProjectionForegroundActive = false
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

    private fun currentNotificationStatusText(): String {
        val l = loc()
        return when {
            localScreenSharePhase == LocalScreenSharePhase.ACTIVE &&
                localScreenShareAudioPhase == LocalScreenShareAudioPhase.ACTIVE -> l.getString(
                if (muted) R.string.voice_service_sharing_audio_muted else R.string.voice_service_sharing_audio_mic_on,
            )
            localScreenSharePhase == LocalScreenSharePhase.ACTIVE -> l.getString(
                if (muted) R.string.voice_service_sharing_muted else R.string.voice_service_sharing_mic_on,
            )
            localScreenSharePhase == LocalScreenSharePhase.STARTING -> l.getString(R.string.voice_service_screen_share_starting)
            else -> l.getString(if (muted) R.string.voice_service_connected_muted else R.string.voice_service_connected_mic_on)
        }
    }

    private fun startMicForeground(channelName: String, statusText: String) {
        mediaProjectionForegroundActive = false
        ensureNotificationChannel()
        val type = ScreenSharePolicy.foregroundServiceTypeFor(Build.VERSION.SDK_INT, includeMediaProjection = false)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(channelName, statusText), type)
    }

    private fun updateForegroundService(includeMediaProjection: Boolean, statusText: String) {
        ensureNotificationChannel()
        val baseType = ScreenSharePolicy.foregroundServiceTypeFor(Build.VERSION.SDK_INT, includeMediaProjection)
        val type = if (cameraForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            baseType or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else baseType
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(activeChannelName.orEmpty(), statusText),
            type,
        )
        mediaProjectionForegroundActive = includeMediaProjection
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
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(l.getString(R.string.voice_service_notif_title, channelName.ifBlank { l.getString(R.string.app_name) }))
            .setContentText(statusText)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, muteLabel, mutePending)
        if (localScreenSharePhase == LocalScreenSharePhase.ACTIVE || localScreenSharePhase == LocalScreenSharePhase.STARTING) {
            val stopSharePending = PendingIntent.getService(
                this,
                3,
                Intent(this, VoiceSessionService::class.java).setAction(ACTION_STOP_SCREEN_SHARE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, l.getString(R.string.screen_share_stop_short), stopSharePending)
        }
        return builder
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
                else -> currentNotificationStatusText()
            }
            updateNotification(activeChannelName.orEmpty(), statusText)
        }
    }

    companion object {
        private const val CHANNEL_ID = "backspace_voice_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TIMEOUT_MS = 8L * 60L * 60L * 1000L

        private fun nextWsReconnectDelayMs(attempt: Int): Long {
            val shift = attempt.coerceIn(0, 4)
            return (1_000L shl shift).coerceAtMost(15_000L)
        }

        private var sessionCounter: Long = 0L
        private var activeInstance: VoiceSessionService? = null

        const val ACTION_JOIN = "com.backspace.mobile.action.JOIN"
        const val ACTION_LEAVE = "com.backspace.mobile.action.LEAVE"
        private const val ACTION_SET_CAMERA = "com.backspace.mobile.action.SET_CAMERA"
        private const val EXTRA_CAMERA_ENABLED = "camera_enabled"

        fun setCameraEnabled(context: Context, enabled: Boolean) {
            context.startService(Intent(context, VoiceSessionService::class.java)
                .setAction(ACTION_SET_CAMERA).putExtra(EXTRA_CAMERA_ENABLED, enabled))
        }

        const val ACTION_TOGGLE_MUTE = "com.backspace.mobile.action.TOGGLE_MUTE"
        const val ACTION_TOGGLE_REMOTE_MICS_MUTE = "com.backspace.mobile.action.TOGGLE_REMOTE_MICS_MUTE"
        const val ACTION_START_SCREEN_SHARE = "com.backspace.mobile.action.START_SCREEN_SHARE"
        const val ACTION_STOP_SCREEN_SHARE = "com.backspace.mobile.action.STOP_SCREEN_SHARE"
        const val ACTION_SET_SCREEN_SHARE_AUDIO = "com.backspace.mobile.action.SET_SCREEN_SHARE_AUDIO"

        const val EXTRA_TOKEN = "token"
        const val EXTRA_CHANNEL_ID = "channel_id"
        const val EXTRA_CHANNEL_NAME = "channel_name"
        const val EXTRA_START_MUTED = "start_muted"
        const val EXTRA_CAN_STREAM = "can_stream"
        const val EXTRA_MEDIA_PROJECTION_RESULT_CODE = "media_projection_result_code"
        const val EXTRA_MEDIA_PROJECTION_DATA = "media_projection_data"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_INCLUDE_DEVICE_AUDIO = "include_device_audio"
        const val EXTRA_QUALITY_PRESET = "quality_preset"

        fun join(
            context: Context,
            token: String,
            channelId: String,
            channelName: String,
            startMuted: Boolean = false,
            canStream: Boolean = true,
        ) {
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_JOIN
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_CHANNEL_ID, channelId)
                putExtra(EXTRA_CHANNEL_NAME, channelName)
                putExtra(EXTRA_START_MUTED, startMuted)
                putExtra(EXTRA_CAN_STREAM, canStream)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun toggleMute(context: Context) {
            context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_TOGGLE_MUTE))
        }

        fun toggleRemoteMicsMuted(context: Context) {
            val service = activeInstance
            if (service != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    service.toggleRemoteMicsMutedInternal()
                } else {
                    service.serviceScope.launch {
                        service.toggleRemoteMicsMutedInternal()
                    }
                }
            } else {
                context.startService(
                    Intent(context, VoiceSessionService::class.java).setAction(ACTION_TOGGLE_REMOTE_MICS_MUTE),
                )
            }
        }

        fun startScreenShare(
            context: Context,
            sessionId: Long,
            resultCode: Int,
            mediaProjectionData: Intent,
            includeDeviceAudio: Boolean = false,
            qualityPreset: ScreenShareQualityPreset = ScreenShareQualityPreset.DEFAULT,
        ) {
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_START_SCREEN_SHARE
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_MEDIA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
                putExtra(EXTRA_INCLUDE_DEVICE_AUDIO, includeDeviceAudio)
                putExtra(EXTRA_QUALITY_PRESET, qualityPreset.storageValue)
            }
            context.startService(intent)
        }

        fun setScreenShareDeviceAudio(context: Context, enabled: Boolean) {
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_SET_SCREEN_SHARE_AUDIO
                putExtra(EXTRA_INCLUDE_DEVICE_AUDIO, enabled)
            }
            context.startService(intent)
        }

        fun stopScreenShare(context: Context) {
            context.startService(Intent(context, VoiceSessionService::class.java).setAction(ACTION_STOP_SCREEN_SHARE))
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

        fun setScreenShareWatch(
            sessionId: Long,
            shareKey: String,
            watch: Boolean,
        ) {
            val service = activeInstance ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.setScreenShareWatchInternal(sessionId, shareKey, watch)
            } else {
                service.serviceScope.launch {
                    service.setScreenShareWatchInternal(sessionId, shareKey, watch)
                }
            }
        }

        fun setRemoteAudioMix(
            context: Context,
            volumeKey: String,
            trackType: RemoteAudioTrackType,
            volumePercent: Int,
            muted: Boolean,
        ) {
            val service = activeInstance
            if (service != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    service.updateRemoteAudioMixInternal(volumeKey, trackType, volumePercent, muted)
                } else {
                    service.serviceScope.launch {
                        service.updateRemoteAudioMixInternal(volumeKey, trackType, volumePercent, muted)
                    }
                }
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
