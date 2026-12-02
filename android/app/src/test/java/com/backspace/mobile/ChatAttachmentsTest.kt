package com.backspace.mobile

import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.UploadedAttachment
import com.backspace.mobile.net.TusAttachmentUploader
import com.backspace.mobile.net.TusUploadException
import com.backspace.mobile.net.UploadSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ChatAttachmentsTest {

    private fun byteSource(
        bytes: ByteArray,
        filename: String = "report.pdf",
        mimeType: String = "application/pdf",
    ): UploadSource = object : UploadSource {
        override val filename: String = filename
        override val mimeType: String = mimeType
        override val sizeBytes: Long = bytes.size.toLong()
        override fun openStream(): InputStream = ByteArrayInputStream(bytes)
    }

    private class TestExchange(request: RecordedRequest) {
        val requestMethod = request.method
        val requestURI = URI.create(requireNotNull(request.path))
        val requestHeaders = request.headers
        val requestBody = request.body.inputStream()
        val responseHeaders = okhttp3.Headers.Builder()
        val responseBody = ByteArrayOutputStream()
        private var status = 500

        fun sendResponseHeaders(code: Int, length: Long) {
            status = code
            responseHeaders.set("Content-Length", length.coerceAtLeast(0).toString())
        }

        fun response(): MockResponse = MockResponse()
            .setResponseCode(status)
            .setHeaders(responseHeaders.build())
            .apply { if (responseBody.size() > 0) setBody(Buffer().write(responseBody.toByteArray())) }
    }

    private suspend fun withTestServer(
        handler: (TestExchange) -> Unit,
        block: suspend (baseUrl: String) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    TestExchange(request).apply(handler).response()
            }
            server.start()
            block(server.url("/").toString().trimEnd('/'))
        }
    }

    @Test
    fun channelItem_attachFilesPermissionRules() {
        val sendOnlyPerms = (1L shl ChannelItem.SEND).toString()
        val attachOnlyPerms = (1L shl ChannelItem.ATTACH_FILES).toString()
        val sendAndAttachPerms = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.ATTACH_FILES)).toString()

        val textSendOnly = ChannelItem(id = "c1", name = "general", type = "text", myPermissions = sendOnlyPerms)
        assertTrue(textSendOnly.can(ChannelItem.SEND))
        assertFalse(textSendOnly.can(ChannelItem.ATTACH_FILES))
        assertFalse(textSendOnly.canAttachFiles())

        val textAttachOnly = ChannelItem(id = "c2", name = "readonly", type = "text", myPermissions = attachOnlyPerms)
        assertFalse(textAttachOnly.can(ChannelItem.SEND))
        assertFalse(textAttachOnly.canAttachFiles())

        val textAllowed = ChannelItem(id = "c3", name = "files", type = "text", myPermissions = sendAndAttachPerms)
        assertTrue(textAllowed.canAttachFiles())

        val textAdmin = ChannelItem(id = "c4", name = "admin", type = "text", myPermissions = "1")
        assertTrue(textAdmin.canAttachFiles())

        val voiceSendOnly = ChannelItem(id = "v1", name = "voice", type = "voice", myPermissions = sendOnlyPerms)
        assertFalse(voiceSendOnly.canAttachFiles())

        val voiceAllowed = ChannelItem(id = "v2", name = "voice", type = "voice", myPermissions = sendAndAttachPerms)
        assertTrue(voiceAllowed.canAttachFiles())

        val dmAdmin = ChannelItem(id = "dm1", name = "Alice", type = "dm", myPermissions = "1")
        assertTrue(dmAdmin.canAttachFiles())

        val dmSendBitOnly = ChannelItem(id = "dm2", name = "Group", type = "dm", myPermissions = sendOnlyPerms)
        assertTrue(dmSendBitOnly.canAttachFiles())

        val dmReadOnly = ChannelItem(id = "dm3", name = "Deleted", type = "dm", myPermissions = "0")
        assertFalse(dmReadOnly.canAttachFiles())
    }

    @Test
    fun originResolutionAndValidation_enforcesHttpsAndSameOrigin() {
        val home = "https://backspace-public.tail613fc0.ts.net:8443"

        val resolvedDefault = TusAttachmentUploader.requireAuthorizedOrigin(null, home)
        assertEquals(home, resolvedDefault.toString().trimEnd('/'))

        val resolvedMatching = TusAttachmentUploader.requireAuthorizedOrigin("$home/", home)
        assertEquals(home, resolvedMatching.toString().trimEnd('/'))

        // Different host must be rejected so home Bearer token is never leaked to a foreign origin
        try {
            TusAttachmentUploader.requireAuthorizedOrigin("https://evil.example.com:8443", home)
            fail("Expected origin mismatch error")
        } catch (_: IOException) {
            // expected
        }

        // Different port must be rejected
        try {
            TusAttachmentUploader.requireAuthorizedOrigin("https://backspace-public.tail613fc0.ts.net:9443", home)
            fail("Expected port mismatch error")
        } catch (_: IOException) {
            // expected
        }

        // Insecure http, userinfo, and non-root origin paths must be rejected
        listOf(
            "http://backspace-public.tail613fc0.ts.net:8443",
            "https://user:pass@backspace-public.tail613fc0.ts.net:8443",
            "https://backspace-public.tail613fc0.ts.net:8443/prefix",
            "https://backspace-public.tail613fc0.ts.net:8443?x=1",
        ).forEach { bad ->
            try {
                TusAttachmentUploader.resolveOrigin(bad, home)
                fail("Expected invalid origin rejection for $bad")
            } catch (_: IOException) {
                // expected
            }
        }

        val endpoint = TusAttachmentUploader.tusEndpoint(resolvedDefault)
        assertEquals("$home/api/files", endpoint.toString())

        // Relative Location preserves host and custom port (#44)
        val relTarget = TusAttachmentUploader.resolveTusLocation(endpoint, "/api/files/upload_abc123")
        assertEquals("$home/api/files/upload_abc123", relTarget.toString())

        // Same-origin absolute Location is accepted
        val absTarget = TusAttachmentUploader.resolveTusLocation(endpoint, "$home/api/files/upload_xyz")
        assertEquals("$home/api/files/upload_xyz", absTarget.toString())

        // Cross-origin, traversal, and bare /api/files Locations are rejected
        listOf(
            "",
            "/api/files",
            "/api/files/",
            "/api/uploads/foo",
            "/api/files/../secret",
            "https://other.example.com/api/files/abc",
            "https://backspace-public.tail613fc0.ts.net/api/files/abc", // port mismatch (443 vs 8443)
        ).forEach { badLoc ->
            try {
                TusAttachmentUploader.resolveTusLocation(endpoint, badLoc)
                fail("Expected invalid Location rejection for '$badLoc'")
            } catch (_: IOException) {
                // expected
            }
        }
    }

    @Test
    fun tusMetadataEncoding_sanitizesAndRoundTripsUnicode() {
        val header = TusAttachmentUploader.encodeTusMetadata("../../docs/회의록_2026.pdf", "application/pdf; charset=utf-8")
        val pairs = header.split(',').associate { entry ->
            val parts = entry.trim().split(' ', limit = 2)
            parts[0] to String(Base64.getDecoder().decode(parts[1]), Charsets.UTF_8)
        }
        assertEquals("회의록_2026.pdf", pairs["filename"])
        assertEquals("application/pdf", pairs["filetype"])

        assertEquals("attachment", TusAttachmentUploader.sanitizeUploadFilename(".."))
        assertEquals("attachment", TusAttachmentUploader.sanitizeUploadFilename("   "))
        assertEquals("cclean.txt", TusAttachmentUploader.sanitizeUploadFilename("a/b\\c\r\nclean.txt"))
        assertEquals("application/octet-stream", TusAttachmentUploader.sanitizeMimeType("bad mime"))
    }

    @Test
    fun buildMessagePayloadJson_handlesTextOnlyAttachmentOnlyAndCombined() {
        val textOnly = TusAttachmentUploader.buildMessagePayloadJson("  hello \"world\"\nline2  ")
        assertEquals("""{"content":"hello \"world\"\nline2"}""", textOnly)

        val attachmentOnly = TusAttachmentUploader.buildMessagePayloadJson("   ", listOf("1001", "1002"))
        assertEquals("""{"content":"","attachments":["1001","1002"]}""", attachmentOnly)

        val combined = TusAttachmentUploader.buildMessagePayloadJson("look here", listOf(" 2001 "))
        assertEquals("""{"content":"look here","attachments":["2001"]}""", combined)

        try {
            TusAttachmentUploader.buildMessagePayloadJson("   ", emptyList())
            fail("Expected empty message rejection")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun draftPolicy_gatingPermissionsAndLifecycleTransitions() {
        val allowedChannel = ChannelItem(
            id = "c1",
            name = "general",
            type = "text",
            myPermissions = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.ATTACH_FILES)).toString(),
        )
        val noAttachChannel = ChannelItem(
            id = "c2",
            name = "text-only",
            type = "text",
            myPermissions = (1L shl ChannelItem.SEND).toString(),
        )
        val readyAttachment = DraftAttachment(
            localId = "d1",
            uriString = "content://doc/1",
            displayName = "photo.png",
            mimeType = "image/png",
            sizeBytes = 2048L,
            status = DraftAttachmentStatus.UPLOADED,
            uploadedBytes = 2048L,
            uploaded = UploadedAttachment("att-1", "att-1.png", "photo.png", "image/png", 2048L),
        )
        val uploadingAttachment = readyAttachment.copy(
            localId = "d2",
            status = DraftAttachmentStatus.UPLOADING,
            uploadedBytes = 1024L,
            uploaded = null,
        )
        val failedAttachment = readyAttachment.copy(
            localId = "d3",
            status = DraftAttachmentStatus.FAILED,
            uploaded = null,
            errorMessage = "Network error",
        )

        // Text-only allowed, blank blocked
        assertTrue(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "hi", emptyList(), sending = false))
        assertFalse(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "   ", emptyList(), sending = false))

        // Attachment-only allowed when uploaded
        assertTrue(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "", listOf(readyAttachment), sending = false))
        assertEquals(listOf("att-1"), ChatAttachmentDraftPolicy.readyAttachmentIds(listOf(readyAttachment)))

        // Blocked while uploading, failed, sending, or when ATTACH_FILES is missing
        assertFalse(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "hi", listOf(readyAttachment, uploadingAttachment), sending = false))
        assertFalse(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "hi", listOf(failedAttachment), sending = false))
        assertFalse(ChatAttachmentDraftPolicy.canSendMessage(allowedChannel, "", listOf(readyAttachment), sending = true))
        assertFalse(ChatAttachmentDraftPolicy.canSendMessage(noAttachChannel, "", listOf(readyAttachment), sending = false))
        assertFalse(
            ChatAttachmentDraftPolicy.canSendMessage(
                allowedChannel,
                "a".repeat(ChatAttachmentDraftPolicy.MAX_MESSAGE_LENGTH + 1),
                emptyList(),
                sending = false,
            ),
        )

        // Lifecycle transitions
        assertTrue(ChatAttachmentDraftPolicy.shouldResetDraftsOnOpen(allowedChannel, "t1", allowedChannel, "t2"))
        assertTrue(ChatAttachmentDraftPolicy.shouldResetDraftsOnOpen(allowedChannel, "t1", noAttachChannel, "t1"))
        assertTrue(
            ChatAttachmentDraftPolicy.shouldResetDraftsOnOpen(
                allowedChannel,
                "t1",
                allowedChannel.copy(origin = "https://other.example"),
                "t1",
            ),
        )
        assertFalse(ChatAttachmentDraftPolicy.shouldResetDraftsOnOpen(allowedChannel, "t1", allowedChannel, "t1"))

        assertTrue(
            ChatAttachmentDraftPolicy.shouldClearAttachmentsOnSync(
                allowedChannel,
                "t1",
                allowedChannel.copy(myPermissions = (1L shl ChannelItem.SEND).toString()),
                "t1",
            ),
        )
        assertFalse(ChatAttachmentDraftPolicy.shouldClearAttachmentsOnSync(allowedChannel, "t1", allowedChannel, "t1"))

        assertTrue(ChatAttachmentDraftPolicy.isAttachmentInvalidError("attachment_invalid"))
        assertTrue(ChatAttachmentDraftPolicy.isAttachmentInvalidError("attachment_not_owned"))
        assertFalse(ChatAttachmentDraftPolicy.isAttachmentInvalidError("rate_limited"))
        assertFalse(ChatAttachmentDraftPolicy.isAttachmentInvalidError(null))

        assertEquals(50, ChatAttachmentDraftPolicy.progressPercent(uploadingAttachment))
        assertEquals(100, ChatAttachmentDraftPolicy.progressPercent(readyAttachment))
        assertEquals("512 B", ChatAttachmentDraftPolicy.formatFileSize(512))
        assertEquals("1.5 KB", ChatAttachmentDraftPolicy.formatFileSize(1536))
        assertEquals("2.0 MB", ChatAttachmentDraftPolicy.formatFileSize(2L * 1024L * 1024L))
    }

    @Test
    fun tusUpload_multiChunkStreaming_headersLocationAndFinalAttachment() = runBlocking {
        val payload = ByteArray(3500) { idx -> (idx % 251).toByte() }
        val received = ByteArrayOutputStream()
        val patchOffsets = mutableListOf<Long>()
        val createdMetadata = AtomicReference<String>()
        val authSeen = AtomicBoolean(true)

        withTestServer({ ex ->
            if (ex.requestHeaders.get("Authorization") != "Bearer tok-123" ||
                ex.requestHeaders.get("Tus-Resumable") != "1.0.0"
            ) {
                authSeen.set(false)
                ex.sendResponseHeaders(401, -1)
                return@withTestServer
            }
            when {
                ex.requestMethod == "POST" && ex.requestURI.path == "/api/files" -> {
                    createdMetadata.set(ex.requestHeaders.get("Upload-Metadata"))
                    assertEquals(payload.size.toString(), ex.requestHeaders.get("Upload-Length"))
                    ex.responseHeaders.add("Location", "/api/files/up-multi-1")
                    ex.responseHeaders.add("Tus-Resumable", "1.0.0")
                    ex.sendResponseHeaders(201, -1)
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path == "/api/files/up-multi-1" -> {
                    assertEquals("application/offset+octet-stream", ex.requestHeaders.get("Content-Type"))
                    val off = requireNotNull(ex.requestHeaders.get("Upload-Offset")).toLong()
                    patchOffsets.add(off)
                    val chunk = ex.requestBody.readBytes()
                    received.write(chunk)
                    val newOff = off + chunk.size
                    ex.responseHeaders.add("Upload-Offset", newOff.toString())
                    ex.responseHeaders.add("Tus-Resumable", "1.0.0")
                    if (newOff >= payload.size) {
                        val resp = """{"id":"att-99","filename":"att-99.bin","originalName":"문서.bin","mimetype":"application/octet-stream","size":${payload.size}}"""
                            .toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.write(resp)
                    } else {
                        ex.sendResponseHeaders(204, -1)
                    }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val progressPoints = mutableListOf<Long>()
            val createdUrl = AtomicReference<String>()
            val result = TusAttachmentUploader.uploadStream(
                client = OkHttpClient(),
                origin = TusAttachmentUploader.resolveOrigin(null, baseUrl, allowHttpForTest = true),
                token = "tok-123",
                source = byteSource(payload, filename = "문서.bin", mimeType = "application/octet-stream"),
                chunkSizeBytes = 1024,
                onUploadCreated = { createdUrl.set(it) },
                onProgress = { loaded, _ -> progressPoints.add(loaded) },
            )
            assertTrue(authSeen.get())
            assertEquals("$baseUrl/api/files/up-multi-1", createdUrl.get())
            assertNotNull(createdMetadata.get())
            assertEquals(listOf(0L, 1024L, 2048L, 3072L), patchOffsets)
            assertArrayEquals(payload, received.toByteArray())
            assertEquals(payload.size.toLong(), progressPoints.last())
            assertEquals("att-99", result.id)
            assertEquals("att-99.bin", result.filename)
            assertEquals("문서.bin", result.originalName)
            assertEquals(payload.size.toLong(), result.size)
        }
    }

    @Test
    fun tusUpload_zeroByteFile_completesCleanly() = runBlocking {
        withTestServer({ ex ->
            if (ex.requestMethod == "POST" && ex.requestURI.path == "/api/files") {
                assertEquals("0", ex.requestHeaders.get("Upload-Length"))
                val resp = """{"id":"att-zero","filename":"att-zero.txt","originalName":"empty.txt","mimetype":"text/plain","size":0}"""
                    .toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.responseHeaders.add("Location", "/api/files/up-zero")
                ex.sendResponseHeaders(201, resp.size.toLong())
                ex.responseBody.write(resp)
            } else {
                ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val result = TusAttachmentUploader.uploadStream(
                client = OkHttpClient(),
                origin = TusAttachmentUploader.resolveOrigin(null, baseUrl, allowHttpForTest = true),
                token = "tok-zero",
                source = byteSource(ByteArray(0), filename = "empty.txt", mimeType = "text/plain"),
            )
            assertEquals("att-zero", result.id)
            assertEquals(0L, result.size)
        }
    }

    @Test
    fun tusUpload_retryResumesViaHeadAndFallsBackWhenExpired() = runBlocking {
        val payload = ByteArray(2500) { idx -> (idx * 7 % 256).toByte() }
        val stored = ByteArrayOutputStream()
        val failSecondPatch = AtomicBoolean(true)
        val postCount = AtomicInteger(0)
        val headCount = AtomicInteger(0)

        withTestServer({ ex ->
            when {
                ex.requestMethod == "POST" && ex.requestURI.path == "/api/files" -> {
                    val n = postCount.incrementAndGet()
                    stored.reset()
                    ex.responseHeaders.add("Location", "/api/files/up-resume-$n")
                    ex.sendResponseHeaders(201, -1)
                }
                ex.requestMethod == "HEAD" && ex.requestURI.path == "/api/files/up-resume-1" -> {
                    headCount.incrementAndGet()
                    ex.responseHeaders.add("Upload-Offset", stored.size().toString())
                    ex.responseHeaders.add("Upload-Length", payload.size.toString())
                    ex.sendResponseHeaders(200, -1)
                }
                ex.requestMethod == "HEAD" && ex.requestURI.path == "/api/files/up-expired" -> {
                    headCount.incrementAndGet()
                    ex.sendResponseHeaders(404, -1)
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path.startsWith("/api/files/up-resume-") -> {
                    val off = requireNotNull(ex.requestHeaders.get("Upload-Offset")).toLong()
                    val chunk = ex.requestBody.readBytes()
                    if (off == 1024L && failSecondPatch.compareAndSet(true, false)) {
                        val err = """{"error":"Temporary upstream failure"}""".toByteArray(Charsets.UTF_8)
                        ex.sendResponseHeaders(500, err.size.toLong())
                        ex.responseBody.write(err)
                        return@withTestServer
                    }
                    assertEquals(stored.size().toLong(), off)
                    stored.write(chunk)
                    val newOff = stored.size().toLong()
                    ex.responseHeaders.add("Upload-Offset", newOff.toString())
                    if (newOff >= payload.size) {
                        val resp = """{"id":"att-resumed","filename":"att-resumed.bin","originalName":"resume.bin","mimetype":"application/octet-stream","size":${payload.size}}"""
                            .toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(200, resp.size.toLong())
                        ex.responseBody.write(resp)
                    } else {
                        ex.sendResponseHeaders(204, -1)
                    }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val origin = TusAttachmentUploader.resolveOrigin(null, baseUrl, allowHttpForTest = true)
            val createdUrl = AtomicReference<String>()

            // First attempt fails on 2nd chunk with retryable 500
            try {
                TusAttachmentUploader.uploadStream(
                    client = OkHttpClient(),
                    origin = origin,
                    token = "tok-resume",
                    source = byteSource(payload, filename = "resume.bin", mimeType = "application/octet-stream"),
                    chunkSizeBytes = 1024,
                    onUploadCreated = { createdUrl.set(it) },
                )
                fail("Expected transient failure on 2nd chunk")
            } catch (err: TusUploadException) {
                assertEquals(500, err.httpCode)
                assertFalse(err.permanent)
            }
            assertEquals("$baseUrl/api/files/up-resume-1", createdUrl.get())
            assertEquals(1024, stored.size())

            // Retry with existingUploadUrl resumes via HEAD without creating a new POST
            val resumed = TusAttachmentUploader.uploadStream(
                client = OkHttpClient(),
                origin = origin,
                token = "tok-resume",
                source = byteSource(payload, filename = "resume.bin", mimeType = "application/octet-stream"),
                existingUploadUrl = createdUrl.get(),
                chunkSizeBytes = 1024,
            )
            assertEquals(1, postCount.get())
            assertEquals(1, headCount.get())
            assertEquals("att-resumed", resumed.id)
            assertArrayEquals(payload, stored.toByteArray())

            // Stale upload URL returning 404 on HEAD falls back to fresh POST
            val recreated = TusAttachmentUploader.uploadStream(
                client = OkHttpClient(),
                origin = origin,
                token = "tok-resume",
                source = byteSource(payload, filename = "resume.bin", mimeType = "application/octet-stream"),
                existingUploadUrl = "$baseUrl/api/files/up-expired",
                chunkSizeBytes = 1024,
            )
            assertEquals(2, postCount.get())
            assertEquals(2, headCount.get())
            assertEquals("att-resumed", recreated.id)
            assertArrayEquals(payload, stored.toByteArray())
        }
    }

    @Test
    fun tusUpload_cancellationAbortsAndDeletesServerSession() = runBlocking {
        val payload = ByteArray(2048) { 42 }
        val patchEntered = CountDownLatch(1)
        val deleteReceived = CountDownLatch(1)
        val deleteAuthOk = AtomicBoolean(false)

        withTestServer({ ex ->
            when {
                ex.requestMethod == "POST" && ex.requestURI.path == "/api/files" -> {
                    ex.responseHeaders.add("Location", "/api/files/up-cancel-1")
                    ex.sendResponseHeaders(201, -1)
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path == "/api/files/up-cancel-1" -> {
                    ex.requestBody.readBytes()
                    patchEntered.countDown()
                    // Hold response open until cancelled or timeout
                    deleteReceived.await(3, TimeUnit.SECONDS)
                    runCatching { ex.sendResponseHeaders(204, -1) }
                }
                ex.requestMethod == "DELETE" && ex.requestURI.path == "/api/files/up-cancel-1" -> {
                    deleteAuthOk.set(
                        ex.requestHeaders.get("Authorization") == "Bearer tok-cancel" &&
                            ex.requestHeaders.get("Tus-Resumable") == "1.0.0",
                    )
                    ex.sendResponseHeaders(204, -1)
                    deleteReceived.countDown()
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val origin = TusAttachmentUploader.resolveOrigin(null, baseUrl, allowHttpForTest = true)
            val cancelledFlag = CompletableDeferred<Boolean>()
            val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    TusAttachmentUploader.uploadStream(
                        client = OkHttpClient(),
                        origin = origin,
                        token = "tok-cancel",
                        source = byteSource(payload, filename = "cancel.bin", mimeType = "application/octet-stream"),
                        chunkSizeBytes = 1024,
                    )
                    cancelledFlag.complete(false)
                } catch (_: CancellationException) {
                    cancelledFlag.complete(true)
                }
            }
            assertTrue("PATCH should start promptly", patchEntered.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertTrue(cancelledFlag.await())
            assertTrue("Server should receive tus DELETE cleanup on cancel", deleteReceived.await(5, TimeUnit.SECONDS))
            assertTrue(deleteAuthOk.get())
        }
    }

    @Test
    fun tusUpload_rejects413AndForeignLocation() = runBlocking {
        val mode = AtomicReference("413")
        withTestServer({ ex ->
            if (ex.requestMethod == "POST" && ex.requestURI.path == "/api/files") {
                if (mode.get() == "413") {
                    val body = "File too large".toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(413, body.size.toLong())
                    ex.responseBody.write(body)
                } else {
                    ex.responseHeaders.add("Location", "https://evil.example/api/files/hijack")
                    ex.sendResponseHeaders(201, -1)
                }
            } else {
                ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val origin = TusAttachmentUploader.resolveOrigin(null, baseUrl, allowHttpForTest = true)

            try {
                TusAttachmentUploader.uploadStream(
                    client = OkHttpClient(),
                    origin = origin,
                    token = "tok-1",
                    source = byteSource(ByteArray(16), filename = "huge.bin"),
                )
                fail("Expected 413 failure")
            } catch (err: TusUploadException) {
                assertEquals(413, err.httpCode)
                assertTrue(err.permanent)
            }

            mode.set("foreign")
            try {
                TusAttachmentUploader.uploadStream(
                    client = OkHttpClient(),
                    origin = origin,
                    token = "tok-1",
                    source = byteSource(ByteArray(16), filename = "ok.bin"),
                )
                fail("Expected foreign Location rejection")
            } catch (_: IOException) {
                // expected
            }
        }
    }
}
