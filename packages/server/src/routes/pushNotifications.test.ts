import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest';
import Fastify, { type FastifyInstance } from 'fastify';
import Database from 'better-sqlite3';
import { drizzle } from 'drizzle-orm/better-sqlite3';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import * as schema from '../db/schema.js';
import { setWorkerId } from '../utils/snowflake.js';
import { DEFAULT_EVERYONE_PERMISSIONS, PermissionBits, permissionsToString } from '@backspace/shared/src/permissions.js';
import { setPushTransportForTest, type PushDeliveryMessage, type PushSendOutcome } from '../utils/pushNotifications.js';

setWorkerId(7);

const __dirname = path.dirname(fileURLToPath(import.meta.url));

type TestDb = ReturnType<typeof drizzle<typeof schema>>;
let sqlite: Database.Database;
let testDb: TestDb;
let currentUserId = 'alice';

vi.mock('../db/index.js', () => ({
  getDb: () => testDb,
  getRawDb: () => sqlite,
  schema,
}));

vi.mock('../utils/auth.js', () => ({
  authenticate: async (req: { userId?: string; username?: string }) => {
    req.userId = currentUserId;
    req.username = currentUserId;
  },
  verifyJwt: vi.fn(),
}));

vi.mock('../utils/embedResolver.js', async (importActual) => {
  const actual = await importActual<typeof import('../utils/embedResolver.js')>();
  return {
    ...actual,
    resolveEmbeds: vi.fn(async () => {}),
    reResolveEmbeds: vi.fn(async () => {}),
  };
});

vi.mock('../utils/federationOutbox.js', async (importActual) => {
  const actual = await importActual<typeof import('../utils/federationOutbox.js')>();
  return {
    ...actual,
    queueDmRelay: vi.fn(),
    sendTypingRelay: vi.fn(),
  };
});

vi.mock('../ws/handler.js', () => ({
  connectionManager: {
    sendToUser: vi.fn(),
    sendToChannel: vi.fn(),
    sendToDmMembers: vi.fn(),
    sendToSpace: vi.fn(),
  },
}));

function applyMigrations(db: Database.Database): void {
  const migrationsDir = path.resolve(__dirname, '../../drizzle');
  const files = fs.readdirSync(migrationsDir).filter(f => f.endsWith('.sql')).sort();
  for (const f of files) {
    const sqlText = fs.readFileSync(path.join(migrationsDir, f), 'utf8');
    for (const stmt of sqlText.split(/-->\s*statement-breakpoint/)) {
      const clean = stmt.trim();
      if (clean) db.exec(clean);
    }
  }
}

const NOW = 1_800_000_000_000;
const SPACE_ID = 'space-1';
const TEXT_CHAN = 'chan-text';
const VOICE_CHAN = 'chan-voice';
const PRIVATE_CHAN = 'chan-private';
const DM_ONE = 'dm-1on1';
const DM_GROUP = 'dm-group';

let app: FastifyInstance;
let sentPushes: PushDeliveryMessage[] = [];
let nextOutcome: (msg: PushDeliveryMessage) => PushSendOutcome = () => 'sent';

async function flushAsync(): Promise<void> {
  await new Promise(resolve => setTimeout(resolve, 15));
}

function seedUser(id: string, opts?: { isAdmin?: number; chosenStatus?: string }): void {
  testDb.insert(schema.users).values({
    id,
    username: id,
    displayName: id.toUpperCase(),
    passwordHash: 'x',
    isAdmin: opts?.isAdmin ?? 0,
    chosenStatus: opts?.chosenStatus ?? 'online',
    createdAt: NOW,
  }).run();
}

async function registerToken(userId: string, token: string, deviceId = `dev-${userId}`, previousToken?: string) {
  currentUserId = userId;
  return app.inject({
    method: 'POST',
    url: '/api/users/@me/push-devices',
    payload: { token, platform: 'android', deviceId, ...(previousToken ? { previousToken } : {}) },
  });
}

