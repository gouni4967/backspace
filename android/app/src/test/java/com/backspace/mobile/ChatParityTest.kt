package com.backspace.mobile

import com.backspace.mobile.data.ChannelItem
import com.backspace.mobile.data.MessageItem
import com.backspace.mobile.data.MessageReaction
import com.backspace.mobile.data.MessageReplyRef
import com.backspace.mobile.net.ApiHttpException
import com.backspace.mobile.net.ChatParityProtocol
import com.backspace.mobile.net.TusAttachmentUploader
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

class ChatParityTest {

    private class TestExchange(request: RecordedRequest) {
        val requestMethod = request.method
        val requestURI = URI.create(requireNotNull(request.path))
        val requestHeaders = request.headers
        val requestBody = request.body.readUtf8()
        val responseHeaders = okhttp3.Headers.Builder()
        val responseBody = ByteArrayOutputStream()
        private var status = 500

        fun respondJson(code: Int, json: String) {
            val bytes = json.toByteArray(Charsets.UTF_8)
            status = code
            responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            responseHeaders.set("Content-Length", bytes.size.toString())
            responseBody.write(bytes)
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
    fun permissionsMatrix_coversTextVoiceDmGroupDmAndAdminRules() {
        val sendAndHistory = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.HISTORY)).toString()
        val modPerms = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.HISTORY) or (1L shl ChannelItem.MANAGE_MESSAGES)).toString()
        val voiceFull = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.HISTORY) or (1L shl ChannelItem.ADD_REACTIONS)).toString()
        val voiceNoHistory = ((1L shl ChannelItem.SEND) or (1L shl ChannelItem.ADD_REACTIONS)).toString()

        val textMember = ChannelItem(id = "c1", name = "general", type = "text", myPermissions = sendAndHistory)
        val textMod = ChannelItem(id = "c2", name = "mod", type = "text", myPermissions = modPerms)
        val textAdmin = ChannelItem(id = "c3", name = "admin", type = "text", myPermissions = "1")
        val voiceChannel = ChannelItem(id = "v1", name = "lounge", type = "voice", myPermissions = voiceFull)
        val voiceNoHistChannel = ChannelItem(id = "v2", name = "live", type = "voice", myPermissions = voiceNoHistory)
        val activeDm = ChannelItem(id = "dm1", name = "Alice", type = "dm", myPermissions = "1")
        val deadDm = ChannelItem(id = "dm2", name = "Deleted", type = "dm", myPermissions = "0")

        val ownMsg = MessageItem(
            id = "m1",
            authorName = "Me",
            content = "hello",
            type = "user",
            createdAt = 1000L,
            authorId = "u-me",
            reactions = listOf(MessageReaction("r1", "m1", "u-me", "👍", 1001L, "Me")),
        )
        val otherMsg = MessageItem(
            id = "m2",
            authorName = "Alice",
            content = "hi",
            type = "user",
            createdAt = 2000L,
            authorId = "u-other",
        )
        val systemMsg = MessageItem(
            id = "m3",
            authorName = "System",
            content = """{"event":"member_added"}""",
            type = "system",
            createdAt = 3000L,
            authorId = "u-me",
        )
        val stickerMsg = MessageItem(
            id = "m4",
            authorName = "Me",
            content = "sticker:https://example.test/api/stickers/assets/${"a".repeat(64)}.webp",
            type = "user",
            createdAt = 4000L,
            authorId = "u-me",
        )

        // Text channel member without ADD_REACTIONS or MANAGE_MESSAGES
        assertTrue(ChatMessagePermissions.canReply(textMember, otherMsg))
        assertTrue(ChatMessagePermissions.canEdit(textMember, ownMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canEdit(textMember, otherMsg, "u-me"))
        assertTrue(ChatMessagePermissions.canDelete(textMember, ownMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canDelete(textMember, otherMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canAddReaction(textMember, ownMsg))
        // Removing own existing reaction stays permitted even without ADD_REACTIONS
        assertEquals(ReactionToggleAction.REMOVE, ChatMessagePermissions.reactionToggleAction(textMember, ownMsg, "👍", "u-me"))
        assertEquals(ReactionToggleAction.BLOCKED, ChatMessagePermissions.reactionToggleAction(textMember, ownMsg, "🔥", "u-me"))
        assertTrue(ChatMessagePermissions.canSearch(textMember))

        // Moderator can delete others' messages, but still cannot edit others' messages
        assertTrue(ChatMessagePermissions.canDelete(textMod, otherMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canEdit(textMod, otherMsg, "u-me"))

        // Space administrator gets everything
        assertTrue(ChatMessagePermissions.canDelete(textAdmin, otherMsg, "u-me"))
        assertTrue(ChatMessagePermissions.canAddReaction(textAdmin, otherMsg))
        assertTrue(ChatMessagePermissions.canSearch(textAdmin))

        // Voice channel chat respects ADD_REACTIONS and HISTORY
        assertTrue(ChatMessagePermissions.canAddReaction(voiceChannel, otherMsg))
        assertEquals(ReactionToggleAction.ADD, ChatMessagePermissions.reactionToggleAction(voiceChannel, otherMsg, "👍", "u-me"))
        assertTrue(ChatMessagePermissions.canSearch(voiceChannel))
        assertFalse(ChatMessagePermissions.canSearch(voiceNoHistChannel))

        // Active DM / Group DM: myPermissions="1" must NEVER allow deleting other users' messages
        assertFalse(activeDm.canManageMessages())
        assertTrue(ChatMessagePermissions.canReply(activeDm, otherMsg))
        assertTrue(ChatMessagePermissions.canEdit(activeDm, ownMsg, "u-me"))
        assertTrue(ChatMessagePermissions.canDelete(activeDm, ownMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canDelete(activeDm, otherMsg, "u-me"))
        assertTrue(ChatMessagePermissions.canAddReaction(activeDm, otherMsg))
        assertTrue(ChatMessagePermissions.canSearch(activeDm))

        // Read-only / deleted-partner DM blocks send, reply, edit, delete, and reaction mutations, but allows search
        assertFalse(ChatMessagePermissions.canReply(deadDm, otherMsg))
        assertFalse(ChatMessagePermissions.canEdit(deadDm, ownMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canDelete(deadDm, ownMsg, "u-me"))
        assertEquals(ReactionToggleAction.BLOCKED, ChatMessagePermissions.reactionToggleAction(deadDm, ownMsg, "👍", "u-me"))
        assertEquals(ReactionToggleAction.BLOCKED, ChatMessagePermissions.reactionToggleAction(deadDm, otherMsg, "👍", "u-me"))
        assertTrue(ChatMessagePermissions.canSearch(deadDm))

        // System messages cannot be replied to, edited, deleted, copied, or reacted to
        assertFalse(ChatMessagePermissions.canReply(textAdmin, systemMsg))
        assertFalse(ChatMessagePermissions.canEdit(textAdmin, systemMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canDelete(textAdmin, systemMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canAddReaction(textAdmin, systemMsg))
        assertFalse(ChatMessagePermissions.canCopyText(systemMsg))

        // Sticker messages cannot be edited or copied as raw tokens, but can be replied to/deleted/reacted
        assertTrue(ChatMessagePermissions.isStickerMessage(stickerMsg.content))
        assertFalse(ChatMessagePermissions.canEdit(textAdmin, stickerMsg, "u-me"))
        assertFalse(ChatMessagePermissions.canCopyText(stickerMsg))
        assertTrue(ChatMessagePermissions.canDelete(textAdmin, stickerMsg, "u-me"))
        assertTrue(ChatMessagePermissions.canReply(textAdmin, stickerMsg))
    }

    @Test
    fun payloadsAndOrigins_includeReplyToIdAndBlockCrossOriginLeak() = runBlocking {
        assertEquals(
            """{"content":"reply text","replyToId":"9001"}""",
            TusAttachmentUploader.buildMessagePayloadJson("  reply text  ", emptyList(), " 9001 "),
        )
        assertEquals(
            """{"content":"","attachments":["att1"],"replyToId":"9001"}""",
            TusAttachmentUploader.buildMessagePayloadJson(" ", listOf("att1"), "9001"),
        )
        assertEquals(
            """{"content":"updated"}""",
            ChatParityProtocol.buildEditMessageJson("  updated  "),
        )
        assertEquals(
            """{"type":"reaction_add","messageId":"m1","emoji":"🔥"}""",
            ChatParityProtocol.buildReactionWsEventJson(true, "m1", "🔥"),
        )
        assertEquals(
            """{"type":"reaction_remove","messageId":"m1","emoji":"👍"}""",
            ChatParityProtocol.buildReactionWsEventJson(false, "m1", "👍"),
        )

        val home = "https://home.backspace.test:8443"
        val evil = "https://evil.backspace.test:8443"
        val client = OkHttpClient()

        try {
            ChatParityProtocol.editMessage(client, home, "tok", "m1", "hi", dm = false, channelOrigin = evil)
            fail("Expected cross-origin rejection on editMessage")
        } catch (_: IOException) {
            // expected
        }
        try {
            ChatParityProtocol.deleteMessage(client, home, "tok", "m1", dm = true, channelOrigin = evil)
            fail("Expected cross-origin rejection on deleteMessage")
        } catch (_: IOException) {
            // expected
        }
        try {
            ChatParityProtocol.searchMessages(client, home, "tok", "c1", query = "hi", dm = false, channelOrigin = evil)
            fail("Expected cross-origin rejection on searchMessages")
        } catch (_: IOException) {
            // expected
        }
        try {
            ChatParityProtocol.getMessagesAround(client, home, "tok", "c1", "m1", dm = true, channelOrigin = evil)
            fail("Expected cross-origin rejection on getMessagesAround")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun sendEditDelete_routesDifferentiateChannelsAndDmsWithMockWebServer() = runBlocking {
        val lastPath = AtomicReference<String>()
        val lastMethod = AtomicReference<String>()
        val lastBody = AtomicReference<String>()
        val lastAuth = AtomicReference<String>()

        withTestServer({ ex ->
            lastMethod.set(ex.requestMethod)
            lastPath.set(ex.requestURI.path)
            lastBody.set(ex.requestBody)
            lastAuth.set(ex.requestHeaders.get("Authorization"))
            when {
                ex.requestMethod == "POST" && ex.requestURI.path == "/api/channels/ch-1/messages" -> {
                    ex.respondJson(
                        201,
                        """
                        {
                          "id": "501",
                          "channelId": "ch-1",
                          "userId": "u1",
                          "replyToId": "500",
                          "content": "got it",
                          "type": "user",
                          "editedAt": null,
                          "createdAt": 1700000100000,
                          "user": {"id": "u1", "username": "alice", "displayName": "Alice", "avatarColor": "lavender"},
                          "attachments": [{"id": "a1", "filename": "doc.pdf", "originalName": "notes.pdf", "mimetype": "application/pdf", "size": 512}],
                          "reactions": [{"id": "r1", "messageId": "501", "userId": "u2", "emoji": "👍", "createdAt": 1700000101000, "user": {"id": "u2", "username": "bob", "displayName": "Bob"}}],
                          "replyTo": {
                            "id": "500",
                            "userId": "u2",
                            "content": "please review",
                            "user": {"id": "u2", "username": "bob", "displayName": "Bob"},
                            "attachments": []
                          }
                        }
                        """.trimIndent(),
                    )
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path == "/api/messages/501" -> {
                    ex.respondJson(
                        200,
                        """
                        {
                          "id": "501",
                          "channelId": "ch-1",
                          "userId": "u1",
                          "content": "got it updated",
                          "type": "user",
                          "editedAt": 1700000200000,
                          "createdAt": 1700000100000,
                          "user": {"id": "u1", "username": "alice", "displayName": "Alice"},
                          "attachments": [],
                          "reactions": []
                        }
                        """.trimIndent(),
                    )
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path == "/api/dm/messages/701" -> {
                    ex.respondJson(
                        200,
                        """
                        {
                          "id": "701",
                          "dmChannelId": "dm-9",
                          "userId": "u1",
                          "content": "dm edited",
                          "type": "user",
                          "editedAt": 1700000300000,
                          "createdAt": 1700000100000,
                          "user": {"id": "u1", "username": "alice", "displayName": "Alice"},
                          "attachments": [],
                          "reactions": []
                        }
                        """.trimIndent(),
                    )
                }
                ex.requestMethod == "PATCH" && ex.requestURI.path == "/api/dm/messages/sys-1" -> {
                    ex.respondJson(403, """{"error":"System messages cannot be edited","code":"system_message_immutable","statusCode":403}""")
                }
                ex.requestMethod == "DELETE" && ex.requestURI.path == "/api/messages/501" -> {
                    ex.respondJson(200, """{"success":true}""")
                }
                ex.requestMethod == "DELETE" && ex.requestURI.path == "/api/dm/messages/701" -> {
                    ex.respondJson(200, """{"success":true}""")
                }
                ex.requestMethod == "DELETE" && ex.requestURI.path == "/api/messages/forbidden" -> {
                    ex.respondJson(403, """{"error":"Forbidden","code":"message_delete_forbidden","statusCode":403}""")
                }
                else -> ex.respondJson(404, """{"error":"Not found","code":"message_not_found","statusCode":404}""")
            }
        }) { baseUrl ->
            val client = OkHttpClient()

            // Send with replyToId + attachment
            val sent = ChatParityProtocol.sendMessage(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-abc",
                channelId = "ch-1",
                content = "got it",
                dm = false,
                attachmentIds = listOf("a1"),
                replyToId = "500",
                allowHttpForTest = true,
            )
            assertEquals("POST", lastMethod.get())
            assertEquals("/api/channels/ch-1/messages", lastPath.get())
            assertEquals("Bearer tok-abc", lastAuth.get())
            assertEquals("""{"content":"got it","attachments":["a1"],"replyToId":"500"}""", lastBody.get())
            assertEquals("501", sent.id)
            assertEquals("500", sent.replyToId)
            assertEquals("Bob", sent.replyTo?.authorName)
            assertEquals("please review", sent.replyTo?.content)
            assertEquals(1, sent.attachments.size)
            assertEquals(1, sent.reactions.size)
            assertEquals("👍", sent.reactions.first().emoji)

            // Edit channel message -> PATCH /api/messages/:id
            val editedCh = ChatParityProtocol.editMessage(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-abc",
                messageId = "501",
                content = "got it updated",
                dm = false,
                allowHttpForTest = true,
            )
            assertEquals("PATCH", lastMethod.get())
            assertEquals("/api/messages/501", lastPath.get())
            assertTrue(editedCh.edited)
            assertEquals("got it updated", editedCh.content)

            // Edit DM message -> PATCH /api/dm/messages/:id
            val editedDm = ChatParityProtocol.editMessage(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-abc",
                messageId = "701",
                content = "dm edited",
                dm = true,
                allowHttpForTest = true,
            )
            assertEquals("PATCH", lastMethod.get())
            assertEquals("/api/dm/messages/701", lastPath.get())
            assertTrue(editedDm.edited)
            assertEquals("dm edited", editedDm.content)

            // System message edit failure surfaces server error code
            try {
                ChatParityProtocol.editMessage(client, baseUrl, "tok-abc", "sys-1", "hack", dm = true, allowHttpForTest = true)
                fail("Expected 403 system_message_immutable")
            } catch (e: ApiHttpException) {
                assertEquals(403, e.statusCode)
                assertEquals("system_message_immutable", e.errorCode)
            }

            // Delete channel vs DM routes
            ChatParityProtocol.deleteMessage(client, baseUrl, "tok-abc", "501", dm = false, allowHttpForTest = true)
            assertEquals("DELETE", lastMethod.get())
            assertEquals("/api/messages/501", lastPath.get())

            ChatParityProtocol.deleteMessage(client, baseUrl, "tok-abc", "701", dm = true, allowHttpForTest = true)
            assertEquals("DELETE", lastMethod.get())
            assertEquals("/api/dm/messages/701", lastPath.get())

            // Delete permission refusal
            try {
                ChatParityProtocol.deleteMessage(client, baseUrl, "tok-abc", "forbidden", dm = false, allowHttpForTest = true)
                fail("Expected 403 message_delete_forbidden")
            } catch (e: ApiHttpException) {
                assertEquals(403, e.statusCode)
                assertEquals("message_delete_forbidden", e.errorCode)
            }
        }
    }

    @Test
    fun searchAndMessagesAround_paginationFiltersAndDetachedWindow() = runBlocking {
        val seenQueries = mutableListOf<String>()

        withTestServer({ ex ->
            seenQueries.add("${ex.requestURI.path}?${ex.requestURI.rawQuery.orEmpty()}")
            when (ex.requestURI.path) {
                "/api/channels/voice-1/search" -> {
                    val isSecondPage = ex.requestURI.rawQuery?.contains("offset=2") == true
                    if (!isSecondPage) {
                        ex.respondJson(
                            200,
                            """
                            {
                              "totalCount": 3,
                              "results": [
                                {"id":"300","channelId":"voice-1","userId":"u1","content":"deploy done","createdAt":3000,"user":{"id":"u1","username":"alice","displayName":"Alice"},"attachments":[],"reactions":[]},
                                {"id":"200","channelId":"voice-1","userId":"u1","content":"deploy staging","createdAt":2000,"user":{"id":"u1","username":"alice","displayName":"Alice"},"attachments":[],"reactions":[]}
                              ]
                            }
                            """.trimIndent(),
                        )
                    } else {
                        ex.respondJson(
                            200,
                            """
                            {
                              "totalCount": 3,
                              "results": [
                                {"id":"100","channelId":"voice-1","userId":"u1","content":"deploy plan","createdAt":1000,"user":{"id":"u1","username":"alice","displayName":"Alice"},"attachments":[],"reactions":[]}
                              ]
                            }
                            """.trimIndent(),
                        )
                    }
                }
                "/api/dm/dm-5/search" -> {
                    ex.respondJson(
                        200,
                        """
                        {
                          "totalCount": 1,
                          "results": [
                            {"id":"800","dmChannelId":"dm-5","userId":"u2","content":"check https://example.com","createdAt":8000,"user":{"id":"u2","username":"bob","displayName":"Bob"},"attachments":[],"reactions":[]}
                          ]
                        }
                        """.trimIndent(),
                    )
                }
                "/api/dm/dm-5/messages/around" -> {
                    val missing = ex.requestURI.rawQuery?.contains("messageId=missing") == true
                    if (missing) {
                        ex.respondJson(404, """{"error":"Message not found","code":"message_not_found","statusCode":404}""")
                    } else {
                        // Return 6 messages with target "800" at index 1 and 4 newer messages -> with limit=8, half=4 -> detached!
                        val items = (1..6).joinToString(",") { n ->
                            val id = 799 + n
                            """{"id":"$id","dmChannelId":"dm-5","userId":"u2","content":"msg $id","createdAt":${id * 1000L},"user":{"id":"u2","username":"bob","displayName":"Bob"},"attachments":[],"reactions":[]}"""
                        }
                        ex.respondJson(200, "[$items]")
                    }
                }
                else -> ex.respondJson(404, """{"error":"Not found"}""")
            }
        }) { baseUrl ->
            val client = OkHttpClient()

            val page1 = ChatParityProtocol.searchMessages(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-s",
                channelId = "voice-1",
                query = "deploy",
                from = "alice",
                has = "file",
                offset = 0,
                limit = 2,
                dm = false,
                allowHttpForTest = true,
            )
            assertEquals(3, page1.totalCount)
            assertEquals(2, page1.results.size)
            assertTrue(page1.hasMore)
            assertEquals(2, page1.nextOffset)
            assertTrue(seenQueries.last().contains("q=deploy"))
            assertTrue(seenQueries.last().contains("from=alice"))
            assertTrue(seenQueries.last().contains("has=file"))
            assertTrue(seenQueries.last().contains("offset=0"))

            val page2 = ChatParityProtocol.searchMessages(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-s",
                channelId = "voice-1",
                query = "deploy",
                from = "alice",
                has = "file",
                offset = page1.nextOffset,
                limit = 2,
                dm = false,
                allowHttpForTest = true,
            )
            assertEquals(1, page2.results.size)
            assertFalse(page2.hasMore)
            assertEquals("100", page2.results.first().id)

            val dmSearch = ChatParityProtocol.searchMessages(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-s",
                channelId = "dm-5",
                has = "link",
                offset = 0,
                limit = 25,
                dm = true,
                allowHttpForTest = true,
            )
            assertEquals(1, dmSearch.totalCount)
            assertEquals("800", dmSearch.results.first().id)

            // Jump around in DM
            val window = ChatParityProtocol.getMessagesAround(
                client = client,
                sessionBaseUrl = baseUrl,
                token = "tok-s",
                channelId = "dm-5",
                messageId = "800",
                limit = 8,
                dm = true,
                allowHttpForTest = true,
            )
            assertEquals(6, window.size)
            // Target 800 is index 0, 5 newer messages >= limit/2 (4) -> detached from present
            assertFalse(ChatMessageListReducer.aroundReachesPresent(window, "800", limit = 8))
            // Target 804 is index 4, 1 newer message < limit/2 (4) -> reaches present
            assertTrue(ChatMessageListReducer.aroundReachesPresent(window, "804", limit = 8))

            // 404 when jumped target was deleted
            try {
                ChatParityProtocol.getMessagesAround(
                    client = client,
                    sessionBaseUrl = baseUrl,
                    token = "tok-s",
                    channelId = "dm-5",
                    messageId = "missing",
                    limit = 50,
                    dm = true,
                    allowHttpForTest = true,
                )
                fail("Expected 404 on deleted jump target")
            } catch (e: ApiHttpException) {
                assertEquals(404, e.statusCode)
                assertEquals("message_not_found", e.errorCode)
            }
        }
    }

    @Test
    fun reactionsAndRealtimeReducers_parseEventsGroupCountsAndRespectDetachedWindow() {
        val addedJson = """
            {
              "type": "reaction_added",
              "messageId": "m1",
              "reaction": {
                "id": "rx1",
                "messageId": "m1",
                "userId": "u-me",
                "emoji": "🎉",
                "createdAt": 1000,
                "user": {"id": "u-me", "username": "me", "displayName": "My Name"}
              }
            }
        """.trimIndent()
        val addedEv = ChatParityProtocol.parseRealtimeEvent(addedJson) as? ChatRealtimeEvent.ReactionAdded
        assertNotNull(addedEv)
        assertEquals("m1", addedEv!!.messageId)
        assertEquals("🎉", addedEv.reaction.emoji)
        assertEquals("My Name", addedEv.reaction.authorName)

        val removedEv = ChatParityProtocol.parseRealtimeEvent(
            """{"type":"reaction_removed","messageId":"m1","userId":"u-me","emoji":"🎉"}""",
        ) as? ChatRealtimeEvent.ReactionRemoved
        assertNotNull(removedEv)
        assertEquals("u-me", removedEv!!.userId)

        val dmDeletedEv = ChatParityProtocol.parseRealtimeEvent(
            """{"type":"dm_message_deleted","messageId":"m2","dmChannelId":"dm-1"}""",
        ) as? ChatRealtimeEvent.MessageDeleted
        assertNotNull(dmDeletedEv)
        assertTrue(dmDeletedEv!!.isDm)
        assertEquals("dm-1", dmDeletedEv.channelId)

        val chUpdatedEv = ChatParityProtocol.parseRealtimeEvent(
            """
            {
              "type": "message_updated",
              "message": {
                "id": "m1",
                "channelId": "c1",
                "userId": "u-me",
                "content": "edited text",
                "type": "user",
                "editedAt": 5000,
                "createdAt": 1000,
                "user": {"id": "u-me", "username": "me", "displayName": "My Name"},
                "attachments": [],
                "reactions": []
              }
            }
            """.trimIndent(),
        ) as? ChatRealtimeEvent.MessageUpdated
        assertNotNull(chUpdatedEv)
        assertFalse(chUpdatedEv!!.isDm)
        assertTrue(chUpdatedEv.message.edited)

        // State reducer: reaction add, dedup, grouping, remove
        val m1 = MessageItem("m1", "My Name", "orig", "user", 1000L, authorId = "u-me")
        val m2 = MessageItem(
            id = "m2",
            authorName = "Bob",
            content = "replying",
            type = "user",
            createdAt = 2000L,
            authorId = "u-bob",
            replyToId = "m1",
            replyTo = MessageReplyRef("m1", "u-me", "My Name", "orig"),
        )
        var list = listOf(m1, m2)
        list = ChatReactionReducer.applyReactionAdded(list, "m1", addedEv.reaction)
        // Duplicate add is ignored
        list = ChatReactionReducer.applyReactionAdded(list, "m1", addedEv.reaction.copy(id = "rx-dup"))
        list = ChatReactionReducer.applyReactionAdded(
            list,
            "m1",
            MessageReaction("rx2", "m1", "u-bob", "🎉", 1005L, "Bob"),
        )
        list = ChatReactionReducer.applyReactionAdded(
            list,
            "m1",
            MessageReaction("rx3", "m1", "u-bob", "🔥", 1010L, "Bob"),
        )
        val groups = ChatReactionReducer.groupReactions(list.first().reactions, currentUserId = "u-me")
        assertEquals(2, groups.size)
        assertEquals("🎉", groups[0].emoji)
        assertEquals(2, groups[0].count)
        assertTrue(groups[0].reactedByMe)
        assertEquals("🔥", groups[1].emoji)
        assertEquals(1, groups[1].count)
        assertFalse(groups[1].reactedByMe)

        list = ChatReactionReducer.applyReactionRemoved(list, "m1", "u-me", "🎉")
        val afterRemove = ChatReactionReducer.groupReactions(list.first().reactions, currentUserId = "u-me")
        assertEquals(1, afterRemove[0].count)
        assertFalse(afterRemove[0].reactedByMe)

        // In-flight tracker TTL
        val tracker = ReactionInFlightTracker(ttlMs = 10_000L)
        assertFalse(tracker.isInFlight("m1", "👍", nowMs = 1000L))
        tracker.markSent("m1", "👍", nowMs = 1000L)
        assertTrue(tracker.isInFlight("m1", "👍", nowMs = 5000L))
        assertFalse(tracker.isInFlight("m1", "👍", nowMs = 11_000L))
        tracker.markSent("m1", "👍", nowMs = 12_000L)
        tracker.clear("m1", "👍")
        assertFalse(tracker.isInFlight("m1", "👍", nowMs = 12_500L))

        // Message update also refreshes quote previews referencing the edited message
        val afterEdit = ChatMessageListReducer.applyMessageUpdated(list, chUpdatedEv.message)
        assertEquals("edited text", afterEdit[0].content)
        assertEquals("edited text", afterEdit[1].replyTo?.content)

        // Detached window defers new messages instead of appending after a gap
        val m3 = MessageItem("m3", "Bob", "new live", "user", 3000L, authorId = "u-bob")
        val detachedCreate = ChatMessageListReducer.applyMessageCreated(afterEdit, m3, detached = true)
        assertFalse(detachedCreate.appended)
        assertTrue(detachedCreate.deferredBecauseDetached)
        assertEquals(2, detachedCreate.messages.size)

        val attachedCreate = ChatMessageListReducer.applyMessageCreated(afterEdit, m3, detached = false)
        assertTrue(attachedCreate.appended)
        assertEquals(3, attachedCreate.messages.size)

        // Delete removes message cleanly
        val afterDel = ChatMessageListReducer.applyMessageDeleted(attachedCreate.messages, "m2")
        assertEquals(listOf("m1", "m3"), afterDel.map { it.id })

        // Reply restore & edit validation helpers
        assertFalse(ChatMessageListReducer.shouldRestoreReplyOnSendError("reply_target_invalid"))
        assertTrue(ChatMessageListReducer.shouldRestoreReplyOnSendError("rate_limited"))
        assertTrue(ChatMessageListReducer.validateEditContent("  ", "hi") is EditValidationResult.Empty)
        assertTrue(ChatMessageListReducer.validateEditContent("hi", "hi") is EditValidationResult.Unchanged)
        assertTrue(ChatMessageListReducer.validateEditContent("a".repeat(4001), "hi") is EditValidationResult.TooLong)
        assertEquals(
            EditValidationResult.Valid("new text"),
            ChatMessageListReducer.validateEditContent("  new text  ", "hi"),
        )
        assertNull(ChatParityProtocol.parseRealtimeEvent("""{"type":"pong"}"""))
    }
}
