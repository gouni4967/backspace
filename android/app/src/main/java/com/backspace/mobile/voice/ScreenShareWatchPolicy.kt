package com.backspace.mobile.voice

import io.livekit.android.room.track.Track

/**
 * Pure descriptor of a remote LiveKit track publication for deterministic
 * subscription planning and JVM unit testing.
 */
data class RemoteTrackDescriptor(
    val sid: String,
    val kind: Track.Kind,
    val source: Track.Source,
    val subscribed: Boolean,
    val subscriptionAllowed: Boolean = true,
    val muted: Boolean = false,
)

/**
 * Pure descriptor of a remote LiveKit participant for deterministic
 * companion pairing and subscription planning.
 */
data class RemoteParticipantDescriptor(
    val identity: String,
    val metadata: String? = null,
    val tracks: List<RemoteTrackDescriptor>,
)

/**
 * Paired remote screen share discovered for a primary share owner.
 */
data class PairedRemoteScreenShare(
    val key: String,
    val ownerIdentity: String,
    val videoTrackSid: String?,
    val audioTrackSid: String?,
    val isWatching: Boolean,
)

/**
 * Desired LiveKit `RemoteTrackPublication.setSubscribed` mutation.
 */
data class SubscriptionDecision(
    val sid: String,
    val shouldSubscribe: Boolean,
)

/**
 * Output of reconciling remote room participants against the local user's
 * per-share opt-in watch selections.
 */
data class ScreenShareReconcileResult(
    val sharesByOwner: Map<String, List<PairedRemoteScreenShare>>,
    val orderedShares: List<PairedRemoteScreenShare>,
    val watchedKeys: Set<String>,
    val desiredSubscribedSids: Set<String>,
    val subscriptionChanges: List<SubscriptionDecision>,
    val undesiredSubscribedAudioSids: Set<String>,
)

/**
 * Session-scoped per-share opt-in watch & WebRTC subscription controller.
 *
 * Guarantees:
 * - No remote video or `SCREEN_SHARE_AUDIO` track is subscribed by default.
 * - Ordinary remote `MICROPHONE` tracks are automatically subscribed whenever allowed.
 * - Dedicated `:screen_share_audio` companion participants are paired by the same share owner
 *   and only subscribed when the corresponding owner share is opted into.
 * - Own `:screen_share_audio` companion tracks are never subscribed.
 * - Late-published companion/direct audio attaches automatically to an already-watched share,
 *   and late-published video upgrades a watched audio-only share from the same owner.
 * - Watch opt-ins survive reconnects when the share remains active, and are pruned cleanly
 *   when shares end or on session reset/logout.
 */
class ScreenShareWatchController {

    private data class WatchedShareEntry(
        val key: String,
        val ownerIdentity: String,
        val audioTrackSid: String?,
    )

    private data class ShareCandidate(
        val key: String,
        val ownerIdentity: String,
        val videoTrackSid: String?,
        val audioTrackSid: String?,
    )

    private val watchedEntries = LinkedHashMap<String, WatchedShareEntry>()
    private val requestedSubscriptions = HashMap<String, Boolean>()
    private var reconnecting: Boolean = false
    private var pendingReconnectRecovery: Boolean = false

    fun watchedShareKeys(): Set<String> = LinkedHashSet(watchedEntries.keys)

    fun isWatching(tileKey: String): Boolean = tileKey.trim() in watchedEntries

    fun isReconnecting(): Boolean = reconnecting

    fun setWatching(
        tileKey: String,
        ownerIdentity: String,
        audioTrackSid: String?,
        watch: Boolean,
    ) {
        val key = tileKey.trim()
        if (key.isEmpty()) return
        if (watch) {
            watchedEntries[key] = WatchedShareEntry(
                key = key,
                ownerIdentity = ownerIdentity.trim(),
                audioTrackSid = audioTrackSid?.trim()?.takeIf { it.isNotEmpty() },
            )
        } else {
            watchedEntries.remove(key)
        }
    }

    fun clearSubscriptionRequest(trackSid: String) {
        val sid = trackSid.trim()
        if (sid.isNotEmpty()) {
            requestedSubscriptions.remove(sid)
        }
    }

    fun onTrackPublished(trackSid: String) {
        clearSubscriptionRequest(trackSid)
    }

    fun onTrackUnpublished(trackSid: String) {
        clearSubscriptionRequest(trackSid)
    }

    fun onReconnecting() {
        reconnecting = true
    }

    fun onReconnected() {
        reconnecting = false
        pendingReconnectRecovery = true
        requestedSubscriptions.clear()
    }

    fun reset() {
        watchedEntries.clear()
        requestedSubscriptions.clear()
        reconnecting = false
        pendingReconnectRecovery = false
    }