beforeEach(async () => {
  sentPushes = [];
  nextOutcome = () => 'sent';
  setPushTransportForTest(async (msg) => {
    sentPushes.push(msg);
    return nextOutcome(msg);
  });

  sqlite = new Database(':memory:');
  sqlite.pragma('foreign_keys = ON');
  applyMigrations(sqlite);
  testDb = drizzle(sqlite, { schema });
  currentUserId = 'alice';

  seedUser('alice');
  seedUser('bob');
  seedUser('carol');
  seedUser('outsider');
  seedUser('admin_outsider', { isAdmin: 1 });
  seedUser('dnd_user', { chosenStatus: 'dnd' });

  testDb.insert(schema.spaces).values({ id: SPACE_ID, name: 'Main Space', ownerId: 'alice', createdAt: NOW }).run();
  testDb.insert(schema.roles).values({
    id: SPACE_ID,
    spaceId: SPACE_ID,
    name: '@everyone',
    position: 0,
    permissions: permissionsToString(DEFAULT_EVERYONE_PERMISSIONS),
    createdAt: NOW,
  }).run();
  for (const uid of ['alice', 'bob', 'carol', 'dnd_user']) {
    testDb.insert(schema.spaceMembers).values({ spaceId: SPACE_ID, userId: uid, joinedAt: NOW }).run();
  }

  testDb.insert(schema.channels).values([
    { id: TEXT_CHAN, spaceId: SPACE_ID, name: 'general', type: 'text', createdAt: NOW },
    { id: VOICE_CHAN, spaceId: SPACE_ID, name: 'lounge', type: 'voice', createdAt: NOW },
    { id: PRIVATE_CHAN, spaceId: SPACE_ID, name: 'mods', type: 'text', createdAt: NOW },
  ]).run();

  // Deny bob VIEW_CHANNEL on PRIVATE_CHAN
  testDb.insert(schema.channelOverrides).values({
    channelId: PRIVATE_CHAN,
    targetType: 'member',
    targetId: 'bob',
    allow: '0',
    deny: permissionsToString(PermissionBits.VIEW_CHANNEL),
  }).run();

  // Seed 1:1 DM (alice + bob) and Group DM (alice + bob + carol)
  testDb.insert(schema.dmChannels).values([
    { id: DM_ONE, ownerId: null, federatedId: '0123456789abcdef0123456789abcdef', createdAt: NOW },
    { id: DM_GROUP, ownerId: 'alice', name: 'Squad', createdAt: NOW },
  ]).run();
  testDb.insert(schema.dmMembers).values([
    { dmChannelId: DM_ONE, userId: 'alice' },
    { dmChannelId: DM_ONE, userId: 'bob' },
    { dmChannelId: DM_GROUP, userId: 'alice' },
    { dmChannelId: DM_GROUP, userId: 'bob' },
    { dmChannelId: DM_GROUP, userId: 'carol' },
  ]).run();

  const { pushDevicesRoutes } = await import('./pushDevices.js');
  const { notificationSettingsRoutes } = await import('./notificationSettings.js');
  const { messageRoutes } = await import('./messages.js');
  const { dmRoutes } = await import('./dm.js');

  app = Fastify();
  await app.register(pushDevicesRoutes);
  await app.register(notificationSettingsRoutes);
  await app.register(messageRoutes);
  await app.register(dmRoutes);

  for (const uid of ['alice', 'bob', 'carol', 'outsider', 'admin_outsider', 'dnd_user']) {
    const res = await registerToken(uid, `fcm-token-${uid}-12345678901234567890`);
    expect(res.statusCode).toBe(200);
  }
});

afterEach(async () => {
  setPushTransportForTest(null);
  await app.close();
  sqlite.close();
});

describe('push device lifecycle', () => {
  it('rotates tokens, reassigns shared device tokens, and scopes deletes to owner', async () => {
    const rot = await registerToken('bob', 'fcm-token-bob-rotated-123456789012', 'dev-bob', 'fcm-token-bob-12345678901234567890');
    expect(rot.statusCode).toBe(200);
    const bobRows = testDb.select().from(schema.pushDevices).all().filter(r => r.userId === 'bob');
    expect(bobRows.map(r => r.token)).toEqual(['fcm-token-bob-rotated-123456789012']);

    // Outsider cannot remove bob's token
    currentUserId = 'outsider';
    const delOther = await app.inject({
      method: 'DELETE',
      url: '/api/users/@me/push-devices',
      payload: { token: 'fcm-token-bob-rotated-123456789012' },
    });
    expect(delOther.statusCode).toBe(200);
    expect(delOther.json()).toEqual({ removed: 0 });

    // Shared device login reassigns token to carol so bob stops receiving pushes there
    const takeover = await registerToken('carol', 'fcm-token-bob-rotated-123456789012', 'dev-shared');
    expect(takeover.statusCode).toBe(200);
    const owner = testDb.select().from(schema.pushDevices).all().find(r => r.token === 'fcm-token-bob-rotated-123456789012');
    expect(owner?.userId).toBe('carol');
  });

  it('prunes UNREGISTERED tokens after FCM permanent failure', async () => {
    nextOutcome = (msg) => (msg.recipientUserId === 'bob' ? 'unregistered' : 'sent');
    currentUserId = 'alice';
    const res = await app.inject({ method: 'POST', url: `/api/dm/${DM_ONE}/messages`, payload: { content: 'ping' } });
    expect(res.statusCode).toBe(201);
    await flushAsync();
    const remaining = testDb.select().from(schema.pushDevices).all().filter(r => r.userId === 'bob');
    expect(remaining).toHaveLength(0);
  });
});

