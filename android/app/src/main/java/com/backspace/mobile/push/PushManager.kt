package com.backspace.mobile.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.backspace.mobile.AppStrings
import com.backspace.mobile.BuildConfig
import com.backspace.mobile.MainActivity
import com.backspace.mobile.R
import com.backspace.mobile.data.AppSettingsStore
import com.backspace.mobile.data.PushNotificationTarget
import com.backspace.mobile.data.SessionStore
import com.backspace.mobile.net.BackspaceApi
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID

internal object ActiveConversationTracker {
    @Volatile
    private var foreground: Boolean = false

    @Volatile
    private var activeId: String? = null

    @Volatile
    private var activeIsDm: Boolean = false

    fun setForeground(isForeground: Boolean) {
        foreground = isForeground
    }

    fun setActive(conversationId: String, isDm: Boolean) {
        activeId = conversationId
        activeIsDm = isDm
    }

    fun clearIfCurrent(conversationId: String) {
        if (activeId == conversationId) {
            activeId = null
        }
    }

    fun isViewing(conversationType: String, conversationId: String): Boolean {
        if (!foreground) return false
        val incomingIsDm = conversationType == "dm" || conversationType == "group_dm"
        return activeId == conversationId && activeIsDm == incomingIsDm
    }
}

internal object PushManager {
    const val CHANNEL_ID = "backspace_messages"
    const val EXTRA_CONVERSATION_TYPE = "com.backspace.mobile.extra.CONVERSATION_TYPE"
    const val EXTRA_CONVERSATION_ID = "com.backspace.mobile.extra.CONVERSATION_ID"
    const val EXTRA_SPACE_ID = "com.backspace.mobile.extra.SPACE_ID"
    const val EXTRA_CONVERSATION_NAME = "com.backspace.mobile.extra.CONVERSATION_NAME"

