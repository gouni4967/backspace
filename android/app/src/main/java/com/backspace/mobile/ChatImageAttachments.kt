package com.backspace.mobile

import com.backspace.mobile.data.ChatAttachment
import com.backspace.mobile.net.TusAttachmentUploader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.regex.Pattern
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal data class ResolvedAttachmentUrl(
    val url: HttpUrl,
    val sendAuth: Boolean,
)

internal data class ImageDisplayBounds(
    val widthPx: Int,
    val heightPx: Int,
)

internal data class PopupAnchorPosition(
    val x: Int,
    val y: Int,
)

internal object ChatImageAttachments {
    const val MAX_THUMBNAIL_BYTES = 16L * 1024L * 1024L
    const val MAX_FULL_IMAGE_BYTES = 24L * 1024L * 1024L
    const val MAX_SOURCE_DIMENSION = 16_384
    const val MAX_SOURCE_PIXELS = 100_000_000L
    const val MAX_THUMBNAIL_DECODE_DIM = 960
    const val MAX_FULL_DECODE_DIM = 2048
    const val MAX_THUMBNAIL_DECODED_PIXELS = 1_500_000L
    const val MAX_FULL_DECODED_PIXELS = 4_194_304L

    private val ENCODED_TRAVERSAL_PATTERN: Pattern =
        Pattern.compile("""(?i)%(?:2e|2f|5c|00)""")

    private val BASE_SUPPORTED_IMAGE_MIMES = setOf(
        "image/jpeg",
        "image/jpg",
        "image/png",
        "image/webp",
        "image/gif",
        "image/bmp",
        "image/x-ms-bmp",
    )
    private val HEIF_IMAGE_MIMES = setOf("image/heic", "image/heif")
    private val AVIF_IMAGE_MIMES = setOf("image/avif")

    private val BASE_SUPPORTED_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private val HEIF_IMAGE_EXTS = setOf("heic", "heif")
    private val AVIF_IMAGE_EXTS = setOf("avif")

