package com.backspace.mobile.net

import com.backspace.mobile.BuildConfig
import com.backspace.mobile.data.AuthSession
import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.LiveKitTokenResponse
import com.backspace.mobile.data.SpaceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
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

    suspend fun getChannels(token: String, spaceId: String): List<ChannelItem> = withContext(Dispatchers.IO) {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("api")
            .addPathSegment("spaces")
            .addPathSegment(spaceId)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val detail = JSONObject(executeForBody(req))
        val groups = detail.getJSONArray("categories")
        val categoryNames = (0 until groups.length()).mapNotNull { groups.optJSONObject(it) }
            .associate { it.getString("id") to it.getString("name") }
        val arr = detail.getJSONArray("channels")
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val type = obj.optString("type")
                if (type != "voice" && type != "text") continue
                val id = obj.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                add(ChannelItem(id = id, name = name, type = type, category = categoryNames[obj.optString("categoryId")]))
            }
        }
    }

    suspend fun getRecentMessages(token: String, channelId: String): List<String> = withContext(Dispatchers.IO) {
        val url = baseUrl.toHttpUrl().newBuilder().addPathSegments("api/channels")
            .addPathSegment(channelId).addPathSegment("messages").addQueryParameter("limit", "30").build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        val messages = JSONArray(executeForBody(request))
        (0 until messages.length()).mapNotNull { messages.optJSONObject(it)?.opt("content") as? String }
            .filter { it.isNotBlank() }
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
}
