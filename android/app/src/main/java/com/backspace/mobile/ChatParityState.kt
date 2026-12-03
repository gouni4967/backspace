package com.backspace.mobile

import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.MessageItem
import com.backspace.mobile.data.MessageReaction
import com.backspace.mobile.data.MessageReplyRef

internal sealed class ChatRealtimeEvent {
    data class MessageCreated(
        val channelId: String,
        val isDm: Boolean,
        val message: MessageItem,
    ) : ChatRealtimeEvent()

    data class MessageUpdated(
        val channelId: String,
        val isDm: Boolean,
        val message: MessageItem,
    ) : ChatRealtimeEvent()

    data class MessageDeleted(
        val channelId: String,
        val isDm: Boolean,
        val messageId: String,
    ) : ChatRealtimeEvent()

    data class ReactionAdded(
        val messageId: String,
        val reaction: MessageReaction,
    ) : ChatRealtimeEvent()

    data class ReactionRemoved(
        val messageId: String,
        val userId: String,
        val emoji: String,
    ) : ChatRealtimeEvent()
}

internal enum class ReactionToggleAction {
    ADD,
    REMOVE,
    BLOCKED,
}

internal data class ReactionGroup(
    val emoji: String,
    val count: Int,
    val reactedByMe: Boolean,
    val reactorNames: List<String>,
    val reactions: List<MessageReaction>,
)

internal sealed class EditValidationResult {
    data class Valid(val trimmed: String) : EditValidationResult()
    object Empty : EditValidationResult()
    data class TooLong(val max: Int) : EditValidationResult()
    object Unchanged : EditValidationResult()
}

internal object ChatMessagePermissions {
    private const val STICKER_PREFIX = "sticker:"
    private val STICKER_URL_REGEX = Regex(
        """^https?://[^@\s/?#]+/api/stickers/assets/[a-f0-9]{64}\.webp$""",
        RegexOption.IGNORE_CASE,
    )

    fun isStickerMessage(content: String?): Boolean {
        val raw = content?.trim() ?: return false
        if (!raw.startsWith(STICKER_PREFIX)) return false
        return STICKER_URL_REGEX.matches(raw.substring(STICKER_PREFIX.length))
    }

    fun isOwnMessage(message: MessageItem, currentUserId: String?): Boolean {
        val uid = currentUserId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return message.authorId == uid
    }

    fun canReply(channel: ChannelItem?, message: MessageItem): Boolean {
        if (channel == null || message.type == "system") return false
        return channel.canReply()
    }

    fun canEdit(channel: ChannelItem?, message: MessageItem, currentUserId: String?): Boolean {
        if (channel == null || message.type == "system") return false
        if (channel.isDm && !channel.can(ChannelItem.SEND)) return false
        if (!isOwnMessage(message, currentUserId)) return false
        return !isStickerMessage(message.content)
    }

    fun canDelete(channel: ChannelItem?, message: MessageItem, currentUserId: String?): Boolean {
        if (channel == null || message.type == "system") return false
        val own = isOwnMessage(message, currentUserId)
        return if (channel.isDm) {
            channel.can(ChannelItem.SEND) && own
        } else {
            own || channel.canManageMessages()
        }
    }

    fun canAddReaction(channel: ChannelItem?, message: MessageItem): Boolean {
        if (channel == null || message.type == "system") return false
        return channel.canAddReactions()
    }

    fun hasOwnReaction(message: MessageItem, emoji: String, currentUserId: String?): Boolean {
        val uid = currentUserId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return message.reactions.any { it.emoji == emoji && it.userId == uid }
    }

