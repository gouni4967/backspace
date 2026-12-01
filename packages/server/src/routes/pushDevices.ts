import type { FastifyInstance, FastifyRequest } from 'fastify';
import { and, eq, ne, or } from 'drizzle-orm';
import type {
  PushPlatform,
  RegisterPushDeviceRequest,
  RegisterPushDeviceResponse,
  UnregisterPushDeviceRequest,
  UnregisterPushDeviceResponse,
} from '@backspace/shared';
import { getDb, schema } from '../db/index.js';
import { authenticate } from '../utils/auth.js';
import { sendError } from '../utils/httpErrors.js';

const TOKEN_MIN_LEN = 20;
const TOKEN_MAX_LEN = 4096;
const DEVICE_ID_MAX_LEN = 128;

function normalizeToken(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  if (trimmed.length < TOKEN_MIN_LEN || trimmed.length > TOKEN_MAX_LEN) return null;
  if (/\s/.test(trimmed)) return null;
  return trimmed;
}

function normalizeDeviceId(value: unknown): string | null | undefined {
  if (value === undefined || value === null || value === '') return undefined;
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  if (trimmed.length === 0 || trimmed.length > DEVICE_ID_MAX_LEN) return null;
  return trimmed;
}

function normalizePlatform(value: unknown): PushPlatform | null {
  if (value === undefined) return 'android';
  return value === 'android' ? 'android' : null;
}

export async function pushDevicesRoutes(app: FastifyInstance): Promise<void> {
  // POST /api/users/@me/push-devices: register or rotate the caller's mobile push token.
  app.post<{ Body: RegisterPushDeviceRequest }>('/api/users/@me/push-devices', {
    preHandler: authenticate,
    config: {
      rateLimit: {
        max: 30,
        timeWindow: '1 minute',
        keyGenerator: (request: FastifyRequest) => request.ip,
      },
    },
  }, async (request, reply) => {
    const body = request.body;
    if (typeof body !== 'object' || body === null || Array.isArray(body)) {
      return sendError(reply, 400, 'validation_failed');
    }

    const token = normalizeToken(body.token);
    const platform = normalizePlatform(body.platform);
    const deviceId = normalizeDeviceId(body.deviceId);
    const previousToken = body.previousToken === undefined ? undefined : normalizeToken(body.previousToken);

    if (!token || !platform || deviceId === null || previousToken === null) {
      return sendError(reply, 400, 'validation_failed');
    }

    const db = getDb();
    const now = Date.now();
    const t = schema.pushDevices;

    db.transaction((tx) => {
      if (previousToken && previousToken !== token) {
        tx.delete(t)
          .where(and(eq(t.userId, request.userId), eq(t.token, previousToken)))
          .run();
      }
      if (deviceId) {
        tx.delete(t)
          .where(and(eq(t.userId, request.userId), eq(t.deviceId, deviceId), ne(t.token, token)))
          .run();
      }
      // Upsert by token: reassigns userId if another account previously used this physical device.
      tx.insert(t)
        .values({
          token,
          userId: request.userId,
          platform,
          deviceId: deviceId ?? null,
          createdAt: now,
          updatedAt: now,
        })
        .onConflictDoUpdate({
          target: t.token,
          set: {
            userId: request.userId,
            platform,
            deviceId: deviceId ?? null,
            updatedAt: now,
          },
        })
        .run();
    });

    const response: RegisterPushDeviceResponse = {
      registered: true,
      platform,
      updatedAt: now,
    };
    return reply.code(200).send(response);
  });

  // DELETE /api/users/@me/push-devices: unregister one token or device owned by the caller.
  app.delete<{ Body?: UnregisterPushDeviceRequest; Querystring?: { token?: string; deviceId?: string } }>(
    '/api/users/@me/push-devices',
    {
      preHandler: authenticate,
      config: {
        rateLimit: {
          max: 30,
          timeWindow: '1 minute',
          keyGenerator: (request: FastifyRequest) => request.ip,
        },
      },
    },
    async (request, reply) => {
      const rawToken = request.body?.token ?? request.query?.token;
      const rawDeviceId = request.body?.deviceId ?? request.query?.deviceId;
      const token = rawToken === undefined ? undefined : normalizeToken(rawToken);
      const deviceId = rawDeviceId === undefined ? undefined : normalizeDeviceId(rawDeviceId);

      if (token === null || deviceId === null || (!token && !deviceId)) {
        return sendError(reply, 400, 'validation_failed');
      }

      const db = getDb();
      const t = schema.pushDevices;
      const match = token && deviceId
        ? or(eq(t.token, token), eq(t.deviceId, deviceId))
        : token
          ? eq(t.token, token)
          : eq(t.deviceId, deviceId!);

      const result = db.delete(t)
        .where(and(eq(t.userId, request.userId), match))
        .run();

      const response: UnregisterPushDeviceResponse = { removed: result.changes };
      return reply.code(200).send(response);
    },
  );
}
