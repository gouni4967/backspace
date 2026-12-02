/**
 * Shared LiveKit identity and metadata helpers for the dedicated secondary
 * `SCREEN_SHARE_AUDIO` publisher used by Android clients (where libwebrtc binds
 * one `AudioDeviceModule` per `Room`, so microphone capture and Android 10+
 * `AudioPlaybackCapture` require isolated LiveKit rooms to keep tracks distinct).
 */

export const SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX = ':screen_share_audio';
export const SCREEN_SHARE_AUDIO_METADATA_KIND = 'screen_share_audio';

export interface ScreenShareAudioPublisherMetadata {
  kind: typeof SCREEN_SHARE_AUDIO_METADATA_KIND;
  ownerIdentity: string;
  ownerUserId: string;
}

/** Derive the companion LiveKit identity for a sharer's primary identity. */
export function screenShareAudioPublisherIdentity(ownerIdentity: string): string {
  return `${ownerIdentity}${SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX}`;
}

/** True when `identity` is a server-minted dedicated screen-share-audio publisher. */
export function isScreenShareAudioPublisherIdentity(identity: string | null | undefined): boolean {
  if (!identity) return false;
  return (
    identity.length > SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX.length &&
    identity.endsWith(SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX)
  );
}

/**
 * Resolve the primary sharer's LiveKit identity for a dedicated screen-share-audio
 * publisher, or null for any regular participant.
 *
 * Ownership is anchored to the server-signed identity suffix (`:screen_share_audio`)
 * so no client can forge ownership of another participant. When metadata is also
 * present and valid, it must agree with the identity-derived owner.
 */
export function screenShareAudioOwnerIdentity(
  identity: string | null | undefined,
  metadata?: string | null,
): string | null {
  if (!identity || !isScreenShareAudioPublisherIdentity(identity)) return null;
  const derivedOwner = identity.slice(0, -SCREEN_SHARE_AUDIO_IDENTITY_SUFFIX.length);
  if (!derivedOwner) return null;

  if (metadata && metadata.trim().length > 0) {
    try {
      const parsed = JSON.parse(metadata) as Record<string, unknown>;
      if (parsed.kind !== SCREEN_SHARE_AUDIO_METADATA_KIND) return null;
      if (typeof parsed.ownerIdentity === 'string' && parsed.ownerIdentity !== derivedOwner) {
        return null;
      }
    } catch {
      // Ignore malformed metadata; server-signed identity suffix remains authoritative.
    }
  }

  return derivedOwner;
}

export function buildScreenShareAudioPublisherMetadata(
  ownerIdentity: string,
  ownerUserId: string,
): string {
  const payload: ScreenShareAudioPublisherMetadata = {
    kind: SCREEN_SHARE_AUDIO_METADATA_KIND,
    ownerIdentity,
    ownerUserId,
  };
  return JSON.stringify(payload);
}
