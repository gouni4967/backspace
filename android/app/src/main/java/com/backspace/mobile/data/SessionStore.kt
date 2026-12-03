package com.backspace.mobile.data

import android.content.Context
import com.backspace.mobile.AvatarPalette

class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences("backspace_session", Context.MODE_PRIVATE)

    fun load(): AuthSession? {
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val username = prefs.getString(KEY_USERNAME, "").orEmpty()
        val displayName = prefs.getString(KEY_DISPLAY_NAME, username).orEmpty().ifBlank { username }
        val userId = prefs.getString(KEY_USER_ID, "").orEmpty()
        val avatar = prefs.getString(KEY_AVATAR, null)?.trim()?.takeIf { it.isNotEmpty() }
        val avatarColor = AvatarPalette.normalize(prefs.getString(KEY_AVATAR_COLOR, null))
        return AuthSession(
            token = token,
            username = username,
            displayName = displayName,
            userId = userId,
            avatar = avatar,
            avatarColor = avatarColor,
        )
    }

    fun save(session: AuthSession) {
        val cleanAvatar = session.avatar?.trim()?.takeIf { it.isNotEmpty() }
        val cleanColor = AvatarPalette.normalize(session.avatarColor)
        val editor = prefs.edit()
            .putString(KEY_TOKEN, session.token)
            .putString(KEY_USERNAME, session.username)
            .putString(KEY_DISPLAY_NAME, session.displayName)
            .putString(KEY_USER_ID, session.userId)
        if (cleanAvatar != null) editor.putString(KEY_AVATAR, cleanAvatar) else editor.remove(KEY_AVATAR)
        if (cleanColor != null) editor.putString(KEY_AVATAR_COLOR, cleanColor) else editor.remove(KEY_AVATAR_COLOR)
        editor.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_TOKEN = "token"
        const val KEY_USERNAME = "username"
        const val KEY_DISPLAY_NAME = "display_name"
        const val KEY_USER_ID = "user_id"
        const val KEY_AVATAR = "avatar"
        const val KEY_AVATAR_COLOR = "avatar_color"
    }
}
