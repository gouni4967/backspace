import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Room, RoomEvent, DisconnectReason, Track } from 'livekit-client';
import {
  buildScreenShareAudioPublisherMetadata,
  screenShareAudioPublisherIdentity,
} from '@backspace/shared/src/livekit';
import { deriveGridTiles, setStreamSubscription, useLiveKit } from './useLiveKit';
import { useVoiceStore } from '../stores/voiceStore';

const mocks = vi.hoisted(() => ({
  token: vi.fn(),
  connect: vi.fn(),
  disconnect: vi.fn(),
  audio: {
    releaseInputStream: vi.fn(),
    resumeContext: vi.fn(),
    setVoiceProcessing: vi.fn(),
    setRnnoiseEnabled: vi.fn(),
    setInputDevice: vi.fn(),
    setInputVolume: vi.fn(),
    onResumed: vi.fn(() => vi.fn()),
    onInputTrackEnded: vi.fn(() => vi.fn()),
    getStreamGeneration: () => 1,
    getFreshTrack: () => null,
  },
}));

vi.mock('livekit-client', async (importOriginal) => {
  const sdk = await importOriginal<typeof import('livekit-client')>();
  return {
    ...sdk,
    Room: class extends sdk.Room {
      connect = mocks.connect;
      disconnect = mocks.disconnect;
    },
  };
});
vi.mock('../audio/AudioManager', () => ({ AudioManager: { getInstance: () => mocks.audio } }));
vi.mock('../audio/SpeakingDetector', () => ({
  SpeakingDetector: { getInstance: () => ({ clear: vi.fn(), syncTracks: vi.fn() }) },
}));
vi.mock('./useWebSocket', () => ({ wsSend: vi.fn() }));
vi.mock('../utils/voice', () => ({ broadcastVoiceStatus: vi.fn(), clearSpaceVoiceForDmCall: vi.fn() }));
vi.mock('../utils/hwOverdrive', () => ({ deactivate: vi.fn() }));
vi.mock('../stores/spaceStore', () => ({
  getApiForOrigin: () => ({ livekit: { token: mocks.token, dmToken: mocks.token } }),
  getChannelOrigin: () => '',
  getMyUserIdForOrigin: () => 'me',
  useSpaceStore: { getState: () => ({ channelToSpaceMap: new Map(), members: [], dmChannels: [] }) },
}));

function makeTrack(id: string) {
  return { id, readyState: 'live' } as unknown as MediaStreamTrack;
}

function makePub(
  sid: string,
  source: Track.Source,
  opts: { subscribed?: boolean; muted?: boolean; trackId?: string } = {},
) {
  const pub = {
    trackSid: sid,
    source,
    isMuted: opts.muted ?? false,
    isSubscribed: opts.subscribed ?? false,
    track: opts.trackId ? { mediaStreamTrack: makeTrack(opts.trackId), detach: vi.fn() } : undefined,
    setSubscribed: vi.fn((next: boolean) => {
      pub.isSubscribed = next;
    }),
  };
  return pub;
}

