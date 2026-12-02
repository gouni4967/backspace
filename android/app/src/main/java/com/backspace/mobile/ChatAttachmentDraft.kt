package com.backspace.mobile

import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.UploadedAttachment
import java.util.Locale

internal enum class DraftAttachmentStatus {
    UPLOADING,
    UPLOADED,
    FAILED,
}

internal data class DraftAttachment(
    val localId: String,
    val uriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: DraftAttachmentStatus = DraftAttachmentStatus.UPLOADING,
    val uploadedBytes: Long = 0L,
    val tusUploadUrl: String? = null,
    val uploaded: UploadedAttachment? = null,
    val errorMessage: String? = null,
    val canResume: Boolean = false,
)

internal object ChatAttachmentDraftPolicy {
    const val MAX_MESSAGE_LENGTH = 4000

    fun hasUploading(drafts: List<DraftAttachment>): Boolean =
        drafts.any { it.status == DraftAttachmentStatus.UPLOADING }

    fun hasFailed(drafts: List<DraftAttachment>): Boolean =
        drafts.any { it.status == DraftAttachmentStatus.FAILED }

    fun readyAttachmentIds(drafts: List<DraftAttachment>): List<String> =
        drafts.mapNotNull { draft ->
            if (draft.status == DraftAttachmentStatus.UPLOADED) {
                draft.uploaded?.id?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

    fun canSendMessage(
        channel: ChannelItem?,
        rawText: String,
        drafts: List<DraftAttachment>,
        sending: Boolean,
    ): Boolean {
        if (channel == null || !channel.can(ChannelItem.SEND) || sending) return false
        if (rawText.length > MAX_MESSAGE_LENGTH) return false
        val trimmed = rawText.trim()
        if (drafts.isEmpty()) return trimmed.isNotEmpty()
        if (!channel.canAttachFiles()) return false
        return drafts.all {
            it.status == DraftAttachmentStatus.UPLOADED && !it.uploaded?.id.isNullOrBlank()
        }
    }

    fun progressPercent(draft: DraftAttachment): Int = when {
        draft.status == DraftAttachmentStatus.UPLOADED -> 100
        draft.sizeBytes <= 0L -> 0
        else -> ((draft.uploadedBytes.coerceAtLeast(0L) * 100L) / draft.sizeBytes).toInt().coerceIn(0, 100)
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 0L) return ""
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun shouldResetDraftsOnOpen(
        previousChannel: ChannelItem?,
        previousToken: String?,
        nextChannel: ChannelItem,
        nextToken: String,
    ): Boolean =
        previousChannel?.id != nextChannel.id ||
            previousChannel.origin != nextChannel.origin ||
            previousToken != nextToken

    fun shouldClearAttachmentsOnSync(
        previousChannel: ChannelItem?,
        previousToken: String?,
        updatedChannel: ChannelItem,
        updatedToken: String,
    ): Boolean =
        previousChannel?.id != updatedChannel.id ||
            previousChannel.origin != updatedChannel.origin ||
            previousToken != updatedToken ||
            !updatedChannel.canAttachFiles()

    fun isAttachmentInvalidError(errorCode: String?): Boolean =
        errorCode == "attachment_invalid" || errorCode == "attachment_not_owned"
}
