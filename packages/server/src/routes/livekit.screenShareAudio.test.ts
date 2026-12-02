import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import Fastify, { type FastifyInstance } from 'fastify';
import jwt from 'jsonwebtoken';
import { TrackSource } from 'livekit-server-sdk';
import { PermissionBits } from '@backspace/shared/src/permissions.js';
import {
  SCREEN_SHARE_AUDIO_METADATA_KIND,
  screenShareAudioPublisherIdentity,
} from '@backspace/shared/src/livekit.js';
import { livekitRoutes } from './livekit.js';

const permissionMocks = vi.hoisted(() => ({
  getChannelSpaceId: vi.fn<(id: string) => string | null>(),
  hasPermission: vi.fn<() => boolean>(),
  computePermissions: vi.fn<() => bigint>(() => 0n),
  isDmMember: vi.fn<() => boolean>(),
}));

const state = vi.hoisted(() => ({
  dbRow: undefined as unknown,
  livekit: { apiKey: 'devkey', apiSecret: 'secret-value-at-least-32-chars-long', url: 'wss://lk.example' },
}));

vi.mock('../utils/auth.js', () => ({
  authenticate: async (request: { userId?: string; username?: string }) => {
    request.userId = 'user-42';
    request.username = 'alice';
  },
}));

vi.mock('../utils/permissions.js', async (importOriginal) => {
  const real = await importOriginal<typeof import('../utils/permissions.js')>();
  return {
    ...real,
    getChannelSpaceId: permissionMocks.getChannelSpaceId,
    hasPermission: permissionMocks.hasPermission,
    computePermissions: permissionMocks.computePermissions,
    isDmMember: permissionMocks.isDmMember,
  };
});

vi.mock('../db/index.js', () => {
  const chain: Record<string, unknown> = {};
  for (const name of ['select', 'from', 'where']) {
    chain[name] = () => chain;
  }
  chain.get = () => state.dbRow;
  return { getDb: () => chain, schema: { dmChannels: { id: 'id', federatedId: 'federatedId' } } };
});

vi.mock('../config.js', () => ({
  config: {
    get livekit() { return state.livekit; },
  },
}));

interface DecodedLiveKitToken {
  sub?: string;
  metadata?: string;
  video?: {
    room?: string;
    roomJoin?: boolean;
    canPublish?: boolean;
    canPublishSources?: string[];
    canSubscribe?: boolean;
    canPublishData?: boolean;
  };
}

const auth = { authorization: 'Bearer test' };
let app: FastifyInstance;

beforeEach(async () => {
  state.dbRow = undefined;
  permissionMocks.getChannelSpaceId.mockReset().mockReturnValue('space-1');
  permissionMocks.hasPermission.mockReset().mockReturnValue(true);
  permissionMocks.isDmMember.mockReset().mockReturnValue(true);
  permissionMocks.computePermissions.mockReset().mockReturnValue(
    PermissionBits.CONNECT | PermissionBits.SPEAK | PermissionBits.STREAM,
  );
  app = Fastify();
  await app.register(livekitRoutes);
  await app.ready();
});

afterEach(async () => {
  await app.close();
});

describe('POST /api/livekit/token dedicated screen_share_audio publisher', () => {
  it('mints a scoped SCREEN_SHARE_AUDIO-only companion token with owner metadata', async () => {
    const res = await app.inject({
      method: 'POST',
      url: '/api/livekit/token',
      headers: auth,
      payload: { channelId: 'vc-1', purpose: 'screen_share_audio' },
    });

    expect(res.statusCode).toBe(200);
    const body = res.json<{ token: string; url: string }>();
    expect(body.url).toBe('wss://lk.example');

    const decoded = jwt.verify(body.token, state.livekit.apiSecret) as DecodedLiveKitToken;
    expect(decoded.sub).toBe(screenShareAudioPublisherIdentity('user-42:alice'));
    expect(JSON.parse(decoded.metadata ?? '{}')).toEqual({
      kind: SCREEN_SHARE_AUDIO_METADATA_KIND,
      ownerIdentity: 'user-42:alice',
      ownerUserId: 'user-42',
    });
    expect(decoded.video?.room).toBe('vc-1');
    expect(decoded.video?.roomJoin).toBe(true);
    expect(decoded.video?.canPublish).toBe(true);
    expect(decoded.video?.canSubscribe).toBe(false);
    expect(decoded.video?.canPublishData).toBe(false);
    // livekit-server-sdk serializes TrackSource enum into JWT video.canPublishSources
    expect(decoded.video?.canPublishSources).toEqual([
      expect.stringMatching(/screen_share_audio/i),
    ]);
    // Ensure TrackSource.SCREEN_SHARE_AUDIO is the only allowed publish source
    expect(TrackSource.SCREEN_SHARE_AUDIO).toBeDefined();
  });

  it('rejects screen_share_audio token when user lacks STREAM permission', async () => {
    permissionMocks.computePermissions.mockReturnValue(PermissionBits.CONNECT | PermissionBits.SPEAK);
    const res = await app.inject({
      method: 'POST',
      url: '/api/livekit/token',
      headers: auth,
      payload: { channelId: 'vc-1', purpose: 'screen_share_audio' },
    });

    expect(res.statusCode).toBe(403);
    expect(res.json()).toMatchObject({
      code: 'missing_permission',
      details: { permission: 'STREAM' },
    });
  });

  it('rejects unknown purpose values with validation_failed', async () => {
    const res = await app.inject({
      method: 'POST',
      url: '/api/livekit/token',
      headers: auth,
      payload: { channelId: 'vc-1', purpose: 'invalid_purpose' },
    });

    expect(res.statusCode).toBe(400);
    expect(res.json()).toMatchObject({ code: 'validation_failed' });
  });

  it('keeps default voice token behavior unchanged when purpose is omitted', async () => {
    const res = await app.inject({
      method: 'POST',
      url: '/api/livekit/token',
      headers: auth,
      payload: { channelId: 'vc-1' },
    });

    expect(res.statusCode).toBe(200);
    const body = res.json<{ token: string }>();
    const decoded = jwt.verify(body.token, state.livekit.apiSecret) as DecodedLiveKitToken;
    expect(decoded.sub).toBe('user-42:alice');
    expect(decoded.video?.canSubscribe).toBe(true);
    expect(decoded.video?.canPublishData).toBe(true);
  });
});
