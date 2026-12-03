package com.backspace.mobile.data

data class AuthSession(
    val token: String,
    val username: String,
    val displayName: String,
    val userId: String = "",
    val avatar: String? = null,
    val avatarColor: String? = null,
)

data class SpaceItem(
    val id: String,
    val name: String,
)

data class CategoryItem(val id: String, val name: String, val position: Int = 0, val isPrivate: Boolean = false)
data class ChannelItem(
    val id: String, val name: String, val type: String, val categoryId: String? = null,
    val position: Int = 0, val topic: String? = null, val myPermissions: String? = null,
    val origin: String? = null,
) {
    val isText get() = type.equals("text", true)
    val isDm get() = type.equals("dm", true)
    fun can(bit: Int) = myPermissions?.trim()?.toBigIntegerOrNull()?.let { it.signum() >= 0 && (it.testBit(0) || it.testBit(bit)) } == true
    fun canAttachFiles(): Boolean = can(SEND) && (isDm || can(ATTACH_FILES))
    fun canManageMessages(): Boolean = !isDm && can(MANAGE_MESSAGES)
    fun canAddReactions(): Boolean = if (isDm) can(SEND) else can(ADD_REACTIONS)
    fun canSearchHistory(): Boolean = isDm || can(HISTORY)
    fun canReply(): Boolean = can(SEND)
    companion object {
        const val SEND = 10
        const val MANAGE_MESSAGES = 11
        const val ATTACH_FILES = 12
        const val HISTORY = 13
        const val ADD_REACTIONS = 14
        const val CONNECT = 20
        const val SPEAK = 21
        const val STREAM = 25
    }
}
data class SpaceMemberItem(val userId: String, val name: String)
data class SpaceDetail(
    val categories: List<CategoryItem>,
    val channels: List<ChannelItem>,
    val members: List<SpaceMemberItem> = emptyList(),
    val isAdministrator: Boolean = false,
)
data class ChatAttachment(
    val filename: String,
    val originalName: String,
    val id: String? = null,
    val size: Long = -1L,
    val mimetype: String? = null,
    val thumbnailFilename: String? = null,
    val width: Int? = null,
    val height: Int? = null,
)

data class UploadedAttachment(
    val id: String,
    val filename: String,
    val originalName: String,
    val mimetype: String,
    val size: Long,
)

data class MessageReaction(
    val id: String,
    val messageId: String,
    val userId: String,
    val emoji: String,
    val createdAt: Long = 0L,
    val authorName: String? = null,
)

data class MessageReplyRef(
    val id: String,
    val authorId: String? = null,
    val authorName: String,
    val content: String? = null,
    val hasAttachments: Boolean = false,
    val attachmentCount: Int = 0,
)

data class MessageItem(
    val id: String,
    val authorName: String,
    val content: String?,
    val type: String,
    val createdAt: Long,
    val edited: Boolean = false,
    val attachments: List<ChatAttachment> = emptyList(),
    val authorId: String? = null,
    val authorAvatar: String? = null,
    val authorAvatarColor: String? = null,
    val replyToId: String? = null,
    val replyTo: MessageReplyRef? = null,
    val reactions: List<MessageReaction> = emptyList(),
)

data class MessageSearchPage(
    val results: List<MessageItem>,
    val totalCount: Int,
    val offset: Int,
    val limit: Int,
) {
    val hasMore: Boolean get() = offset + results.size < totalCount
    val nextOffset: Int get() = offset + results.size
}

data class LiveKitTokenResponse(
    val token: String,
    val url: String,
)

data class ChannelNotificationSetting(
    val spaceId: String,
    val channelId: String?,
    val level: String?,
    val muted: Boolean,
    val mutedUntil: Long?,
    val suppressEveryone: Boolean = false,
    val suppressRoles: Boolean = false,
    val updatedAt: Long = 0L,
) {
    fun isMutedAt(now: Long): Boolean = muted && (mutedUntil == null || mutedUntil > now)
}

data class DmNotificationSetting(
    val dmChannelId: String,
    val muted: Boolean,
    val mutedUntil: Long?,
    val updatedAt: Long = 0L,
) {
    fun isMutedAt(now: Long): Boolean = muted && (mutedUntil == null || mutedUntil > now)
}

data class NotificationSettingsSnapshot(
    val settings: List<ChannelNotificationSetting>,
    val dmSettings: List<DmNotificationSetting>,
)

data class DmChannelSummary(
    val id: String,
    val isGroup: Boolean,
    val name: String,
    val peerIds: List<String>,
)

data class PushNotificationTarget(
    val conversationType: String,
    val conversationId: String,
    val spaceId: String?,
    val conversationName: String?,
)
