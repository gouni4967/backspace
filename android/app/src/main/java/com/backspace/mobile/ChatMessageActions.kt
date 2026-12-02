package com.backspace.mobile

import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.backspace.mobile.data.AppSettingsStore
import java.util.UUID
import java.util.regex.Pattern
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val HTTP_URL_PATTERN: Pattern =
    Pattern.compile("""(?i)\bhttps?://[^\s<>"'`]+""")
private val INVALID_FILENAME_CHARS_REGEX =
    Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]+""")
private val MULTI_DOT_REGEX = Regex("""\.{2,}""")

fun configureMessageLinks(textView: TextView) {
    textView.autoLinkMask = 0
    val rawText = textView.text
    if (rawText.isNullOrEmpty()) {
        textView.linksClickable = false
        textView.movementMethod = null
        return
    }

    val matcher = HTTP_URL_PATTERN.matcher(rawText)
    val matches = mutableListOf<Triple<Int, Int, String>>()
    while (matcher.find()) {
        val start = matcher.start()
        val candidate = trimTrailingUrlPunctuation(matcher.group())
        val validUrl = parseSafeHttpUrl(candidate) ?: continue
        matches.add(Triple(start, start + candidate.length, validUrl.toString()))
    }

    if (matches.isEmpty()) {
        if (rawText is Spannable) {
            rawText.getSpans(0, rawText.length, MessageLinkSpan::class.java).forEach {
                rawText.removeSpan(it)
            }
        }
        textView.linksClickable = false
        textView.movementMethod = null
        return
    }

    val spannable = SpannableString(rawText)
    spannable.getSpans(0, spannable.length, MessageLinkSpan::class.java).forEach {
        spannable.removeSpan(it)
    }
    for ((start, end, url) in matches) {
        spannable.setSpan(
            MessageLinkSpan(textView, url),
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }

    textView.text = spannable
    textView.linksClickable = true
    textView.movementMethod = LinkMovementMethod.getInstance()
}

fun enqueueChatAttachment(
    context: Context,
    serverUrl: String,
    filename: String,
    title: String,
    authToken: String? = null,
    trustedOrigin: String = BuildConfig.BASE_URL,
) {
    val locCtx = AppSettingsStore.localizedContext(context)
    val resolved = ChatImageAttachments.resolveAttachmentUrl(
        rawRef = filename,
        channelOrigin = serverUrl,
        trustedSessionOrigin = trustedOrigin,
    )
    if (resolved == null) {
        showToast(locCtx, locCtx.getString(R.string.chat_attachment_invalid))
        return
    }

    val downloadUrl = resolved.url
    val safeLeafFilename = downloadUrl.pathSegments.last()

    val downloadManager = context.getSystemService(DownloadManager::class.java)
    if (downloadManager == null) {
        showToast(locCtx, locCtx.getString(R.string.chat_download_manager_unavailable))
        return
    }

    val displayTitle = sanitizeFileName(title)
        .ifEmpty { sanitizeFileName(safeLeafFilename) }
        .ifEmpty { locCtx.getString(R.string.chat_attachment_default_name) }
    val destinationName = buildUniqueDestinationName(title, safeLeafFilename)

    try {
        val request = DownloadManager.Request(Uri.parse(downloadUrl.toString()))
        .setTitle(displayTitle)
        .setDescription(locCtx.getString(R.string.chat_attachment_download_desc))
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setAllowedOverMetered(true)
        .setAllowedOverRoaming(true)

        if (android.os.Build.VERSION.SDK_INT >= 29) {
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, destinationName)
        } else {
            request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, destinationName)
        }
        downloadManager.enqueue(request)
        showToast(locCtx, locCtx.getString(R.string.chat_download_started))
    } catch (_: SecurityException) {
        showToast(locCtx, locCtx.getString(R.string.chat_download_storage_denied))
    } catch (_: IllegalArgumentException) {
        showToast(locCtx, locCtx.getString(R.string.chat_download_start_failed))
    } catch (_: IllegalStateException) {
        showToast(locCtx, locCtx.getString(R.string.chat_download_manager_unavailable))
    }
}

fun openChatWebLink(context: Context, url: String) {
    val locCtx = AppSettingsStore.localizedContext(context)
    val safeUrl = parseSafeHttpUrl(url)
    if (safeUrl == null) {
        showToast(locCtx, locCtx.getString(R.string.chat_link_invalid))
        return
    }

    val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl.toString())).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
    }
    viewIntent.apply {
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    try {
        context.startActivity(viewIntent)
    } catch (_: ActivityNotFoundException) {
        showToast(locCtx, locCtx.getString(R.string.chat_link_no_app))
    } catch (_: SecurityException) {
        showToast(locCtx, locCtx.getString(R.string.chat_link_open_failed))
    }
}

private class MessageLinkSpan(
    private val textView: TextView,
    private val url: String,
) : ClickableSpan() {
    override fun onClick(widget: View) {
        openChatWebLink(widget.context, url)
    }

    override fun updateDrawState(ds: TextPaint) {
        ds.color = textView.currentTextColor
        ds.isUnderlineText = true
    }
}

private fun parseSafeHttpUrl(rawUrl: String): HttpUrl? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null

    val afterScheme = trimmed.substringAfter("://", "")
    val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if ('@' in authority) return null

    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.scheme != "http" && parsed.scheme != "https") return null
    if (parsed.host.isBlank()) return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
    return parsed
}

private fun buildUniqueDestinationName(originalName: String, fallbackFilename: String): String {
    val sanitizedOriginal = sanitizeFileName(originalName)
    val sanitizedFallback = sanitizeFileName(fallbackFilename)
    val candidate = sanitizedOriginal.ifEmpty { sanitizedFallback }.ifEmpty { "attachment" }

    val (rawStem, rawExt) = splitStemAndExtension(candidate)
    val ext = rawExt.ifEmpty { splitStemAndExtension(sanitizedFallback).second }
    val stem = rawStem.take(80).trimEnd('.', ' ', '_').ifEmpty { "attachment" }
    val suffix = "${System.currentTimeMillis()}_${UUID.randomUUID().toString().substring(0, 6)}"

    return if (ext.isNotEmpty()) "${stem}_${suffix}.$ext" else "${stem}_${suffix}"
}

private fun sanitizeFileName(name: String): String {
    return name
        .trim()
        .replace(INVALID_FILENAME_CHARS_REGEX, "_")
        .replace(MULTI_DOT_REGEX, ".")
        .trim('.', ' ', '_')
}

private fun splitStemAndExtension(name: String): Pair<String, String> {
    val dotIndex = name.lastIndexOf('.')
    if (dotIndex <= 0 || dotIndex == name.lastIndex) return name to ""
    val ext = name.substring(dotIndex + 1)
    if (ext.length > 15 || !ext.all { it.isLetterOrDigit() }) return name to ""
    return name.substring(0, dotIndex) to ext
}

private fun trimTrailingUrlPunctuation(rawUrl: String): String {
    var end = rawUrl.length
    while (end > 0) {
        when (rawUrl[end - 1]) {
            '.', ',', ';', ':', '!', '?' -> end--
            ')' -> if (countChar(rawUrl, '(', end) < countChar(rawUrl, ')', end)) end-- else break
            ']' -> if (countChar(rawUrl, '[', end) < countChar(rawUrl, ']', end)) end-- else break
            '}' -> if (countChar(rawUrl, '{', end) < countChar(rawUrl, '}', end)) end-- else break
            else -> break
        }
    }
    return rawUrl.substring(0, end)
}

private fun countChar(value: String, target: Char, endExclusive: Int): Int {
    var count = 0
    for (i in 0 until endExclusive) {
        if (value[i] == target) count++
    }
    return count
}

private fun showToast(context: Context, message: String) {
    val appContext = context.applicationContext ?: context
    if (Looper.myLooper() == Looper.getMainLooper()) {
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
    } else {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }
}
