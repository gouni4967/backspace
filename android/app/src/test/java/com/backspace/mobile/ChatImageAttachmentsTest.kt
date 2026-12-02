package com.backspace.mobile

import com.backspace.mobile.data.ChatAttachment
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ChatImageAttachmentsTest {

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
    fun supportedImageDetection_handlesExistingNewApiLevelsAndFallbacks() {
        // Supported raster image mimetypes
        listOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif", "image/bmp", "image/x-ms-bmp")
            .forEach { mime ->
                val att = ChatAttachment(filename = "a.bin", originalName = "photo", mimetype = mime)
                assertTrue("Expected supported for $mime", ChatImageAttachments.isSupportedImageAttachment(att, sdkInt = 26))
            }

        // Parameterized mimetype header
        assertTrue(
            ChatImageAttachments.isSupportedImageAttachment(
                ChatAttachment(filename = "a.jpg", originalName = "a.jpg", mimetype = "image/jpeg; charset=binary"),
                sdkInt = 26,
            ),
        )

        // API-gated HEIF/AVIF
        val heic = ChatAttachment(filename = "p.heic", originalName = "p.heic", mimetype = "image/heic")
        assertFalse(ChatImageAttachments.isSupportedImageAttachment(heic, sdkInt = 27))
        assertTrue(ChatImageAttachments.isSupportedImageAttachment(heic, sdkInt = 28))

        val avif = ChatAttachment(filename = "p.avif", originalName = "p.avif", mimetype = "image/avif")
        assertFalse(ChatImageAttachments.isSupportedImageAttachment(avif, sdkInt = 30))
        assertTrue(ChatImageAttachments.isSupportedImageAttachment(avif, sdkInt = 31))

        // Legacy/existing messages with missing or generic mimetype fall back to extension
        assertTrue(
            ChatImageAttachments.isSupportedImageAttachment(
                ChatAttachment(filename = "legacy123.png", originalName = "screenshot.PNG", mimetype = null),
                sdkInt = 26,
            ),
        )
        assertTrue(
            ChatImageAttachments.isSupportedImageAttachment(
                ChatAttachment(filename = "legacy.webp", originalName = "img", mimetype = "application/octet-stream"),
                sdkInt = 26,
            ),
        )

        // Unsupported image formats & non-image files (including videos with thumbnailFilename) must fall back
        listOf(
            ChatAttachment(filename = "logo.svg", originalName = "logo.svg", mimetype = "image/svg+xml"),
            ChatAttachment(filename = "logo.svg", originalName = "logo.svg", mimetype = null),
            ChatAttachment(filename = "scan.tiff", originalName = "scan.tiff", mimetype = "image/tiff"),
            ChatAttachment(filename = "fav.ico", originalName = "fav.ico", mimetype = "image/x-icon"),
            ChatAttachment(filename = "doc.pdf", originalName = "doc.pdf", mimetype = "application/pdf"),
            ChatAttachment(
                filename = "clip.mp4",
                originalName = "clip.mp4",
                mimetype = "video/mp4",
                thumbnailFilename = "thumb_clip.webp",
            ),
            ChatAttachment(filename = "fake.png", originalName = "fake.png", mimetype = "application/pdf"),
        ).forEach { att ->
            assertFalse("Expected fallback for ${att.originalName} (${att.mimetype})", ChatImageAttachments.isSupportedImageAttachment(att, sdkInt = 35))
        }
    }

    @Test
    fun photoPickerValidation_andMimeInference() {
        assertTrue(ChatImageAttachments.isPickedImageFile("image/jpeg", "IMG_001.jpg"))
        assertTrue(ChatImageAttachments.isPickedImageFile("image/heic", "IMG_002.heic"))
        assertTrue(ChatImageAttachments.isPickedImageFile("application/octet-stream", "photo.webp"))
        assertTrue(ChatImageAttachments.isPickedImageFile(null, "capture.PNG"))

        assertFalse(ChatImageAttachments.isPickedImageFile("video/mp4", "movie.mp4"))
        assertFalse(ChatImageAttachments.isPickedImageFile("application/pdf", "report.pdf"))
        assertFalse(ChatImageAttachments.isPickedImageFile("application/octet-stream", "archive.zip"))

        assertEquals("image/jpeg", ChatImageAttachments.inferImageMimeTypeFromName("vacation.JPG"))
        assertEquals("image/png", ChatImageAttachments.inferImageMimeTypeFromName("shot.png"))
        assertEquals("image/webp", ChatImageAttachments.inferImageMimeTypeFromName("sticker.webp"))
        assertNull(ChatImageAttachments.inferImageMimeTypeFromName("notes.txt"))
    }

    @Test
    fun urlResolution_enforcesTrustedOriginAuthAndRejectsUnsafePaths() {
        val home = "https://backspace-public.tail613fc0.ts.net:8443"

        // Same-origin bare filename -> trusted auth enabled
        val bare = ChatImageAttachments.resolveAttachmentUrl("abc123.webp", channelOrigin = null, trustedSessionOrigin = home)
        assertNotNull(bare)
        assertEquals("$home/api/uploads/abc123.webp", bare!!.url.toString())
        assertTrue(bare.sendAuth)

        // Same-origin root-relative path -> trusted auth enabled
        val relative = ChatImageAttachments.resolveAttachmentUrl("/api/uploads/abc123.png", channelOrigin = home, trustedSessionOrigin = home)
        assertNotNull(relative)
        assertEquals("$home/api/uploads/abc123.png", relative!!.url.toString())
        assertTrue(relative.sendAuth)

        // Same-origin absolute URL (case-insensitive host) -> trusted auth enabled
        val absoluteLocal = ChatImageAttachments.resolveAttachmentUrl(
            "https://BACKSPACE-PUBLIC.tail613fc0.ts.net:8443/api/uploads/img.jpg",
            channelOrigin = null,
            trustedSessionOrigin = home,
        )
        assertNotNull(absoluteLocal)
        assertTrue(absoluteLocal!!.sendAuth)

        // Cross-origin federated HTTPS attachment -> allowed to load, NEVER sends auth token
        val remoteHost = ChatImageAttachments.resolveAttachmentUrl(
            "https://remote.example.org/api/uploads/fed_1.jpg",
            channelOrigin = null,
            trustedSessionOrigin = home,
        )
        assertNotNull(remoteHost)
        assertEquals("https://remote.example.org/api/uploads/fed_1.jpg", remoteHost!!.url.toString())
        assertFalse(remoteHost.sendAuth)

        // Same host with different port -> cross-origin, NEVER sends auth token
        val differentPort = ChatImageAttachments.resolveAttachmentUrl(
            "https://backspace-public.tail613fc0.ts.net:9443/api/uploads/other.png",
            channelOrigin = null,
            trustedSessionOrigin = home,
        )
        assertNotNull(differentPort)
        assertFalse(differentPort!!.sendAuth)

        // Remote channelOrigin with bare filename -> resolves to remote channelOrigin with sendAuth=false
        val remoteChannelBare = ChatImageAttachments.resolveAttachmentUrl(
            "pic.png",
            channelOrigin = "https://federated.example",
            trustedSessionOrigin = home,
        )
        assertNotNull(remoteChannelBare)
        assertEquals("https://federated.example/api/uploads/pic.png", remoteChannelBare!!.url.toString())
        assertFalse(remoteChannelBare.sendAuth)

        // Unsafe / invalid URLs and traversal attempts must all be rejected
        listOf(
            "",
            "   ",
            "../secret.png",
            "foo/bar.png",
            "foo\\bar.png",
            "%2e%2e/secret.png",
            "a.png?token=1",
            "a.png#frag",
            "//evil.example/api/uploads/a.png",
            "http://backspace-public.tail613fc0.ts.net:8443/api/uploads/a.png",
            "https://user:pass@backspace-public.tail613fc0.ts.net:8443/api/uploads/a.png",
            "https://evil.example/not-uploads/a.png",
            "/api/users/@me",
            "/api/uploads/",
            "/api/uploads/sub/a.png",
            "/api/uploads/../secret.png",
        ).forEach { bad ->
            assertNull("Expected rejection for '$bad'", ChatImageAttachments.resolveAttachmentUrl(bad, null, home))
        }

        // Malformed channelOrigin must fail rather than silently falling back to trusted home origin
        assertNull(
            ChatImageAttachments.resolveAttachmentUrl(
                "photo.png",
                channelOrigin = "http://insecure.example",
                trustedSessionOrigin = home,
            ),
        )
    }

    @Test
    fun thumbnailCandidates_preferServerThumbnailAndFallbackToOriginal() {
        val home = "https://backspace-public.tail613fc0.ts.net:8443"

        val withThumb = ChatAttachment(
            filename = "full_1.jpg",
            originalName = "cat.jpg",
            mimetype = "image/jpeg",
            thumbnailFilename = "thumb_1.webp",
        )
        val candidates = ChatImageAttachments.thumbnailCandidateUrls(withThumb, null, home)
        assertEquals(2, candidates.size)
        assertEquals("$home/api/uploads/thumb_1.webp", candidates[0].url.toString())
        assertEquals("$home/api/uploads/full_1.jpg", candidates[1].url.toString())
        assertEquals("$home/api/uploads/full_1.jpg", ChatImageAttachments.fullImageUrl(withThumb, null, home)?.url.toString())

        // Legacy image without thumbnailFilename uses filename directly
        val withoutThumb = ChatAttachment(
            filename = "old_img.png",
            originalName = "old_img.png",
            mimetype = "image/png",
            thumbnailFilename = null,
        )
        val legacyCandidates = ChatImageAttachments.thumbnailCandidateUrls(withoutThumb, null, home)
        assertEquals(1, legacyCandidates.size)
        assertEquals("$home/api/uploads/old_img.png", legacyCandidates[0].url.toString())
    }

    @Test
    fun thumbnailBoundsAndSampleSize_keepDisplayAndDecodingBounded() {
        // Landscape 16:9 image scales proportionally within 720x660
        val landscape = ChatImageAttachments.computeThumbnailBounds(
            intrinsicWidth = 1920,
            intrinsicHeight = 1080,
            maxWidthPx = 720,
            maxHeightPx = 660,
            minWidthPx = 288,
            minHeightPx = 192,
            defaultWidthPx = 640,
            defaultHeightPx = 450,
        )
        assertEquals(720, landscape.widthPx)
        assertEquals(405, landscape.heightPx)

        // Portrait 9:16 image fits maxHeightPx
        val portrait = ChatImageAttachments.computeThumbnailBounds(
            intrinsicWidth = 1080,
            intrinsicHeight = 1920,
            maxWidthPx = 720,
            maxHeightPx = 660,
            minWidthPx = 288,
            minHeightPx = 192,
            defaultWidthPx = 640,
            defaultHeightPx = 450,
        )
        assertEquals(371, portrait.widthPx)
        assertEquals(660, portrait.heightPx)

        // Missing metadata uses bounded defaults
        val missing = ChatImageAttachments.computeThumbnailBounds(
            intrinsicWidth = null,
            intrinsicHeight = null,
            maxWidthPx = 720,
            maxHeightPx = 660,
            minWidthPx = 288,
            minHeightPx = 192,
            defaultWidthPx = 640,
            defaultHeightPx = 450,
        )
        assertEquals(640, missing.widthPx)
        assertEquals(450, missing.heightPx)

        // Bounded decode inSampleSize
        assertEquals(1, ChatImageAttachments.computeDecodeInSampleSize(800, 600, maxDimensionPx = 960))
        assertEquals(2, ChatImageAttachments.computeDecodeInSampleSize(1920, 1080, maxDimensionPx = 960))
        assertEquals(8, ChatImageAttachments.computeDecodeInSampleSize(4032, 3024, maxDimensionPx = 960))
        assertEquals(2, ChatImageAttachments.computeDecodeInSampleSize(4032, 3024, maxDimensionPx = 2048))

        // Invalid & decompression-bomb dimensions rejected
        assertNull(ChatImageAttachments.computeDecodeInSampleSize(0, 100, 960))
        assertNull(ChatImageAttachments.computeDecodeInSampleSize(-10, 100, 960))
        assertNull(ChatImageAttachments.computeDecodeInSampleSize(20_000, 20_000, 960))
        assertNull(ChatImageAttachments.computeDecodeInSampleSize(12_000, 12_000, 960))
    }

    @Test
    fun popupAboveAnchor_positionsAboveAndClampsToWindowBounds() {
        val normalLtr = ChatImageAttachments.computePopupAboveAnchor(
            anchorX = 30,
            anchorY = 1800,
            anchorWidth = 132,
            popupWidth = 360,
            popupHeight = 280,
            windowWidth = 1080,
            gapPx = 18,
            marginPx = 24,
            isRtl = false,
        )
        assertEquals(30, normalLtr.x)
        assertEquals(1502, normalLtr.y)

        val rtlClamped = ChatImageAttachments.computePopupAboveAnchor(
            anchorX = 920,
            anchorY = 1800,
            anchorWidth = 132,
            popupWidth = 360,
            popupHeight = 280,
            windowWidth = 1080,
            gapPx = 18,
            marginPx = 24,
            isRtl = true,
        )
        assertEquals(692, rtlClamped.x)
        assertEquals(1502, rtlClamped.y)

        val topClamped = ChatImageAttachments.computePopupAboveAnchor(
            anchorX = 0,
            anchorY = 100,
            anchorWidth = 120,
            popupWidth = 360,
            popupHeight = 280,
            windowWidth = 1080,
            gapPx = 18,
            marginPx = 24,
            isRtl = false,
        )
        assertEquals(24, topClamped.x)
        assertEquals(24, topClamped.y)
    }

    @Test
    fun fetchBoundedImageBytes_authCrossOriginRedirectSizeCapAndCancellation() = runBlocking {
        val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val seenAuth = AtomicReference<String?>(null)
        val slowEntered = CountDownLatch(1)
        val slowRelease = CountDownLatch(1)

        withTestServer({ ex ->
            seenAuth.set(ex.requestHeaders.get("Authorization"))
            when (ex.requestURI.path) {
                "/api/uploads/trusted.png" -> {
                    ex.responseHeaders.add("Content-Type", "image/png")
                    ex.sendResponseHeaders(200, samplePng.size.toLong())
                    ex.responseBody.write(samplePng)
                }
                "/api/uploads/redirect.png" -> {
                    ex.responseHeaders.add("Location", "https://evil.example/api/uploads/steal.png")
                    ex.sendResponseHeaders(302, -1)
                }
                "/api/uploads/svg.svg" -> {
                    val body = "<svg/>".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "image/svg+xml")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.write(body)
                }
                "/api/uploads/huge.png" -> {
                    val huge = ByteArray(4096) { 7 }
                    ex.responseHeaders.add("Content-Type", "image/png")
                    ex.sendResponseHeaders(200, huge.size.toLong())
                    ex.responseBody.write(huge)
                }
                "/api/uploads/slow.png" -> {
                    ex.responseHeaders.add("Content-Type", "image/png")
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.write(samplePng)
                    ex.responseBody.flush()
                    slowEntered.countDown()
                    slowRelease.await(3, TimeUnit.SECONDS)
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }) { baseUrl ->
            val client = OkHttpClient()

            // 1. Trusted same origin sends Bearer token
            val trustedTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "trusted.png",
                channelOrigin = null,
                trustedSessionOrigin = baseUrl,
                allowHttpForTest = true,
            )!!
            assertTrue(trustedTarget.sendAuth)
            val trustedBytes = ChatImageAttachments.fetchBoundedImageBytes(
                client = client,
                target = trustedTarget,
                authToken = "secret-tok",
                maxBytes = 1024,
            )
            assertArrayEquals(samplePng, trustedBytes)
            assertEquals("Bearer secret-tok", seenAuth.get())

            // 2. Cross-origin request MUST NOT send Authorization header
            seenAuth.set("sentinel")
            val crossOriginTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "$baseUrl/api/uploads/trusted.png",
                channelOrigin = null,
                trustedSessionOrigin = "https://other-home.example",
                allowHttpForTest = true,
            )!!
            assertFalse(crossOriginTarget.sendAuth)
            val remoteBytes = ChatImageAttachments.fetchBoundedImageBytes(
                client = client,
                target = crossOriginTarget,
                authToken = "secret-tok",
                maxBytes = 1024,
            )
            assertArrayEquals(samplePng, remoteBytes)
            assertNull("Cross-origin image request must never send Authorization", seenAuth.get())

            // 3. Redirect from trusted origin is NOT followed (prevents token leakage)
            val redirectTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "redirect.png",
                channelOrigin = null,
                trustedSessionOrigin = baseUrl,
                allowHttpForTest = true,
            )!!
            assertNull(
                ChatImageAttachments.fetchBoundedImageBytes(
                    client = client,
                    target = redirectTarget,
                    authToken = "secret-tok",
                    maxBytes = 1024,
                ),
            )

            // 4. SVG response is rejected
            val svgTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "svg.svg",
                channelOrigin = null,
                trustedSessionOrigin = baseUrl,
                allowHttpForTest = true,
            )!!
            assertNull(
                ChatImageAttachments.fetchBoundedImageBytes(
                    client = client,
                    target = svgTarget,
                    authToken = "secret-tok",
                    maxBytes = 1024,
                ),
            )

            // 5. Oversized image exceeding maxBytes is rejected
            val hugeTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "huge.png",
                channelOrigin = null,
                trustedSessionOrigin = baseUrl,
                allowHttpForTest = true,
            )!!
            assertNull(
                ChatImageAttachments.fetchBoundedImageBytes(
                    client = client,
                    target = hugeTarget,
                    authToken = "secret-tok",
                    maxBytes = 1024,
                ),
            )

            // 6. Coroutine cancellation aborts in-flight image fetch promptly
            val slowTarget = ChatImageAttachments.resolveAttachmentUrl(
                rawRef = "slow.png",
                channelOrigin = null,
                trustedSessionOrigin = baseUrl,
                allowHttpForTest = true,
            )!!
            val cancelled = CompletableDeferred<Boolean>()
            val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    ChatImageAttachments.fetchBoundedImageBytes(
                        client = client,
                        target = slowTarget,
                        authToken = "secret-tok",
                        maxBytes = 64 * 1024,
                    )
                    cancelled.complete(false)
                } catch (_: CancellationException) {
                    cancelled.complete(true)
                }
            }
            assertTrue("Slow image fetch should start promptly", slowEntered.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            slowRelease.countDown()
            assertTrue("Expected CancellationException on cancel", cancelled.await())
        }
    }
}
