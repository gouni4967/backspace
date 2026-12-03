package com.backspace.mobile.voice

import io.livekit.android.room.track.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenShareWatchControllerTest {

    private fun micTrack(sid: String, subscribed: Boolean = false, allowed: Boolean = true) =
        RemoteTrackDescriptor(
            sid = sid,
            kind = Track.Kind.AUDIO,
            source = Track.Source.MICROPHONE,
            subscribed = subscribed,
            subscriptionAllowed = allowed,
        )

    private fun screenVideoTrack(sid: String, subscribed: Boolean = false, allowed: Boolean = true) =
        RemoteTrackDescriptor(
            sid = sid,
            kind = Track.Kind.VIDEO,
            source = Track.Source.SCREEN_SHARE,
            subscribed = subscribed,
            subscriptionAllowed = allowed,
        )

    private fun screenAudioTrack(sid: String, subscribed: Boolean = false, allowed: Boolean = true) =
        RemoteTrackDescriptor(
            sid = sid,
            kind = Track.Kind.AUDIO,
            source = Track.Source.SCREEN_SHARE_AUDIO,
            subscribed = subscribed,
            subscriptionAllowed = allowed,
        )

    private fun cameraTrack(sid: String, subscribed: Boolean = false) =
        RemoteTrackDescriptor(
            sid = sid,
            kind = Track.Kind.VIDEO,
            source = Track.Source.CAMERA,
            subscribed = subscribed,
        )

    private fun companionMeta(ownerIdentity: String): String =
        """{"kind":"screen_share_audio","ownerIdentity":"$ownerIdentity"}"""

    @Test
    fun defaultJoin_autoSubscribesOnlyMicrophonesAndNeverVideoOrScreenShareAudio() {
        val controller = ScreenShareWatchController()
        val participants = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice"),
                    cameraTrack("cam_alice"),
                    screenVideoTrack("vid_alice"),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice_companion")),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(
                    micTrack("mic_bob"),
                    screenVideoTrack("vid_bob"),
                    screenAudioTrack("aud_bob_direct"),
                ),
            ),
        )

        val result = controller.reconcile(localIdentity = "u0:me", participants = participants)

        assertEquals(setOf("mic_alice", "mic_bob"), result.desiredSubscribedSids)
        assertEquals(
            listOf(
                SubscriptionDecision("mic_alice", true),
                SubscriptionDecision("mic_bob", true),
            ),
            result.subscriptionChanges,
        )
        assertTrue(result.watchedKeys.isEmpty())
        assertEquals(2, result.orderedShares.size)
        assertTrue(result.orderedShares.none { it.isWatching })

        val aliceShare = result.sharesByOwner["u1:alice"]?.single()
        assertEquals("video:vid_alice", aliceShare?.key)
        assertEquals("aud_alice_companion", aliceShare?.audioTrackSid)
        assertFalse(aliceShare?.isWatching ?: true)

        val bobShare = result.sharesByOwner["u2:bob"]?.single()
        assertEquals("video:vid_bob", bobShare?.key)
        assertEquals("aud_bob_direct", bobShare?.audioTrackSid)
        assertFalse(bobShare?.isWatching ?: true)

        // Repeated reconcile while subscription is in flight does not spam duplicate requests.
        val second = controller.reconcile(localIdentity = "u0:me", participants = participants)
        assertTrue(second.subscriptionChanges.isEmpty())
    }

    @Test
    fun perShareOptInWatchAndStopWatching_onlyTogglesSelectedShareAndPairedOwnerAudio() {
        val controller = ScreenShareWatchController()
        val initialParticipants = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_alice", subscribed = false),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice", subscribed = false)),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(
                    micTrack("mic_bob", subscribed = true),
                    screenVideoTrack("vid_bob", subscribed = false),
                    screenAudioTrack("aud_bob", subscribed = false),
                ),
            ),
        )

        controller.reconcile("u0:me", initialParticipants)

        // Opt in to Alice only
        controller.setWatching("video:vid_alice", "u1:alice", "aud_alice", watch = true)
        val watchingAlice = controller.reconcile("u0:me", initialParticipants)
        assertEquals(setOf("mic_alice", "mic_bob", "vid_alice", "aud_alice"), watchingAlice.desiredSubscribedSids)
        assertEquals(
            listOf(
                SubscriptionDecision("vid_alice", true),
                SubscriptionDecision("aud_alice", true),
            ),
            watchingAlice.subscriptionChanges,
        )
        assertTrue(watchingAlice.sharesByOwner["u1:alice"]?.single()?.isWatching == true)
        assertFalse(watchingAlice.sharesByOwner["u2:bob"]?.single()?.isWatching == true)

        // Tracks are now subscribed; opt out of Alice
        val subscribedParticipants = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_alice", subscribed = true),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(
                    micTrack("mic_bob", subscribed = true),
                    screenVideoTrack("vid_bob", subscribed = false),
                    screenAudioTrack("aud_bob", subscribed = false),
                ),
            ),
        )
        controller.reconcile("u0:me", subscribedParticipants)

        controller.setWatching("video:vid_alice", "u1:alice", "aud_alice", watch = false)
        val stoppedAlice = controller.reconcile("u0:me", subscribedParticipants)
        assertEquals(setOf("mic_alice", "mic_bob"), stoppedAlice.desiredSubscribedSids)
        assertEquals(
            listOf(
                SubscriptionDecision("vid_alice", false),
                SubscriptionDecision("aud_alice", false),
            ),
            stoppedAlice.subscriptionChanges,
        )
        assertEquals(setOf("aud_alice"), stoppedAlice.undesiredSubscribedAudioSids)
        assertFalse(stoppedAlice.sharesByOwner["u1:alice"]?.single()?.isWatching == true)
    }

    @Test
    fun latePublishedDedicatedAudio_subscribesOnlyWhenSameOwnerShareIsWatched() {
        val controller = ScreenShareWatchController()
        val videoOnly = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true), screenVideoTrack("vid_alice")),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(micTrack("mic_bob", subscribed = true), screenVideoTrack("vid_bob")),
            ),
        )
        controller.reconcile("u0:me", videoOnly)

        // Watch Alice only, leave Bob unwatched
        controller.setWatching("video:vid_alice", "u1:alice", null, watch = true)
        controller.reconcile("u0:me", videoOnly)

        // Both Alice and Bob publish dedicated companion audio late
        val withLateAudio = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true), screenVideoTrack("vid_alice", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice_late")),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(micTrack("mic_bob", subscribed = true), screenVideoTrack("vid_bob")),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob:screen_share_audio",
                metadata = companionMeta("u2:bob"),
                tracks = listOf(screenAudioTrack("aud_bob_late")),
            ),
        )

        val result = controller.reconcile("u0:me", withLateAudio)
        assertEquals(setOf("mic_alice", "mic_bob", "vid_alice", "aud_alice_late"), result.desiredSubscribedSids)
        assertEquals(listOf(SubscriptionDecision("aud_alice_late", true)), result.subscriptionChanges)
        assertEquals("aud_alice_late", result.sharesByOwner["u1:alice"]?.single()?.audioTrackSid)
        assertEquals("aud_bob_late", result.sharesByOwner["u2:bob"]?.single()?.audioTrackSid)
        assertFalse(result.sharesByOwner["u2:bob"]?.single()?.isWatching == true)
    }

    @Test
    fun latePublishedVideo_upgradesWatchedAudioOnlyShareFromSameOwner() {
        val controller = ScreenShareWatchController()
        val audioFirst = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice", subscribed = false)),
            ),
        )
        val initial = controller.reconcile("u0:me", audioFirst)
        assertEquals("audio:aud_alice", initial.sharesByOwner["u1:alice"]?.single()?.key)
        assertFalse(initial.sharesByOwner["u1:alice"]?.single()?.isWatching == true)

        controller.setWatching("audio:aud_alice", "u1:alice", "aud_alice", watch = true)
        val watchedAudio = controller.reconcile("u0:me", audioFirst)
        assertEquals(listOf(SubscriptionDecision("aud_alice", true)), watchedAudio.subscriptionChanges)

        // Video arrives late from same owner u1:alice
        val videoArrived = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_alice_late", subscribed = false),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice", subscribed = true)),
            ),
        )
        val upgraded = controller.reconcile("u0:me", videoArrived)
        assertEquals(setOf("video:vid_alice_late"), upgraded.watchedKeys)
        assertEquals(setOf("mic_alice", "vid_alice_late", "aud_alice"), upgraded.desiredSubscribedSids)
        assertEquals(listOf(SubscriptionDecision("vid_alice_late", true)), upgraded.subscriptionChanges)
        val tile = upgraded.sharesByOwner["u1:alice"]?.single()
        assertEquals("video:vid_alice_late", tile?.key)
        assertEquals("aud_alice", tile?.audioTrackSid)
        assertTrue(tile?.isWatching == true)
    }

    @Test
    fun reconnect_preservesActiveWatchedSharesResubscribesTracksAndPrunesEndedShares() {
        val controller = ScreenShareWatchController()
        val beforeDrop = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true), screenVideoTrack("vid_alice_1", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice_1", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(micTrack("mic_bob", subscribed = true), screenVideoTrack("vid_bob_1", subscribed = true)),
            ),
        )
        controller.setWatching("video:vid_alice_1", "u1:alice", "aud_alice_1", watch = true)
        controller.setWatching("video:vid_bob_1", "u2:bob", null, watch = true)
        controller.reconcile("u0:me", beforeDrop)

        // Transient empty room state while reconnecting must NOT discard watched selections
        controller.onReconnecting()
        val duringReconnect = controller.reconcile("u0:me", emptyList())
        assertEquals(setOf("video:vid_alice_1", "video:vid_bob_1"), duringReconnect.watchedKeys)

        // After reconnect: Alice's share resumed with rotated SIDs, Bob stopped sharing completely
        controller.onReconnected()
        val afterReconnect = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = false), screenVideoTrack("vid_alice_2", subscribed = false)),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_alice_2", subscribed = false)),
            ),
            RemoteParticipantDescriptor(
                identity = "u2:bob",
                tracks = listOf(micTrack("mic_bob", subscribed = false)),
            ),
        )
        val recovered = controller.reconcile("u0:me", afterReconnect)
        assertEquals(setOf("video:vid_alice_2"), recovered.watchedKeys)
        assertEquals(setOf("mic_alice", "mic_bob", "vid_alice_2", "aud_alice_2"), recovered.desiredSubscribedSids)
        assertEquals(
            setOf(
                SubscriptionDecision("mic_alice", true),
                SubscriptionDecision("vid_alice_2", true),
                SubscriptionDecision("aud_alice_2", true),
                SubscriptionDecision("mic_bob", true),
            ),
            recovered.subscriptionChanges.toSet(),
        )

        // If Bob later starts a brand new share, it must remain unwatched (opt-in required again)
        val bobNewShare = afterReconnect.map {
            if (it.identity == "u2:bob") {
                it.copy(tracks = listOf(micTrack("mic_bob", subscribed = true), screenVideoTrack("vid_bob_new", subscribed = false)))
            } else {
                it
            }
        }
        val afterBobStarts = controller.reconcile("u0:me", bobNewShare)
        assertFalse(afterBobStarts.sharesByOwner["u2:bob"]?.single()?.isWatching == true)
        assertFalse("vid_bob_new" in afterBobStarts.desiredSubscribedSids)
    }

    @Test
    fun ownCompanionNeverSubscribed_andInFlightCancelAndResetCleanupWorkCleanly() {
        val controller = ScreenShareWatchController()
        val withOwnCompanion = listOf(
            RemoteParticipantDescriptor(
                identity = "u0:me:screen_share_audio",
                metadata = companionMeta("u0:me"),
                tracks = listOf(screenAudioTrack("own_aud", subscribed = true)),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = false), screenVideoTrack("vid_alice", subscribed = false)),
            ),
        )

        val first = controller.reconcile("u0:me", withOwnCompanion)
        assertFalse("own_aud" in first.desiredSubscribedSids)
        assertEquals(setOf("own_aud"), first.undesiredSubscribedAudioSids)
        assertTrue(SubscriptionDecision("own_aud", false) in first.subscriptionChanges)
        assertTrue(SubscriptionDecision("mic_alice", true) in first.subscriptionChanges)

        // Opt in then cancel before TrackSubscribed arrives -> cancels in-flight subscribe
        controller.setWatching("video:vid_alice", "u1:alice", null, watch = true)
        val requesting = controller.reconcile("u0:me", withOwnCompanion.drop(1))
        assertEquals(listOf(SubscriptionDecision("vid_alice", true)), requesting.subscriptionChanges)

        controller.setWatching("video:vid_alice", "u1:alice", null, watch = false)
        val cancelled = controller.reconcile("u0:me", withOwnCompanion.drop(1))
        assertEquals(listOf(SubscriptionDecision("vid_alice", false)), cancelled.subscriptionChanges)

        // Logout / leave cleanup clears all watch state
        controller.setWatching("video:vid_alice", "u1:alice", null, watch = true)
        controller.onReconnecting()
        controller.reset()
        assertTrue(controller.watchedShareKeys().isEmpty())
        assertFalse(controller.isReconnecting())

        val freshSession = controller.reconcile(
            "u9:other",
            listOf(
                RemoteParticipantDescriptor(
                    identity = "u1:alice",
                    tracks = listOf(micTrack("mic_alice", subscribed = false), screenVideoTrack("vid_alice", subscribed = false)),
                ),
            ),
        )
        assertEquals(setOf("mic_alice"), freshSession.desiredSubscribedSids)
        assertFalse(freshSession.sharesByOwner["u1:alice"]?.single()?.isWatching == true)
    }

    @Test
    fun endedShareWhileConnected_prunesWatchAndRequiresFreshOptInOnNextShare() {
        val controller = ScreenShareWatchController()
        val activeShare = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true), screenVideoTrack("vid_1", subscribed = true)),
            ),
        )
        controller.setWatching("video:vid_1", "u1:alice", null, watch = true)
        assertTrue(controller.reconcile("u0:me", activeShare).sharesByOwner["u1:alice"]?.single()?.isWatching == true)

        // Alice stops sharing
        controller.onTrackUnpublished("vid_1")
        val noShare = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true)),
            ),
        )
        val pruned = controller.reconcile("u0:me", noShare)
        assertTrue(pruned.watchedKeys.isEmpty())

        // Alice starts a new share later -> must NOT auto-watch
        val restartedShare = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(micTrack("mic_alice", subscribed = true), screenVideoTrack("vid_2", subscribed = false)),
            ),
        )
        val next = controller.reconcile("u0:me", restartedShare)
        assertFalse(next.sharesByOwner["u1:alice"]?.single()?.isWatching == true)
        assertEquals(setOf("mic_alice"), next.desiredSubscribedSids)
        assertTrue(next.subscriptionChanges.isEmpty())
    }

    @Test
    fun permissionRevokedAndRestored_andAudioReplacementWhileWatching() {
        val controller = ScreenShareWatchController()
        val initial = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_1", subscribed = false, allowed = true),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_1", subscribed = false, allowed = true)),
            ),
            // Spoofed companion claiming wrong owner must never pair or subscribe
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = """{"kind":"screen_share_audio","ownerIdentity":"u9:mallory"}""",
                tracks = listOf(screenAudioTrack("aud_spoof", subscribed = false, allowed = true)),
            ),
        )
        controller.setWatching("video:vid_1", "u1:alice", "aud_1", watch = true)
        val first = controller.reconcile("u0:me", initial)
        assertEquals(setOf("mic_alice", "vid_1", "aud_1"), first.desiredSubscribedSids)
        assertFalse("aud_spoof" in first.desiredSubscribedSids)

        // Subscription permission revoked then restored
        val denied = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_1", subscribed = false, allowed = false),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_1", subscribed = true, allowed = true)),
            ),
        )
        val deniedResult = controller.reconcile("u0:me", denied)
        assertFalse("vid_1" in deniedResult.desiredSubscribedSids)
        assertTrue(SubscriptionDecision("vid_1", false) in deniedResult.subscriptionChanges)

        val restored = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_1", subscribed = false, allowed = true),
                ),
            ),
            RemoteParticipantDescriptor(
                identity = "u1:alice:screen_share_audio",
                metadata = companionMeta("u1:alice"),
                tracks = listOf(screenAudioTrack("aud_2", subscribed = false, allowed = true)),
            ),
        )
        controller.onTrackUnpublished("aud_1")
        controller.onTrackPublished("aud_2")
        val restoredResult = controller.reconcile("u0:me", restored)
        assertEquals(setOf("mic_alice", "vid_1", "aud_2"), restoredResult.desiredSubscribedSids)
        assertEquals(
            setOf(
                SubscriptionDecision("vid_1", true),
                SubscriptionDecision("aud_2", true),
            ),
            restoredResult.subscriptionChanges.toSet(),
        )
    }

    @Test
    fun multipleSharesFromSameOwner_optInRemainsPerShare() {
        val controller = ScreenShareWatchController()
        val participants = listOf(
            RemoteParticipantDescriptor(
                identity = "u1:alice",
                tracks = listOf(
                    micTrack("mic_alice", subscribed = true),
                    screenVideoTrack("vid_1", subscribed = false),
                    screenVideoTrack("vid_2", subscribed = false),
                ),
            ),
        )
        controller.reconcile("u0:me", participants)
        controller.setWatching("video:vid_2", "u1:alice", null, watch = true)
        val result = controller.reconcile("u0:me", participants)
        assertEquals(setOf("mic_alice", "vid_2"), result.desiredSubscribedSids)
        assertEquals(listOf(SubscriptionDecision("vid_2", true)), result.subscriptionChanges)
        val shares = result.sharesByOwner["u1:alice"].orEmpty()
        assertEquals(2, shares.size)
        assertFalse(shares.first { it.key == "video:vid_1" }.isWatching)
        assertTrue(shares.first { it.key == "video:vid_2" }.isWatching)
    }
}