    fun reactionToggleAction(
        channel: ChannelItem?,
        message: MessageItem,
        emoji: String,
        currentUserId: String?,
    ): ReactionToggleAction {
        if (channel == null || message.type == "system" || emoji.isBlank()) {
            return ReactionToggleAction.BLOCKED
        }
        // Read-only DM (e.g. deleted 1:1 partner) blocks both adding and removing reactions.
        if (channel.isDm && !channel.can(ChannelItem.SEND)) {
            return ReactionToggleAction.BLOCKED
        }
        if (hasOwnReaction(message, emoji, currentUserId)) {
            return ReactionToggleAction.REMOVE
        }
        return if (channel.canAddReactions()) ReactionToggleAction.ADD else ReactionToggleAction.BLOCKED
    }

    fun canCopyText(message: MessageItem): Boolean =
        message.type != "system" &&
            !message.content.isNullOrBlank() &&
            !isStickerMessage(message.content)

    fun canSearch(channel: ChannelItem?): Boolean = channel?.canSearchHistory() == true

    fun hasAnyLongPressAction(
        channel: ChannelItem?,
        message: MessageItem,
        currentUserId: String?,
    ): Boolean =
        canAddReaction(channel, message) ||
            canReply(channel, message) ||
            canCopyText(message) ||
            canEdit(channel, message, currentUserId) ||
            canDelete(channel, message, currentUserId)
}

internal object ChatReactionReducer {
    const val REACTION_ADD_IN_FLIGHT_MS = 10_000L

    val QUICK_EMOJIS: List<String> = listOf("👍", "❤️", "😂", "😮", "🔥", "🎉")

    fun groupReactions(
        reactions: List<MessageReaction>,
        currentUserId: String?,
        unknownLabel: String = "Unknown",
    ): List<ReactionGroup> {
        if (reactions.isEmpty()) return emptyList()
        val selfId = currentUserId?.trim()?.takeIf { it.isNotEmpty() }
        val byEmoji = LinkedHashMap<String, MutableList<MessageReaction>>()
        for (r in reactions) {
            if (r.emoji.isBlank()) continue
            byEmoji.getOrPut(r.emoji) { mutableListOf() }.add(r)
        }
        return byEmoji.map { (emoji, list) ->
            val ordered = list.sortedBy { it.createdAt }
            val seenUsers = LinkedHashSet<String>()
            val deduped = mutableListOf<MessageReaction>()
            for (r in ordered) {
                if (seenUsers.add(r.userId)) {
                    deduped.add(r)
                }
            }
            val reactedByMe = selfId != null && deduped.any { it.userId == selfId }
            val names = deduped.map { it.authorName?.takeIf(String::isNotBlank) ?: unknownLabel }
            ReactionGroup(
                emoji = emoji,
                count = deduped.size,
                reactedByMe = reactedByMe,
                reactorNames = names,
                reactions = deduped,
            )
        }
    }

    fun applyReactionAdded(
        messages: List<MessageItem>,
        messageId: String,
        reaction: MessageReaction,
    ): List<MessageItem> {
        val idx = messages.indexOfFirst { it.id == messageId }
        if (idx < 0) return messages
        val current = messages[idx]
        val exists = current.reactions.any {
            it.id == reaction.id || (it.userId == reaction.userId && it.emoji == reaction.emoji)
        }
        if (exists) return messages
        val next = messages.toMutableList()
        next[idx] = current.copy(reactions = current.reactions + reaction)
        return next
    }

    fun applyReactionRemoved(
        messages: List<MessageItem>,
        messageId: String,
        userId: String,
        emoji: String,
    ): List<MessageItem> {
        val idx = messages.indexOfFirst { it.id == messageId }
        if (idx < 0) return messages
        val current = messages[idx]
        val filtered = current.reactions.filterNot { it.userId == userId && it.emoji == emoji }
        if (filtered.size == current.reactions.size) return messages
        val next = messages.toMutableList()
        next[idx] = current.copy(reactions = filtered)
        return next
    }
}