    private val EXT_TO_IMAGE_MIME = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
    )

    fun isSafeUploadFilename(filename: String): Boolean {
        if (filename.isBlank() || filename != filename.trim()) return false
        if (filename == "." || filename == ".." || filename.contains("..")) return false
        if (filename.contains('/') || filename.contains('\\')) return false
        if (filename.contains('?') || filename.contains('#')) return false
        if (filename.any { it.code < 0x20 || it.code == 0x7F }) return false
        if (ENCODED_TRAVERSAL_PATTERN.matcher(filename).find()) return false
        return true
    }

    fun isSupportedImageMime(rawMime: String?, sdkInt: Int = 26): Boolean {
        val mime = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime.isEmpty()) return false
        return when {
            mime in BASE_SUPPORTED_IMAGE_MIMES -> true
            mime in HEIF_IMAGE_MIMES -> sdkInt >= 28
            mime in AVIF_IMAGE_MIMES -> sdkInt >= 31
            else -> false
        }
    }

    private fun extractExtension(nameOrUrl: String?): String {
        val raw = nameOrUrl?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val leaf = raw
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot == leaf.lastIndex) return ""
        return leaf.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun isSupportedImageExt(ext: String, sdkInt: Int): Boolean = when {
        ext in BASE_SUPPORTED_IMAGE_EXTS -> true
        ext in HEIF_IMAGE_EXTS -> sdkInt >= 28
        ext in AVIF_IMAGE_EXTS -> sdkInt >= 31
        else -> false
    }

    fun isSupportedImageAttachment(attachment: ChatAttachment, sdkInt: Int = 26): Boolean {
        val mime = attachment.mimetype?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime.isNotEmpty() && mime != "application/octet-stream") {
            return isSupportedImageMime(mime, sdkInt)
        }
        val origExt = extractExtension(attachment.originalName)
        if (origExt.isNotEmpty()) {
            return isSupportedImageExt(origExt, sdkInt)
        }
        val fileExt = extractExtension(attachment.filename)
        return fileExt.isNotEmpty() && isSupportedImageExt(fileExt, sdkInt)
    }

    fun isPickedImageFile(mimeType: String?, displayName: String?): Boolean {
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime.isNotEmpty() && mime != "application/octet-stream") {
            return mime.startsWith("image/")
        }
        return inferImageMimeTypeFromName(displayName) != null
    }

    fun inferImageMimeTypeFromName(displayName: String?): String? {
        val ext = extractExtension(displayName)
        return EXT_TO_IMAGE_MIME[ext]
    }

    fun isSupportedImageResponseContentType(
        rawContentType: String?,
        allowGenericOctetStream: Boolean = false,
    ): Boolean {
        val mime = rawContentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (allowGenericOctetStream && mime == "application/octet-stream") return true
        return mime in BASE_SUPPORTED_IMAGE_MIMES ||
            mime in HEIF_IMAGE_MIMES ||
            mime in AVIF_IMAGE_MIMES
    }

    fun resolveAttachmentUrl(
        rawRef: String?,
        channelOrigin: String?,
        trustedSessionOrigin: String,
        allowHttpForTest: Boolean = false,
    ): ResolvedAttachmentUrl? {
        val trustedOrigin = runCatching {
            TusAttachmentUploader.resolveOrigin(null, trustedSessionOrigin, allowHttpForTest)
        }.getOrNull() ?: return null

        val baseOrigin = if (channelOrigin.isNullOrBlank()) {
            trustedOrigin
        } else {
            runCatching {
                TusAttachmentUploader.resolveOrigin(channelOrigin, trustedSessionOrigin, allowHttpForTest)
            }.getOrNull() ?: return null
        }

        val ref = rawRef?.trim().orEmpty()
        if (ref.isEmpty()) return null
        if (ref.any { it.code < 0x20 || it.code == 0x7F }) return null
        if (ref.contains('\\') || ENCODED_TRAVERSAL_PATTERN.matcher(ref).find()) return null
        if (ref.startsWith("//")) return null

        val resolved: HttpUrl = when {
            ref.startsWith("https://", ignoreCase = true) || ref.startsWith("http://", ignoreCase = true) -> {
                val afterScheme = ref.substringAfter("://", "")
                val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
                if ('@' in authority) return null
                val parsed = ref.toHttpUrlOrNull() ?: return null
                val schemeAllowed = parsed.scheme == "https" || (allowHttpForTest && parsed.scheme == "http")
                if (!schemeAllowed || parsed.host.isBlank() ||
                    parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                    parsed.query != null || parsed.fragment != null
                ) {
                    return null
                }
                if (!isValidUploadPath(parsed)) return null
                parsed
            }
            ref.startsWith("/") -> {
                val parsed = baseOrigin.resolve(ref) ?: return null
                if (!TusAttachmentUploader.isSameOrigin(parsed, baseOrigin) ||
                    parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                    parsed.query != null || parsed.fragment != null
                ) {
                    return null
                }
                if (!isValidUploadPath(parsed)) return null
                parsed
            }
            else -> {
                if (!isSafeUploadFilename(ref)) return null
                val built = baseOrigin.newBuilder()
                    .encodedPath("/")
                    .query(null)
                    .fragment(null)
                    .addPathSegment("api")
                    .addPathSegment("uploads")
                    .addPathSegment(ref)
                    .build()
                if (!isValidUploadPath(built) || built.pathSegments.last() != ref) return null
                built
            }
        }

        val sendAuth = TusAttachmentUploader.isSameOrigin(resolved, trustedOrigin) &&
            resolved.username.isEmpty() &&
            resolved.password.isEmpty()
        return ResolvedAttachmentUrl(url = resolved, sendAuth = sendAuth)
    }

    private fun isValidUploadPath(url: HttpUrl): Boolean {
        val segments = url.pathSegments
        return segments.size == 3 &&
            segments[0] == "api" &&
            segments[1] == "uploads" &&
            isSafeUploadFilename(segments[2])
    }

    fun thumbnailCandidateUrls(
        attachment: ChatAttachment,
        channelOrigin: String?,
        trustedSessionOrigin: String,
        allowHttpForTest: Boolean = false,
    ): List<ResolvedAttachmentUrl> {
        val candidates = ArrayList<ResolvedAttachmentUrl>(2)
        resolveAttachmentUrl(
            rawRef = attachment.thumbnailFilename,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = trustedSessionOrigin,
            allowHttpForTest = allowHttpForTest,
        )?.let { candidates.add(it) }

        resolveAttachmentUrl(
            rawRef = attachment.filename,
            channelOrigin = channelOrigin,
            trustedSessionOrigin = trustedSessionOrigin,
            allowHttpForTest = allowHttpForTest,
        )?.let { full ->
            if (candidates.none { it.url == full.url }) {
                candidates.add(full)
            }
        }
        return candidates
    }

    fun fullImageUrl(
        attachment: ChatAttachment,
        channelOrigin: String?,
        trustedSessionOrigin: String,
        allowHttpForTest: Boolean = false,
    ): ResolvedAttachmentUrl? = resolveAttachmentUrl(
        rawRef = attachment.filename,
        channelOrigin = channelOrigin,
        trustedSessionOrigin = trustedSessionOrigin,
        allowHttpForTest = allowHttpForTest,
    )

    fun computeThumbnailBounds(
        intrinsicWidth: Int?,
        intrinsicHeight: Int?,
        maxWidthPx: Int,
        maxHeightPx: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        defaultWidthPx: Int,
        defaultHeightPx: Int,
    ): ImageDisplayBounds {
        val safeMaxW = maxWidthPx.coerceAtLeast(1)
        val safeMaxH = maxHeightPx.coerceAtLeast(1)
        val safeMinW = minWidthPx.coerceIn(1, safeMaxW)
        val safeMinH = minHeightPx.coerceIn(1, safeMaxH)

        if (intrinsicWidth == null || intrinsicHeight == null || intrinsicWidth <= 0 || intrinsicHeight <= 0) {
            return ImageDisplayBounds(
                widthPx = defaultWidthPx.coerceIn(safeMinW, safeMaxW),
                heightPx = defaultHeightPx.coerceIn(safeMinH, safeMaxH),
            )
        }

        val w = intrinsicWidth.toFloat()
        val h = intrinsicHeight.toFloat()
        val downScale = minOf(safeMaxW / w, safeMaxH / h, 1f)
        var outW = (w * downScale).roundToInt()
        var outH = (h * downScale).roundToInt()

        // Scale small images up gently while keeping aspect ratio and respecting max bounds
        if (outW < safeMinW && outH < safeMinH) {
            val upScale = minOf(
                maxOf(safeMinW / w, safeMinH / h),
                safeMaxW / w,
                safeMaxH / h,
            )
            if (upScale > downScale) {
                outW = (w * upScale).roundToInt()
                outH = (h * upScale).roundToInt()
            }
        }

        return ImageDisplayBounds(
            widthPx = outW.coerceIn(safeMinW, safeMaxW),
            heightPx = outH.coerceIn(safeMinH, safeMaxH),
        )
    }

    fun computeDecodeInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxDimensionPx: Int,
        maxDecodedPixels: Long = MAX_FULL_DECODED_PIXELS,
    ): Int? {
        if (srcWidth !in 1..MAX_SOURCE_DIMENSION || srcHeight !in 1..MAX_SOURCE_DIMENSION) return null
        if (srcWidth.toLong() * srcHeight.toLong() > MAX_SOURCE_PIXELS) return null
        val targetDim = maxDimensionPx.coerceAtLeast(1)
        val targetPixels = maxDecodedPixels.coerceAtLeast(1L)
        var sample = 1
        while (
            (srcWidth / sample) > targetDim ||
            (srcHeight / sample) > targetDim ||
            (srcWidth / sample).toLong() * (srcHeight / sample).toLong() > targetPixels
        ) {
            if (sample >= 1024) break
            sample *= 2
        }
        return sample
    }

    fun computePopupAboveAnchor(
        anchorX: Int,
        anchorY: Int,
        anchorWidth: Int,
        popupWidth: Int,
        popupHeight: Int,
        windowWidth: Int,
        gapPx: Int,
        marginPx: Int,
        isRtl: Boolean = false,
    ): PopupAnchorPosition {
        val safeMargin = marginPx.coerceAtLeast(0)
        val rawX = if (isRtl) {
            anchorX + anchorWidth - popupWidth
        } else {
            anchorX
        }
        val maxX = (windowWidth - popupWidth - safeMargin).coerceAtLeast(safeMargin)
        val clampedX = rawX.coerceIn(safeMargin, maxX)
        val clampedY = (anchorY - popupHeight - gapPx.coerceAtLeast(0)).coerceAtLeast(safeMargin)
        return PopupAnchorPosition(x = clampedX, y = clampedY)
    }

    suspend fun fetchBoundedImageBytes(
        client: OkHttpClient,
        target: ResolvedAttachmentUrl,
        authToken: String?,
        maxBytes: Long,
        allowGenericOctetStream: Boolean = false,
    ): ByteArray? = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val requestBuilder = Request.Builder()
            .url(target.url)
            .get()
        if (target.sendAuth && !authToken.isNullOrBlank()) {
            requestBuilder.header("Authorization", "Bearer $authToken")
        }
        val call = noRedirectClient.newCall(requestBuilder.build())
        val job = coroutineContext[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                coroutineContext.ensureActive()
                if (!response.isSuccessful) return@withContext null
                val contentType = response.header("Content-Type")
                    ?: response.body?.contentType()?.toString()
                if (!isSupportedImageResponseContentType(contentType, allowGenericOctetStream)) {
                    return@withContext null
                }
                val body = response.body ?: return@withContext null
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) return@withContext null
                val initialCapacity = if (contentLength in 1L..262_144L) contentLength.toInt() else 16 * 1024
                val out = ByteArrayOutputStream(initialCapacity)
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                body.byteStream().use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) return@withContext null
                        out.write(buffer, 0, read)
                    }
                }
                if (total <= 0L) null else out.toByteArray()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            coroutineContext.ensureActive()
            null
        } finally {
            handle?.dispose()
        }
    }
}