    fun reconcile(
        localIdentity: String?,
        participants: List<RemoteParticipantDescriptor>,
    ): ScreenShareReconcileResult {
        val normalizedLocal = localIdentity?.trim().orEmpty()
        val companionAudioByOwner = LinkedHashMap<String, MutableList<RemoteTrackDescriptor>>()
        val primaryRemotes = ArrayList<RemoteParticipantDescriptor>()
        val ownCompanionTrackSids = HashSet<String>()
        val allTracksBySid = LinkedHashMap<String, RemoteTrackDescriptor>()

        participants.forEach { remote ->
            val rawId = remote.identity.trim()
            remote.tracks.forEach { track ->
                allTracksBySid[track.sid] = track
            }
            val companionOwner = ScreenSharePolicy.screenShareAudioOwnerIdentity(rawId, remote.metadata)
            if (companionOwner != null) {
                if (normalizedLocal.isNotEmpty() && companionOwner == normalizedLocal) {
                    remote.tracks.forEach { ownCompanionTrackSids.add(it.sid) }
                } else {
                    val audioTracks = remote.tracks
                        .filter { it.kind == Track.Kind.AUDIO && it.source == Track.Source.SCREEN_SHARE_AUDIO }
                        .sortedBy { it.sid }
                    if (audioTracks.isNotEmpty()) {
                        companionAudioByOwner.getOrPut(companionOwner) { mutableListOf() }.addAll(audioTracks)
                    }
                }
            } else {
                primaryRemotes.add(remote)
            }
        }

        val candidatesByOwner = LinkedHashMap<String, List<ShareCandidate>>()
        val candidatesByKey = LinkedHashMap<String, ShareCandidate>()

        primaryRemotes.forEach { remote ->
            val ownerId = remote.identity.trim()
            val directShareAudio = remote.tracks
                .filter { it.kind == Track.Kind.AUDIO && it.source == Track.Source.SCREEN_SHARE_AUDIO }
                .sortedBy { it.sid }
            val companionShareAudio = companionAudioByOwner[ownerId].orEmpty()
            val shareAudio = (directShareAudio + companionShareAudio).distinctBy { it.sid }
            val screenVideos = remote.tracks
                .filter { it.kind == Track.Kind.VIDEO && it.source == Track.Source.SCREEN_SHARE }
                .sortedBy { it.sid }

            val ownerCandidates = ArrayList<ShareCandidate>()
            if (screenVideos.isNotEmpty()) {
                screenVideos.forEachIndexed { idx, videoPub ->
                    val pairedAudio = if (idx == 0) shareAudio.firstOrNull() else shareAudio.getOrNull(idx)
                    val candidate = ShareCandidate(
                        key = "video:${videoPub.sid}",
                        ownerIdentity = ownerId,
                        videoTrackSid = videoPub.sid,
                        audioTrackSid = pairedAudio?.sid,
                    )
                    ownerCandidates.add(candidate)
                    candidatesByKey[candidate.key] = candidate
                }
            } else if (shareAudio.isNotEmpty()) {
                shareAudio.forEach { audioPub ->
                    val candidate = ShareCandidate(
                        key = "audio:${audioPub.sid}",
                        ownerIdentity = ownerId,
                        videoTrackSid = null,
                        audioTrackSid = audioPub.sid,
                    )
                    ownerCandidates.add(candidate)
                    candidatesByKey[candidate.key] = candidate
                }
            }
            if (ownerCandidates.isNotEmpty()) {
                candidatesByOwner[ownerId] = ownerCandidates
            }
        }

        // Reconcile watched entries against current candidates.
        val nextWatched = LinkedHashMap<String, WatchedShareEntry>()
        val claimedCandidateKeys = HashSet<String>()

        // Pass 1: exact key matches take precedence.
        watchedEntries.values.forEach { entry ->
            val exact = candidatesByKey[entry.key]
            if (exact != null) {
                nextWatched[exact.key] = WatchedShareEntry(
                    key = exact.key,
                    ownerIdentity = exact.ownerIdentity,
                    audioTrackSid = exact.audioTrackSid,
                )
                claimedCandidateKeys.add(exact.key)
            }
        }

        // Pass 2: handle audio-only -> video late publication upgrades, reconnect recovery, or pruning.
        watchedEntries.values.forEach { entry ->
            if (entry.key in candidatesByKey) return@forEach

            val ownerCandidates = candidatesByOwner[entry.ownerIdentity]
                .orEmpty()
                .filter { it.key !in claimedCandidateKeys }

            val audioUpgradeTarget = if (entry.key.startsWith("audio:")) {
                ownerCandidates.firstOrNull { cand ->
                    cand.videoTrackSid != null &&
                        entry.audioTrackSid != null &&
                        cand.audioTrackSid == entry.audioTrackSid
                } ?: ownerCandidates.singleOrNull { it.videoTrackSid != null }
            } else {
                null
            }

            if (audioUpgradeTarget != null) {
                nextWatched[audioUpgradeTarget.key] = WatchedShareEntry(
                    key = audioUpgradeTarget.key,
                    ownerIdentity = audioUpgradeTarget.ownerIdentity,
                    audioTrackSid = audioUpgradeTarget.audioTrackSid,
                )
                claimedCandidateKeys.add(audioUpgradeTarget.key)
                return@forEach
            }

            if (pendingReconnectRecovery) {
                val reconnectTarget = ownerCandidates.firstOrNull { cand ->
                    entry.audioTrackSid != null && cand.audioTrackSid == entry.audioTrackSid
                } ?: ownerCandidates.singleOrNull()
                if (reconnectTarget != null) {
                    nextWatched[reconnectTarget.key] = WatchedShareEntry(
                        key = reconnectTarget.key,
                        ownerIdentity = reconnectTarget.ownerIdentity,
                        audioTrackSid = reconnectTarget.audioTrackSid,
                    )
                    claimedCandidateKeys.add(reconnectTarget.key)
                }
                return@forEach
            }

            if (reconnecting) {
                // Preserve watch selection across transient disconnect/reconnecting states.
                nextWatched[entry.key] = entry
            }
        }

        watchedEntries.clear()
        watchedEntries.putAll(nextWatched)
        pendingReconnectRecovery = false

        val sharesByOwner = LinkedHashMap<String, List<PairedRemoteScreenShare>>()
        val orderedShares = ArrayList<PairedRemoteScreenShare>()
        candidatesByOwner.forEach { (ownerId, candidates) ->
            val mapped = candidates.map { cand ->
                PairedRemoteScreenShare(
                    key = cand.key,
                    ownerIdentity = cand.ownerIdentity,
                    videoTrackSid = cand.videoTrackSid,
                    audioTrackSid = cand.audioTrackSid,
                    isWatching = cand.key in watchedEntries,
                )
            }
            sharesByOwner[ownerId] = mapped
            orderedShares.addAll(mapped)
        }

        // Build desired subscription set:
        // 1. All allowed ordinary MICROPHONE tracks on primary remote participants.
        // 2. Allowed video and paired SCREEN_SHARE_AUDIO tracks for opted-in watched shares only.
        val desiredSubscribedSids = LinkedHashSet<String>()
        primaryRemotes.forEach { remote ->
            remote.tracks.forEach { track ->
                if (track.kind == Track.Kind.AUDIO &&
                    track.source == Track.Source.MICROPHONE &&
                    track.subscriptionAllowed
                ) {
                    desiredSubscribedSids.add(track.sid)
                }
            }
        }

        orderedShares.forEach { share ->
            if (!share.isWatching) return@forEach
            share.videoTrackSid?.let { videoSid ->
                val videoTrack = allTracksBySid[videoSid]
                if (videoTrack != null && videoTrack.subscriptionAllowed && videoSid !in ownCompanionTrackSids) {
                    desiredSubscribedSids.add(videoSid)
                }
            }
            share.audioTrackSid?.let { audioSid ->
                val audioTrack = allTracksBySid[audioSid]
                if (audioTrack != null && audioTrack.subscriptionAllowed && audioSid !in ownCompanionTrackSids) {
                    desiredSubscribedSids.add(audioSid)
                }
            }
        }

        // Compute minimal setSubscribed mutations.
        requestedSubscriptions.keys.retainAll(allTracksBySid.keys)
        val changes = ArrayList<SubscriptionDecision>()
        val undesiredSubscribedAudioSids = LinkedHashSet<String>()

        allTracksBySid.values.forEach { track ->
            val wantSubscribed = track.sid in desiredSubscribedSids
            val lastRequested = requestedSubscriptions[track.sid]
            if (wantSubscribed) {
                if (!track.subscribed && lastRequested != true) {
                    changes.add(SubscriptionDecision(sid = track.sid, shouldSubscribe = true))
                    requestedSubscriptions[track.sid] = true
                } else if (track.subscribed) {
                    requestedSubscriptions[track.sid] = true
                }
            } else {
                if (track.kind == Track.Kind.AUDIO && track.subscribed) {
                    undesiredSubscribedAudioSids.add(track.sid)
                }
                if (track.subscribed || lastRequested == true) {
                    changes.add(SubscriptionDecision(sid = track.sid, shouldSubscribe = false))
                    requestedSubscriptions[track.sid] = false
                }
            }
        }

        return ScreenShareReconcileResult(
            sharesByOwner = sharesByOwner,
            orderedShares = orderedShares,
            watchedKeys = LinkedHashSet(watchedEntries.keys),
            desiredSubscribedSids = desiredSubscribedSids,
            subscriptionChanges = changes,
            undesiredSubscribedAudioSids = undesiredSubscribedAudioSids,
        )
    }
}