internal class ReactionInFlightTracker(
    private val ttlMs: Long = ChatReactionReducer.REACTION_ADD_IN_FLIGHT_MS,
) {
    private val entries = LinkedHashMap<Pair<String, String>, Long>()

    fun isInFlight(messageId: String, emoji: String, nowMs: Long): Boolean {
        val sentAt = entries[messageId to emoji] ?: return false
        return nowMs - sentAt < ttlMs
    }

    fun markSent(messageId: String, emoji: String, nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value >= ttlMs) it.remove()
        }
        entries[messageId to emoji] = nowMs
    }

    fun clear(messageId: String, emoji: String) {
        entries.remove(messageId to emoji)
    }

    fun clearAll() {
        entries.clear()
    }
}

internal object ChatMessageListReducer {
    const val DEFAULT_AROUND_LIMIT = 50
    const val DEFAULT_SEARCH_LIMIT = 25

    data class CreateApplyResult(
        val messages: List<MessageItem>,
        val appended: Boolean,
        val deferredBecauseDetached: Boolean,
    )

    fun applyMessageCreated(
        messages: List<MessageItem>,
        incoming: MessageItem,
        detached: Boolean,
    ): CreateApplyResult {
        if (messages.any { it.id == incoming.id }) {
            return CreateApplyResult(messages, appended = false, deferredBecauseDetached = false)
        }
        if (detached) {
            return CreateApplyResult(messages, appended = false, deferredBecauseDetached = true)
        }
        return CreateApplyResult(messages + incoming, appended = true, deferredBecauseDetached = false)
    }

    fun applyMessageUpdated(
        messages: List<MessageItem>,
        updated: MessageItem,
    ): List<MessageItem> {
        var changed = false
        val next = messages.map { existing ->
            when {
                existing.id == updated.id -> {
                    changed = true
                    updated
                }
                existing.replyTo?.id == updated.id -> {
                    changed = true
                    existing.copy(
                        replyTo = existing.replyTo.copy(
                            authorName = updated.authorName,
                            content = updated.content,
                            hasAttachments = updated.attachments.isNotEmpty(),
                            attachmentCount = updated.attachments.size,
                        ),
                    )
                }
                else -> existing
            }
        }
        return if (changed) next else messages
    }

    fun applyMessageDeleted(
        messages: List<MessageItem>,
        messageId: String,
    ): List<MessageItem> {
        if (messages.none { it.id == messageId }) return messages
        return messages.filterNot { it.id == messageId }
    }

    fun aroundReachesPresent(
        messages: List<MessageItem>,
        targetMessageId: String,
        limit: Int = DEFAULT_AROUND_LIMIT,
    ): Boolean {
        val targetIdx = messages.indexOfFirst { it.id == targetMessageId }
        val newerCount = if (targetIdx < 0) 0 else (messages.size - 1 - targetIdx).coerceAtLeast(0)
        return newerCount < (limit / 2)
    }

    fun shouldRestoreReplyOnSendError(errorCode: String?): Boolean =
        errorCode != "reply_target_invalid"

    fun validateEditContent(rawText: String, originalContent: String?): EditValidationResult {
        if (rawText.length > ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH) {
            return EditValidationResult.TooLong(ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH)
        }
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return EditValidationResult.Empty
        if (trimmed == originalContent?.trim()) return EditValidationResult.Unchanged
        return EditValidationResult.Valid(trimmed)
    }

    fun toReplyRef(message: MessageItem): MessageReplyRef = MessageReplyRef(
        id = message.id,
        authorId = message.authorId,
        authorName = message.authorName,
        content = message.content,
        hasAttachments = message.attachments.isNotEmpty(),
        attachmentCount = message.attachments.size,
    )

    fun replyPreviewSnippet(
        content: String?,
        hasAttachments: Boolean,
        attachmentFallback: String,
        emptyFallback: String,
        maxLength: Int = 90,
    ): String {
        val singleLine = content.orEmpty()
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        val chosen = when {
            singleLine.isNotEmpty() && !ChatMessagePermissions.isStickerMessage(singleLine) -> singleLine
            hasAttachments -> attachmentFallback
            else -> emptyFallback
        }
        return if (chosen.length > maxLength) chosen.take(maxLength - 1) + "…" else chosen
    }
}
