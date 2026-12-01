package com.backspace.mobile

import okhttp3.*
import org.json.JSONObject

internal data class DmUnreadEntry(
    val dmId: String, val isGroup: Boolean, val peerIds: List<String>, val peerName: String,
    val unreadCount: Int, val lastMessageId: String?, val lastMessageContent: String?, val lastMessageAt: String?,
)

internal class DmUnreadConnection(
    private val baseUrl: String, private val http: OkHttpClient,
    private val onState: (List<DmUnreadEntry>) -> Unit, private val onMessage: (String) -> Unit,
    private val onRetry: () -> Unit,
    private val onReady: () -> Unit,
    private val onFriendsChanged: () -> Unit,
) {
    private val lock = Any()
    private var socket: WebSocket? = null
    private var selfId: String? = null
    private val entries = LinkedHashMap<String, DmUnreadEntry>()

    fun start(token: String) {
        if (token.isBlank()) return
        val req = Request.Builder().url(wsUrl()).build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (synchronized(lock) { webSocket !== socket }) return
                webSocket.send(JSONObject().put("type", "auth").put("token", token).put("client", "mobile").toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (synchronized(lock) { webSocket !== socket }) return
                val obj = try { JSONObject(text) } catch (_: Exception) { return }
                when (obj.str("type")) {
                    "ready" -> {
                        handleReady(webSocket, obj)
                        onReady()
                    }
                    "message_created", "message_updated" ->
                        obj.optJSONObject("message")?.optStr("channelId")?.let(onMessage)
                    "dm_message_created", "dm_message_updated" ->
                        obj.optJSONObject("message")?.optStr("dmChannelId")?.let(onMessage)
                    "message_deleted" -> obj.optStr("channelId")?.let(onMessage)
                    "dm_message_deleted" -> obj.optStr("dmChannelId")?.let(onMessage)
                    "friend_request_accepted", "friend_removed" -> onFriendsChanged()
                    "channel_unread_count" -> applyCounts(webSocket, obj)
                    "dm_channel_created" -> onRetry()
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = clearIfActive(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = clearIfActive(webSocket)
        }
        val prev = synchronized(lock) { val old = socket; selfId = null; entries.clear(); socket = http.newWebSocket(req, listener); old }
        prev?.close(1000, "restarted")
    }

    fun ack(dmId: String, messageId: String): Boolean {
        val id = dmId.trim(); val msgId = messageId.trim()
        if (id.isEmpty() || msgId.isEmpty()) return false
        val ws = synchronized(lock) { socket } ?: return false
        val payload = JSONObject().put("type", "channel_ack").put("channelId", id).put("messageId", msgId)
        if (!ws.send(payload.toString())) return false
        return true
    }

    fun stop() {
        val ws = synchronized(lock) { val old = socket; socket = null; selfId = null; entries.clear(); old }
        ws?.close(1000, "stopped")
    }

    private fun clearIfActive(webSocket: WebSocket) {
        val wasActive = synchronized(lock) {
            if (webSocket !== socket) false else { socket = null; true }
        }
        if (wasActive) onRetry()
    }

    private fun handleReady(webSocket: WebSocket, obj: JSONObject) {
        val channels = obj.optJSONArray("dmChannels") ?: return
        val readySelf = obj.optJSONObject("user")?.optStr("id")
        val counts = obj.optJSONObject("unreadCounts")
        val next = LinkedHashMap<String, DmUnreadEntry>(channels.length())
        for (i in 0 until channels.length()) {
            val ch = channels.optJSONObject(i) ?: continue
            val id = ch.str("id"); if (id.isEmpty()) continue
            val members = ch.optJSONArray("members")
            val peerIds = mutableListOf<String>(); val peerNames = mutableListOf<String>()
            for (j in 0 until (members?.length() ?: 0)) {
                val m = members?.optJSONObject(j) ?: continue
                val u = m.optJSONObject("user") ?: m
                val uid = u.str("id").ifEmpty { m.str("userId") }
                if (uid.isNotEmpty() && uid != readySelf) {
                    peerIds.add(uid)
                    u.str("displayName").ifEmpty { u.str("username") }.takeIf { it.isNotEmpty() }?.let(peerNames::add)
                }
            }
            val isGroup = ch.optBoolean("isGroup", false) || (members?.length() ?: 0) > 2
            val last = ch.optJSONObject("lastMessage")
            val unread = counts?.optInt(id, 0)?.coerceAtLeast(0) ?: 0
            next[id] = DmUnreadEntry(id, isGroup, peerIds, peerNames.joinToString(", "), unread, last?.optStr("id"), last?.rawStr("content"), last?.optStr("createdAt"))
        }
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            selfId = readySelf; entries.clear(); entries.putAll(next); entries.values.toList()
        }
        onState(snapshot)
    }

    private fun applyCounts(webSocket: WebSocket, event: JSONObject) {
        val counts = event.optJSONObject("counts") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            for ((id, entry) in entries) {
                if (counts.has(id)) entries[id] = entry.copy(unreadCount = counts.optInt(id, entry.unreadCount).coerceAtLeast(0))
            }
            entries.values.toList()
        }
        onState(snapshot)
    }

    private fun wsUrl(): String {
        val c = baseUrl.trimEnd('/')
        return when {
            c.startsWith("https://", true) -> "wss://${c.substring(8)}/ws"
            c.startsWith("http://", true) -> "ws://${c.substring(7)}/ws"
            c.startsWith("wss://", true) || c.startsWith("ws://", true) -> "$c/ws"
            else -> "wss://$c/ws"
        }
    }
}

private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "").trim()
private fun JSONObject.optStr(key: String): String? = str(key).ifEmpty { null }
private fun JSONObject.rawStr(key: String): String? = if (isNull(key)) null else optString(key, "")