beforeEach(() => {
  vi.clearAllMocks();
  mocks.token.mockResolvedValue({ token: 'test', url: 'wss://example.invalid' });
  mocks.audio.resumeContext.mockResolvedValue(undefined);
  mocks.audio.setRnnoiseEnabled.mockResolvedValue(undefined);
  mocks.audio.setInputDevice.mockResolvedValue(null);
  mocks.connect.mockResolvedValue(undefined);
  mocks.disconnect.mockImplementation(async function (this: Room) {
    this.emit(RoomEvent.Disconnected, DisconnectReason.CLIENT_INITIATED);
  });
  useVoiceStore.setState({ ...useVoiceStore.getInitialState(), isMuted: false });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

describe('dedicated screen_share_audio companion association on PC/web', () => {
  it('folds companion SCREEN_SHARE_AUDIO into the owner stream tile while keeping mic untouched and hiding the companion participant', async () => {
    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });

    const room = result.current.room!;
    Object.defineProperty(room.localParticipant, 'identity', { value: 'me:viewer', configurable: true });

    const ownerIdentity = 'u7:android_sharer';
    const companionIdentity = screenShareAudioPublisherIdentity(ownerIdentity);

    const micPub = makePub('mic-1', Track.Source.Microphone, { subscribed: true, trackId: 'mst-mic' });
    const videoPub = makePub('vid-1', Track.Source.ScreenShare, { subscribed: true, trackId: 'mst-video' });
    const companionAudioPub = makePub('aud-1', Track.Source.ScreenShareAudio, { subscribed: true, trackId: 'mst-share-audio' });

    const owner = {
      identity: ownerIdentity,
      metadata: '',
      isMicrophoneEnabled: true,
      isCameraEnabled: false,
      trackPublications: new Map([
        ['mic-1', micPub],
        ['vid-1', videoPub],
      ]),
    };
    const companion = {
      identity: companionIdentity,
      metadata: buildScreenShareAudioPublisherMetadata(ownerIdentity, 'u7'),
      isMicrophoneEnabled: false,
      isCameraEnabled: false,
      trackPublications: new Map([['aud-1', companionAudioPub]]),
    };

    (room.remoteParticipants as Map<string, unknown>).set(ownerIdentity, owner);
    (room.remoteParticipants as Map<string, unknown>).set(companionIdentity, companion);

    act(() => {
      room.emit(RoomEvent.ParticipantConnected, companion as never);
    });

    const participants = useVoiceStore.getState().participants;
    expect(participants.map((p) => p.identity)).toEqual(['me:viewer', ownerIdentity]);

    const remoteOwner = participants.find((p) => p.identity === ownerIdentity)!;
    expect(remoteOwner.isScreenSharing).toBe(true);
    expect(remoteOwner.audioTrack?.id).toBe('mst-mic');
    expect(remoteOwner.screenTrack?.id).toBe('mst-video');
    expect(remoteOwner.screenAudioTrack?.id).toBe('mst-share-audio');

    const tiles = deriveGridTiles(participants);
    const streamTiles = tiles.filter((t) => t.kind === 'stream');
    expect(streamTiles).toHaveLength(1);
    expect(streamTiles[0]!.key).toBe(`${ownerIdentity}:stream`);
    expect(streamTiles[0]!.screenAudioTrack?.id).toBe('mst-share-audio');
  });

  it('subscribes and unsubscribes companion audio alongside owner video and auto-subscribes late companion audio while watching', async () => {
    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });

    const room = result.current.room!;
    Object.defineProperty(room.localParticipant, 'identity', { value: 'me:viewer', configurable: true });

    const ownerIdentity = 'u7:android_sharer';
    const companionIdentity = screenShareAudioPublisherIdentity(ownerIdentity);
    const videoPub = makePub('vid-1', Track.Source.ScreenShare, { subscribed: false, trackId: 'mst-video' });
    const companionAudioPub = makePub('aud-1', Track.Source.ScreenShareAudio, { subscribed: false, trackId: 'mst-share-audio' });

    const owner = {
      identity: ownerIdentity,
      metadata: '',
      isMicrophoneEnabled: true,
      isCameraEnabled: false,
      trackPublications: new Map([['vid-1', videoPub]]),
    };
    const companion = {
      identity: companionIdentity,
      metadata: buildScreenShareAudioPublisherMetadata(ownerIdentity, 'u7'),
      isMicrophoneEnabled: false,
      isCameraEnabled: false,
      trackPublications: new Map([['aud-1', companionAudioPub]]),
    };

    (room.remoteParticipants as Map<string, unknown>).set(ownerIdentity, owner);
    (room.remoteParticipants as Map<string, unknown>).set(companionIdentity, companion);

    // Watch stream -> subscribes both owner ScreenShare and companion ScreenShareAudio
    setStreamSubscription(room, ownerIdentity, true);
    expect(videoPub.setSubscribed).toHaveBeenCalledWith(true);
    expect(companionAudioPub.setSubscribed).toHaveBeenCalledWith(true);

    // Unwatch stream -> unsubscribes both
    setStreamSubscription(room, ownerIdentity, false);
    expect(videoPub.setSubscribed).toHaveBeenLastCalledWith(false);
    expect(companionAudioPub.setSubscribed).toHaveBeenLastCalledWith(false);

    // Mid-stream opt-in audio arriving while already watching -> auto-subscribes companion audio
    useVoiceStore.getState().watchStream('u7');
    const lateAudioPub = makePub('aud-2', Track.Source.ScreenShareAudio, { subscribed: false, trackId: 'mst-late-audio' });
    companion.trackPublications.set('aud-2', lateAudioPub);
    act(() => {
      room.emit(RoomEvent.TrackPublished, lateAudioPub as never, companion as never);
    });
    expect(lateAudioPub.setSubscribed).toHaveBeenCalledWith(true);
  });

  it('does not clear owner voice status when companion disconnects', async () => {
    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });

    const room = result.current.room!;
    Object.defineProperty(room.localParticipant, 'identity', { value: 'me:viewer', configurable: true });

    const ownerIdentity = 'u7:android_sharer';
    const companionIdentity = screenShareAudioPublisherIdentity(ownerIdentity);
    useVoiceStore.getState().setVoiceUserStatus('u7', true, false, false, true);

    const owner = {
      identity: ownerIdentity,
      metadata: '',
      isMicrophoneEnabled: false,
      isCameraEnabled: false,
      trackPublications: new Map([
        ['vid-1', makePub('vid-1', Track.Source.ScreenShare, { subscribed: true, trackId: 'mst-video' })],
      ]),
    };
    const companion = {
      identity: companionIdentity,
      metadata: buildScreenShareAudioPublisherMetadata(ownerIdentity, 'u7'),
      isMicrophoneEnabled: false,
      isCameraEnabled: false,
      trackPublications: new Map(),
    };

    (room.remoteParticipants as Map<string, unknown>).set(ownerIdentity, owner);
    (room.remoteParticipants as Map<string, unknown>).set(companionIdentity, companion);

    act(() => {
      (room.remoteParticipants as Map<string, unknown>).delete(companionIdentity);
      room.emit(RoomEvent.ParticipantDisconnected, companion as never);
    });

    expect(useVoiceStore.getState().voiceUserStates.get('u7')).toEqual({
      isMuted: true,
      isDeafened: false,
      isCameraOn: false,
      isScreenSharing: true,
    });
  });
});
