package com.backspace.mobile

import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.net.ChatParityProtocol
import okhttp3.*
import org.json.JSONObject

internal data class DmUnreadEntry(
    val dmId: String, val isGroup: Boolean, val peerIds: List<String>, val peerName: String,
    val unreadCount: Int, val lastMessageId: String?, val lastMessageContent: String?, val lastMessageAt: String?,
)

internal data class IncomingMessageSoundEvent(
    val conversationId: String,
    val isDm: Boolean,
    val mentionsSelf: Boolean,
)

internal data class VoicePresenceSnapshot(
    val synced: Boolean = false,
    val channelOccupants: Map<String, List<String>> = emptyMap(),
    val channelToSpace: Map<String, String> = emptyMap(),
    val spaceNicknames: Map<String, Map<String, String>> = emptyMap(),
    val userNames: Map<String, String> = emptyMap(),
    val voiceChannels: Map<String, Pair<String, ChannelItem>> = emptyMap(),
) {
    fun participantNames(channelId: String, extraSpaceMembers: Map<String, String> = emptyMap()): List<String> =
        channelOccupants[channelId].orEmpty().map { uid -> resolveName(channelId, uid, extraSpaceMembers) }

    fun resolveName(channelId: String?, userId: String, extraSpaceMembers: Map<String, String> = emptyMap(), fallback: String? = null): String {
        val spaceId = channelId?.let(channelToSpace::get)
        return spaceId?.let { spaceNicknames[it]?.get(userId) }
            ?: extraSpaceMembers[userId]
            ?: userNames[userId]
            ?: fallback
            ?: userId
    }
}

