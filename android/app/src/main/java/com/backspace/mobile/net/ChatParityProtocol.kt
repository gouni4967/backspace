package com.backspace.mobile.net

import androidx.annotation.StringRes
import com.backspace.mobile.AppStrings
import com.backspace.mobile.ChatAttachmentDraftPolicy
import com.backspace.mobile.ChatRealtimeEvent
import com.backspace.mobile.R
import com.backspace.mobile.data.ChatAttachment
import com.backspace.mobile.data.MessageItem
import com.backspace.mobile.data.MessageReaction
import com.backspace.mobile.data.MessageReplyRef
import com.backspace.mobile.data.MessageSearchPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

internal object ChatParityProtocol {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val AVATAR_COLOR_KEYS = setOf("mint", "sky", "lavender", "coral", "rose", "teal", "amber")

    private fun str(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        AppStrings.get(resId, *args).ifBlank { fallback }

    private fun apiBuilder(origin: HttpUrl, vararg segs: String): HttpUrl.Builder =
        origin.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .addPathSegment("api")
            .apply { segs.forEach { addPathSegment(it) } }

    fun messagesUrl(
        origin: HttpUrl,
        channelId: String,
        dm: Boolean,
        limit: Int = 50,
        before: String? = null,
        after: String? = null,
    ): HttpUrl = apiBuilder(origin, if (dm) "dm" else "channels", channelId, "messages").apply {
        addQueryParameter("limit", limit.coerceIn(1, 100).toString())
        before?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("before", it) }
        after?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("after", it) }
    }.build()

    fun sendMessageUrl(origin: HttpUrl, channelId: String, dm: Boolean): HttpUrl =
        apiBuilder(origin, if (dm) "dm" else "channels", channelId, "messages").build()

    fun editMessageUrl(origin: HttpUrl, messageId: String, dm: Boolean): HttpUrl =
        if (dm) apiBuilder(origin, "dm", "messages", messageId).build()
        else apiBuilder(origin, "messages", messageId).build()

    fun deleteMessageUrl(origin: HttpUrl, messageId: String, dm: Boolean): HttpUrl =
        if (dm) apiBuilder(origin, "dm", "messages", messageId).build()
        else apiBuilder(origin, "messages", messageId).build()

    fun searchMessagesUrl(
        origin: HttpUrl,
        channelId: String,
        dm: Boolean,
        query: String? = null,
        from: String? = null,
        has: String? = null,
        before: String? = null,
        after: String? = null,
        offset: Int = 0,
        limit: Int = 25,
    ): HttpUrl = apiBuilder(origin, if (dm) "dm" else "channels", channelId, "search").apply {
        query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
        from?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("from", it) }
        has?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("has", it) }
        before?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("before", it) }
        after?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("after", it) }
        addQueryParameter("offset", offset.coerceAtLeast(0).toString())
        addQueryParameter("limit", limit.coerceIn(1, 50).toString())
    }.build()

    fun messagesAroundUrl(
        origin: HttpUrl,
        channelId: String,
        dm: Boolean,
        messageId: String,
        limit: Int = 50,
    ): HttpUrl = apiBuilder(origin, if (dm) "dm" else "channels", channelId, "messages", "around").apply {
        addQueryParameter("messageId", messageId.trim())
        addQueryParameter("limit", limit.coerceIn(1, 100).toString())
    }.build()

    fun buildEditMessageJson(content: String): String {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Message content is required")
        }
        if (trimmed.length > ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH) {
            throw IllegalArgumentException("Message content exceeds maximum length")
        }
        return buildString {
            append("{\"content\":")
            appendJsonString(this, trimmed)
            append('}')
        }
    }

    fun buildReactionWsEventJson(add: Boolean, messageId: String, emoji: String): String {
        val cleanId = messageId.trim()
        val cleanEmoji = emoji.trim()
        if (cleanId.isEmpty() || cleanEmoji.isEmpty()) {
            throw IllegalArgumentException("messageId and emoji are required")
        }
        return buildString {
            append("{\"type\":")
            appendJsonString(this, if (add) "reaction_add" else "reaction_remove")
            append(",\"messageId\":")
            appendJsonString(this, cleanId)
            append(",\"emoji\":")
            appendJsonString(this, cleanEmoji)
            append('}')
        }
    }

    suspend fun getMessages(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        channelId: String,
        limit: Int = 50,
        dm: Boolean = false,
        before: String? = null,
        after: String? = null,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): List<MessageItem> = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val url = messagesUrl(origin, channelId, dm, limit, before, after)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val body = executeForBody(client, req)
        parseMessageList(body, fallbackKey = "messages")
    }

    suspend fun sendMessage(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        channelId: String,
        content: String,
        dm: Boolean = false,
        attachmentIds: List<String> = emptyList(),
        replyToId: String? = null,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): MessageItem = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val payload = TusAttachmentUploader.buildMessagePayloadJson(content, attachmentIds, replyToId)
        val req = Request.Builder()
            .url(sendMessageUrl(origin, channelId, dm))
            .header("Authorization", "Bearer $token")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(client, req)
        parseMessageItem(body) ?: throw IOException(str(R.string.api_message_invalid, "Invalid message response."))
    }

    suspend fun editMessage(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        messageId: String,
        content: String,
        dm: Boolean = false,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): MessageItem = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val payload = buildEditMessageJson(content)
        val req = Request.Builder()
            .url(editMessageUrl(origin, messageId, dm))
            .header("Authorization", "Bearer $token")
            .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(client, req)
        parseMessageItem(body) ?: throw IOException(str(R.string.api_message_invalid, "Invalid message response."))
    }

    suspend fun deleteMessage(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        messageId: String,
        dm: Boolean = false,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): Unit = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val req = Request.Builder()
            .url(deleteMessageUrl(origin, messageId, dm))
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        executeForBody(client, req)
    }

    suspend fun searchMessages(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        channelId: String,
        query: String? = null,
        from: String? = null,
        has: String? = null,
        before: String? = null,
        after: String? = null,
        offset: Int = 0,
        limit: Int = 25,
        dm: Boolean = false,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): MessageSearchPage = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val url = searchMessagesUrl(
            origin = origin,
            channelId = channelId,
            dm = dm,
            query = query,
            from = from,
            has = has,
            before = before,
            after = after,
            offset = offset,
            limit = limit,
        )
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val body = executeForBody(client, req)
        parseSearchPage(body, offset = offset.coerceAtLeast(0), limit = limit.coerceIn(1, 50))
    }

    suspend fun getMessagesAround(
        client: OkHttpClient,
        sessionBaseUrl: String,
        token: String,
        channelId: String,
        messageId: String,
        limit: Int = 50,
        dm: Boolean = false,
        channelOrigin: String? = null,
        allowHttpForTest: Boolean = false,
    ): List<MessageItem> = withContext(Dispatchers.IO) {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, sessionBaseUrl, allowHttpForTest)
        val url = messagesAroundUrl(origin, channelId, dm, messageId, limit)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val body = executeForBody(client, req)
        parseMessageList(body, fallbackKey = "messages")
    }

    private fun executeForBody(client: OkHttpClient, request: Request): String {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val parsed = parseJson(text) as? JsonVal.Obj
                val serverMsg = parsed?.str("error") ?: parsed?.str("message")
                val errorCode = parsed?.str("code")
                throw ApiHttpException(
                    statusCode = response.code,
                    errorCode = errorCode,
                    message = serverMsg?.takeIf { it.isNotBlank() }
                        ?: str(R.string.api_request_failed, "Request failed (HTTP ${response.code}).", response.code),
                )
            }
            return text
        }
    }

    fun parseMessageItem(
        rawJson: String,
        unknownAuthor: String = str(R.string.common_unknown, "Unknown"),
    ): MessageItem? {
        val obj = parseJson(rawJson) as? JsonVal.Obj ?: return null
        return parseMessageObj(obj, unknownAuthor)
    }

    fun parseMessageList(
        rawJson: String,
        fallbackKey: String = "messages",
        unknownAuthor: String = str(R.string.common_unknown, "Unknown"),
    ): List<MessageItem> {
        val root = parseJson(rawJson) ?: return emptyList()
        val arr = when (root) {
            is JsonVal.Arr -> root
            is JsonVal.Obj -> root.arr(fallbackKey) ?: root.arr("items") ?: root.arr("data")
            else -> null
        } ?: return emptyList()
        return arr.items.mapNotNull { item ->
            (item as? JsonVal.Obj)?.let { parseMessageObj(it, unknownAuthor) }
        }
    }

    fun parseSearchPage(
        rawJson: String,
        offset: Int,
        limit: Int,
        unknownAuthor: String = str(R.string.common_unknown, "Unknown"),
    ): MessageSearchPage {
        val root = parseJson(rawJson) as? JsonVal.Obj
            ?: throw IOException(str(R.string.api_search_invalid, "Invalid search response."))
        val resultsArr = root.arr("results") ?: JsonVal.Arr(emptyList())
        val results = resultsArr.items.mapNotNull { item ->
            (item as? JsonVal.Obj)?.let { parseMessageObj(it, unknownAuthor) }
        }
        val total = root.long("totalCount")?.toInt()?.coerceAtLeast(results.size) ?: results.size
        return MessageSearchPage(
            results = results,
            totalCount = total,
            offset = offset.coerceAtLeast(0),
            limit = limit.coerceIn(1, 50),
        )
    }

    fun parseRealtimeEvent(
        rawJson: String,
        unknownAuthor: String = str(R.string.common_unknown, "Unknown"),
    ): ChatRealtimeEvent? {
        val obj = parseJson(rawJson) as? JsonVal.Obj ?: return null
        return when (obj.str("type")) {
            "message_created" -> {
                val msgObj = obj.obj("message") ?: return null
                val cid = msgObj.str("channelId") ?: return null
                val msg = parseMessageObj(msgObj, unknownAuthor) ?: return null
                ChatRealtimeEvent.MessageCreated(channelId = cid, isDm = false, message = msg)
            }
            "message_updated" -> {
                val msgObj = obj.obj("message") ?: return null
                val cid = msgObj.str("channelId") ?: return null
                val msg = parseMessageObj(msgObj, unknownAuthor) ?: return null
                ChatRealtimeEvent.MessageUpdated(channelId = cid, isDm = false, message = msg)
            }
            "message_deleted" -> {
                val cid = obj.str("channelId") ?: return null
                val mid = obj.str("messageId") ?: return null
                ChatRealtimeEvent.MessageDeleted(channelId = cid, isDm = false, messageId = mid)
            }
            "dm_message_created" -> {
                val msgObj = obj.obj("message") ?: return null
                val cid = msgObj.str("dmChannelId") ?: return null
                val msg = parseMessageObj(msgObj, unknownAuthor) ?: return null
                ChatRealtimeEvent.MessageCreated(channelId = cid, isDm = true, message = msg)
            }
            "dm_message_updated" -> {
                val msgObj = obj.obj("message") ?: return null
                val cid = msgObj.str("dmChannelId") ?: return null
                val msg = parseMessageObj(msgObj, unknownAuthor) ?: return null
                ChatRealtimeEvent.MessageUpdated(channelId = cid, isDm = true, message = msg)
            }
            "dm_message_deleted" -> {
                val cid = obj.str("dmChannelId") ?: return null
                val mid = obj.str("messageId") ?: return null
                ChatRealtimeEvent.MessageDeleted(channelId = cid, isDm = true, messageId = mid)
            }
            "reaction_added" -> {
                val mid = obj.str("messageId") ?: return null
                val rObj = obj.obj("reaction") ?: return null
                val reaction = parseReactionObj(rObj, fallbackMessageId = mid) ?: return null
                ChatRealtimeEvent.ReactionAdded(messageId = mid, reaction = reaction)
            }
            "reaction_removed" -> {
                val mid = obj.str("messageId") ?: return null
                val uid = obj.str("userId") ?: return null
                val emoji = obj.str("emoji") ?: return null
                ChatRealtimeEvent.ReactionRemoved(messageId = mid, userId = uid, emoji = emoji)
            }
            else -> null
        }
    }

    private fun parseMessageObj(o: JsonVal.Obj, unknownAuthor: String): MessageItem? {
        val id = o.str("id") ?: return null
        val user = o.obj("user")
        val author = user?.str("displayName") ?: user?.str("username") ?: unknownAuthor
        val attachments = parseAttachments(o.arr("attachments"))
        val reactions = parseReactions(o.arr("reactions"), fallbackMessageId = id)
        val replyToId = o.str("replyToId")
        val replyTo = o.obj("replyTo")?.let { parseReplyRef(it, unknownAuthor) }
        val editedAt = o.long("editedAt") ?: 0L
        return MessageItem(
            id = id,
            authorName = author,
            content = o.rawStr("content")?.takeIf { it.isNotBlank() },
            type = o.str("type") ?: "user",
            createdAt = o.long("createdAt") ?: 0L,
            edited = editedAt > 0L,
            attachments = attachments,
            authorId = o.str("userId") ?: user?.str("id"),
            authorAvatar = user?.str("avatar"),
            authorAvatarColor = normalizeAvatarColor(user?.str("avatarColor")),
            replyToId = replyToId ?: replyTo?.id,
            replyTo = replyTo,
            reactions = reactions,
        )
    }

    private fun parseReplyRef(o: JsonVal.Obj, unknownAuthor: String): MessageReplyRef? {
        val id = o.str("id") ?: return null
        val user = o.obj("user")
        val author = user?.str("displayName") ?: user?.str("username") ?: unknownAuthor
        val atts = o.arr("attachments")?.items?.size ?: 0
        return MessageReplyRef(
            id = id,
            authorId = o.str("userId") ?: user?.str("id"),
            authorName = author,
            content = o.rawStr("content")?.takeIf { it.isNotBlank() },
            hasAttachments = atts > 0,
            attachmentCount = atts,
        )
    }

    private fun parseAttachments(arr: JsonVal.Arr?): List<ChatAttachment> {
        if (arr == null) return emptyList()
        return arr.items.mapNotNull { item ->
            val entry = item as? JsonVal.Obj ?: return@mapNotNull null
            val filename = entry.str("filename") ?: return@mapNotNull null
            val width = entry.long("width")?.toInt()?.takeIf { it > 0 }
            val height = entry.long("height")?.toInt()?.takeIf { it > 0 }
            ChatAttachment(
                filename = filename,
                originalName = entry.str("originalName") ?: filename,
                id = entry.str("id"),
                size = entry.long("size") ?: -1L,
                mimetype = entry.str("mimetype"),
                thumbnailFilename = entry.str("thumbnailFilename"),
                width = width,
                height = height,
            )
        }
    }

    private fun parseReactions(arr: JsonVal.Arr?, fallbackMessageId: String): List<MessageReaction> {
        if (arr == null) return emptyList()
        return arr.items.mapNotNull { item ->
            (item as? JsonVal.Obj)?.let { parseReactionObj(it, fallbackMessageId) }
        }
    }

    private fun parseReactionObj(o: JsonVal.Obj, fallbackMessageId: String): MessageReaction? {
        val userId = o.str("userId") ?: return null
        val emoji = o.str("emoji") ?: return null
        val messageId = o.str("messageId") ?: fallbackMessageId
        val id = o.str("id") ?: "$messageId:$userId:$emoji"
        val user = o.obj("user")
        val authorName = user?.str("displayName") ?: user?.str("username")
        return MessageReaction(
            id = id,
            messageId = messageId,
            userId = userId,
            emoji = emoji,
            createdAt = o.long("createdAt") ?: 0L,
            authorName = authorName,
        )
    }

    private fun normalizeAvatarColor(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed in AVATAR_COLOR_KEYS) trimmed else null
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    // ─── Pure-Kotlin RFC 8259 JSON parser (runs identically on Android & JVM tests) ──

    internal sealed class JsonVal {
        data class Obj(val fields: Map<String, JsonVal>) : JsonVal() {
            fun rawStr(key: String): String? = when (val v = fields[key]) {
                is Str -> v.value
                is Num -> v.raw
                is Bool -> v.value.toString()
                else -> null
            }

            fun str(key: String): String? = rawStr(key)?.trim()?.takeIf { it.isNotEmpty() }
            fun long(key: String): Long? = when (val v = fields[key]) {
                is Num -> v.raw.toLongOrNull() ?: v.raw.toDoubleOrNull()?.toLong()
                is Str -> v.value.trim().toLongOrNull()
                else -> null
            }

            fun obj(key: String): Obj? = fields[key] as? Obj
            fun arr(key: String): Arr? = fields[key] as? Arr
        }

        data class Arr(val items: List<JsonVal>) : JsonVal()
        data class Str(val value: String) : JsonVal()
        data class Num(val raw: String) : JsonVal()
        data class Bool(val value: Boolean) : JsonVal()
        object Null : JsonVal()
    }

    internal fun parseJson(raw: String): JsonVal? {
        val parser = JsonParser(raw)
        val value = parser.readValue() ?: return null
        parser.skipWs()
        return if (parser.isAtEnd()) value else null
    }

    private class JsonParser(private val s: String) {
        private var i = 0

        fun isAtEnd(): Boolean = i >= s.length

        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\r' || s[i] == '\n')) i++
        }

        fun readValue(depth: Int = 0): JsonVal? {
            if (depth > 64) return null
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()?.let(JsonVal::Str)
                't' -> if (s.startsWith("true", i)) { i += 4; JsonVal.Bool(true) } else null
                'f' -> if (s.startsWith("false", i)) { i += 5; JsonVal.Bool(false) } else null
                'n' -> if (s.startsWith("null", i)) { i += 4; JsonVal.Null } else null
                '-', in '0'..'9' -> readNumber()
                else -> null
            }
        }

        private fun readObject(depth: Int): JsonVal.Obj? {
            if (s[i] != '{') return null
            i++
            skipWs()
            val out = LinkedHashMap<String, JsonVal>()
            if (i < s.length && s[i] == '}') {
                i++
                return JsonVal.Obj(out)
            }
            while (i < s.length) {
                skipWs()
                val key = readString() ?: return null
                skipWs()
                if (i >= s.length || s[i] != ':') return null
                i++
                val value = readValue(depth) ?: return null
                out[key] = value
                skipWs()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return JsonVal.Obj(out)
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readArray(depth: Int): JsonVal.Arr? {
            if (s[i] != '[') return null
            i++
            skipWs()
            val out = mutableListOf<JsonVal>()
            if (i < s.length && s[i] == ']') {
                i++
                return JsonVal.Arr(out)
            }
            while (i < s.length) {
                val value = readValue(depth) ?: return null
                out.add(value)
                skipWs()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return JsonVal.Arr(out)
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readString(): String? {
            if (i >= s.length || s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) return null
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) return null
                            val hex = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                            sb.append(hex.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        private fun readNumber(): JsonVal.Num? {
            val start = i
            if (i < s.length && s[i] == '-') i++
            if (i >= s.length || s[i] !in '0'..'9') return null
            while (i < s.length && s[i] in '0'..'9') i++
            if (i < s.length && s[i] == '.') {
                i++
                if (i >= s.length || s[i] !in '0'..'9') return null
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') return null
                while (i < s.length && s[i] in '0'..'9') i++
            }
            return JsonVal.Num(s.substring(start, i))
        }
    }
}
