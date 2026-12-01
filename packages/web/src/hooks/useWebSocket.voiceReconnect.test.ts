import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConnectionState as LiveKitConnectionState } from 'livekit-client';
import type { ServerEvent, User } from '@backspace/shared';

const lkMocks = vi.hoisted(() => ({
  activeRoom: null as { state: LiveKitConnectionState } | null,
}));

vi.mock('./useLiveKit', () => ({
  getActiveRoom: () => lkMocks.activeRoom,
}));

vi.mock('../audio/AudioManager', () => ({
  AudioManager: {
    getInstance: vi.fn().mockReturnValue({
      setOutputDevice: vi.fn(),
      setVolume: vi.fn(),
      playSound: vi.fn(() => Promise.resolve(null)),
    }),
  },
}));

class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static all: FakeWebSocket[] = [];
  readyState = FakeWebSocket.CONNECTING;
  sent: Array<Record<string, unknown>> = [];
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: (() => void) | null = null;
  onerror: (() => void) | null = null;
  constructor(public url: string) { FakeWebSocket.all.push(this); }
  send(data: string): void { this.sent.push(JSON.parse(data) as Record<string, unknown>); }
  close(): void { this.readyState = FakeWebSocket.CLOSED; }
  open(): void { this.readyState = FakeWebSocket.OPEN; this.onopen?.(); }
  deliver(event: Record<string, unknown>): void { this.onmessage?.({ data: JSON.stringify(event) }); }
}

class InertWorker {
  onmessage: (() => void) | null = null;
  postMessage(): void {}
  terminate(): void {}
}

vi.stubGlobal('WebSocket', FakeWebSocket);
vi.stubGlobal('Worker', InertWorker);
vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: () => 'blob:heartbeat', revokeObjectURL: () => {} }));

const { connectInstance, disconnectInstance } = await import('./useWebSocket');
const { useAuthStore } = await import('../stores/authStore');
const { useSpaceStore } = await import('../stores/spaceStore');
const { useVoiceStore } = await import('../stores/voiceStore');

const me = {
  id: 'u-1',
  username: 'alice',
  displayName: 'Alice',
  avatar: null,
  banner: null,
  accentColor: null,
  avatarColor: null,
  bio: null,
  status: 'online',
  customStatus: null,
  isAdmin: false,
  createdAt: 1,
  homeInstance: null,
  homeUserId: null,
  replicatedInstances: [],
} as User;

const VOICE_CHANNEL = 'vc-1';

function readyPayload(voiceStates: Record<string, string[]>): Record<string, unknown> {
  return {
    type: 'ready',
    user: me,
    spaces: [],
    dmChannels: [],
    folders: [],
    spaceLayout: null,
    layoutUpdatedAt: null,
    voiceStates,
    voiceChannelElapsedSeconds: {},
    voiceUserStates: {},
    spaceVoiceStates: {},
    readStates: [],
    activeCalls: [],
    userActivities: {},
    rejectedPeerOrigins: [],
    awaitingApprovalPeerOrigins: [],
    activePeerOrigins: [],
    pendingApprovalCount: 0,
  } satisfies Partial<Record<keyof Extract<ServerEvent, { type: 'ready' }> | 'type', unknown>>;
}

function openHomeSocket(): FakeWebSocket {
  connectInstance('', 'token-home');
  const ws = FakeWebSocket.all.at(-1)!;
  ws.open();
  return ws;
}

beforeEach(() => {
  FakeWebSocket.all = [];
  lkMocks.activeRoom = null;
  vi.spyOn(console, 'error').mockImplementation(() => {});
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  useAuthStore.setState({ user: me, trueHomeStatus: null, myRowIds: new Map() });
  useSpaceStore.setState({
    spaces: [],
    channels: [],
    channelOriginMap: new Map([[VOICE_CHANNEL, '']]),
    channelToSpaceMap: new Map([[VOICE_CHANNEL, 'sp-1']]),
  });
  useVoiceStore.setState({
    ...useVoiceStore.getInitialState(),
    currentVoiceChannelId: null,
    voiceConnectionStatus: 'disconnected',
    isLiveKitConnected: false,
  });
});

afterEach(() => {
  disconnectInstance('');
  useAuthStore.setState({ user: null, trueHomeStatus: null, myRowIds: new Map() });
  useVoiceStore.getState().reset();
  vi.restoreAllMocks();
});

describe('space voice rebind on WebSocket ready', () => {
  it('re-sends voice_join on a replacement socket even when ready still lists us in grace', () => {
    lkMocks.activeRoom = { state: LiveKitConnectionState.Connected };
    useVoiceStore.setState({
      currentVoiceChannelId: VOICE_CHANNEL,
      voiceConnectionStatus: 'connected',
      isLiveKitConnected: true,
    });

    const ws = openHomeSocket();
    ws.deliver(readyPayload({ [VOICE_CHANNEL]: [me.id] }));

    expect(ws.sent).toContainEqual({ type: 'voice_join', channelId: VOICE_CHANNEL });
    expect(ws.sent).toContainEqual(expect.objectContaining({ type: 'voice_status' }));
  });

  it('does not re-send voice_join on a refresh ready over the same socket when server already knows us', () => {
    lkMocks.activeRoom = { state: LiveKitConnectionState.Connected };
    useVoiceStore.setState({
      currentVoiceChannelId: VOICE_CHANNEL,
      voiceConnectionStatus: 'connected',
      isLiveKitConnected: true,
    });

    const ws = openHomeSocket();
    ws.deliver(readyPayload({ [VOICE_CHANNEL]: [me.id] }));
    ws.sent = [];

    ws.deliver(readyPayload({ [VOICE_CHANNEL]: [me.id] }));

    expect(ws.sent.filter((e) => e.type === 'voice_join')).toHaveLength(0);
  });

  it('does not send voice_join when a dropped session is only retained for manual retry', () => {
    lkMocks.activeRoom = null;
    useVoiceStore.setState({
      currentVoiceChannelId: VOICE_CHANNEL,
      voiceConnectionStatus: 'disconnected',
      isLiveKitConnected: false,
      connectionError: 'network_disconnect',
    });

    const ws = openHomeSocket();
    ws.deliver(readyPayload({ [VOICE_CHANNEL]: [me.id] }));

    expect(ws.sent.filter((e) => e.type === 'voice_join')).toHaveLength(0);
  });

  it('does not send voice_join from an ordinary tab not in voice', () => {
    const ws = openHomeSocket();
    ws.deliver(readyPayload({ [VOICE_CHANNEL]: [me.id] }));

    expect(ws.sent.filter((e) => e.type === 'voice_join')).toHaveLength(0);
  });
});
