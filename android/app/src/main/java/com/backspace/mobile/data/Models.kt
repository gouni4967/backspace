package com.backspace.mobile.data

data class AuthSession(
    val token: String,
    val username: String,
    val displayName: String,
)

data class SpaceItem(
    val id: String,
    val name: String,
)

data class CategoryItem(val id: String, val name: String, val position: Int = 0, val isPrivate: Boolean = false)
data class ChannelItem(
    val id: String, val name: String, val type: String, val categoryId: String? = null,
    val position: Int = 0, val topic: String? = null, val myPermissions: String? = null,
) {
    val isText get() = type.equals("text", true)
    fun can(bit: Int) = myPermissions?.trim()?.toBigIntegerOrNull()?.let { it.signum() >= 0 && (it.testBit(0) || it.testBit(bit)) } == true
    companion object { const val SEND = 10; const val HISTORY = 13; const val CONNECT = 20 }
}
data class SpaceMemberItem(val userId: String, val name: String)
data class SpaceDetail(
    val categories: List<CategoryItem>,
    val channels: List<ChannelItem>,
    val members: List<SpaceMemberItem> = emptyList(),
)
data class ChatAttachment(val filename: String, val originalName: String)

data class MessageItem(val id: String, val authorName: String, val content: String?, val type: String, val createdAt: Long, val edited: Boolean = false, val attachments: List<ChatAttachment> = emptyList(), val authorId: String? = null, val authorAvatar: String? = null)

data class LiveKitTokenResponse(
    val token: String,
    val url: String,
)