    private const val PREFS_NAME = "backspace_push"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_LAST_TOKEN = "last_registered_token"
    private const val KEY_LAST_AUTH_HASH = "last_registered_auth_hash"
    private const val KEY_PERMISSION_PROMPTED = "permission_prompted"
    private const val NOTIF_ID_BASE = 2000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun deviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        p.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun wasPermissionPrompted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PERMISSION_PROMPTED, false)

    fun markPermissionPrompted(context: Context) {
        prefs(context).edit().putBoolean(KEY_PERMISSION_PROMPTED, true).apply()
    }

    fun isFirebaseReady(context: Context): Boolean {
        if (!BuildConfig.FCM_CONFIGURED) return false
        val appContext = context.applicationContext
        return runCatching {
            FirebaseApp.getApps(appContext).isNotEmpty() || FirebaseApp.initializeApp(appContext) != null
        }.getOrDefault(false)
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val locCtx = AppSettingsStore.localizedContext(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            locCtx.getString(R.string.push_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = locCtx.getString(R.string.push_channel_desc)
            enableVibration(true)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    fun syncRegistration(context: Context, authToken: String, force: Boolean = false) {
        if (authToken.isBlank()) return
        val appContext = context.applicationContext
        if (!isFirebaseReady(appContext)) return
        val authHash = authToken.hashCode()
        val p = prefs(appContext)
        val storedToken = p.getString(KEY_LAST_TOKEN, null)
        val storedAuthHash = p.getInt(KEY_LAST_AUTH_HASH, 0)

        runCatching {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) return@addOnCompleteListener
                val fcmToken = task.result?.trim().orEmpty()
                if (fcmToken.length < 20) return@addOnCompleteListener
                if (!force && storedToken == fcmToken && storedAuthHash == authHash) return@addOnCompleteListener
                val previousToken = storedToken?.takeIf { it != fcmToken }
                scope.launch {
                    val ok = runCatching {
                        BackspaceApi.registerPushDevice(
                            token = authToken,
                            fcmToken = fcmToken,
                            deviceId = deviceId(appContext),
                            previousToken = previousToken,
                        )
                    }.isSuccess
                    if (ok) {
                        p.edit()
                            .putString(KEY_LAST_TOKEN, fcmToken)
                            .putInt(KEY_LAST_AUTH_HASH, authHash)
                            .apply()
                    }
                }
            }
        }
    }

    fun onNewToken(context: Context, newToken: String) {
        val trimmed = newToken.trim()
        if (trimmed.length < 20) return
        val appContext = context.applicationContext
        val p = prefs(appContext)
        val previousToken = p.getString(KEY_LAST_TOKEN, null)?.takeIf { it != trimmed }
        val session = SessionStore(appContext).load()
        if (session == null) {
            p.edit().remove(KEY_LAST_AUTH_HASH).apply()
            return
        }
        scope.launch {
            val ok = runCatching {
                BackspaceApi.registerPushDevice(
                    token = session.token,
                    fcmToken = trimmed,
                    deviceId = deviceId(appContext),
                    previousToken = previousToken,
                )
            }.isSuccess
            if (ok) {
                p.edit()
                    .putString(KEY_LAST_TOKEN, trimmed)
                    .putInt(KEY_LAST_AUTH_HASH, session.token.hashCode())
                    .apply()
            } else {
                p.edit().remove(KEY_LAST_AUTH_HASH).apply()
            }
        }
    }

    fun unregisterOnLogout(context: Context, authToken: String?) {
        val appContext = context.applicationContext
        val p = prefs(appContext)
        val lastToken = p.getString(KEY_LAST_TOKEN, null)
        val devId = p.getString(KEY_DEVICE_ID, null)
        p.edit().remove(KEY_LAST_TOKEN).remove(KEY_LAST_AUTH_HASH).apply()
        cancelAllMessageNotifications(appContext)

        scope.launch {
            if (!authToken.isNullOrBlank() && (!lastToken.isNullOrBlank() || !devId.isNullOrBlank())) {
                runCatching { BackspaceApi.unregisterPushDevice(authToken, lastToken, devId) }
            }
            if (isFirebaseReady(appContext)) {
                runCatching { FirebaseMessaging.getInstance().deleteToken() }
            }
        }
    }

    fun handleRemoteMessage(context: Context, data: Map<String, String>) {
        if (data["type"] != "message") return
        val appContext = context.applicationContext
        AppStrings.init(appContext)
        if (SessionStore(appContext).load() == null) return

        val conversationType = data["conversationType"]?.trim().orEmpty()
        val conversationId = data["conversationId"]?.trim().orEmpty()
        if (conversationId.isBlank()) return
        if (conversationType !in setOf("dm", "group_dm", "channel", "voice_channel")) return
        if (ActiveConversationTracker.isViewing(conversationType, conversationId)) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        ensureChannel(appContext)
        val locCtx = AppSettingsStore.localizedContext(appContext)
        val spaceId = data["spaceId"]?.trim()?.takeIf { it.isNotEmpty() }
        val senderName = data["senderName"]?.trim().orEmpty()
        val conversationName = data["conversationName"]?.trim().orEmpty()
        val spaceName = data["spaceName"]?.trim().orEmpty()
        val isMention = data["isMention"] == "true"

        val title = when (conversationType) {
            "dm" -> senderName.ifBlank { locCtx.getString(R.string.common_dm) }
            "group_dm" -> conversationName.ifBlank { locCtx.getString(R.string.common_group_dm) }
            "voice_channel" -> {
                val base = conversationName.ifBlank { locCtx.getString(R.string.voice_channel_default) }
                if (spaceName.isNotBlank()) locCtx.getString(R.string.push_voice_chat_space, spaceName, base) else locCtx.getString(R.string.push_voice_chat_plain, base)
            }
            else -> {
                val base = conversationName.ifBlank { locCtx.getString(R.string.notif_default_channel) }
                if (spaceName.isNotBlank()) "$spaceName · #$base" else "#$base"
            }
        }
        // Privacy default: never display message previews in notifications.
        val body = locCtx.getString(if (isMention) R.string.push_body_mention else R.string.push_body_message)

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CONVERSATION_TYPE, conversationType)
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
            if (spaceId != null) putExtra(EXTRA_SPACE_ID, spaceId)
            if (conversationName.isNotBlank()) putExtra(EXTRA_CONVERSATION_NAME, conversationName)
        }
        val notifId = notificationIdFor(conversationId)
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val publicFallback = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_chat_nav)
            .setContentTitle(locCtx.getString(R.string.app_name))
            .setContentText(locCtx.getString(R.string.push_body_message))
            .build()

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_chat_nav)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicFallback)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        manager.notify(conversationId, notifId, notification)
    }

    fun cancelConversationNotification(context: Context, conversationId: String) {
        val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(conversationId, notificationIdFor(conversationId))
    }

    private fun cancelAllMessageNotifications(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        for (active in manager.activeNotifications) {
            if (active.id >= NOTIF_ID_BASE) {
                manager.cancel(active.tag, active.id)
            }
        }
    }

    fun parseIntentTarget(intent: Intent?): PushNotificationTarget? {
        if (intent == null) return null
        val type = intent.getStringExtra(EXTRA_CONVERSATION_TYPE)?.trim().orEmpty()
        val id = intent.getStringExtra(EXTRA_CONVERSATION_ID)?.trim().orEmpty()
        if (type.isBlank() || id.isBlank()) return null
        val spaceId = intent.getStringExtra(EXTRA_SPACE_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val name = intent.getStringExtra(EXTRA_CONVERSATION_NAME)?.trim()?.takeIf { it.isNotEmpty() }
        intent.removeExtra(EXTRA_CONVERSATION_TYPE)
        intent.removeExtra(EXTRA_CONVERSATION_ID)
        intent.removeExtra(EXTRA_SPACE_ID)
        intent.removeExtra(EXTRA_CONVERSATION_NAME)
        return PushNotificationTarget(
            conversationType = type,
            conversationId = id,
            spaceId = spaceId,
            conversationName = name,
        )
    }

    private fun notificationIdFor(conversationId: String): Int =
        NOTIF_ID_BASE + (conversationId.hashCode() and 0x7FFF)
}
