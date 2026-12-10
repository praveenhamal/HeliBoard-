// SleekType Cloud Sync Backend (Email + Password + KV Storage)
// Supports up to 5 timestamped backups per account (oldest overwritten after 5).

const MAX_BLOB_SIZE = 5 * 1024 * 1024; // 5 MB
const MAX_BACKUPS_PER_USER = 5;

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);

    const corsHeaders = {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS',
      'Access-Control-Allow-Headers': 'Authorization, Content-Type',
    };

    if (request.method === 'OPTIONS') {
      return new Response(null, { headers: corsHeaders });
    }

    try {
      // 1. REGISTER
      if (url.pathname === '/auth/register' && request.method === 'POST') {
        const { email, passwordHash } = await request.json();
        if (!email || !passwordHash) {
          return jsonResponse({ error: 'Email and password required' }, 400, corsHeaders);
        }

        const normalizedEmail = email.trim().toLowerCase();
        const existing = await env.SYNC.get(`user:${normalizedEmail}`);
        if (existing) {
          return jsonResponse({ error: 'Account already exists. Please log in.' }, 409, corsHeaders);
        }

        const token = generateToken();
        const userData = {
          email: normalizedEmail,
          passwordHash: passwordHash,
          token: token,
          createdAt: Date.now(),
        };

        await env.SYNC.put(`user:${normalizedEmail}`, JSON.stringify(userData));
        await env.SYNC.put(`token:${token}`, normalizedEmail);

        return jsonResponse({ success: true, email: normalizedEmail, token: token }, 200, corsHeaders);
      }

      // 2. LOGIN
      if (url.pathname === '/auth/login' && request.method === 'POST') {
        const { email, passwordHash } = await request.json();
        if (!email || !passwordHash) {
          return jsonResponse({ error: 'Email and password required' }, 400, corsHeaders);
        }

        const normalizedEmail = email.trim().toLowerCase();
        const userJson = await env.SYNC.get(`user:${normalizedEmail}`);
        if (!userJson) {
          return jsonResponse({ error: 'No account found with this email' }, 404, corsHeaders);
        }

        const user = JSON.parse(userJson);
        if (user.passwordHash !== passwordHash) {
          return jsonResponse({ error: 'Incorrect password' }, 401, corsHeaders);
        }

        const token = generateToken();
        user.token = token;
        await env.SYNC.put(`user:${normalizedEmail}`, JSON.stringify(user));
        await env.SYNC.put(`token:${token}`, normalizedEmail);

        return jsonResponse({ success: true, email: normalizedEmail, token: token }, 200, corsHeaders);
      }

      // Authentication Middleware for Sync Endpoints
      const authHeader = request.headers.get('Authorization');
      if (!authHeader || !authHeader.startsWith('Bearer ')) {
        return jsonResponse({ error: 'Unauthorized: missing token' }, 401, corsHeaders);
      }

      const token = authHeader.substring(7).trim();
      const userEmail = await env.SYNC.get(`token:${token}`);
      if (!userEmail) {
        return jsonResponse({ error: 'Invalid or expired session. Please log in again.' }, 401, corsHeaders);
      }

      const legacyBackupKey = `backup:${userEmail}`;
      const listKey = `backups:${userEmail}`;

      // 3. LIST BACKUPS (up to 5 timestamps)
      if (url.pathname === '/sync/list' && request.method === 'GET') {
        const list = await getBackupList(env, listKey, legacyBackupKey);
        return jsonResponse({ success: true, backups: list }, 200, corsHeaders);
      }

      // 4. UPLOAD BACKUP (rolling 5-slot history)
      if (url.pathname === '/sync' && request.method === 'PUT') {
        const body = await request.arrayBuffer();
        if (body.byteLength === 0) {
          return jsonResponse({ error: 'Empty backup payload' }, 400, corsHeaders);
        }
        if (body.byteLength > MAX_BLOB_SIZE) {
          return jsonResponse({ error: 'Backup exceeds 5MB size limit' }, 413, corsHeaders);
        }

        const now = Date.now();
        const id = `${now}`;
        const metadata = { updatedAt: now, size: body.byteLength };
        await env.SYNC.put(`backup:${userEmail}:${id}`, body, { metadata });

        // Load existing list (migrating legacy single backup if present)
        let list = await getBackupList(env, listKey, legacyBackupKey);
        list.unshift({ id, createdAt: now, size: body.byteLength });
        list.sort((a, b) => b.createdAt - a.createdAt);

        // Enforce max 5 backups: delete oldest ones beyond limit
        while (list.length > MAX_BACKUPS_PER_USER) {
          const oldest = list.pop();
          if (oldest) {
            const keyToDelete = oldest.id === 'legacy' ? legacyBackupKey : `backup:${userEmail}:${oldest.id}`;
            await env.SYNC.delete(keyToDelete);
          }
        }

        await env.SYNC.put(listKey, JSON.stringify(list));

        return jsonResponse({ success: true, id, updatedAt: now, size: body.byteLength, backups: list }, 200, corsHeaders);
      }

      // 5. DOWNLOAD BACKUP (by ?id=... or latest)
      if (url.pathname === '/sync' && request.method === 'GET') {
        const requestedId = url.searchParams.get('id');
        let targetKey = null;

        if (requestedId) {
          targetKey = requestedId === 'legacy' ? legacyBackupKey : `backup:${userEmail}:${requestedId}`;
        } else {
          const list = await getBackupList(env, listKey, legacyBackupKey);
          if (list.length > 0) {
            targetKey = list[0].id === 'legacy' ? legacyBackupKey : `backup:${userEmail}:${list[0].id}`;
          }
        }

        if (!targetKey) {
          return jsonResponse({ error: 'No cloud backup found for this account.' }, 404, corsHeaders);
        }

        const { value, metadata } = await env.SYNC.getWithMetadata(targetKey, { type: 'arrayBuffer' });
        if (!value) {
          return jsonResponse({ error: 'No cloud backup found for this timestamp.' }, 404, corsHeaders);
        }

        return new Response(value, {
          headers: {
            ...corsHeaders,
            'Content-Type': 'application/octet-stream',
            'X-Updated-At': metadata?.updatedAt ? metadata.updatedAt.toString() : '0',
          },
        });
      }

      // 6. DELETE BACKUP (by ?id=... or all)
      if (url.pathname === '/sync' && request.method === 'DELETE') {
        const requestedId = url.searchParams.get('id');
        if (requestedId) {
          const keyToDelete = requestedId === 'legacy' ? legacyBackupKey : `backup:${userEmail}:${requestedId}`;
          await env.SYNC.delete(keyToDelete);
          let list = await getBackupList(env, listKey, legacyBackupKey);
          list = list.filter((b) => b.id !== requestedId);
          await env.SYNC.put(listKey, JSON.stringify(list));
        } else {
          const list = await getBackupList(env, listKey, legacyBackupKey);
          for (const item of list) {
            const keyToDelete = item.id === 'legacy' ? legacyBackupKey : `backup:${userEmail}:${item.id}`;
            await env.SYNC.delete(keyToDelete);
          }
          await env.SYNC.delete(listKey);
          await env.SYNC.delete(legacyBackupKey);
        }
        return jsonResponse({ success: true }, 200, corsHeaders);
      }

      return jsonResponse({ error: 'Endpoint not found' }, 404, corsHeaders);
    } catch (err) {
      return jsonResponse({ error: 'Server error: ' + err.message }, 500, corsHeaders);
    }
  },
};

async function getBackupList(env, listKey, legacyBackupKey) {
  const rawList = await env.SYNC.get(listKey);
  if (rawList) {
    try {
      const parsed = JSON.parse(rawList);
      if (Array.isArray(parsed)) {
        return parsed;
      }
    } catch (_) {}
  }

  // Fallback for existing single-slot backup before multi-backup upgrade
  const legacy = await env.SYNC.getWithMetadata(legacyBackupKey, { type: 'arrayBuffer' });
  if (legacy && legacy.value) {
    return [{
      id: 'legacy',
      createdAt: legacy.metadata?.updatedAt || 0,
      size: legacy.metadata?.size || legacy.value.byteLength,
    }];
  }
  return [];
}

function jsonResponse(data, status = 200, headers = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...headers, 'Content-Type': 'application/json' },
  });
}

function generateToken() {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  return Array.from(bytes).map((b) => b.toString(16).padStart(2, '0')).join('');
}
