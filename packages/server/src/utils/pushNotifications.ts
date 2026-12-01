import crypto from 'node:crypto';
import fs from 'node:fs';
import { and, eq, inArray } from 'drizzle-orm';
import {
  isMuteActive,
  ownsChosenStatus,
  resolveChannelNotificationPolicy,
  type DmMessageWithUser,
  type MessageWithUser,
  type NotificationSetting,
} from '@backspace/shared';
import { parseMentions } from '@backspace/shared/src/mentions.js';
import { parseDmSystemEvent } from '@backspace/shared/src/dmSystemEvents.js';
import { config } from '../config.js';
import { getDb, schema } from '../db/index.js';
import { computePermissions, isBanned, isDmMember, isMember, PermissionBits } from './permissions.js';
import { isGroupConversation } from './dmConversation.js';
import { rowToNotificationSetting } from '../routes/notificationSettings.js';

export type PushConversationType = 'dm' | 'group_dm' | 'channel' | 'voice_channel';

export interface PushDeliveryMessage {
  token: string;
  recipientUserId: string;
  data: Record<string, string>;
}

export type PushSendOutcome = 'sent' | 'unregistered' | 'failed';
export type PushTransport = (msg: PushDeliveryMessage) => Promise<PushSendOutcome>;

interface FcmCredentials {
  projectId: string;
  clientEmail: string;
  privateKey: string;
}

const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const OAUTH_TOKEN_URL = 'https://oauth2.googleapis.com/token';

let cachedCredentials: FcmCredentials | null | undefined;
let cachedAccessToken: { token: string; expiresAt: number } | null = null;
let testTransport: PushTransport | null = null;

export function setPushTransportForTest(transport: PushTransport | null): void {
  testTransport = transport;
}

function loadFcmCredentials(): FcmCredentials | null {
  if (cachedCredentials !== undefined) return cachedCredentials;
  if (config.push.fcmServiceAccountPath) {
    try {
      const raw = JSON.parse(fs.readFileSync(config.push.fcmServiceAccountPath, 'utf8')) as {
        project_id?: unknown;
        client_email?: unknown;
        private_key?: unknown;
      };
      if (
        typeof raw.project_id === 'string' && raw.project_id.trim()
        && typeof raw.client_email === 'string' && raw.client_email.trim()
        && typeof raw.private_key === 'string' && raw.private_key.trim()
      ) {
        cachedCredentials = {
          projectId: raw.project_id.trim(),
          clientEmail: raw.client_email.trim(),
          privateKey: raw.private_key,
        };
        return cachedCredentials;
      }
    } catch (err) {
      console.warn('[push] Failed to load FCM_SERVICE_ACCOUNT_PATH:', (err as Error).message);
    }
  }
  if (config.push.fcmProjectId && config.push.fcmClientEmail && config.push.fcmPrivateKey) {
    cachedCredentials = {
      projectId: config.push.fcmProjectId,
      clientEmail: config.push.fcmClientEmail,
      privateKey: config.push.fcmPrivateKey,
    };
    return cachedCredentials;
  }
  cachedCredentials = null;
  return null;
}

function base64Url(input: Buffer | string): string {
  const buf = typeof input === 'string' ? Buffer.from(input, 'utf8') : input;
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

async function getFcmAccessToken(creds: FcmCredentials): Promise<string> {
  const now = Date.now();
  if (cachedAccessToken && cachedAccessToken.expiresAt - 300_000 > now) {
    return cachedAccessToken.token;
  }
  const iat = Math.floor(now / 1000);
  const exp = iat + 3600;
  const header = base64Url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const claim = base64Url(JSON.stringify({
    iss: creds.clientEmail,
    scope: FCM_SCOPE,
    aud: OAUTH_TOKEN_URL,
    iat,
    exp,
  }));
  const unsigned = `${header}.${claim}`;
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  signer.end();
  const signature = base64Url(signer.sign(creds.privateKey));
  const assertion = `${unsigned}.${signature}`;

  const res = await fetch(OAUTH_TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion,
    }),
  });
  if (!res.ok) {
    throw new Error(`FCM OAuth token exchange failed (HTTP ${res.status})`);
  }
  const json = await res.json() as { access_token?: string; expires_in?: number };
  if (!json.access_token) {
    throw new Error('FCM OAuth response missing access_token');
  }
  cachedAccessToken = {
    token: json.access_token,
    expiresAt: now + (json.expires_in ?? 3600) * 1000,
  };
  return cachedAccessToken.token;
}