internal class DmUnreadConnection(
    private val baseUrl: String, private val http: OkHttpClient,
    private val onState: (List<DmUnreadEntry>) -> Unit, private val onMessage: (String) -> Unit,
    private val onRetry: () -> Unit,
    private val onReady: () -> Unit,
    private val onFriendsChanged: () -> Unit,
    private val onVoicePresence: (VoicePresenceSnapshot) -> Unit = {},
    private val onNotificationSettingsChanged: () -> Unit = {},
    private val onIncomingMessageSound: (IncomingMessageSoundEvent) -> Unit = {},
    private val onChatRealtimeEvent: (ChatRealtimeEvent) -> Unit = {},
    private val onSelfUserResolved: (String) -> Unit = {},
) {
    private val lock = Any()
    private var socket: WebSocket? = null
    private var selfId: String? = null
    private var selfUsername: String? = null
    private val entries = LinkedHashMap<String, DmUnreadEntry>()
    private var voiceSynced = false
    private val voiceChannelUsers = LinkedHashMap<String, LinkedHashSet<String>>()
    private val channelToSpace = LinkedHashMap<String, String>()
    private val spaceNicknames = LinkedHashMap<String, LinkedHashMap<String, String>>()
    private val userNames = LinkedHashMap<String, String>()
    private val voiceChannels = LinkedHashMap<String, Pair<String, ChannelItem>>()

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
                        handleReadyVoice(webSocket, obj)
                        handleReady(webSocket, obj)
                        obj.optJSONObject("user")?.optStr("id")?.let(onSelfUserResolved)
                        onReady()
                    }
                    "message_created" -> {
                        val msg = obj.optJSONObject("message")
                        val cid = msg?.optStr("channelId")
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) {
                            onChatRealtimeEvent(parsed)
                        } else if (cid != null) {
                            onMessage(cid)
                        }
                        if (cid != null) {
                            dispatchIncomingSound(msg, cid, isDm = false)
                        }
                    }
                    "message_updated" -> {
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) onChatRealtimeEvent(parsed)
                        else obj.optJSONObject("message")?.optStr("channelId")?.let(onMessage)
                    }
                    "dm_message_created" -> {
                        val msg = obj.optJSONObject("message")
                        val cid = msg?.optStr("dmChannelId")
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) {
                            onChatRealtimeEvent(parsed)
                        } else if (cid != null) {
                            onMessage(cid)
                        }
                        if (cid != null) {
                            dispatchIncomingSound(msg, cid, isDm = true)
                        }
                    }
                    "dm_message_updated" -> {
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) onChatRealtimeEvent(parsed)
                        else obj.optJSONObject("message")?.optStr("dmChannelId")?.let(onMessage)
                    }
                    "message_deleted" -> {
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) onChatRealtimeEvent(parsed)
                        else obj.optStr("channelId")?.let(onMessage)
                    }
                    "dm_message_deleted" -> {
                        val parsed = ChatParityProtocol.parseRealtimeEvent(text)
                        if (parsed != null) onChatRealtimeEvent(parsed)
                        else obj.optStr("dmChannelId")?.let(onMessage)
                    }
                    "reaction_added", "reaction_removed" -> {
                        ChatParityProtocol.parseRealtimeEvent(text)?.let(onChatRealtimeEvent)
                    }
                    "friend_request_accepted", "friend_removed" -> onFriendsChanged()
                    "channel_unread_count" -> applyCounts(webSocket, obj)
                    "dm_channel_created" -> onRetry()
                    "voice_state_update" -> handleVoiceStateUpdate(webSocket, obj)
                    "space_voice_state" -> handleSpaceVoiceState(webSocket, obj)
                    "member_joined", "member_updated" -> handleMemberUpsert(webSocket, obj)
                    "member_left" -> handleMemberLeft(webSocket, obj)
                    "user_updated" -> handleUserUpdated(webSocket, obj)
                    "join_request_accepted" -> handleSpaceJoined(webSocket, obj)
                    "channel_created", "channel_updated" -> handleChannelUpsert(webSocket, obj)
                    "channel_deleted" -> handleChannelDeleted(webSocket, obj)
                    "member_banned" -> handleSpaceRemoved(webSocket, obj)
                    "notification_settings_updated", "dm_notification_settings_updated" -> onNotificationSettingsChanged()
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = clearIfActive(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = clearIfActive(webSocket)
        }
        val prev = synchronized(lock) {
            val old = socket
            selfId = null
            selfUsername = null
            entries.clear()
            clearVoiceStateLocked()
            socket = http.newWebSocket(req, listener)
            old
        }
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

    fun sendReactionAdd(messageId: String, emoji: String): Boolean {
        val ws = synchronized(lock) { socket } ?: return false
        val payload = runCatching { ChatParityProtocol.buildReactionWsEventJson(true, messageId, emoji) }.getOrNull()
            ?: return false
        return ws.send(payload)
    }

    fun sendReactionRemove(messageId: String, emoji: String): Boolean {
        val ws = synchronized(lock) { socket } ?: return false
        val payload = runCatching { ChatParityProtocol.buildReactionWsEventJson(false, messageId, emoji) }.getOrNull()
            ?: return false
        return ws.send(payload)
    }

    fun currentSelfUserId(): String? = synchronized(lock) { selfId }

    fun stop() {
        val ws = synchronized(lock) {
            val old = socket
            socket = null
            selfId = null
            selfUsername = null
            entries.clear()
            clearVoiceStateLocked()
            old
        }
        ws?.close(1000, "stopped")
    }

    private fun clearVoiceStateLocked() { voiceSynced = false; voiceChannelUsers.clear(); channelToSpace.clear(); spaceNicknames.clear(); userNames.clear(); voiceChannels.clear() }

    private fun clearIfActive(webSocket: WebSocket) {
        val wasActive = synchronized(lock) {
            if (webSocket !== socket) false else { socket = null; true }
        }
        if (wasActive) onRetry()
    }

    private fun handleReadyVoice(webSocket: WebSocket, obj: JSONObject) {
        val nextOccupants = LinkedHashMap<String, LinkedHashSet<String>>()
        val nextChToSpace = LinkedHashMap<String, String>()
        val nextSpaceNicks = LinkedHashMap<String, LinkedHashMap<String, String>>()
        val nextUsers = LinkedHashMap<String, String>()
        val nextVoiceChannels = LinkedHashMap<String, Pair<String, ChannelItem>>()

        obj.optJSONObject("user")?.let { recordUser(nextUsers, it) }

        obj.optJSONArray("spaces")?.let { spaces ->
            for (i in 0 until spaces.length()) {
                val sp = spaces.optJSONObject(i) ?: continue
                ingestSpace(sp, nextChToSpace, nextSpaceNicks, nextUsers, nextVoiceChannels)
            }
        }
        obj.optJSONArray("dmChannels")?.let { dms ->
            for (i in 0 until dms.length()) {
                val dm = dms.optJSONObject(i) ?: continue
                val members = dm.optJSONArray("members") ?: continue
                for (j in 0 until members.length()) {
                    val m = members.optJSONObject(j) ?: continue
                    recordUser(nextUsers, m.optJSONObject("user") ?: m)
                }
            }
        }
        obj.optJSONObject("voiceStates")?.let { states ->
            val keys = states.keys()
            while (keys.hasNext()) {
                val chId = keys.next().trim()
                if (chId.isEmpty()) continue
                val arr = states.optJSONArray(chId) ?: continue
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val uid = arr.optString(i, "").trim()
                    if (uid.isNotEmpty()) set.add(uid)
                }
                if (set.isNotEmpty()) nextOccupants[chId] = set
            }
        }

        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            voiceSynced = true
            voiceChannelUsers.clear(); voiceChannelUsers.putAll(nextOccupants)
            channelToSpace.clear(); channelToSpace.putAll(nextChToSpace)
            spaceNicknames.clear(); spaceNicknames.putAll(nextSpaceNicks)
            userNames.clear(); userNames.putAll(nextUsers)
            voiceChannels.clear(); voiceChannels.putAll(nextVoiceChannels)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleVoiceStateUpdate(webSocket: WebSocket, obj: JSONObject) {
        val channelId = obj.str("channelId")
        val userId = obj.str("userId")
        val action = obj.str("action")
        if (channelId.isEmpty() || userId.isEmpty()) return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            when (action) {
                "join" -> voiceChannelUsers.getOrPut(channelId) { LinkedHashSet() }.add(userId)
                "leave" -> {
                    val set = voiceChannelUsers[channelId]
                    if (set != null) {
                        set.remove(userId)
                        if (set.isEmpty()) voiceChannelUsers.remove(channelId)
                    }
                }
                else -> return
            }
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleSpaceVoiceState(webSocket: WebSocket, obj: JSONObject) {
        val spaceId = obj.str("spaceId")
        val states = obj.optJSONObject("voiceStates") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            if (spaceId.isNotEmpty()) {
                val toClear = channelToSpace.entries.filter { it.value == spaceId }.map { it.key }
                toClear.forEach { voiceChannelUsers.remove(it) }
            }
            val keys = states.keys()
            while (keys.hasNext()) {
                val chId = keys.next().trim()
                if (chId.isEmpty()) continue
                if (spaceId.isNotEmpty()) channelToSpace[chId] = spaceId
                val arr = states.optJSONArray(chId) ?: continue
                val set = LinkedHashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val uid = arr.optString(i, "").trim()
                    if (uid.isNotEmpty()) set.add(uid)
                }
                if (set.isNotEmpty()) voiceChannelUsers[chId] = set else voiceChannelUsers.remove(chId)
            }
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleMemberUpsert(webSocket: WebSocket, obj: JSONObject) {
        val spaceId = obj.str("spaceId")
        val member = obj.optJSONObject("member") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            ingestMember(spaceId, member, spaceNicknames, userNames)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleMemberLeft(webSocket: WebSocket, obj: JSONObject) {
        val spaceId = obj.str("spaceId")
        val userId = obj.str("userId")
        if (spaceId.isEmpty() || userId.isEmpty()) return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            spaceNicknames[spaceId]?.remove(userId)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleUserUpdated(webSocket: WebSocket, obj: JSONObject) {
        val user = obj.optJSONObject("user") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            recordUser(userNames, user)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleSpaceJoined(webSocket: WebSocket, obj: JSONObject) {
        val sp = obj.optJSONObject("space") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            ingestSpace(sp, channelToSpace, spaceNicknames, userNames, voiceChannels)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleChannelUpsert(webSocket: WebSocket, obj: JSONObject) {
        val spaceId = obj.str("spaceId")
        val ch = obj.optJSONObject("channel") ?: return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            ingestChannel(spaceId, ch, channelToSpace, voiceChannels)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleChannelDeleted(webSocket: WebSocket, obj: JSONObject) {
        val channelId = obj.str("channelId")
        if (channelId.isEmpty()) return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            voiceChannelUsers.remove(channelId)
            channelToSpace.remove(channelId)
            voiceChannels.remove(channelId)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun handleSpaceRemoved(webSocket: WebSocket, obj: JSONObject) {
        val spaceId = obj.str("spaceId")
        if (spaceId.isEmpty()) return
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            val removed = channelToSpace.entries.filter { it.value == spaceId }.map { it.key }
            removed.forEach {
                voiceChannelUsers.remove(it)
                channelToSpace.remove(it)
                voiceChannels.remove(it)
            }
            spaceNicknames.remove(spaceId)
            snapshotVoiceLocked()
        }
        onVoicePresence(snapshot)
    }

    private fun ingestSpace(
        sp: JSONObject,
        chToSpace: MutableMap<String, String>,
        spaceNicks: MutableMap<String, LinkedHashMap<String, String>>,
        users: MutableMap<String, String>,
        vChannels: MutableMap<String, Pair<String, ChannelItem>>,
    ) {
        val spaceId = sp.str("id"); if (spaceId.isEmpty()) return
        sp.optJSONArray("channels")?.let { arr ->
            for (i in 0 until arr.length()) {
                val ch = arr.optJSONObject(i) ?: continue
                ingestChannel(spaceId, ch, chToSpace, vChannels)
            }
        }
        sp.optJSONArray("members")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                ingestMember(spaceId, m, spaceNicks, users)
            }
        }
    }

    private fun ingestChannel(
        spaceId: String,
        ch: JSONObject,
        chToSpace: MutableMap<String, String>,
        vChannels: MutableMap<String, Pair<String, ChannelItem>>,
    ) {
        val id = ch.str("id"); if (id.isEmpty()) return
        if (spaceId.isNotEmpty()) chToSpace[id] = spaceId
        val type = ch.str("type")
        if (type.equals("voice", true)) {
            val item = ChannelItem(
                id = id,
                name = ch.optStr("name") ?: id,
                type = type,
                categoryId = ch.optStr("categoryId"),
                position = ch.optInt("position", 0),
                topic = ch.optStr("topic"),
                myPermissions = ch.optStr("myPermissions"),
            )
            vChannels[id] = spaceId to item
        }
    }

    private fun ingestMember(
        spaceId: String,
        member: JSONObject,
        spaceNicks: MutableMap<String, LinkedHashMap<String, String>>,
        users: MutableMap<String, String>,
    ) {
        val u = member.optJSONObject("user")
        val uid = member.str("userId").ifEmpty { u?.str("id").orEmpty() }
        if (uid.isEmpty()) return
        if (u != null) recordUser(users, u)
        val sid = spaceId.ifEmpty { member.str("spaceId") }
        if (sid.isNotEmpty()) {
            val nick = member.optStr("nickname")
            if (nick != null) {
                spaceNicks.getOrPut(sid) { LinkedHashMap() }[uid] = nick
            } else {
                spaceNicks[sid]?.remove(uid)
            }
        }
    }

    private fun recordUser(users: MutableMap<String, String>, u: JSONObject) {
        val uid = u.str("id"); if (uid.isEmpty()) return
        val name = u.str("displayName").ifEmpty { u.str("username") }
        if (name.isNotEmpty()) users[uid] = name
    }

    private fun snapshotVoiceLocked(): VoicePresenceSnapshot = VoicePresenceSnapshot(
        synced = voiceSynced,
        channelOccupants = voiceChannelUsers.mapValues { it.value.toList() },
        channelToSpace = HashMap(channelToSpace),
        spaceNicknames = spaceNicknames.mapValues { HashMap(it.value) },
        userNames = HashMap(userNames),
        voiceChannels = HashMap(voiceChannels),
    )

    private fun handleReady(webSocket: WebSocket, obj: JSONObject) {
        val channels = obj.optJSONArray("dmChannels") ?: return
        val readySelf = obj.optJSONObject("user")?.optStr("id")
        val readyUsername = obj.optJSONObject("user")?.optStr("username")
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
            val isGroup = ch.optBoolean("isGroup", false) || ch.optStr("ownerId") != null || (members?.length() ?: 0) > 2
            val title = ch.optStr("name") ?: peerNames.joinToString(", ").ifBlank { if (isGroup) AppStrings.get(R.string.common_group_dm) else "" }
            val last = ch.optJSONObject("lastMessage")
            val unread = counts?.optInt(id, 0)?.coerceAtLeast(0) ?: 0
            next[id] = DmUnreadEntry(id, isGroup, peerIds, title, unread, last?.optStr("id"), last?.rawStr("content"), last?.optStr("createdAt"))
        }
        val snapshot = synchronized(lock) {
            if (webSocket !== socket) return
            selfId = readySelf; selfUsername = readyUsername; entries.clear(); entries.putAll(next); entries.values.toList()
        }
        onState(snapshot)
    }

    private fun dispatchIncomingSound(msg: JSONObject, conversationId: String, isDm: Boolean) {
        val (myId, myUsername) = synchronized(lock) { selfId to selfUsername }
        val authorId = msg.optStr("userId") ?: msg.optJSONObject("user")?.optStr("id")
        if (myId != null && authorId == myId) return
        val content = msg.rawStr("content").orEmpty()
        val mentionsSelf = isDm || isSelfMentioned(msg, content, myId, myUsername)
        onIncomingMessageSound(IncomingMessageSoundEvent(conversationId = conversationId, isDm = isDm, mentionsSelf = mentionsSelf))
    }

    private fun isSelfMentioned(msg: JSONObject, content: String, myId: String?, myUsername: String?): Boolean {
        val mentionsArr = msg.optJSONArray("mentions")
        if (mentionsArr != null && myId != null) {
            for (i in 0 until mentionsArr.length()) {
                val item = mentionsArr.opt(i)
                val mentionedId = when (item) {
                    is String -> item.trim()
                    is JSONObject -> item.optStr("id") ?: item.optStr("userId")
                    else -> null
                }
                if (mentionedId == myId) return true
            }
        }
        if (content.contains("@everyone", ignoreCase = true) || content.contains("@here", ignoreCase = true)) {
            return true
        }
        if (!myUsername.isNullOrBlank()) {
            val token = "@$myUsername"
            var idx = content.indexOf(token, ignoreCase = true)
            while (idx >= 0) {
                val beforeOk = idx == 0 || !content[idx - 1].isLetterOrDigit()
                val afterIdx = idx + token.length
                val afterOk = afterIdx >= content.length || (!content[afterIdx].isLetterOrDigit() && content[afterIdx] != '_')
                if (beforeOk && afterOk) return true
                idx = content.indexOf(token, startIndex = idx + 1, ignoreCase = true)
            }
        }
        return false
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
