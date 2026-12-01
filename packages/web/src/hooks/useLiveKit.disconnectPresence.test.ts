import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DisconnectReason, Room, RoomEvent } from 'livekit-client';
import { useLiveKit } from './useLiveKit';
import { useVoiceStore } from '../stores/voiceStore';

const mocks = vi.hoisted(() => ({
  token: vi.fn(),
  connect: vi.fn(),
  disconnect: vi.fn(),
  wsSend: vi.fn(),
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
    playSound: vi.fn(),
  },
  space: {
    channelToSpaceMap: new Map<string, string>([['vc-1', 'sp-1']]),
    members: [] as unknown[],
    dmChannels: [] as unknown[],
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
vi.mock('./useWebSocket', () => ({ wsSend: mocks.wsSend }));
vi.mock('../utils/voice', () => ({ broadcastVoiceStatus: vi.fn(), clearSpaceVoiceForDmCall: vi.fn() }));
vi.mock('../utils/hwOverdrive', () => ({ activate: vi.fn(), deactivate: vi.fn() }));
vi.mock('../stores/spaceStore', () => ({
  getApiForOrigin: () => ({ livekit: { token: mocks.token, dmToken: mocks.token } }),
  getChannelOrigin: () => '',
  getMyUserIdForOrigin: () => 'u-1',
  useSpaceStore: { getState: () => mocks.space },
}));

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
  useVoiceStore.setState({
    ...useVoiceStore.getInitialState(),
    currentVoiceChannelId: 'vc-1',
    isMuted: true,
  });
});

afterEach(() => {
  cleanup();
  useVoiceStore.getState().reset();
  vi.restoreAllMocks();
});

describe('useLiveKit disconnect presence cleanup', () => {
  it('sends voice_leave when LiveKit drops unexpectedly so server does not retain a ghost occupant', async () => {
    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });
    const room = result.current.room!;
    mocks.wsSend.mockClear();

    act(() => { room.emit(RoomEvent.Disconnected, DisconnectReason.SIGNAL_CLOSE); });

    expect(mocks.wsSend).toHaveBeenCalledWith({ type: 'voice_leave' }, '');
    expect(useVoiceStore.getState().currentVoiceChannelId).toBe('vc-1');
    expect(useVoiceStore.getState().connectionError).toBe('network_disconnect');
  });

  it('does not send voice_leave on same-account displacement (DUPLICATE_IDENTITY)', async () => {
    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });
    const room = result.current.room!;
    mocks.wsSend.mockClear();

    act(() => { room.emit(RoomEvent.Disconnected, DisconnectReason.DUPLICATE_IDENTITY); });

    expect(mocks.wsSend).not.toHaveBeenCalledWith({ type: 'voice_leave' }, expect.anything());
    expect(useVoiceStore.getState().currentVoiceChannelId).toBeNull();
  });

  it('does not send voice_leave if initial LiveKit connect fails before registration', async () => {
    mocks.connect.mockImplementationOnce(async function (this: Room) {
      this.emit(RoomEvent.Disconnected, DisconnectReason.JOIN_FAILURE);
      throw new Error('join failed');
    });

    const { result } = renderHook(() => useLiveKit());
    await act(async () => { await result.current.connect('vc-1'); });

    expect(mocks.wsSend).not.toHaveBeenCalledWith({ type: 'voice_leave' }, expect.anything());
  });
});