function isUnregisteredFcmError(status: number, bodyText: string): boolean {
  if (status === 404) return true;
  if (status !== 400) return false;
  try {
    const parsed = JSON.parse(bodyText) as {
      error?: { status?: string; details?: Array<{ errorCode?: string }> };
    };
    if (parsed.error?.status === 'NOT_FOUND') return true;
    const codes = parsed.error?.details?.map(d => d.errorCode) ?? [];
    return codes.includes('UNREGISTERED');
  } catch {
    return bodyText.includes('UNREGISTERED');
  }
}

async function sendViaFcmHttpV1(msg: PushDeliveryMessage): Promise<PushSendOutcome> {
  const creds = loadFcmCredentials();
  if (!creds) return 'failed';
  const accessToken = await getFcmAccessToken(creds);
  const url = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(creds.projectId)}/messages:send`;
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${accessToken}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({
      message: {
        token: msg.token,
        data: msg.data,
        android: {
          priority: 'HIGH',
          ttl: '3600s',
        },
      },
    }),
  });
  if (res.ok) return 'sent';
  const errBody = await res.text().catch(() => '');
  if (isUnregisteredFcmError(res.status, errBody)) return 'unregistered';
  console.warn(`[push] FCM send failed (HTTP ${res.status})`);
  return 'failed';
}

function isPushDeliveryConfigured(): boolean {
  return testTransport !== null || loadFcmCredentials() !== null;
}

async function dispatchPushBatch(messages: PushDeliveryMessage[]): Promise<void> {
  if (messages.length === 0) return;
  const transport = testTransport ?? sendViaFcmHttpV1;
  const db = getDb();
  await Promise.all(messages.map(async (msg) => {
    try {
      const outcome = await transport(msg);
      if (outcome === 'unregistered') {
        db.delete(schema.pushDevices).where(eq(schema.pushDevices.token, msg.token)).run();
      }
    } catch (err) {
      console.warn('[push] delivery error:', (err as Error).message);
    }
  }));
}

function senderDisplayName(user: { displayName?: string | null; username?: string } | undefined): string {
  const name = user?.displayName?.trim() || user?.username?.trim() || '';
  return name.slice(0, 80);
}

function hasTableSupport(): boolean {
  try {
    getDb().select({ token: schema.pushDevices.token }).from(schema.pushDevices).limit(1).get();
    return true;
  } catch {
    return false;
  }
}

export async function notifyChannelMessagePush(input: {
  spaceId: string;
  channelId: string;
  message: MessageWithUser;
}): Promise<void> {
  if (!isPushDeliveryConfigured()) return;
  if (input.message.type !== 'user') return;
  if (!hasTableSupport()) return;

  const db = getDb();
  const channel = db.select({
    id: schema.channels.id,
    spaceId: schema.channels.spaceId,
    name: schema.channels.name,
    type: schema.channels.type,
  })
    .from(schema.channels)
    .where(eq(schema.channels.id, input.channelId))
    .get();
  if (!channel || channel.spaceId !== input.spaceId) return;

  const space = db.select({ id: schema.spaces.id, name: schema.spaces.name })
    .from(schema.spaces)
    .where(eq(schema.spaces.id, input.spaceId))
    .get();
  if (!space) return;

  const memberRows = db.select({ userId: schema.spaceMembers.userId })
    .from(schema.spaceMembers)
    .where(eq(schema.spaceMembers.spaceId, input.spaceId))
    .all();

  const candidateIds = memberRows
    .map(m => m.userId)
    .filter(uid => uid !== input.message.userId);
  if (candidateIds.length === 0) return;

  const devices = db.select()
    .from(schema.pushDevices)
    .where(inArray(schema.pushDevices.userId, candidateIds))
    .all();
  if (devices.length === 0) return;

  const devicesByUser = new Map<string, string[]>();
  for (const d of devices) {
    const list = devicesByUser.get(d.userId) ?? [];
    list.push(d.token);
    devicesByUser.set(d.userId, list);
  }
  const userIdsWithDevices = [...devicesByUser.keys()];

  const userRows = db.select()
    .from(schema.users)
    .where(inArray(schema.users.id, userIdsWithDevices))
    .all();
  const userById = new Map(userRows.map(u => [u.id, u]));

  const settingRows = db.select()
    .from(schema.notificationSettings)
    .where(and(
      inArray(schema.notificationSettings.userId, userIdsWithDevices),
      eq(schema.notificationSettings.spaceId, input.spaceId),
    ))
    .all();

  const spaceSettings = new Map<string, NotificationSetting>();
  const channelSettings = new Map<string, NotificationSetting>();
  for (const row of settingRows) {
    const parsed = rowToNotificationSetting(row);
    if (row.channelId === null) spaceSettings.set(row.userId, parsed);
    else if (row.channelId === input.channelId) channelSettings.set(row.userId, parsed);
  }

  const parsedMentions = parseMentions(input.message.content);
  const stampedRoles = input.message.mentionRoleIds ?? [];
  const stampedEveryone = input.message.mentionEveryone === true;

  const roleAssignments = stampedRoles.length > 0
    ? db.select({ userId: schema.memberRoles.userId, roleId: schema.memberRoles.roleId })
      .from(schema.memberRoles)
      .where(and(
        eq(schema.memberRoles.spaceId, input.spaceId),
        inArray(schema.memberRoles.userId, userIdsWithDevices),
      ))
      .all()
    : [];
  const rolesByUser = new Map<string, Set<string>>();
  for (const r of roleAssignments) {
    const set = rolesByUser.get(r.userId) ?? new Set<string>();
    set.add(r.roleId);
    rolesByUser.set(r.userId, set);
  }

  const now = Date.now();
  const conversationType: PushConversationType = channel.type === 'voice' ? 'voice_channel' : 'channel';
  const authorName = senderDisplayName(input.message.user);
  const deliveries: PushDeliveryMessage[] = [];

  for (const recipientId of userIdsWithDevices) {
    if (recipientId === input.message.userId) continue;
    const user = userById.get(recipientId);
    if (!user || user.isDeleted === 1) continue;
    if (ownsChosenStatus(user) && user.chosenStatus === 'dnd') continue;
    if (!isMember(input.spaceId, recipientId) || isBanned(input.spaceId, recipientId)) continue;

    const perms = computePermissions(recipientId, input.spaceId, input.channelId);
    const canView = (perms & PermissionBits.VIEW_CHANNEL) !== 0n
      || (perms & PermissionBits.ADMINISTRATOR) !== 0n;
    if (!canView) continue;

    const policy = resolveChannelNotificationPolicy(
      spaceSettings.get(recipientId),
      channelSettings.get(recipientId),
      now,
    );
    if (policy.muted || policy.level === 'nothing') continue;

    const directMention = parsedMentions.userIds.has(recipientId);
    const everyoneMention = stampedEveryone && !policy.suppressEveryone;
    const recipientRoles = rolesByUser.get(recipientId);
    const roleMention = !policy.suppressRoles
      && stampedRoles.some(rid => recipientRoles?.has(rid) === true);
    const isMention = directMention || everyoneMention || roleMention;

    if (policy.level === 'mentions' && !isMention) continue;

    // Privacy default: never transmit message body/content or attachment previews.
    const data: Record<string, string> = {
      type: 'message',
      conversationType,
      conversationId: input.channelId,
      spaceId: input.spaceId,
      messageId: input.message.id,
      senderName: authorName,
      conversationName: channel.name.slice(0, 80),
      spaceName: space.name.slice(0, 80),
      isMention: isMention ? 'true' : 'false',
    };

    for (const token of devicesByUser.get(recipientId) ?? []) {
      deliveries.push({ token, recipientUserId: recipientId, data });
    }
  }

  await dispatchPushBatch(deliveries);
}

export async function notifyDmMessagePush(input: {
  dmChannelId: string;
  message: DmMessageWithUser;
}): Promise<void> {
  if (!isPushDeliveryConfigured()) return;
  if (!hasTableSupport()) return;

  if (input.message.type === 'system') {
    const parsed = parseDmSystemEvent(input.message.content);
    if (!parsed || parsed.event !== 'space_invite') return;
  } else if (input.message.type !== 'user') {
    return;
  }

  const db = getDb();
  const dmChannel = db.select({
    id: schema.dmChannels.id,
    ownerId: schema.dmChannels.ownerId,
    federatedId: schema.dmChannels.federatedId,
    name: schema.dmChannels.name,
    deletedAt: schema.dmChannels.deletedAt,
  })
    .from(schema.dmChannels)
    .where(eq(schema.dmChannels.id, input.dmChannelId))
    .get();
  if (!dmChannel || dmChannel.deletedAt !== null) return;

  const memberRows = db.select({ userId: schema.dmMembers.userId })
    .from(schema.dmMembers)
    .where(eq(schema.dmMembers.dmChannelId, input.dmChannelId))
    .all();

  const candidateIds = memberRows
    .map(m => m.userId)
    .filter(uid => uid !== input.message.userId);
  if (candidateIds.length === 0) return;

  const devices = db.select()
    .from(schema.pushDevices)
    .where(inArray(schema.pushDevices.userId, candidateIds))
    .all();
  if (devices.length === 0) return;

  const devicesByUser = new Map<string, string[]>();
  for (const d of devices) {
    const list = devicesByUser.get(d.userId) ?? [];
    list.push(d.token);
    devicesByUser.set(d.userId, list);
  }
  const userIdsWithDevices = [...devicesByUser.keys()];

  const userRows = db.select()
    .from(schema.users)
    .where(inArray(schema.users.id, userIdsWithDevices))
    .all();
  const userById = new Map(userRows.map(u => [u.id, u]));

  const dmSettingRows = db.select()
    .from(schema.dmNotificationSettings)
    .where(and(
      inArray(schema.dmNotificationSettings.userId, userIdsWithDevices),
      eq(schema.dmNotificationSettings.dmChannelId, input.dmChannelId),
    ))
    .all();
  const dmSettingsByUser = new Map(dmSettingRows.map(r => [r.userId, {
    muted: r.muted === 1,
    mutedUntil: r.muted === 1 ? r.mutedUntil ?? null : null,
  }]));

  const isGroup = isGroupConversation({
    owner_id: dmChannel.ownerId,
    federated_id: dmChannel.federatedId,
  });
  const conversationType: PushConversationType = isGroup ? 'group_dm' : 'dm';
  const authorName = senderDisplayName(input.message.user);
  const conversationName = isGroup
    ? (dmChannel.name?.trim() || '').slice(0, 80)
    : authorName;

  const now = Date.now();
  const deliveries: PushDeliveryMessage[] = [];

  for (const recipientId of userIdsWithDevices) {
    if (recipientId === input.message.userId) continue;
    const user = userById.get(recipientId);
    if (!user || user.isDeleted === 1) continue;
    if (ownsChosenStatus(user) && user.chosenStatus === 'dnd') continue;
    if (!isDmMember(input.dmChannelId, recipientId)) continue;
    if (isMuteActive(dmSettingsByUser.get(recipientId), now)) continue;

    // Privacy default: never transmit message body/content or attachment previews.
    const data: Record<string, string> = {
      type: 'message',
      conversationType,
      conversationId: input.dmChannelId,
      spaceId: '',
      messageId: input.message.id,
      senderName: authorName,
      conversationName,
      spaceName: '',
      isMention: 'false',
    };

    for (const token of devicesByUser.get(recipientId) ?? []) {
      deliveries.push({ token, recipientUserId: recipientId, data });
    }
  }

  await dispatchPushBatch(deliveries);
}
