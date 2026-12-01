package com.backspace.mobile.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.backspace.mobile.MainActivity
import com.backspace.mobile.R
import com.backspace.mobile.net.BackspaceApi
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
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

class VoiceSessionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var sessionJob: Job? = null
    private var pingJob: Job? = null
    private var roomEventsJob: Job? = null
    private var webSocket: WebSocket? = null
    private var room: Room? = null
    private var activeChannelId: String? = null
    private var activeChannelName: String? = null
    private var muted: Boolean = false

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
                startMicForeground(channelName, "연결 중...")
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
                sessionJob?.cancel()
                teardownSession(sendLeave = true)
                VoiceStateStore.reset()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        sessionJob?.cancel()
        teardownSession(sendLeave = true)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun joinChannel(token: String, channelId: String, channelName: String, startMuted: Boolean) {
        teardownSession(sendLeave = true)
        activeChannelId = channelId
        activeChannelName = channelName
        muted = startMuted

        VoiceStateStore.update {
            VoiceUiState(
                phase = VoicePhase.CONNECTING,
                channelId = channelId,
                channelName = channelName,
                muted = startMuted,
                wsReady = false,
                message = "음성 채널에 연결하는 중...",
            )
        }

        try {
            val lk = BackspaceApi.getLiveKitToken(token, channelId)
            openAuthenticatedWebSocket(token, channelId)

            val lkRoom = LiveKit.create(applicationContext)
            room = lkRoom
            roomEventsJob = serviceScope.launch {
                lkRoom.events.collect { event ->
                    handleRoomEvent(lkRoom, event)
                }
            }

            lkRoom.connect(lk.url, lk.token)
            lkRoom.localParticipant.setMicrophoneEnabled(!startMuted)
            refreshParticipants(lkRoom)

            VoiceStateStore.update {
                it.copy(
                    phase = VoicePhase.CONNECTED,
                    muted = startMuted,
                    message = null,
                )
            }
            updateNotification(channelName, if (startMuted) "연결됨 · 음소거" else "연결됨 · 마이크 켜짐")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            teardownSession(sendLeave = true)
            VoiceStateStore.update {
                VoiceUiState(
                    phase = VoicePhase.ERROR,
                    channelId = channelId,
                    channelName = channelName,
                    message = e.message ?: "음성 연결에 실패했습니다",
                )
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun openAuthenticatedWebSocket(token: String, channelId: String) {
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

                    "error" -> {
                        val err = json.optString("message").ifBlank { json.optString("error", "WebSocket 인증 오류") }
                        if (!readyDeferred.isCompleted) {
                            readyDeferred.completeExceptionally(IllegalStateException(err))
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(t)
                }
                serviceScope.launch {
                    if (this@VoiceSessionService.webSocket === webSocket) {
                        VoiceStateStore.update { it.copy(wsReady = false, message = "WebSocket 연결 끊김") }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!readyDeferred.isCompleted) {
                    readyDeferred.completeExceptionally(IllegalStateException("WebSocket 종료됨 ($code)"))
                }
                serviceScope.launch {
                    if (this@VoiceSessionService.webSocket === webSocket) {
                        VoiceStateStore.update { it.copy(wsReady = false) }
                    }
                }
            }
        })
        webSocket = ws

        withTimeout(10_000L) {
            readyDeferred.await()
        }

        val joinMsg = JSONObject()
            .put("type", "voice_join")
            .put("channelId", channelId)
            .toString()
        ws.send(joinMsg)
        VoiceStateStore.update { it.copy(wsReady = true) }

        pingJob?.cancel()
        pingJob = serviceScope.launch {
            val pingPayload = JSONObject().put("type", "ping").toString()
            while (isActive) {
                delay(20_000L)
                webSocket?.send(pingPayload)
            }
        }
    }

    private fun handleRoomEvent(lkRoom: Room, event: RoomEvent) {
        if (room !== lkRoom) return
        when (event) {
            is RoomEvent.Connected -> {
                refreshParticipants(lkRoom)
                VoiceStateStore.update { it.copy(phase = VoicePhase.CONNECTED, message = null) }
                updateNotification(activeChannelName.orEmpty(), if (muted) "연결됨 · 음소거" else "연결됨 · 마이크 켜짐")
            }

            is RoomEvent.Reconnecting -> {
                VoiceStateStore.update { it.copy(phase = VoicePhase.RECONNECTING, message = "재연결 중...") }
                updateNotification(activeChannelName.orEmpty(), "재연결 중...")
            }

            is RoomEvent.Reconnected -> {
                refreshParticipants(lkRoom)
                VoiceStateStore.update { it.copy(phase = VoicePhase.CONNECTED, message = null) }
                updateNotification(activeChannelName.orEmpty(), if (muted) "연결됨 · 음소거" else "연결됨 · 마이크 켜짐")
            }

            is RoomEvent.ParticipantConnected,
            is RoomEvent.ParticipantDisconnected,
            is RoomEvent.ActiveSpeakersChanged,
            is RoomEvent.TrackMuted,
            is RoomEvent.TrackUnmuted,
            is RoomEvent.TrackPublished,
            is RoomEvent.TrackUnpublished,
            is RoomEvent.TrackSubscribed,
            is RoomEvent.TrackUnsubscribed,
            is RoomEvent.ParticipantNameChanged -> {
                refreshParticipants(lkRoom)
            }

            is RoomEvent.Disconnected -> {
                teardownSession(sendLeave = true)
                VoiceStateStore.reset()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            else -> Unit
        }
    }

    private fun refreshParticipants(lkRoom: Room) {
        val tiles = buildList {
            val local = lkRoom.localParticipant
            val localRawId = local.identity?.value.orEmpty()
            val (localUserId, localName) = parseIdentity(localRawId, local.name, "나")
            val localMuted = muted || !local.isMicrophoneEnabled()
            add(
                VoiceParticipant(
                    identity = localRawId.ifBlank { "local" },
                    userId = localUserId,
                    name = localName,
                    isLocal = true,
                    isMuted = localMuted,
                    isSpeaking = local.isSpeaking && !localMuted,
                )
            )
            lkRoom.remoteParticipants.values.forEach { remote ->
                val rawId = remote.identity?.value.orEmpty()
                val (uid, label) = parseIdentity(rawId, remote.name, "참여자")
                val remoteMuted = !remote.isMicrophoneEnabled()
                add(
                    VoiceParticipant(
                        identity = rawId.ifBlank { label },
                        userId = uid,
                        name = label,
                        isLocal = false,
                        isMuted = remoteMuted,
                        isSpeaking = remote.isSpeaking && !remoteMuted,
                    )
                )
            }
        }
        val names = tiles.map { if (it.isLocal) "${it.name} (나)" else it.name }
        VoiceStateStore.update { it.copy(participants = names, participantTiles = tiles) }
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
            VoiceStateStore.update { it.copy(muted = nextMuted) }
            refreshParticipants(currentRoom)
            updateNotification(activeChannelName.orEmpty(), if (nextMuted) "연결됨 · 음소거" else "연결됨 · 마이크 켜짐")
        }
    }

    private fun teardownSession(sendLeave: Boolean) {
        pingJob?.cancel()
        pingJob = null
        roomEventsJob?.cancel()
        roomEventsJob = null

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
            runCatching { lkRoom.disconnect() }
            runCatching { lkRoom.release() }
        }
        activeChannelId = null
        activeChannelName = null
        muted = false
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Backspace 음성 통화",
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
        val muteLabel = if (muted) "음소거 해제" else "음소거"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("음성 채널: ${channelName.ifBlank { "Backspace" }}")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, muteLabel, mutePending)
            .addAction(0, "나가기", leavePending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "backspace_voice_channel"
        private const val NOTIFICATION_ID = 1001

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
    }
}
