package com.backspace.mobile.net

import com.backspace.mobile.BuildConfig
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

object BackspaceApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val baseUrl = BuildConfig.BASE_URL.trimEnd('/')
    private val avatarCache = android.util.LruCache<String, android.graphics.Bitmap>(64)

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
        if (token.isBlank()) throw IOException("로그인 토큰이 응답에 없습니다")
        val user = json.optJSONObject("user")
        val resolvedUser = user?.optString("username").orEmpty().ifBlank { username }
        val displayName = user?.optString("displayName").orEmpty()
            .ifBlank { user?.optString("display_name").orEmpty() }
            .ifBlank { resolvedUser }
        AuthSession(token = token, username = resolvedUser, displayName = displayName)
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

    suspend fun getLiveKitToken(token: String, channelId: String): LiveKitTokenResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("channelId", channelId)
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
            throw IOException("LiveKit 토큰 응답이 올바르지 않습니다")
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
                val serverMsg = runCatching {
                    val obj = JSONObject(text)
                    obj.optString("error").ifBlank { obj.optString("message") }
                }.getOrNull().orEmpty()
                throw IOException(serverMsg.ifBlank { "요청 실패 (HTTP ${response.code})" })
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
        com.backspace.mobile.data.SpaceDetail(cats, chs, members)
    }
    suspend fun getMessages(token: String, channelId: String, limit: Int = 50, dm: Boolean = false): List<com.backspace.mobile.data.MessageItem> = withContext(Dispatchers.IO) {
        val url = apiUrl(if (dm) "dm" else "channels", channelId, "messages").addQueryParameter("limit", limit.toString()).build()
        val arr = parseJsonArray(executeForBody(Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()), "messages")
        buildList { for (i in 0 until arr.length()) parseMessage(arr.optJSONObject(i) ?: continue)?.let { add(it) } }
    }
    suspend fun sendMessage(token: String, channelId: String, content: String, dm: Boolean = false): com.backspace.mobile.data.MessageItem = withContext(Dispatchers.IO) {
        val body = JSONObject().put("content", content).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder().url(apiUrl(if (dm) "dm" else "channels", channelId, "messages").build()).header("Authorization", "Bearer $token").post(body).build()
        parseMessage(JSONObject(executeForBody(req))) ?: throw IOException("메시지 응답이 올바르지 않습니다")
    }
    suspend fun getHomeFriends(token: String): List<com.backspace.mobile.HomeFriend> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(apiUrl("social", "friends").build())
            .header("Authorization", "Bearer $token").build()
        val friends = JSONArray(executeForBody(request))
        (0 until friends.length()).mapNotNull { index ->
            val friend = friends.optJSONObject(index) ?: return@mapNotNull null
            val username = friend.optStr("username") ?: return@mapNotNull null
            val id = friend.optStr("id") ?: return@mapNotNull null
            com.backspace.mobile.HomeFriend(friend.optStr("displayName") ?: username, username, friend.optStr("status"), id, bio = friend.optStr("bio"), avatar = friend.optStr("avatar"))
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
                val title = ch.optStr("name") ?: peerNames.joinToString(", ").ifBlank { if (isGroup) "그룹 메시지" else "다이렉트 메시지" }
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
        parseChannelNotificationSetting(json) ?: throw IOException("알림 설정 응답이 올바르지 않습니다")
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
        parseChannelNotificationSetting(json) ?: throw IOException("알림 설정 응답이 올바르지 않습니다")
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
        parseDmNotificationSetting(json) ?: throw IOException("DM 알림 설정 응답이 올바르지 않습니다")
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
        if (trimmed.isEmpty()) throw IOException("초대 코드 또는 링크를 입력해 주세요.")
        val codePattern = Regex("[A-Za-z0-9_-]{1,128}")
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IOException("올바른 초대 링크 형식이 아닙니다.")
            val origin = baseUrl.toHttpUrl()
            if (parsed.scheme != "https" || !parsed.host.equals(origin.host, ignoreCase = true) || parsed.port != origin.port) {
                throw IOException("현재 연결된 서버의 초대 링크만 참가할 수 있습니다.")
            }
            val segs = parsed.pathSegments.filter { it.isNotEmpty() }
            val code = if (segs.size == 2 && segs[0].equals("join", ignoreCase = true)) segs[1] else ""
            if (!codePattern.matches(code)) throw IOException("유효한 스페이스 초대 링크가 아닙니다.")
            return code
        }
        val normalized = trimmed.removePrefix("/").let {
            if (it.startsWith("join/", ignoreCase = true)) it.substring(5).substringBefore('?').substringBefore('#') else it
        }
        if (!codePattern.matches(normalized)) throw IOException("유효한 초대 코드를 입력해 주세요.")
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
        val id = obj.optStr("id") ?: throw IOException("스페이스 응답이 올바르지 않습니다")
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
                val id = obj?.optStr("id") ?: throw IOException("스페이스 응답이 올바르지 않습니다")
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
            throw IOException(msg ?: "스페이스에 참가하지 못했습니다 (HTTP ${response.code})")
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

    fun clearAvatarCache() = avatarCache.evictAll()

    suspend fun loadChatAvatar(avatar: String): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val url = resolveSafeAvatarUrl(avatar) ?: return@withContext null
        val key = url.toString()
        avatarCache.get(key)?.let { return@withContext it }
        val request = Request.Builder().url(url).build()
        httpClient.newBuilder().followRedirects(false).build().newCall(request).execute().use { response ->
            val body = response.body ?: return@withContext null
            if (!response.isSuccessful || body.contentType()?.type != "image") return@withContext null
            val source = body.source()
            if (source.request(1024 * 1024 + 1L)) return@withContext null
            val bytes = source.readByteArray()
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth !in 1..4096 || opts.outHeight !in 1..4096) return@withContext null
            opts.inJustDecodeBounds = false
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 256) {
                opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.also { bitmap ->
                avatarCache.put(key, bitmap)
            }
        }
    }

    suspend fun getMe(token: String): com.backspace.mobile.UserProfile = withContext(Dispatchers.IO) {
        parseUserProfile(JSONObject(executeForBody(Request.Builder().url(apiUrl("users", "@me").build()).header("Authorization", "Bearer $token").get().build())))
    }
    suspend fun uploadProfileImage(
        token: String,
        resolver: android.content.ContentResolver,
        uri: android.net.Uri,
    ): String = withContext(Dispatchers.IO) {
        val extension = when (resolver.getType(uri)) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> throw IOException("JPG, PNG 또는 WebP 이미지를 선택해 주세요.")
        }
        val maxBytes = 8 * 1024 * 1024
        val buffer = ByteArray(8192)
        val output = java.io.ByteArrayOutputStream()
        val stream = resolver.openInputStream(uri) ?: throw IOException("이미지를 읽을 수 없습니다.")
        stream.use {
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                if (output.size() + read > maxBytes) throw IOException("8MB 이하 이미지를 선택해 주세요.")
                output.write(buffer, 0, read)
            }
        }
        if (output.size() == 0) throw IOException("비어 있는 이미지입니다.")
        val endpoint = apiUrl("files", "").build()
        val filenameMeta = android.util.Base64.encodeToString("profile.$extension".toByteArray(), android.util.Base64.NO_WRAP)
        val create = Request.Builder().url(endpoint)
            .header("Authorization", "Bearer $token")
            .header("Tus-Resumable", "1.0.0")
            .header("Upload-Length", output.size().toString())
            .header("Upload-Metadata", "filename $filenameMeta")
            .post(ByteArray(0).toRequestBody()).build()
        val uploadUrl = httpClient.newCall(create).execute().use { response ->
            if (!response.isSuccessful) throw IOException("이미지 업로드를 시작하지 못했습니다 (${response.code}).")
            val target = response.header("Location")?.let(endpoint::resolve)
                ?: throw IOException("이미지 업로드 주소가 없습니다.")
            if (target.host != endpoint.host || target.scheme != endpoint.scheme ||
                target.port != endpoint.port || !target.encodedPath.startsWith("/api/files/")) {
                throw IOException("잘못된 이미지 업로드 주소입니다.")
            }
            target
        }
        val upload = Request.Builder().url(uploadUrl)
            .header("Authorization", "Bearer $token")
            .header("Tus-Resumable", "1.0.0")
            .header("Upload-Offset", "0")
            .patch(output.toByteArray().toRequestBody("application/offset+octet-stream".toMediaType()))
            .build()
        JSONObject(executeForBody(upload)).getString("filename")
    }

    suspend fun updateMe(token: String, payload: JSONObject): com.backspace.mobile.UserProfile = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(apiUrl("users", "@me").build()).header("Authorization", "Bearer $token").patch(payload.toString().toRequestBody(jsonMediaType)).build()
        parseUserProfile(JSONObject(executeForBody(req)))
    }
    suspend fun changePassword(token: String, currentPassword: String, newPassword: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("currentPassword", currentPassword).put("newPassword", newPassword).toString().toRequestBody(jsonMediaType)
        val req = Request.Builder().url(apiUrl("users", "@me", "change-password").build()).header("Authorization", "Bearer $token").post(body).build()
        JSONObject(executeForBody(req)).optStr("token") ?: throw IOException("토큰 응답이 올바르지 않습니다")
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
                throw IOException("소유 중인 스페이스를 먼저 이전하거나 삭제해야 계정을 삭제할 수 있어요$suffix.")
            }
            val msg = obj?.optStr("error") ?: obj?.optStr("message")
            throw IOException(msg ?: "계정을 삭제하지 못했습니다 (HTTP ${response.code})")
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
        o.optStr("username").orEmpty(), o.optStr("displayName").orEmpty(), o.optStr("bio").orEmpty(),
        o.optStr("status") ?: "online", o.optStr("customStatus").orEmpty(),
        o.optBoolean("discoverable", true), o.optBoolean("showActivity", true),
        o.optStr("homeInstance") != null && !o.optBoolean("federationHomeOrphaned", false),
        avatar = o.optStr("avatar"),
        banner = o.optStr("banner"),
        avatarColor = o.optStr("avatarColor"),
        isAdmin = o.optBoolean("isAdmin", false),
    )

    private fun apiUrl(vararg segs: String) = baseUrl.toHttpUrl().newBuilder().addPathSegment("api").apply { segs.forEach { addPathSegment(it) } }
    private fun parseMessage(o: JSONObject): com.backspace.mobile.data.MessageItem? {
        val id = o.optStr("id") ?: return null; val u = o.optJSONObject("user")
        val author = u?.optStr("displayName") ?: u?.optStr("username") ?: "알 수 없음"
        val atts = o.optJSONArray("attachments")
        val attachments = (0 until (atts?.length() ?: 0)).mapNotNull { index ->
            val entry = atts?.optJSONObject(index) ?: return@mapNotNull null
            val filename = entry.optStr("filename") ?: return@mapNotNull null
            com.backspace.mobile.data.ChatAttachment(filename, entry.optStr("originalName") ?: filename)
        }
        return com.backspace.mobile.data.MessageItem(id, author, o.optStr("content"), o.optStr("type") ?: "user", o.optLong("createdAt", 0L), !o.isNull("editedAt") && o.optLong("editedAt", 0L) > 0L, attachments, authorId = o.optStr("userId") ?: u?.optStr("id"), authorAvatar = u?.optStr("avatar"))
    }
    private fun JSONObject.optStr(key: String): String? = if (!has(key) || isNull(key)) null else opt(key)?.toString()?.takeIf { it.isNotBlank() }
}