describe('1-on-1 DM and group DM push notifications', () => {
  it('notifies recipient without message preview, excludes sender, and does not notify on edit', async () => {
    currentUserId = 'alice';
    const res = await app.inject({
      method: 'POST',
      url: `/api/dm/${DM_ONE}/messages`,
      payload: { content: 'super-secret-dm-body' },
    });
    expect(res.statusCode).toBe(201);
    await flushAsync();

    expect(sentPushes).toHaveLength(1);
    expect(sentPushes[0]).toMatchObject({
      recipientUserId: 'bob',
      data: { type: 'message', conversationType: 'dm', conversationId: DM_ONE },
    });
    expect(JSON.stringify(sentPushes[0]?.data)).not.toContain('super-secret-dm-body');

    // Editing a DM message must not trigger a push
    sentPushes = [];
    const msgId = res.json<{ id: string }>().id;
    const edit = await app.inject({
      method: 'PATCH',
      url: `/api/dm/messages/${msgId}`,
      payload: { content: 'edited-secret-body' },
    });
    expect(edit.statusCode).toBe(200);
    await flushAsync();
    expect(sentPushes).toHaveLength(0);
  });

  it('suppresses muted 1-on-1 DM and refuses non-member preference/message access', async () => {
    // Outsider cannot mute or message a DM they do not belong to
    currentUserId = 'outsider';
    const badMute = await app.inject({
      method: 'PATCH',
      url: `/api/dm/${DM_ONE}/notification-settings`,
      payload: { mute: 'indefinite' },
    });
    expect(badMute.statusCode).toBe(403);
    const badMsg = await app.inject({
      method: 'POST',
      url: `/api/dm/${DM_ONE}/messages`,
      payload: { content: 'intrusion' },
    });
    expect(badMsg.statusCode).toBe(403);
    await flushAsync();
    expect(sentPushes).toHaveLength(0);

    // Bob mutes 1:1 DM
    currentUserId = 'bob';
    const muteRes = await app.inject({
      method: 'PATCH',
      url: `/api/dm/${DM_ONE}/notification-settings`,
      payload: { mute: 'indefinite' },
    });
    expect(muteRes.statusCode).toBe(200);
    expect(muteRes.json()).toMatchObject({ dmChannelId: DM_ONE, muted: true });

    const listRes = await app.inject({ method: 'GET', url: '/api/users/@me/notification-settings' });
    expect(listRes.statusCode).toBe(200);
    expect(listRes.json().dmSettings).toEqual([expect.objectContaining({ dmChannelId: DM_ONE, muted: true })]);

    currentUserId = 'alice';
    const sendRes = await app.inject({
      method: 'POST',
      url: `/api/dm/${DM_ONE}/messages`,
      payload: { content: 'muted dm test' },
    });
    expect(sendRes.statusCode).toBe(201);
    await flushAsync();
    expect(sentPushes).toHaveLength(0);
  });

  it('skips muted group DM member while still notifying unmuted members', async () => {
    currentUserId = 'bob';
    const muteRes = await app.inject({
      method: 'PATCH',
      url: `/api/dm/${DM_GROUP}/notification-settings`,
      payload: { mute: 'indefinite' },
    });
    expect(muteRes.statusCode).toBe(200);

    currentUserId = 'alice';
    const res = await app.inject({
      method: 'POST',
      url: `/api/dm/${DM_GROUP}/messages`,
      payload: { content: 'group secret' },
    });
    expect(res.statusCode).toBe(201);
    await flushAsync();

    expect(sentPushes.map(p => p.recipientUserId)).toEqual(['carol']);
    expect(sentPushes[0]?.data.conversationType).toBe('group_dm');
    expect(JSON.stringify(sentPushes[0]?.data)).not.toContain('group secret');
  });
});

