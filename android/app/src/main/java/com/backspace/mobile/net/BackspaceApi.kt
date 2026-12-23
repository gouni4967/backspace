package com.backspace.mobile.net

import com.backspace.mobile.AppStrings
import com.backspace.mobile.BuildConfig
import com.backspace.mobile.R
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.LiveKitTokenResponse
import com.backspace.mobile.data.SpaceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiHttpException(
    val statusCode: Int,
    val errorCode: String?,
    message: String,
) : IOException(message)

object BackspaceApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val baseUrl = BuildConfig.BASE_URL.trimEnd('/')
    private val avatarCache = android.util.LruCache<String, android.graphics.Bitmap>(64)
    private val bannerCache = android.util.LruCache<String, android.graphics.Bitmap>(16)
    private val chatThumbCache = object : android.util.LruCache<String, android.graphics.Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    private val chatFullImageCache = object : android.util.LruCache<String, android.graphics.Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    enum class ProfileImageKind(val baseName: String, val maxDimension: Int) {
        AVATAR("avatar", 512),
        BANNER("banner", 1280),
    }

    sealed class SpaceJoinResult {
        data class Joined(val space: SpaceItem) : SpaceJoinResult()
        data class RequestRequired(val spaceId: String) : SpaceJoinResult()
        object RequestPending : SpaceJoinResult()
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun wsUrl(): String {
        val wsBase = when {
            baseUrl.startsWith("https://") -> "wss://${baseUrl.removePrefix("https://")}"
            baseUrl.startsWith("http://") -> "ws://${baseUrl.removePrefix("http://")}"
            else -> baseUrl
        }
        return "$wsBase/ws"
    }

    suspend fun login(username: String, password: String): AuthSession = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("username", username)
            .put("password", password)
            .toString()
        val req = Request.Builder()
            .url("$baseUrl/api/auth/login")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        val body = executeForBody(req)
        val json = JSONObject(body)
        val token = json.optString("token")
        if (token.isBlank()) throw IOException(AppStrings.get(R.string.api_login_token_missing))
        val user = json.optJSONObject("user")
        val resolvedUser = user?.optString("username").orEmpty().ifBlank { username }
        val displayName = user?.optString("displayName").orEmpty()
            .ifBlank { user?.optString("display_name").orEmpty() }
            .ifBlank { resolvedUser }
        val userId = user?.optStr("id").orEmpty()
        val avatar = user?.optStr("avatar")
        val avatarColor = com.backspace.mobile.AvatarPalette.normalize(
            user?.optStr("avatarColor") ?: user?.optStr("avatar_color")
        )
        AuthSession(
            token = token,
            username = resolvedUser,
            displayName = displayName,
            userId = userId,
            avatar = avatar,
            avatarColor = avatarColor,
        )
    }

    suspend fun getSpaces(token: String): List<SpaceItem> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$baseUrl/api/spaces")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val arr = parseJsonArray(executeForBody(req), "spaces")
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                add(SpaceItem(id = id, name = name))
            }
        }
    }

    suspend fun getVoiceChannels(token: String, spaceId: String): List<ChannelItem> = withContext(Dispatchers.IO) {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("api")
            .addPathSegment("spaces")
            .addPathSegment(spaceId)
            .addPathSegment("channels")
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val arr = parseJsonArray(executeForBody(req), "channels")
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val type = obj.optString("type")
                if (!type.equals("voice", ignoreCase = true)) continue
                val id = obj.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                add(ChannelItem(id = id, name = name, type = type))
            }
        }
    }

    suspend fun getLiveKitToken(
        token: String,
        channelId: String,
        purpose: String? = null,
    ): LiveKitTokenResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("channelId", channelId)
            .apply {
                if (!purpose.isNullOrBlank()) put("purpose", purpose)
            }
            .toString()
        val req = Request.Builder()
            .url("$baseUrl/api/livekit/token")
            .header("Authorization", "Bearer $token")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        val json = JSONObject(executeForBody(req))
        val lkToken = json.optString("token")
        val rawUrl = json.optString("url")
        if (lkToken.isBlank() || rawUrl.isBlank()) {
            throw IOException(AppStrings.get(R.string.api_livekit_invalid))
        }
        val resolvedUrl = if (rawUrl.startsWith("/")) {
            wsUrl().removeSuffix("/ws") + rawUrl
        } else {
            rawUrl
        }
        LiveKitTokenResponse(token = lkToken, url = resolvedUrl)
    }

    private fun executeForBody(request: Request): String {
        httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                val serverMsg = parsed?.optString("error").orEmpty()
                    .ifBlank { parsed?.optString("message").orEmpty() }
                val errorCode = parsed?.optStr("code")
                throw ApiHttpException(
                    statusCode = response.code,
                    errorCode = errorCode,
                    message = serverMsg.ifBlank { AppStrings.get(R.string.api_request_failed, response.code) },
                )
            }
            return text
        }
    }

    private fun parseJsonArray(body: String, fallbackKey: String): JSONArray {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) return JSONArray(trimmed)
        val obj = JSONObject(trimmed)
        return obj.optJSONArray(fallbackKey)
            ?: obj.optJSONArray("items")
            ?: obj.optJSONArray("data")
            ?: JSONArray()
    }

    suspend fun getSpaceDetail(token: String, spaceId: String): com.backspace.mobile.data.SpaceDetail = withContext(Dispatchers.IO) {
        val json = JSONObject(executeForBody(Request.Builder().url(apiUrl("spaces", spaceId).build()).header("Authorization", "Bearer $token").get().build()))
        val cats = (json.optJSONArray("categories") ?: JSONArray()).let { a -> buildList {
            for (i in 0 until a.length()) { val o = a.optJSONObject(i) ?: continue; val id = o.optStr("id") ?: continue
                add(com.backspace.mobile.data.CategoryItem(id, o.optStr("name") ?: id, o.optInt("position", 0), o.optBoolean("isPrivate", false))) }
        }.sortedBy { it.position } }
        val chs = (json.optJSONArray("channels") ?: JSONArray()).let { a -> buildList {
            for (i in 0 until a.length()) { val o = a.optJSONObject(i) ?: continue; val t = o.optString("type")
                if (!t.equals("text", true) && !t.equals("voice", true)) continue; val id = o.optStr("id") ?: continue
                add(ChannelItem(id, o.optStr("name") ?: id, t, o.optStr("categoryId"), o.optInt("position", 0), o.optStr("topic"), o.optStr("myPermissions"))) }
        }.sortedBy { it.position } }
        val members = (json.optJSONArray("members") ?: JSONArray()).let { a -> buildList {
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val u = o.optJSONObject("user")
                val uid = o.optStr("userId") ?: u?.optStr("id") ?: continue
                val name = o.optStr("nickname") ?: u?.optStr("displayName") ?: u?.optStr("username") ?: continue
                add(com.backspace.mobile.data.SpaceMemberItem(uid, name))
            }
        } }
        val isAdministrator = json.optString("myPermissions").toBigIntegerOrNull()?.let {
            it.signum() >= 0 && it.testBit(0)
        } == true
        com.backspace.mobile.data.SpaceDetail(cats, chs, members, isAdministrator)
    }
    internal suspend fun spaceAdminRequest(
        token: String,
        method: String,
        path: List<String>,
        payload: JSONObject? = null,
    ): String = withContext(Dispatchers.IO) {
        val body = payload?.toString()?.toRequestBody(jsonMediaType)
        val request = Request.Builder().url(apiUrl(*path.toTypedArray()).build())
            .header("Authorization", "Bearer $token").method(method, body).build()
        executeForBody(request)
    }

    data class PickedDocumentInfo(
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
    )

    suspend fun getMessages(
        token: String,
        channelId: String,
        limit: Int = 50,
        dm: Boolean = false,
        before: String? = null,
        after: String? = null,
        channelOrigin: String? = null,
    ): List<com.backspace.mobile.data.MessageItem> = ChatParityProtocol.getMessages(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        channelId = channelId,
        limit = limit,
        dm = dm,
        before = before,
        after = after,
        channelOrigin = channelOrigin,
    )

    suspend fun sendMessage(
        token: String,
        channelId: String,
        content: String,
        dm: Boolean = false,
        attachmentIds: List<String> = emptyList(),
        replyToId: String? = null,
        channelOrigin: String? = null,
    ): com.backspace.mobile.data.MessageItem = ChatParityProtocol.sendMessage(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        channelId = channelId,
        content = content,
        dm = dm,
        attachmentIds = attachmentIds,
        replyToId = replyToId,
        channelOrigin = channelOrigin,
    )

    suspend fun editMessage(
        token: String,
        messageId: String,
        content: String,
        dm: Boolean = false,
        channelOrigin: String? = null,
    ): com.backspace.mobile.data.MessageItem = ChatParityProtocol.editMessage(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        messageId = messageId,
        content = content,
        dm = dm,
        channelOrigin = channelOrigin,
    )

    suspend fun deleteMessage(
        token: String,
        messageId: String,
        dm: Boolean = false,
        channelOrigin: String? = null,
    ): Unit = ChatParityProtocol.deleteMessage(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        messageId = messageId,
        dm = dm,
        channelOrigin = channelOrigin,
    )

    suspend fun searchMessages(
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
    ): com.backspace.mobile.data.MessageSearchPage = ChatParityProtocol.searchMessages(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        channelId = channelId,
        query = query,
        from = from,
        has = has,
        before = before,
        after = after,
        offset = offset,
        limit = limit,
        dm = dm,
        channelOrigin = channelOrigin,
    )

    suspend fun getMessagesAround(
        token: String,
        channelId: String,
        messageId: String,
        limit: Int = 50,
        dm: Boolean = false,
        channelOrigin: String? = null,
    ): List<com.backspace.mobile.data.MessageItem> = ChatParityProtocol.getMessagesAround(
        client = httpClient,
        sessionBaseUrl = baseUrl,
        token = token,
        channelId = channelId,
        messageId = messageId,
        limit = limit,
        dm = dm,
        channelOrigin = channelOrigin,
    )

    suspend fun inspectPickedDocument(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
    ): PickedDocumentInfo = withContext(Dispatchers.IO) {
        var rawName: String? = null
        var rawSize = -1L
        runCatching {
            resolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) rawName = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) rawSize = cursor.getLong(sizeIdx)
                }
            }
        }
        if (rawSize < 0L) {
            rawSize = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull()?.takeIf { it >= 0L } ?: -1L
        }
        if (rawSize < 0L) {
            rawSize = countStreamBytes(resolver, uri)
        }
        val name = TusAttachmentUploader.sanitizeUploadFilename(rawName ?: uri.lastPathSegment)
        val rawMime = resolver.getType(uri)
        val sanitizedMime = TusAttachmentUploader.sanitizeMimeType(rawMime)
        val mime = if (sanitizedMime == "application/octet-stream") {
            com.backspace.mobile.ChatImageAttachments.inferImageMimeTypeFromName(name) ?: sanitizedMime
        } else {
            sanitizedMime
        }
        PickedDocumentInfo(displayName = name, mimeType = mime, sizeBytes = rawSize)
    }

    private fun countStreamBytes(resolver: android.content.ContentResolver, uri: android.net.Uri): Long {
        val stream = resolver.openInputStream(uri)
            ?: throw IOException(AppStrings.get(R.string.api_attachment_read_failed))
        val buf = ByteArray(32 * 1024)
        var total = 0L
        stream.use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
            }
        }
        return total
    }

    suspend fun uploadChatAttachment(
        token: String,
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        displayName: String,
        mimeType: String,
        sizeBytes: Long,
        channelOrigin: String? = null,
        existingUploadUrl: String? = null,
        onUploadCreated: (String) -> Unit = {},
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): com.backspace.mobile.data.UploadedAttachment {
        val origin = TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, baseUrl)
        val resolvedSize = if (sizeBytes >= 0L) sizeBytes else withContext(Dispatchers.IO) { countStreamBytes(resolver, uri) }
        val source = object : UploadSource {
            override val filename: String = displayName
            override val mimeType: String = mimeType
            override val sizeBytes: Long = resolvedSize
            override fun openStream(): java.io.InputStream =
                resolver.openInputStream(uri)
                    ?: throw IOException(AppStrings.get(R.string.api_attachment_read_failed))
        }
        return TusAttachmentUploader.uploadStream(
            client = httpClient,
            origin = origin,
            token = token,
            source = source,
            existingUploadUrl = existingUploadUrl,
            onUploadCreated = onUploadCreated,
            onProgress = onProgress,
        )
    }

    suspend fun abortChatAttachmentUpload(
        token: String,
        uploadUrl: String,
        channelOrigin: String? = null,
    ) {
        val origin = runCatching { TusAttachmentUploader.requireAuthorizedOrigin(channelOrigin, baseUrl) }.getOrNull()
            ?: return
        TusAttachmentUploader.deleteUpload(httpClient, uploadUrl, origin, token)
    }
    suspend fun getHomeFriends(token: String): List<com.backspace.mobile.HomeFriend> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(apiUrl("social", "friends").build())
            .header("Authorization", "Bearer $token").build()
        val friends = JSONArray(executeForBody(request))
        (0 until friends.length()).mapNotNull { index ->
            val friend = friends.optJSONObject(index) ?: return@mapNotNull null
            val username = friend.optStr("username") ?: return@mapNotNull null
            val id = friend.optStr("id") ?: return@mapNotNull null
            com.backspace.mobile.HomeFriend(
                name = friend.optStr("displayName") ?: username,
                username = username,
                status = friend.optStr("status"),
                id = id,
                bio = friend.optStr("bio"),
                avatar = friend.optStr("avatar"),
                avatarColor = com.backspace.mobile.AvatarPalette.normalize(friend.optStr("avatarColor")),
            )
        }
    }

    suspend fun sendHomeFriendRequest(token: String, username: String): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject().put("username", username).toString().toRequestBody(jsonMediaType)
        val request = Request.Builder().url(apiUrl("social", "requests").build())
            .header("Authorization", "Bearer $token").post(body).build()
        executeForBody(request)
    }

    internal suspend fun getIncomingFriendRequests(token: String): List<com.backspace.mobile.IncomingFriendRequest> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(apiUrl("social", "requests").build()).header("Authorization", "Bearer $token").get().build()
        val items = parseJsonArray(executeForBody(request), "requests")
        (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null; val id = o.optStr("id") ?: return@mapNotNull null
            if (!(o.optStr("status") ?: "pending").equals("pending", ignoreCase = true)) return@mapNotNull null
            val fromId = o.optStr("fromId") ?: return@mapNotNull null; val u = o.optJSONObject("user") ?: return@mapNotNull null
            if (u.optStr("id") != fromId) return@mapNotNull null; val username = u.optStr("username") ?: return@mapNotNull null
            com.backspace.mobile.IncomingFriendRequest(id, u.optStr("displayName") ?: username, username)
        }
    }

    suspend fun respondToFriendRequest(token: String, requestId: String, accept: Boolean): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject().put("status", if (accept) "accepted" else "declined").toString().toRequestBody(jsonMediaType)
        val request = Request.Builder().url(apiUrl("social", "requests", requestId).build()).header("Authorization", "Bearer $token").patch(body).build()
        executeForBody(request)
    }

    suspend fun createSpaceInvite(token: String, spaceId: String): String = withContext(Dispatchers.IO) {
        val url = apiUrl("spaces", spaceId, "invite").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .post("".toRequestBody()).build()
        val code = JSONObject(executeForBody(request)).getString("inviteCode")
        baseUrl.toHttpUrl().newBuilder().addPathSegment("join").addPathSegment(code).build().toString()
    }

    suspend fun openFriendDm(token: String, friendId: String): String = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("userId", friendId).toString().toRequestBody(jsonMediaType)
        val request = Request.Builder().url(apiUrl("dm").build()).header("Authorization", "Bearer $token").post(payload).build()
        JSONObject(executeForBody(request)).getString("id")
    }

    suspend fun getDmChannels(token: String, selfUsername: String? = null): List<com.backspace.mobile.data.DmChannelSummary> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("dm").build()).header("Authorization", "Bearer $token").get().build()
        val arr = parseJsonArray(executeForBody(req), "dmChannels")
        buildList {
            for (i in 0 until arr.length()) {
                val ch = arr.optJSONObject(i) ?: continue
                val id = ch.optStr("id") ?: continue
                val members = ch.optJSONArray("members")
                val peerIds = mutableListOf<String>()
                val peerNames = mutableListOf<String>()
                for (j in 0 until (members?.length() ?: 0)) {
                    val m = members?.optJSONObject(j) ?: continue
                    val u = m.optJSONObject("user") ?: m
                    val uid = u.optStr("id") ?: m.optStr("userId") ?: continue
                    val uname = u.optStr("username")
                    if (selfUsername != null && uname != null && uname.equals(selfUsername, ignoreCase = true)) continue
                    peerIds.add(uid)
                    (u.optStr("displayName") ?: uname)?.let(peerNames::add)
                }
                val isGroup = ch.optBoolean("isGroup", false) || ch.optStr("ownerId") != null || (members?.length() ?: 0) > 2
                val title = ch.optStr("name") ?: peerNames.joinToString(", ").ifBlank { AppStrings.get(if (isGroup) R.string.common_group_dm else R.string.common_dm) }
                add(com.backspace.mobile.data.DmChannelSummary(id = id, isGroup = isGroup, name = title, peerIds = peerIds))
            }
        }
    }

    suspend fun registerPushDevice(
        token: String,
        fcmToken: String,
        deviceId: String?,
        previousToken: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject().put("token", fcmToken).put("platform", "android").apply {
            if (!deviceId.isNullOrBlank()) put("deviceId", deviceId)
            if (!previousToken.isNullOrBlank() && previousToken != fcmToken) put("previousToken", previousToken)
        }.toString().toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(apiUrl("users", "@me", "push-devices").build())
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        executeForBody(req)
    }

    suspend fun unregisterPushDevice(token: String, fcmToken: String?, deviceId: String?): Unit = withContext(Dispatchers.IO) {
        val urlBuilder = apiUrl("users", "@me", "push-devices")
        val payload = JSONObject().apply {
            if (!fcmToken.isNullOrBlank()) {
                put("token", fcmToken)
                urlBuilder.addQueryParameter("token", fcmToken)
            }
            if (!deviceId.isNullOrBlank()) {
                put("deviceId", deviceId)
                urlBuilder.addQueryParameter("deviceId", deviceId)
            }
        }
        if (payload.length() == 0) return@withContext
        val req = Request.Builder()
            .url(urlBuilder.build())
            .header("Authorization", "Bearer $token")
            .delete(payload.toString().toRequestBody(jsonMediaType))
            .build()
        executeForBody(req)
    }

    suspend fun getNotificationSettings(token: String): com.backspace.mobile.data.NotificationSettingsSnapshot = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("users", "@me", "notification-settings").build())
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val json = JSONObject(executeForBody(req))
        val settingsArr = json.optJSONArray("settings") ?: JSONArray()
        val settings = buildList {
            for (i in 0 until settingsArr.length()) {
                val o = settingsArr.optJSONObject(i) ?: continue
                parseChannelNotificationSetting(o)?.let(::add)
            }
        }
        val dmArr = json.optJSONArray("dmSettings") ?: JSONArray()
        val dmSettings = buildList {
            for (i in 0 until dmArr.length()) {
                val o = dmArr.optJSONObject(i) ?: continue
                parseDmNotificationSetting(o)?.let(::add)
            }
        }
        com.backspace.mobile.data.NotificationSettingsSnapshot(settings = settings, dmSettings = dmSettings)
    }

    suspend fun updateChannelNotificationSetting(
        token: String,
        channelId: String,
        level: String? = null,
        includeLevel: Boolean = false,
        mute: String? = null,
        includeMute: Boolean = false,
    ): com.backspace.mobile.data.ChannelNotificationSetting = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            if (includeLevel) put("level", level ?: JSONObject.NULL)
            if (includeMute) put("mute", mute ?: JSONObject.NULL)
        }
        val req = Request.Builder()
            .url(apiUrl("channels", channelId, "notification-settings").build())
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()
        val json = JSONObject(executeForBody(req))
        parseChannelNotificationSetting(json) ?: throw IOException(AppStrings.get(R.string.api_notif_invalid))
    }

    suspend fun updateSpaceNotificationSetting(
        token: String,
        spaceId: String,
        mute: String? = null,
        includeMute: Boolean = true,
    ): com.backspace.mobile.data.ChannelNotificationSetting = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            if (includeMute) put("mute", mute ?: JSONObject.NULL)
        }
        val req = Request.Builder()
            .url(apiUrl("spaces", spaceId, "notification-settings").build())
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()
        val json = JSONObject(executeForBody(req))
        parseChannelNotificationSetting(json) ?: throw IOException(AppStrings.get(R.string.api_notif_invalid))
    }

    suspend fun updateDmNotificationSetting(
        token: String,
        dmChannelId: String,
        mute: String?,
    ): com.backspace.mobile.data.DmNotificationSetting = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("mute", mute ?: JSONObject.NULL)
        val req = Request.Builder()
            .url(apiUrl("dm", dmChannelId, "notification-settings").build())
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()
        val json = JSONObject(executeForBody(req))
        parseDmNotificationSetting(json) ?: throw IOException(AppStrings.get(R.string.api_dm_notif_invalid))
    }

    private fun parseChannelNotificationSetting(o: JSONObject): com.backspace.mobile.data.ChannelNotificationSetting? {
        val spaceId = o.optStr("spaceId") ?: return null
        val mutedUntil = if (!o.has("mutedUntil") || o.isNull("mutedUntil")) null else o.optLong("mutedUntil", -1L).takeIf { it > 0L }
        return com.backspace.mobile.data.ChannelNotificationSetting(
            spaceId = spaceId,
            channelId = o.optStr("channelId"),
            level = o.optStr("level"),
            muted = o.optBoolean("muted", false),
            mutedUntil = mutedUntil,
            suppressEveryone = o.optBoolean("suppressEveryone", false),
            suppressRoles = o.optBoolean("suppressRoles", false),
            updatedAt = o.optLong("updatedAt", 0L),
        )
    }

    private fun parseDmNotificationSetting(o: JSONObject): com.backspace.mobile.data.DmNotificationSetting? {
        val dmChannelId = o.optStr("dmChannelId") ?: return null
        val mutedUntil = if (!o.has("mutedUntil") || o.isNull("mutedUntil")) null else o.optLong("mutedUntil", -1L).takeIf { it > 0L }
        return com.backspace.mobile.data.DmNotificationSetting(
            dmChannelId = dmChannelId,
            muted = o.optBoolean("muted", false),
            mutedUntil = mutedUntil,
            updatedAt = o.optLong("updatedAt", 0L),
        )
    }

    suspend fun joinSpaceFromChat(token: String, inviteCode: String): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject().put("inviteCode", inviteCode).toString().toRequestBody(jsonMediaType)
        val request = Request.Builder().url(apiUrl("spaces", "join").build())
            .header("Authorization", "Bearer $token").post(body).build()
        executeForBody(request)
    }

    fun parseLocalInviteCode(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) throw IOException(AppStrings.get(R.string.api_invite_empty))
        val codePattern = Regex("[A-Za-z0-9_-]{1,128}")
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IOException(AppStrings.get(R.string.api_invite_invalid_url))
            val origin = baseUrl.toHttpUrl()
            if (parsed.scheme != "https" || !parsed.host.equals(origin.host, ignoreCase = true) || parsed.port != origin.port) {
                throw IOException(AppStrings.get(R.string.api_invite_wrong_server))
            }
            val segs = parsed.pathSegments.filter { it.isNotEmpty() }
            val code = if (segs.size == 2 && segs[0].equals("join", ignoreCase = true)) segs[1] else ""
            if (!codePattern.matches(code)) throw IOException(AppStrings.get(R.string.api_invite_invalid_link))
            return code
        }
        val normalized = trimmed.removePrefix("/").let {
            if (it.startsWith("join/", ignoreCase = true)) it.substring(5).substringBefore('?').substringBefore('#') else it
        }
        if (!codePattern.matches(normalized)) throw IOException(AppStrings.get(R.string.api_invite_invalid_code))
        return normalized
    }

    suspend fun createSpace(
        token: String,
        name: String,
        visibility: String = "private",
        description: String? = null,
    ): SpaceItem = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("name", name.trim())
            .put("visibility", visibility)
        description?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("description", it) }
        val req = Request.Builder()
            .url(apiUrl("spaces").build())
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        val obj = JSONObject(executeForBody(req))
        val id = obj.optStr("id") ?: throw IOException(AppStrings.get(R.string.api_space_invalid))
        SpaceItem(id = id, name = obj.optStr("name") ?: name.trim())
    }

    suspend fun joinSpace(token: String, rawInvite: String): SpaceJoinResult = withContext(Dispatchers.IO) {
        val code = parseLocalInviteCode(rawInvite)
        val body = JSONObject().put("inviteCode", code).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(apiUrl("spaces", "join").build())
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        httpClient.newCall(req).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val obj = runCatching { JSONObject(text) }.getOrNull()
            if (response.isSuccessful) {
                val id = obj?.optStr("id") ?: throw IOException(AppStrings.get(R.string.api_space_invalid))
                return@withContext SpaceJoinResult.Joined(SpaceItem(id = id, name = obj.optStr("name") ?: id))
            }
            val errCode = obj?.optStr("code")
            if (response.code == 403 && errCode == "join_request_required") {
                val spaceId = obj.optJSONObject("details")?.optStr("spaceId")
                if (!spaceId.isNullOrBlank()) return@withContext SpaceJoinResult.RequestRequired(spaceId)
            }
            if (response.code == 409 && errCode == "join_request_pending") {
                return@withContext SpaceJoinResult.RequestPending
            }
            val msg = obj?.optStr("error") ?: obj?.optStr("message")
            throw IOException(msg ?: AppStrings.get(R.string.api_space_join_failed, response.code))
        }
    }

    suspend fun requestJoinSpace(token: String, spaceId: String, message: String? = null): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject()
        message?.trim()?.takeIf { it.isNotEmpty() }?.let { payload.put("message", it) }
        val req = Request.Builder()
            .url(apiUrl("spaces", spaceId, "request-join").build())
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        executeForBody(req)
    }

    private fun resolveSafeAvatarUrl(avatar: String): okhttp3.HttpUrl? {
        val trimmed = avatar.trim()
        if (trimmed.isEmpty()) return null
        val origin = baseUrl.toHttpUrl()
        val url = when {
            trimmed.startsWith("/") || trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) ->
                origin.resolve(trimmed)
            !trimmed.contains('/') && !trimmed.contains('\\') && !trimmed.contains("..") &&
                !trimmed.contains('?') && !trimmed.contains('#') ->
                apiUrl("uploads", trimmed).build()
            else -> null
        } ?: return null
        if (url.scheme != "https" || url.host != origin.host || url.port != origin.port ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || !url.encodedPath.startsWith("/api/uploads/")) return null
        return url
    }

    fun getCachedAvatar(avatar: String?): android.graphics.Bitmap? {
        val key = avatar?.let(::resolveSafeAvatarUrl)?.toString() ?: return null
        return avatarCache.get(key)
    }

    fun getCachedBanner(banner: String?): android.graphics.Bitmap? {
        val key = banner?.let(::resolveSafeAvatarUrl)?.toString() ?: return null
        return bannerCache.get(key)
    }

    fun evictProfileImageCache(path: String?) {
        val key = path?.let(::resolveSafeAvatarUrl)?.toString() ?: return
        avatarCache.remove(key)
        bannerCache.remove(key)
    }

    fun clearAvatarCache() {
        avatarCache.evictAll()
        bannerCache.evictAll()
        clearChatImageCache()
    }

    fun clearChatImageCache() {
        chatThumbCache.evictAll()
        chatFullImageCache.evictAll()
    }

    /**
     * Shed cached bitmaps when Android signals UI hide or low-memory pressure so low-RAM
     * devices (e.g. 3-4 GB phones) keep the active voice session alive when the screen turns off.
     */
    @Suppress("DEPRECATION")
    fun trimMemoryCaches(level: Int) {
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                clearAvatarCache()
            }
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                chatFullImageCache.evictAll()
                bannerCache.evictAll()
                chatThumbCache.trimToSize(3 * 1024)
                avatarCache.trimToSize(32)
            }
        }
    }

    private fun chatImageCacheKey(url: okhttp3.HttpUrl, maxDimension: Int): String =
        "$maxDimension|$url"

    internal fun getCachedChatThumbnail(
        attachment: com.backspace.mobile.data.ChatAttachment,
        channelOrigin: String?,
        maxDimension: Int,
    ): android.graphics.Bitmap? {
        val candidates = com.backspace.mobile.ChatImageAttachments.thumbnailCandidateUrls(
            attachment = attachment,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = baseUrl,
        )
        for (candidate in candidates) {
            chatThumbCache.get(chatImageCacheKey(candidate.url, maxDimension))?.let { return it }
        }
        return null
    }

    internal fun getCachedChatFullImage(
        attachment: com.backspace.mobile.data.ChatAttachment,
        channelOrigin: String?,
        maxDimension: Int,
    ): android.graphics.Bitmap? {
        val target = com.backspace.mobile.ChatImageAttachments.fullImageUrl(
            attachment = attachment,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = baseUrl,
        ) ?: return null
        return chatFullImageCache.get(chatImageCacheKey(target.url, maxDimension))
    }

    internal suspend fun loadChatAttachmentThumbnail(
        token: String?,
        attachment: com.backspace.mobile.data.ChatAttachment,
        channelOrigin: String?,
        maxDimension: Int,
    ): android.graphics.Bitmap? {
        val boundedDim = maxDimension.coerceIn(128, com.backspace.mobile.ChatImageAttachments.MAX_THUMBNAIL_DECODE_DIM)
        val candidates = com.backspace.mobile.ChatImageAttachments.thumbnailCandidateUrls(
            attachment = attachment,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = baseUrl,
        )
        if (candidates.isEmpty()) return null
        val allowGenericOctet = attachment.mimetype.isNullOrBlank() ||
            attachment.mimetype.substringBefore(';').trim().equals("application/octet-stream", ignoreCase = true)
        for (candidate in candidates) {
            val cacheKey = chatImageCacheKey(candidate.url, boundedDim)
            chatThumbCache.get(cacheKey)?.let { return it }
            val bytes = com.backspace.mobile.ChatImageAttachments.fetchBoundedImageBytes(
                client = httpClient,
                target = candidate,
                authToken = token,
                maxBytes = com.backspace.mobile.ChatImageAttachments.MAX_THUMBNAIL_BYTES,
                allowGenericOctetStream = allowGenericOctet,
            ) ?: continue
            val bitmap = withContext(Dispatchers.Default) {
                decodeBoundedAttachmentBitmap(
                    raw = bytes,
                    maxDimension = boundedDim,
                    maxDecodedPixels = com.backspace.mobile.ChatImageAttachments.MAX_THUMBNAIL_DECODED_PIXELS,
                )
            }
            if (bitmap != null) {
                chatThumbCache.put(cacheKey, bitmap)
                return bitmap
            }
        }
        return null
    }

    internal suspend fun loadChatAttachmentFullImage(
        token: String?,
        attachment: com.backspace.mobile.data.ChatAttachment,
        channelOrigin: String?,
        maxDimension: Int,
    ): android.graphics.Bitmap? {
        val boundedDim = maxDimension.coerceIn(512, com.backspace.mobile.ChatImageAttachments.MAX_FULL_DECODE_DIM)
        val target = com.backspace.mobile.ChatImageAttachments.fullImageUrl(
            attachment = attachment,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = baseUrl,
        ) ?: return null
        val cacheKey = chatImageCacheKey(target.url, boundedDim)
        chatFullImageCache.get(cacheKey)?.let { return it }
        val allowGenericOctet = attachment.mimetype.isNullOrBlank() ||
            attachment.mimetype.substringBefore(';').trim().equals("application/octet-stream", ignoreCase = true)
        val bytes = com.backspace.mobile.ChatImageAttachments.fetchBoundedImageBytes(
            client = httpClient,
            target = target,
            authToken = token,
            maxBytes = com.backspace.mobile.ChatImageAttachments.MAX_FULL_IMAGE_BYTES,
            allowGenericOctetStream = allowGenericOctet,
        ) ?: return null
        val bitmap = withContext(Dispatchers.Default) {
            decodeBoundedAttachmentBitmap(
                raw = bytes,
                maxDimension = boundedDim,
                maxDecodedPixels = com.backspace.mobile.ChatImageAttachments.MAX_FULL_DECODED_PIXELS,
            )
        } ?: return null
        chatFullImageCache.put(cacheKey, bitmap)
        return bitmap
    }

    internal suspend fun collectSticker(auth: String, sticker: String, name: String) = withContext(Dispatchers.IO) {
        val asset = stickerAsset(sticker) ?: throw IOException(AppStrings.get(R.string.chat_sticker_save_failed))
        postSticker(auth, apiUrl("stickers", asset.pathSegments.last().removeSuffix(".webp"), "collect").build(),
            JSONObject().put("token", sticker).put("name", name))
    }

    internal suspend fun uploadSticker(
        auth: String,
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        name: String,
    ) = withContext(Dispatchers.IO) {
        val bytes = readBoundedBytes(resolver, uri, 5 * 1024 * 1024)
        if (bytes.isEmpty()) throw IOException(AppStrings.get(R.string.chat_sticker_save_failed))
        val payload = JSONObject().put("name", name)
            .put("image", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        postSticker(auth, apiUrl("stickers").build(), payload)
    }

    private fun postSticker(auth: String, url: okhttp3.HttpUrl, payload: JSONObject) {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $auth")
            .post(payload.toString().toRequestBody(jsonMediaType)).build()
        executeForBody(request)
    }

    internal suspend fun listStickerTokens(token: String): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(apiUrl("stickers").build())
            .header("Authorization", "Bearer $token").build()
        val items = JSONArray(executeForBody(request))
        (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val value = item.optString("token")
            if (stickerAsset(value) == null) null else item.optString("name") to value
        }
    }

    internal fun stickerAsset(content: String): okhttp3.HttpUrl? {
        if (!content.startsWith("sticker:")) return null
        val url = content.removePrefix("sticker:").toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null ||
            !Regex("/api/stickers/assets/[a-f0-9]{64}\\.webp").matches(url.encodedPath)
        ) return null
        return url
    }

    internal suspend fun loadSticker(content: String): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val url = stickerAsset(content) ?: return@withContext null
        val raw = com.backspace.mobile.ChatImageAttachments.fetchBoundedImageBytes(
            httpClient, com.backspace.mobile.ResolvedAttachmentUrl(url, sendAuth = false), null, 4L * 1024 * 1024,
        ) ?: return@withContext null
        decodeOrientedBitmap(raw, 384)
    }

    private fun decodeBoundedAttachmentBitmap(
        raw: ByteArray,
        maxDimension: Int,
        maxDecodedPixels: Long,
    ): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val sample = com.backspace.mobile.ChatImageAttachments.computeDecodeInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            maxDimensionPx = maxDimension,
            maxDecodedPixels = maxDecodedPixels,
        ) ?: return null
        val decoded = android.graphics.BitmapFactory.decodeByteArray(
            raw,
            0,
            raw.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        val orientation = runCatching {
            android.media.ExifInterface(java.io.ByteArrayInputStream(raw)).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

        val matrix = android.graphics.Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        }
        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide > maxDimension) {
            val scale = maxDimension.toFloat() / maxSide.toFloat()
            matrix.postScale(scale, scale)
        }
        if (matrix.isIdentity) return decoded
        val transformed = runCatching {
            android.graphics.Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        }.getOrNull()
        if (transformed == null) return decoded
        if (transformed !== decoded) decoded.recycle()
        return transformed
    }

    suspend fun loadChatAvatar(avatar: String): android.graphics.Bitmap? =
        loadUploadedImage(avatar, avatarCache, maxBytes = 2L * 1024L * 1024L, maxDimension = 256)

    suspend fun loadProfileBanner(banner: String): android.graphics.Bitmap? =
        loadUploadedImage(banner, bannerCache, maxBytes = 6L * 1024L * 1024L, maxDimension = 1280)

    private suspend fun loadUploadedImage(
        assetPath: String,
        cache: android.util.LruCache<String, android.graphics.Bitmap>,
        maxBytes: Long,
        maxDimension: Int,
    ): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val url = resolveSafeAvatarUrl(assetPath) ?: return@withContext null
        val key = url.toString()
        cache.get(key)?.let { return@withContext it }
        val request = Request.Builder().url(url).build()
        httpClient.newBuilder().followRedirects(false).build().newCall(request).execute().use { response ->
            val body = response.body ?: return@withContext null
            if (!response.isSuccessful || body.contentType()?.type != "image") return@withContext null
            val source = body.source()
            if (source.request(maxBytes + 1L)) return@withContext null
            val bytes = source.readByteArray()
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth !in 1..8192 || opts.outHeight !in 1..8192) return@withContext null
            opts.inJustDecodeBounds = false
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > maxDimension) {
                opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.also { bitmap ->
                cache.put(key, bitmap)
            }
        }
    }

    suspend fun decodeLocalProfilePreview(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        maxDimension: Int,
    ): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val raw = runCatching { readBoundedBytes(resolver, uri, MAX_RAW_IMAGE_BYTES) }.getOrNull() ?: return@withContext null
        decodeOrientedBitmap(raw, maxDimension)
    }

    suspend fun uploadProfileImage(
        token: String,
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        kind: ProfileImageKind,
    ): String = withContext(Dispatchers.IO) {
        val prepared = prepareProfileImageUpload(resolver, uri, kind)
        val endpoint = apiUrl("files").build()
        val filenameMeta = android.util.Base64.encodeToString(prepared.filename.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val filetypeMeta = android.util.Base64.encodeToString(prepared.mimeType.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val create = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $token")
            .header("Tus-Resumable", "1.0.0")
            .header("Upload-Length", prepared.bytes.size.toString())
            .header("Upload-Metadata", "filename $filenameMeta,filetype $filetypeMeta")
            .post(ByteArray(0).toRequestBody())
            .build()
        val uploadUrl = httpClient.newBuilder().followRedirects(false).build().newCall(create).execute().use { response ->
            val errBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException(extractUploadError(errBody, response.code))
            }
            val location = response.header("Location")
                ?: throw IOException(AppStrings.get(R.string.api_upload_no_location))
            val target = endpoint.resolve(location)
                ?: throw IOException(AppStrings.get(R.string.api_upload_invalid_location))
            if (target.scheme != endpoint.scheme || target.host != endpoint.host ||
                target.port != endpoint.port || !target.encodedPath.startsWith("/api/files/")
            ) {
                throw IOException(AppStrings.get(R.string.api_upload_invalid_location))
            }
            target
        }

        val chunkSize = 4 * 1024 * 1024
        var offset = 0
        var finalBody = ""
        try {
            while (offset < prepared.bytes.size) {
                val end = minOf(offset + chunkSize, prepared.bytes.size)
                val chunk = if (offset == 0 && end == prepared.bytes.size) {
                    prepared.bytes
                } else {
                    prepared.bytes.copyOfRange(offset, end)
                }
                val patch = Request.Builder()
                    .url(uploadUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Tus-Resumable", "1.0.0")
                    .header("Upload-Offset", offset.toString())
                    .patch(chunk.toRequestBody("application/offset+octet-stream".toMediaType()))
                    .build()
                httpClient.newBuilder().followRedirects(false).build().newCall(patch).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IOException(extractUploadError(text, response.code))
                    }
                    offset = response.header("Upload-Offset")?.toIntOrNull() ?: end
                    if (text.isNotBlank()) finalBody = text
                }
            }
        } catch (t: Throwable) {
            runCatching {
                val abort = Request.Builder()
                    .url(uploadUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Tus-Resumable", "1.0.0")
                    .delete()
                    .build()
                httpClient.newCall(abort).execute().close()
            }
            throw t
        }
        val uploadedFilename = runCatching { JSONObject(finalBody).optStr("filename") }.getOrNull()
            ?: throw IOException(AppStrings.get(R.string.api_upload_no_filename))
        "/api/uploads/$uploadedFilename"
    }

    private data class PreparedImage(val bytes: ByteArray, val filename: String, val mimeType: String)

    private fun prepareProfileImageUpload(
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
        kind: ProfileImageKind,
    ): PreparedImage {
        val raw = readBoundedBytes(resolver, uri, MAX_RAW_IMAGE_BYTES)
        if (raw.isEmpty()) throw IOException(AppStrings.get(R.string.api_upload_empty))

        val mime = resolver.getType(uri)?.lowercase(java.util.Locale.US)
        if (isGifHeader(raw) || mime == "image/gif") {
            if (raw.size > MAX_UPLOAD_IMAGE_BYTES) {
                throw IOException(AppStrings.get(R.string.api_upload_gif_too_large))
            }
            return PreparedImage(raw, "${kind.baseName}.gif", "image/gif")
        }

        val bitmap = decodeOrientedBitmap(raw, kind.maxDimension)
            ?: throw IOException(AppStrings.get(R.string.api_upload_unsupported))
        try {
            val out = java.io.ByteArrayOutputStream()
            val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                android.graphics.Bitmap.CompressFormat.WEBP
            }
            val encoded = bitmap.compress(format, 88, out) && out.size() > 0
            val result = if (encoded) {
                PreparedImage(out.toByteArray(), "${kind.baseName}.webp", "image/webp")
            } else {
                val jpegOut = java.io.ByteArrayOutputStream()
                if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, jpegOut) || jpegOut.size() == 0) {
                    throw IOException(AppStrings.get(R.string.api_upload_process_failed))
                }
                PreparedImage(jpegOut.toByteArray(), "${kind.baseName}.jpg", "image/jpeg")
            }
            if (result.bytes.size > MAX_UPLOAD_IMAGE_BYTES) {
                throw IOException(AppStrings.get(R.string.api_upload_max_8mb))
            }
            return result
        } finally {
            bitmap.recycle()
        }
    }

    private fun readBoundedBytes(resolver: android.content.ContentResolver, uri: android.net.Uri, maxBytes: Int): ByteArray {
        val stream = resolver.openInputStream(uri) ?: throw IOException(AppStrings.get(R.string.api_upload_read_failed))
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        stream.use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > maxBytes) {
                    throw IOException(AppStrings.get(R.string.api_upload_too_large))
                }
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    private fun isGifHeader(bytes: ByteArray): Boolean = bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()

    private fun decodeOrientedBitmap(raw: ByteArray, maxDimension: Int): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension) {
            sample *= 2
        }
        val decoded = android.graphics.BitmapFactory.decodeByteArray(
            raw,
            0,
            raw.size,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        val orientation = runCatching {
            android.media.ExifInterface(java.io.ByteArrayInputStream(raw)).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(android.media.ExifInterface.ORIENTATION_NORMAL)

        val matrix = android.graphics.Matrix()
        when (orientation) {
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        }
        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide > maxDimension) {
            val scale = maxDimension.toFloat() / maxSide.toFloat()
            matrix.postScale(scale, scale)
        }
        if (matrix.isIdentity) return decoded
        val transformed = android.graphics.Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) decoded.recycle()
        return transformed
    }

    private fun extractUploadError(body: String, code: Int): String {
        val fromJson = runCatching {
            val obj = JSONObject(body)
            obj.optStr("error") ?: obj.optStr("message")
        }.getOrNull()
        if (!fromJson.isNullOrBlank()) return fromJson
        val trimmed = body.trim().takeIf { it.isNotEmpty() && !it.startsWith("<") }
        if (trimmed != null) return trimmed
        return when (code) {
            413 -> AppStrings.get(R.string.api_upload_413)
            429 -> AppStrings.get(R.string.api_upload_429)
            else -> AppStrings.get(R.string.api_upload_failed_http, code)
        }
    }

    private const val MAX_RAW_IMAGE_BYTES = 24 * 1024 * 1024
    private const val MAX_UPLOAD_IMAGE_BYTES = 8 * 1024 * 1024

    suspend fun getMe(token: String): com.backspace.mobile.UserProfile = withContext(Dispatchers.IO) {
        parseUserProfile(JSONObject(executeForBody(Request.Builder().url(apiUrl("users", "@me").build()).header("Authorization", "Bearer $token").get().build())))
    }
    suspend fun updateMe(token: String, payload: JSONObject): com.backspace.mobile.UserProfile = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("users", "@me").build()).header("Authorization", "Bearer $token").patch(payload.toString().toRequestBody(jsonMediaType)).build()
        parseUserProfile(JSONObject(executeForBody(req)))
    }
    suspend fun changePassword(token: String, currentPassword: String, newPassword: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("currentPassword", currentPassword).put("newPassword", newPassword).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder().url(apiUrl("users", "@me", "change-password").build()).header("Authorization", "Bearer $token").post(body).build()
        JSONObject(executeForBody(req)).optStr("token") ?: throw IOException(AppStrings.get(R.string.api_token_invalid))
    }
    suspend fun deleteAccount(token: String, username: String, password: String?): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("username", username)
        if (!password.isNullOrEmpty()) payload.put("password", password)
        val req = Request.Builder().url(apiUrl("users", "@me").build())
            .header("Authorization", "Bearer $token")
            .delete(payload.toString().toRequestBody(jsonMediaType))
            .build()
        httpClient.newCall(req).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (response.isSuccessful) return@withContext
            val obj = runCatching { JSONObject(text) }.getOrNull()
            if (obj?.optStr("code") == "account_deletion_blocked_owned_spaces") {
                val names = obj.optJSONArray("ownedSpaces")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optStr("name") }
                }.orEmpty()
                val suffix = if (names.isNotEmpty()) " (${names.joinToString(", ")})" else ""
                throw IOException(AppStrings.get(R.string.api_delete_owned_spaces, suffix))
            }
            val msg = obj?.optStr("error") ?: obj?.optStr("message")
            throw IOException(msg ?: AppStrings.get(R.string.api_delete_failed, response.code))
        }
    }
    suspend fun getInstanceInfo(): com.backspace.mobile.InstanceInfo = withContext(Dispatchers.IO) {
        val o = JSONObject(executeForBody(Request.Builder().url(apiUrl("instance", "info").build()).get().build()))
        com.backspace.mobile.InstanceInfo(
            name = o.optStr("name") ?: "Backspace",
            version = o.optStr("version").orEmpty(),
            commit = o.optStr("commit"),
            sourceCodeUrl = o.optStr("sourceCodeUrl"),
            registrationOpen = o.optBoolean("registrationOpen", false),
            federatedRegistrationOpen = o.optBoolean("federatedRegistrationOpen", false),
            directoryConfigured = o.optBoolean("directoryConfigured", false),
            directoryEnabled = o.optBoolean("directoryEnabled", false),
        )
    }
    suspend fun getFederationRegistry(token: String): List<com.backspace.mobile.LinkedInstanceItem> = withContext(Dispatchers.IO) {
        val o = JSONObject(executeForBody(Request.Builder().url(apiUrl("users", "@me", "federation-registry").build()).header("Authorization", "Bearer $token").get().build()))
        val arr = o.optJSONArray("registry") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val origin = e.optStr("origin") ?: return@mapNotNull null
            com.backspace.mobile.LinkedInstanceItem(
                origin = origin,
                label = e.optStr("label"),
                username = e.optStr("username"),
                status = e.optStr("status") ?: "unknown",
            )
        }
    }
    suspend fun getInstanceAdminSettings(token: String): com.backspace.mobile.InstanceAdminSettings = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("settings", "instance").build()).header("Authorization", "Bearer $token").get().build()
        parseAdminSettings(JSONObject(executeForBody(req)))
    }
    suspend fun updateInstanceAdminSettings(token: String, payload: JSONObject): com.backspace.mobile.InstanceAdminSettings = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("settings", "instance").build())
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()
        parseAdminSettings(JSONObject(executeForBody(req)))
    }
    suspend fun getAdminStorageStats(token: String): com.backspace.mobile.AdminStorageStats = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("admin", "storage", "stats").build()).header("Authorization", "Bearer $token").get().build()
        val o = JSONObject(executeForBody(req))
        com.backspace.mobile.AdminStorageStats(
            totalFiles = o.optInt("totalFiles", 0),
            totalSize = o.optLong("totalSize", 0L),
            orphanedFiles = o.optInt("orphanedFiles", 0),
            orphanedSize = o.optLong("orphanedSize", 0L),
            unlinkedAttachments = o.optInt("unlinkedAttachments", 0),
            danglingAttachments = o.optInt("danglingAttachments", 0),
            staleTusSessions = o.optInt("staleTusSessions", 0),
        )
    }
    suspend fun getAdminUpdateStatus(token: String, refresh: Boolean = false): com.backspace.mobile.AdminUpdateStatus = withContext(Dispatchers.IO) {
        val url = apiUrl("admin", "instance", "update-status").apply { if (refresh) addQueryParameter("refresh", "true") }.build()
        val o = JSONObject(executeForBody(Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()))
        val current = o.optJSONObject("current")
        val latest = o.optJSONObject("latest")
        com.backspace.mobile.AdminUpdateStatus(
            currentVersion = current?.optStr("version").orEmpty(),
            currentCommit = current?.optStr("commit"),
            latestVersion = latest?.optStr("version"),
            state = o.optStr("state") ?: "unknown",
            checkEnabled = o.optBoolean("checkEnabled", true),
            reason = o.optStr("reason"),
        )
    }
    suspend fun getAdminTelemetry(token: String): com.backspace.mobile.AdminTelemetryStatus = withContext(Dispatchers.IO) {
        val o = JSONObject(executeForBody(Request.Builder().url(apiUrl("admin", "telemetry").build()).header("Authorization", "Bearer $token").get().build()))
        com.backspace.mobile.AdminTelemetryStatus(
            enabled = !o.isNull("enabled") && o.optBoolean("enabled", false),
            lastDay = o.optStr("lastDay"),
        )
    }
    suspend fun setAdminTelemetry(token: String, enabled: Boolean): com.backspace.mobile.AdminTelemetryStatus = withContext(Dispatchers.IO) {
        val body = JSONObject().put("enabled", enabled).toString().toRequestBody(jsonMediaType)
        val o = JSONObject(executeForBody(Request.Builder().url(apiUrl("admin", "telemetry").build()).header("Authorization", "Bearer $token").put(body).build()))
        com.backspace.mobile.AdminTelemetryStatus(
            enabled = !o.isNull("enabled") && o.optBoolean("enabled", false),
            lastDay = o.optStr("lastDay"),
        )
    }

    suspend fun getStreamingLimits(token: String): com.backspace.mobile.InstanceStreamingLimits = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("settings", "streaming").build())
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        parseStreamingLimits(JSONObject(executeForBody(req)))
    }

    suspend fun updateStreamingLimits(
        token: String,
        payload: JSONObject,
    ): com.backspace.mobile.InstanceStreamingLimits = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("settings", "streaming").build())
            .header("Authorization", "Bearer $token")
            .patch(payload.toString().toRequestBody(jsonMediaType))
            .build()
        parseStreamingLimits(JSONObject(executeForBody(req)))
    }

    suspend fun getAdminUsers(
        token: String,
        query: String = "",
        page: Int = 1,
        pageSize: Int = 25,
        showDeleted: Boolean = false,
        homeInstance: String = "",
        role: String = "",
        sort: String = "newest",
    ): com.backspace.mobile.AdminUserListResponse = withContext(Dispatchers.IO) {
        val url = apiUrl("admin", "users").apply {
            if (query.isNotBlank()) addQueryParameter("q", query.trim())
            addQueryParameter("page", page.coerceAtLeast(1).toString())
            addQueryParameter("pageSize", pageSize.coerceIn(1, 100).toString())
            if (showDeleted) addQueryParameter("showDeleted", "true")
            if (homeInstance.isNotBlank()) addQueryParameter("homeInstance", homeInstance)
            if (role.isNotBlank()) addQueryParameter("role", role)
            if (sort.isNotBlank()) addQueryParameter("sort", sort)
        }.build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        val o = JSONObject(executeForBody(req))
        val arr = o.optJSONArray("users") ?: JSONArray()
        val users = buildList {
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i) ?: continue
                parseAdminUser(u)?.let(::add)
            }
        }
        com.backspace.mobile.AdminUserListResponse(
            users = users,
            total = o.optInt("total", users.size),
            page = o.optInt("page", page),
            pageSize = o.optInt("pageSize", pageSize),
        )
    }

    suspend fun getAdminUserInstances(token: String): List<String> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("admin", "users", "instances").build())
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val o = JSONObject(executeForBody(req))
        val arr = o.optJSONArray("instances") ?: JSONArray()
        buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) add(item)
            }
        }
    }

    suspend fun setAdminUserRole(
        token: String,
        userId: String,
        isAdmin: Boolean,
    ): com.backspace.mobile.AdminUser = withContext(Dispatchers.IO) {
        val body = JSONObject().put("isAdmin", isAdmin).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder()
            .url(apiUrl("admin", "users", userId, "role").build())
            .header("Authorization", "Bearer $token")
            .patch(body)
            .build()
        val obj = JSONObject(executeForBody(req))
        parseAdminUser(obj) ?: throw IOException(AppStrings.get(R.string.admin_users_role_failed))
    }

    suspend fun resetAdminUserPassword(token: String, userId: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("admin", "users", userId, "reset-password").build())
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody(jsonMediaType))
            .build()
        val obj = JSONObject(executeForBody(req))
        obj.optStr("temporaryPassword") ?: throw IOException(AppStrings.get(R.string.api_admin_reset_pw_invalid))
    }

    suspend fun deleteAdminUser(token: String, userId: String): Unit = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(apiUrl("admin", "users", userId).build())
            .header("Authorization", "Bearer $token")
            .delete()
            .build()
        httpClient.newCall(req).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (response.isSuccessful) return@withContext
            val obj = runCatching { JSONObject(text) }.getOrNull()
            if (obj?.optStr("code") == "user_owns_spaces") {
                val names = obj.optJSONArray("ownedSpaces")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optStr("name") }
                }.orEmpty()
                val suffix = if (names.isNotEmpty()) " (${names.joinToString(", ")})" else ""
                throw IOException(AppStrings.get(R.string.api_admin_delete_owned_spaces, suffix))
            }
            val msg = obj?.optStr("error") ?: obj?.optStr("message")
            throw IOException(msg ?: AppStrings.get(R.string.api_request_failed, response.code))
        }
    }

    private fun parseStreamingLimits(o: JSONObject): com.backspace.mobile.InstanceStreamingLimits {
        val resArr = o.optJSONArray("allowedResolutions") ?: JSONArray()
        val allowedRes = buildList {
            for (i in 0 until resArr.length()) {
                val raw = resArr.opt(i)?.toString()?.trim().orEmpty()
                if (raw == "native" || raw.toIntOrNull() in com.backspace.mobile.StreamingConstants.STANDARD_RESOLUTIONS) {
                    if (raw !in this) add(raw)
                }
            }
        }
        val fpsArr = o.optJSONArray("allowedFramerates") ?: JSONArray()
        val allowedFps = buildList {
            for (i in 0 until fpsArr.length()) {
                val n = fpsArr.optInt(i, -1)
                if (n in com.backspace.mobile.StreamingConstants.STANDARD_FRAMERATES && n !in this) {
                    add(n)
                }
            }
        }.sorted()
        val overridesObj = if (o.has("bitrateMatrixOverrides") && !o.isNull("bitrateMatrixOverrides")) {
            o.optJSONObject("bitrateMatrixOverrides")
        } else null
        val overrides = overridesObj?.let { mapObj ->
            val out = LinkedHashMap<String, Int>()
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = mapObj.optInt(k, -1)
                if (v in 1..com.backspace.mobile.StreamingConstants.BITRATE_CEILING) {
                    out[k] = v
                }
            }
            out.takeIf { it.isNotEmpty() }
        }
        return com.backspace.mobile.InstanceStreamingLimits(
            maxBitrateKbps = o.optInt("maxBitrateKbps", 8000),
            minBitrateKbps = o.optInt("minBitrateKbps", 500),
            bitrateStepKbps = o.optInt("bitrateStepKbps", 500),
            allowedResolutions = allowedRes,
            allowedFramerates = allowedFps,
            maxResolution = o.optInt("maxResolution", 1080),
            maxFramerate = o.optInt("maxFramerate", 60),
            allowCustomBitrate = o.optBoolean("allowCustomBitrate", true),
            bitrateMatrixOverrides = overrides,
        )
    }

    private fun parseAdminUser(o: JSONObject): com.backspace.mobile.AdminUser? {
        val id = o.optStr("id") ?: return null
        val username = o.optStr("username") ?: return null
        return com.backspace.mobile.AdminUser(
            id = id,
            username = username,
            displayName = o.optStr("displayName") ?: username,
            avatar = o.optStr("avatar"),
            avatarColor = com.backspace.mobile.AvatarPalette.normalize(o.optStr("avatarColor")),
            status = o.optStr("status") ?: "offline",
            isAdmin = o.optBoolean("isAdmin", false),
            isDeleted = o.optBoolean("isDeleted", false),
            homeInstance = o.optStr("homeInstance"),
            createdAt = o.optLong("createdAt", 0L),
        )
    }
    private fun parseAdminSettings(o: JSONObject) = com.backspace.mobile.InstanceAdminSettings(
        instanceName = o.optStr("instanceName") ?: "Backspace",
        registrationOpen = o.optBoolean("registrationOpen", false),
        federatedRegistrationOpen = o.optBoolean("federatedRegistrationOpen", false),
        discoveryEnabled = o.optBoolean("discoveryEnabled", false),
        directoryEnabled = o.optBoolean("directoryEnabled", false),
        directoryBrowseEnabled = o.optBoolean("directoryBrowseEnabled", false),
        supportCardEnabled = o.optBoolean("supportCardEnabled", true),
        maxUploadSizeMb = o.optInt("maxUploadSizeMb", 10),
        federationRelayEnabled = o.optBoolean("federationRelayEnabled", false),
        federationRelayTtlDays = o.optInt("federationRelayTtlDays", 7),
        defaultAutoRotateIntervalDays = o.optInt("defaultAutoRotateIntervalDays", 30),
        autoAcceptPeering = o.optBoolean("autoAcceptPeering", false),
    )
    private fun parseUserProfile(o: JSONObject) = com.backspace.mobile.UserProfile(
        id = o.optStr("id").orEmpty(),
        username = o.optStr("username").orEmpty(),
        displayName = o.optStr("displayName").orEmpty(),
        bio = o.optStr("bio").orEmpty(),
        status = o.optStr("status") ?: "online",
        customStatus = o.optStr("customStatus").orEmpty(),
        discoverable = o.optBoolean("discoverable", true),
        showActivity = o.optBoolean("showActivity", true),
        managedByHome = o.optStr("homeInstance") != null && !o.optBoolean("federationHomeOrphaned", false),
        avatar = o.optStr("avatar"),
        banner = o.optStr("banner"),
        avatarColor = com.backspace.mobile.AvatarPalette.normalize(o.optStr("avatarColor")),
        isAdmin = o.optBoolean("isAdmin", false),
    )

    private fun apiUrl(vararg segs: String) = baseUrl.toHttpUrl().newBuilder().addPathSegment("api").apply { segs.forEach { addPathSegment(it) } }
    private fun JSONObject.optStr(key: String): String? = if (!has(key) || isNull(key)) null else opt(key)?.toString()?.takeIf { it.isNotBlank() }
}
