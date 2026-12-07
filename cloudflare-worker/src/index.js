// SleekType Cloud Sync Backend (Email + Password + KV Storage)
// Zero third-party services. Zero email APIs. Fast & completely independent.

const MAX_BLOB_SIZE = 5 * 1024 * 1024; // 5 MB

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

      const backupKey = `backup:${userEmail}`;

      // 3. UPLOAD BACKUP
      if (url.pathname === '/sync' && request.method === 'PUT') {
        const body = await request.arrayBuffer();
        if (body.byteLength === 0) {
          return jsonResponse({ error: 'Empty backup payload' }, 400, corsHeaders);
        }
        if (body.byteLength > MAX_BLOB_SIZE) {
          return jsonResponse({ error: 'Backup exceeds 5MB size limit' }, 413, corsHeaders);
        }

        const now = Date.now();
        const metadata = { updatedAt: now, size: body.byteLength };
        await env.SYNC.put(backupKey, body, { metadata });

        return jsonResponse({ success: true, updatedAt: now, size: body.byteLength }, 200, corsHeaders);
      }

      // 4. DOWNLOAD BACKUP
      if (url.pathname === '/sync' && request.method === 'GET') {
        const { value, metadata } = await env.SYNC.getWithMetadata(backupKey, { type: 'arrayBuffer' });
        if (!value) {
          return jsonResponse({ error: 'No cloud backup found for this account.' }, 404, corsHeaders);
        }

        return new Response(value, {
          headers: {
            ...corsHeaders,
            'Content-Type': 'application/octet-stream',
            'X-Updated-At': metadata?.updatedAt ? metadata.updatedAt.toString() : '0',
          },
        });
      }

      // 5. DELETE BACKUP
      if (url.pathname === '/sync' && request.method === 'DELETE') {
        await env.SYNC.delete(backupKey);
        return jsonResponse({ success: true }, 200, corsHeaders);
      }

      return jsonResponse({ error: 'Endpoint not found' }, 404, corsHeaders);
    } catch (err) {
      return jsonResponse({ error: 'Server error: ' + err.message }, 500, corsHeaders);
    }
  },
};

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