describe('space text and voice chat channel push notifications', () => {
  it('enforces channel level, mute, DND, permissions, membership, and no-edit push', async () => {
    // Enable all messages for bob, carol, dnd_user on TEXT_CHAN; then mute carol
    for (const uid of ['bob', 'carol', 'dnd_user']) {
      currentUserId = uid;
      const r = await app.inject({
        method: 'PATCH',
        url: `/api/channels/${TEXT_CHAN}/notification-settings`,
        payload: { level: 'all' },
      });
      expect(r.statusCode).toBe(200);
    }
    currentUserId = 'carol';
    await app.inject({
      method: 'PATCH',
      url: `/api/channels/${TEXT_CHAN}/notification-settings`,
      payload: { mute: 'indefinite' },
    });

    currentUserId = 'alice';
    const post = await app.inject({
      method: 'POST',
      url: `/api/channels/${TEXT_CHAN}/messages`,
      payload: { content: 'confidential channel body' },
    });
    expect(post.statusCode).toBe(201);
    await flushAsync();

    // Only bob receives push (alice=sender, carol=muted, dnd_user=DND, outsider/admin_outsider=not space members)
    expect(sentPushes.map(p => p.recipientUserId)).toEqual(['bob']);
    expect(sentPushes[0]?.data).toMatchObject({
      conversationType: 'channel',
      conversationId: TEXT_CHAN,
      spaceId: SPACE_ID,
    });
    expect(JSON.stringify(sentPushes[0]?.data)).not.toContain('confidential channel body');

    // Editing channel message triggers zero pushes
    sentPushes = [];
    const msgId = post.json<{ id: string }>().id;
    const edit = await app.inject({
      method: 'PATCH',
      url: `/api/messages/${msgId}`,
      payload: { content: 'edited channel body' },
    });
    expect(edit.statusCode).toBe(200);
    await flushAsync();
    expect(sentPushes).toHaveLength(0);
  });

  it('never notifies users denied VIEW_CHANNEL or unauthorized senders', async () => {
    currentUserId = 'carol';
    await app.inject({
      method: 'PATCH',
      url: `/api/channels/${PRIVATE_CHAN}/notification-settings`,
      payload: { level: 'all' },
    });

    // Bob is denied VIEW_CHANNEL -> PATCH preferences refused with 403 and no push delivered even if mentioned
    currentUserId = 'bob';
    const deniedPref = await app.inject({
      method: 'PATCH',
      url: `/api/channels/${PRIVATE_CHAN}/notification-settings`,
      payload: { level: 'all' },
    });
    expect(deniedPref.statusCode).toBe(403);

    currentUserId = 'outsider';
    const unauthPost = await app.inject({
      method: 'POST',
      url: `/api/channels/${PRIVATE_CHAN}/messages`,
      payload: { content: 'unauthorized attempt' },
    });
    expect(unauthPost.statusCode).toBe(403);
    await flushAsync();
    expect(sentPushes).toHaveLength(0);

    currentUserId = 'alice';
    const post = await app.inject({
      method: 'POST',
      url: `/api/channels/${PRIVATE_CHAN}/messages`,
      payload: { content: 'ping <@bob> in private channel' },
    });
    expect(post.statusCode).toBe(201);
    await flushAsync();
    expect(sentPushes.map(p => p.recipientUserId)).toEqual(['carol']);
  });

  it('supports space voice chat channels and respects channel mute', async () => {
    for (const uid of ['bob', 'carol']) {
      currentUserId = uid;
      const r = await app.inject({
        method: 'PATCH',
        url: `/api/channels/${VOICE_CHAN}/notification-settings`,
        payload: { level: 'all' },
      });
      expect(r.statusCode).toBe(200);
    }
    // Mute voice channel for bob
    currentUserId = 'bob';
    await app.inject({
      method: 'PATCH',
      url: `/api/channels/${VOICE_CHAN}/notification-settings`,
      payload: { mute: 'indefinite' },
    });

    currentUserId = 'alice';
    const post = await app.inject({
      method: 'POST',
      url: `/api/channels/${VOICE_CHAN}/messages`,
      payload: { content: 'voice chat link' },
    });
    expect(post.statusCode).toBe(201);
    await flushAsync();

    expect(sentPushes.map(p => p.recipientUserId)).toEqual(['carol']);
    expect(sentPushes[0]?.data).toMatchObject({
      conversationType: 'voice_channel',
      conversationId: VOICE_CHAN,
      spaceId: SPACE_ID,
    });
    expect(JSON.stringify(sentPushes[0]?.data)).not.toContain('voice chat link');
  });
});
