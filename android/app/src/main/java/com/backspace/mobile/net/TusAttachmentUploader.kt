package com.backspace.mobile.net

import androidx.annotation.StringRes
import com.backspace.mobile.AppStrings
import com.backspace.mobile.R
import com.backspace.mobile.data.UploadedAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal class TusUploadException(
    val httpCode: Int? = null,
    val permanent: Boolean = false,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal interface UploadSource {
    val filename: String
    val mimeType: String
    val sizeBytes: Long
    fun openStream(): InputStream
}

internal object TusAttachmentUploader {
    const val TUS_VERSION = "1.0.0"
    const val DEFAULT_CHUNK_SIZE_BYTES = 2 * 1024 * 1024
    private const val MAX_FILENAME_LENGTH = 200
    private val OFFSET_OCTET_STREAM = "application/offset+octet-stream".toMediaType()
    private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]+")

    private fun str(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        AppStrings.get(resId, *args).ifBlank { fallback }

    fun resolveOrigin(
        channelOrigin: String?,
        defaultBaseUrl: String,
        allowHttpForTest: Boolean = false,
    ): HttpUrl {
        val raw = channelOrigin?.trim()?.takeIf { it.isNotEmpty() } ?: defaultBaseUrl.trim()
        val parsed = raw.toHttpUrlOrNull()
            ?: throw IOException(str(R.string.api_attachment_origin_invalid, "Invalid channel origin."))
        val schemeAllowed = parsed.scheme == "https" || (allowHttpForTest && parsed.scheme == "http")
        if (!schemeAllowed || parsed.host.isBlank() ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.query != null || parsed.fragment != null
        ) {
            throw IOException(str(R.string.api_attachment_origin_invalid, "Invalid channel origin."))
        }
        val path = parsed.encodedPath
        if (path.isNotEmpty() && path != "/") {
            throw IOException(str(R.string.api_attachment_origin_invalid, "Invalid channel origin."))
        }
        return HttpUrl.Builder()
            .scheme(parsed.scheme)
            .host(parsed.host)
            .port(parsed.port)
            .build()
    }

    fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    fun requireAuthorizedOrigin(
        channelOrigin: String?,
        sessionOrigin: String,
        allowHttpForTest: Boolean = false,
    ): HttpUrl {
        val authorized = resolveOrigin(null, sessionOrigin, allowHttpForTest)
        val requested = resolveOrigin(channelOrigin, sessionOrigin, allowHttpForTest)
        if (!isSameOrigin(requested, authorized)) {
            throw IOException(str(R.string.api_attachment_origin_mismatch, "Channel origin does not match the signed-in server."))
        }
        return requested
    }

    fun tusEndpoint(origin: HttpUrl): HttpUrl =
        origin.newBuilder()
            .encodedPath("/api/files")
            .query(null)
            .fragment(null)
            .build()

    fun resolveTusLocation(endpoint: HttpUrl, rawLocation: String?): HttpUrl {
        val trimmed = rawLocation?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            throw IOException(str(R.string.api_attachment_no_location, "Server did not return an upload URL."))
        }
        val resolved = endpoint.resolve(trimmed)
            ?: throw IOException(str(R.string.api_attachment_invalid_location, "Invalid upload URL."))
        if (!isSameOrigin(resolved, endpoint) ||
            resolved.username.isNotEmpty() || resolved.password.isNotEmpty() ||
            resolved.query != null || resolved.fragment != null
        ) {
            throw IOException(str(R.string.api_attachment_invalid_location, "Invalid upload URL."))
        }
        val segments = resolved.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 3 ||
            segments[0] != "api" ||
            segments[1] != "files" ||
            segments.any { it == "." || it == ".." }
        ) {
            throw IOException(str(R.string.api_attachment_invalid_location, "Invalid upload URL."))
        }
        return resolved
    }

    fun sanitizeUploadFilename(rawName: String?): String {
        val cleaned = rawName.orEmpty()
            .replace(CONTROL_CHARS_REGEX, "")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .take(MAX_FILENAME_LENGTH)
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "attachment" else cleaned
    }

    fun sanitizeMimeType(rawMime: String?): String {
        val cleaned = rawMime.orEmpty()
            .replace(CONTROL_CHARS_REGEX, "")
            .trim()
            .substringBefore(';')
            .trim()
        return if (cleaned.contains('/') && !cleaned.any { it.isWhitespace() }) {
            cleaned
        } else {
            "application/octet-stream"
        }
    }

    fun encodeTusMetadata(filename: String, mimeType: String): String {
        val safeName = sanitizeUploadFilename(filename)
        val safeMime = sanitizeMimeType(mimeType)
        val encoder = Base64.getEncoder()
        val nameB64 = encoder.encodeToString(safeName.toByteArray(Charsets.UTF_8))
        val mimeB64 = encoder.encodeToString(safeMime.toByteArray(Charsets.UTF_8))
        return "filename $nameB64,filetype $mimeB64"
    }

    fun buildMessagePayloadJson(
        content: String,
        attachmentIds: List<String> = emptyList(),
        replyToId: String? = null,
    ): String {
        val trimmed = content.trim()
        val cleanIds = attachmentIds.map { it.trim() }.filter { it.isNotEmpty() }
        val cleanReplyToId = replyToId?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed.isEmpty() && cleanIds.isEmpty()) {
            throw IllegalArgumentException("Message content or attachments required")
        }
        return buildString {
            append("{\"content\":")
            appendJsonString(this, trimmed)
            if (cleanIds.isNotEmpty()) {
                append(",\"attachments\":[")
                cleanIds.forEachIndexed { idx, id ->
                    if (idx > 0) append(',')
                    appendJsonString(this, id)
                }
                append(']')
            }
            if (cleanReplyToId != null) {
                append(",\"replyToId\":")
                appendJsonString(this, cleanReplyToId)
            }
            append('}')
        }
    }

    suspend fun uploadStream(
        client: OkHttpClient,
        origin: HttpUrl,
        token: String,
        source: UploadSource,
        existingUploadUrl: String? = null,
        chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
        onUploadCreated: (String) -> Unit = {},
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): UploadedAttachment = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw TusUploadException(
                httpCode = 401,
                permanent = true,
                message = str(R.string.api_attachment_auth_required, "Authentication required."),
            )
        }
        if (source.sizeBytes < 0L) {
            throw TusUploadException(
                permanent = true,
                message = str(R.string.api_attachment_read_failed, "Could not read selected file."),
            )
        }

        val safeName = sanitizeUploadFilename(source.filename)
        val safeMime = sanitizeMimeType(source.mimeType)
        val endpoint = tusEndpoint(origin)
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        var uploadUrl: HttpUrl? = null
        var offset = 0L
        var finalBody = ""
        var completed = false

        try {
            // Attempt tus resume via HEAD when retrying a previously created upload URL
            val resumeCandidate = existingUploadUrl?.trim()?.takeIf { it.isNotEmpty() }?.toHttpUrlOrNull()
            if (resumeCandidate != null && isSameOrigin(resumeCandidate, endpoint)) {
                coroutineContext.ensureActive()
                val headReq = Request.Builder()
                    .url(resumeCandidate)
                    .header("Authorization", "Bearer $token")
                    .header("Tus-Resumable", TUS_VERSION)
                    .head()
                    .build()
                executeCancellable(noRedirectClient.newCall(headReq)).use { response ->
                    when {
                        response.isSuccessful -> {
                            val serverOffset = response.header("Upload-Offset")?.toLongOrNull()
                            val serverLength = response.header("Upload-Length")?.toLongOrNull()
                            if (serverOffset != null &&
                                serverOffset in 0L..source.sizeBytes &&
                                (serverLength == null || serverLength == source.sizeBytes)
                            ) {
                                uploadUrl = resumeCandidate
                                offset = serverOffset
                                onProgress(offset, source.sizeBytes)
                            }
                        }
                        response.code == 401 || response.code == 403 -> {
                            throw TusUploadException(
                                httpCode = response.code,
                                permanent = true,
                                message = extractUploadError(response.body?.string().orEmpty(), response.code),
                            )
                        }
                        // 404 / 410 / other stale state: fall through to create a fresh upload
                    }
                }
            }

            // Create a new tus upload session if we don't have a valid resumable URL
            if (uploadUrl == null) {
                coroutineContext.ensureActive()
                val createReq = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $token")
                    .header("Tus-Resumable", TUS_VERSION)
                    .header("Upload-Length", source.sizeBytes.toString())
                    .header("Upload-Metadata", encodeTusMetadata(safeName, safeMime))
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
                executeCancellable(noRedirectClient.newCall(createReq)).use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw TusUploadException(
                            httpCode = response.code,
                            permanent = isPermanentHttpFailure(response.code),
                            message = extractUploadError(text, response.code),
                        )
                    }
                    if (source.sizeBytes == 0L && text.isNotBlank()) {
                        parseUploadedAttachment(text, safeName, safeMime, 0L)?.let { created ->
                            completed = true
                            onProgress(0L, 0L)
                            return@withContext created
                        }
                    }
                    val target = resolveTusLocation(endpoint, response.header("Location"))
                    uploadUrl = target
                    offset = 0L
                    onUploadCreated(target.toString())
                    onProgress(0L, source.sizeBytes)
                }
            }

            val activeUrl = uploadUrl
                ?: throw TusUploadException(
                    permanent = true,
                    message = str(R.string.api_attachment_no_location, "Server did not return an upload URL."),
                )

            // Stream file content in fixed-size chunks without loading entire file into RAM
            val effectiveChunk = chunkSizeBytes.coerceAtLeast(1024)
            if (source.sizeBytes == 0L) {
                coroutineContext.ensureActive()
                val patchReq = Request.Builder()
                    .url(activeUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Tus-Resumable", TUS_VERSION)
                    .header("Upload-Offset", "0")
                    .patch(ByteArray(0).toRequestBody(OFFSET_OCTET_STREAM))
                    .build()
                executeCancellable(noRedirectClient.newCall(patchReq)).use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw TusUploadException(
                            httpCode = response.code,
                            permanent = isPermanentHttpFailure(response.code),
                            message = extractUploadError(text, response.code),
                        )
                    }
                    if (text.isNotBlank()) finalBody = text
                }
            } else {
                source.openStream().use { input ->
                    if (offset > 0L) {
                        skipExactly(input, offset)
                    }
                    val bufferSize = minOf(effectiveChunk.toLong(), source.sizeBytes).toInt().coerceAtLeast(1)
                    val buffer = ByteArray(bufferSize)
                    while (offset < source.sizeBytes) {
                        coroutineContext.ensureActive()
                        val remaining = source.sizeBytes - offset
                        val desired = minOf(buffer.size.toLong(), remaining).toInt()
                        val readBytes = readChunk(input, buffer, desired)
                        if (readBytes <= 0) {
                            throw TusUploadException(
                                permanent = true,
                                message = str(R.string.api_attachment_read_failed, "Could not read selected file."),
                            )
                        }
                        coroutineContext.ensureActive()
                        val patchReq = Request.Builder()
                            .url(activeUrl)
                            .header("Authorization", "Bearer $token")
                            .header("Tus-Resumable", TUS_VERSION)
                            .header("Upload-Offset", offset.toString())
                            .patch(buffer.toRequestBody(OFFSET_OCTET_STREAM, 0, readBytes))
                            .build()
                        executeCancellable(noRedirectClient.newCall(patchReq)).use { response ->
                            val text = response.body?.string().orEmpty()
                            if (!response.isSuccessful) {
                                throw TusUploadException(
                                    httpCode = response.code,
                                    permanent = isPermanentHttpFailure(response.code),
                                    message = extractUploadError(text, response.code),
                                )
                            }
                            val reported = response.header("Upload-Offset")?.toLongOrNull()
                            val expectedNext = offset + readBytes
                            val nextOffset = when {
                                reported == null -> expectedNext
                                reported == expectedNext -> reported
                                reported in (offset + 1L)..source.sizeBytes -> {
                                    throw TusUploadException(
                                        httpCode = 409,
                                        permanent = false,
                                        message = str(R.string.api_attachment_upload_failed_http, "Upload failed (HTTP 409).", 409),
                                    )
                                }
                                else -> throw TusUploadException(
                                    permanent = false,
                                    message = str(R.string.api_attachment_upload_invalid_response, "Invalid upload response."),
                                )
                            }
                            offset = nextOffset
                            if (text.isNotBlank()) finalBody = text
                            onProgress(offset, source.sizeBytes)
                        }
                    }
                }
            }

            val attachment = parseUploadedAttachment(finalBody, safeName, safeMime, source.sizeBytes)
                ?: throw TusUploadException(
                    permanent = true,
                    message = str(R.string.api_attachment_upload_invalid_response, "Invalid upload response."),
                )
            completed = true
            attachment
        } catch (ce: CancellationException) {
            val pendingUrl = uploadUrl
            if (!completed && pendingUrl != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteUploadInternal(noRedirectClient, pendingUrl, token)
                }
            }
            throw ce
        } catch (err: TusUploadException) {
            val pendingUrl = uploadUrl
            if (!completed && err.permanent && pendingUrl != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    deleteUploadInternal(noRedirectClient, pendingUrl, token)
                }
            }
            throw err
        }
    }

    suspend fun deleteUpload(
        client: OkHttpClient,
        uploadUrl: String,
        origin: HttpUrl,
        token: String,
    ) = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext
        val parsed = runCatching { resolveTusLocation(tusEndpoint(origin), uploadUrl) }.getOrNull()
            ?: return@withContext
        deleteUploadInternal(client, parsed, token)
    }

    private fun deleteUploadInternal(client: OkHttpClient, uploadUrl: HttpUrl, token: String) {
        runCatching {
            val deleteClient = client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(uploadUrl)
                .header("Authorization", "Bearer $token")
                .header("Tus-Resumable", TUS_VERSION)
                .delete()
                .build()
            deleteClient.newCall(req).execute().close()
        }
    }

    private suspend fun executeCancellable(call: Call): Response {
        val job = coroutineContext[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute()
        } catch (ioe: IOException) {
            coroutineContext.ensureActive()
            throw ioe
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun skipExactly(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(16 * 1024)
        while (remaining > 0L) {
            coroutineContext.ensureActive()
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read < 0) {
                    throw TusUploadException(
                        permanent = true,
                        message = str(R.string.api_attachment_read_failed, "Could not read selected file."),
                    )
                }
                remaining -= read
            }
        }
    }

    private suspend fun readChunk(input: InputStream, buffer: ByteArray, desired: Int): Int {
        var total = 0
        while (total < desired) {
            coroutineContext.ensureActive()
            val n = input.read(buffer, total, desired - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun isPermanentHttpFailure(code: Int): Boolean =
        code in 400..499 && code != 408 && code != 409 && code != 429

    internal fun parseUploadedAttachment(
        body: String,
        fallbackOriginalName: String,
        fallbackMimeType: String,
        fallbackSize: Long,
    ): UploadedAttachment? {
        val fields = parseFlatJsonObject(body) ?: return null
        val id = fields["id"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val filename = fields["filename"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return UploadedAttachment(
            id = id,
            filename = filename,
            originalName = fields["originalName"]?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackOriginalName,
            mimetype = fields["mimetype"]?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackMimeType,
            size = fields["size"]?.toLongOrNull()?.coerceAtLeast(0L) ?: fallbackSize.coerceAtLeast(0L),
        )
    }

    internal fun extractUploadError(body: String, code: Int): String {
        val fields = parseFlatJsonObject(body)
        val fromJson = fields?.get("error")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fields?.get("message")?.trim()?.takeIf { it.isNotEmpty() }
        if (!fromJson.isNullOrBlank()) return fromJson
        val trimmed = body.trim().takeIf { it.isNotEmpty() && !it.startsWith("<") && it.length <= 200 }
        return when (code) {
            401 -> str(R.string.api_attachment_auth_required, "Authentication required.")
            403 -> str(R.string.api_attachment_forbidden, "Upload not allowed.")
            413 -> str(R.string.api_upload_413, "File exceeds maximum upload size.")
            429 -> str(R.string.api_upload_429, "Too many upload requests.")
            else -> trimmed ?: str(R.string.api_attachment_upload_failed_http, "Upload failed (HTTP $code).", code)
        }
    }

    private fun appendJsonString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < 0x20) {
                    out.append("\\u")
                    out.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    /**
     * Minimal RFC 8259 top-level JSON object parser that runs in both Android and JVM unit tests
     * without relying on android.jar's stubbed org.json.JSONObject.
     */
    internal fun parseFlatJsonObject(raw: String): Map<String, String>? {
        val s = raw.trim()
        if (s.length < 2 || s[0] != '{') return null
        var i = 1
        val out = LinkedHashMap<String, String>()

        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\r' || s[i] == '\n')) i++
        }

        fun readString(): String? {
            if (i >= s.length || s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) return null
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) return null
                            val hex = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                            sb.append(hex.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        fun skipComposite(open: Char, close: Char): Boolean {
            if (i >= s.length || s[i] != open) return false
            var depth = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '"') {
                    if (readString() == null) return false
                    continue
                }
                if (c == open) depth++
                else if (c == close) {
                    depth--
                    i++
                    if (depth == 0) return true
                    continue
                }
                i++
            }
            return false
        }

        skipWs()
        if (i < s.length && s[i] == '}') return out
        while (i < s.length) {
            skipWs()
            val key = readString() ?: return null
            skipWs()
            if (i >= s.length || s[i] != ':') return null
            i++
            skipWs()
            if (i >= s.length) return null
            when (s[i]) {
                '"' -> {
                    val v = readString() ?: return null
                    out[key] = v
                }
                '{' -> if (!skipComposite('{', '}')) return null
                '[' -> if (!skipComposite('[', ']')) return null
                else -> {
                    val start = i
                    while (i < s.length && s[i] != ',' && s[i] != '}' &&
                        s[i] != ' ' && s[i] != '\t' && s[i] != '\r' && s[i] != '\n'
                    ) {
                        i++
                    }
                    val token = s.substring(start, i)
                    if (token.isEmpty()) return null
                    if (token != "null") out[key] = token
                }
            }
            skipWs()
            if (i >= s.length) return null
            when (s[i]) {
                ',' -> i++
                '}' -> return out
                else -> return null
            }
        }
        return null
    }
}
