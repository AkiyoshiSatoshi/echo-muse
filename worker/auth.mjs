// Hardcoded administrator X usernames (normalized to lowercase).
export const ADMIN_USERNAMES = Object.freeze(['nuits_jp']);

export const SESSION_COOKIE_NAME = 'em_session';
export const OAUTH_COOKIE_NAME = 'em_oauth';
export const SESSION_TTL_SECONDS = 60 * 60 * 24 * 7; // 7 days
export const OAUTH_TTL_SECONDS = 60 * 10; // 10 minutes

const X_AUTHORIZE_URL = 'https://x.com/i/oauth2/authorize';
const X_TOKEN_URL = 'https://api.x.com/2/oauth2/token';
const X_USER_ME_URL = 'https://api.x.com/2/users/me?user.fields=profile_image_url';
const X_OAUTH_SCOPES = 'users.read tweet.read';

const encoder = new TextEncoder();
const decoder = new TextDecoder();

export function normalizeUsername(username) {
  return typeof username === 'string' ? username.trim().replace(/^@/, '').toLowerCase() : '';
}

export function isAdminUsername(username) {
  const normalized = normalizeUsername(username);
  return normalized !== '' && ADMIN_USERNAMES.includes(normalized);
}

export function toBase64Url(bytes) {
  let binary = '';
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

export function fromBase64Url(text) {
  if (typeof text !== 'string' || !/^[A-Za-z0-9_-]+$/.test(text)) {
    return null;
  }
  const padded = text.replaceAll('-', '+').replaceAll('_', '/') + '='.repeat((4 - (text.length % 4)) % 4);
  try {
    const binary = atob(padded);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

export function randomToken(byteLength = 32) {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  return toBase64Url(bytes);
}

export async function sha256Base64Url(value) {
  const digest = await crypto.subtle.digest('SHA-256', encoder.encode(value));
  return toBase64Url(new Uint8Array(digest));
}

async function importHmacKey(secret) {
  return crypto.subtle.importKey(
    'raw',
    encoder.encode(secret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign', 'verify'],
  );
}

export async function signPayload(payload, secret) {
  const data = toBase64Url(encoder.encode(JSON.stringify(payload)));
  const key = await importHmacKey(secret);
  const sig = await crypto.subtle.sign('HMAC', key, encoder.encode(data));
  return `${data}.${toBase64Url(new Uint8Array(sig))}`;
}

export async function verifyPayload(token, secret, nowSeconds = Math.floor(Date.now() / 1000)) {
  if (typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 2) return null;
  const [data, sigPart] = parts;
  const sigBytes = fromBase64Url(sigPart);
  if (!sigBytes) return null;

  const key = await importHmacKey(secret);
  const valid = await crypto.subtle.verify('HMAC', key, sigBytes, encoder.encode(data));
  if (!valid) return null;

  const jsonBytes = fromBase64Url(data);
  if (!jsonBytes) return null;
  try {
    const payload = JSON.parse(decoder.decode(jsonBytes));
    if (!payload || typeof payload !== 'object') return null;
    if (typeof payload.exp === 'number' && payload.exp <= nowSeconds) return null;
    return payload;
  } catch {
    return null;
  }
}

export function timingSafeEqualStrings(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const ab = encoder.encode(a);
  const bb = encoder.encode(b);
  if (ab.length !== bb.length) return false;
  let diff = 0;
  for (let i = 0; i < ab.length; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

export function parseCookies(cookieHeader) {
  const map = new Map();
  if (!cookieHeader) return map;
  for (const part of cookieHeader.split(';')) {
    const eq = part.indexOf('=');
    if (eq === -1) continue;
    const name = part.slice(0, eq).trim();
    const value = part.slice(eq + 1).trim();
    if (name) map.set(name, value);
  }
  return map;
}

export function serializeCookie(name, value, { maxAge, path = '/', secure = true, httpOnly = true, sameSite = 'Lax' } = {}) {
  const parts = [`${name}=${value}`, `Path=${path}`, `SameSite=${sameSite}`];
  if (typeof maxAge === 'number') parts.push(`Max-Age=${maxAge}`);
  if (httpOnly) parts.push('HttpOnly');
  if (secure) parts.push('Secure');
  return parts.join('; ');
}

export function sanitizeNextPath(raw) {
  if (typeof raw !== 'string') return '/';
  const trimmed = raw.trim();
  if (!trimmed.startsWith('/') || trimmed.startsWith('//') || trimmed.includes('\\')) return '/';
  if (/[\u0000-\u001f\u007f]/.test(trimmed)) return '/';
  if (trimmed.startsWith('/auth/')) return '/';
  return trimmed;
}

export function isSameOriginPost(request, requestUrl) {
  const origin = request.headers.get('Origin');
  if (origin) {
    return origin === requestUrl.origin;
  }
  const fetchSite = request.headers.get('Sec-Fetch-Site');
  if (fetchSite) {
    return fetchSite === 'same-origin';
  }
  return false;
}

function isSecureRequest(url) {
  return url.protocol === 'https:';
}

function redirectWithError(origin, path, code, extraHeaders = []) {
  const target = new URL(sanitizeNextPath(path), origin);
  target.searchParams.set('auth_error', code);
  const headers = new Headers({
    Location: target.pathname + target.search,
    'Cache-Control': 'no-store',
  });
  for (const [k, v] of extraHeaders) headers.append(k, v);
  return new Response(null, { status: 302, headers });
}

export async function readSession(request, env, nowSeconds = Math.floor(Date.now() / 1000)) {
  if (!env?.SESSION_SECRET) return null;
  const cookies = parseCookies(request.headers.get('Cookie'));
  const raw = cookies.get(SESSION_COOKIE_NAME);
  if (!raw) return null;
  const payload = await verifyPayload(raw, env.SESSION_SECRET, nowSeconds);
  if (!payload || payload.v !== 1 || typeof payload.sub !== 'string' || typeof payload.username !== 'string') {
    return null;
  }
  return {
    user: {
      id: payload.sub,
      username: payload.username,
      name: typeof payload.name === 'string' && payload.name ? payload.name : payload.username,
      avatarUrl: typeof payload.avatarUrl === 'string' ? payload.avatarUrl : null,
    },
    isAdmin: isAdminUsername(payload.username),
    issuedAt: typeof payload.iat === 'number' ? payload.iat : null,
    expiresAt: typeof payload.exp === 'number' ? payload.exp : null,
  };
}

export async function startXLogin(request, env) {
  const url = new URL(request.url);
  if (!env?.X_CLIENT_ID || !env?.X_CLIENT_SECRET || !env?.SESSION_SECRET) {
    return redirectWithError(url.origin, '/', 'config_missing');
  }

  const next = sanitizeNextPath(url.searchParams.get('next') ?? '/');
  const state = randomToken(24);
  const codeVerifier = randomToken(32);
  const codeChallenge = await sha256Base64Url(codeVerifier);
  const now = Math.floor(Date.now() / 1000);

  const oauthCookieValue = await signPayload(
    { state, codeVerifier, next, exp: now + OAUTH_TTL_SECONDS },
    env.SESSION_SECRET,
  );

  const redirectUri = `${url.origin}/auth/x/callback`;
  const authorizeUrl = new URL(X_AUTHORIZE_URL);
  authorizeUrl.searchParams.set('response_type', 'code');
  authorizeUrl.searchParams.set('client_id', env.X_CLIENT_ID);
  authorizeUrl.searchParams.set('redirect_uri', redirectUri);
  authorizeUrl.searchParams.set('scope', X_OAUTH_SCOPES);
  authorizeUrl.searchParams.set('state', state);
  authorizeUrl.searchParams.set('code_challenge', codeChallenge);
  authorizeUrl.searchParams.set('code_challenge_method', 'S256');

  const headers = new Headers({
    Location: authorizeUrl.toString(),
    'Cache-Control': 'no-store',
  });
  headers.append(
    'Set-Cookie',
    serializeCookie(OAUTH_COOKIE_NAME, oauthCookieValue, {
      maxAge: OAUTH_TTL_SECONDS,
      path: '/auth/x/callback',
      secure: isSecureRequest(url),
    }),
  );

  return new Response(null, { status: 302, headers });
}

export async function handleXCallback(request, env, fetchImpl = fetch) {
  const url = new URL(request.url);
  const secure = isSecureRequest(url);
  const clearOauthHeader = [
    'Set-Cookie',
    serializeCookie(OAUTH_COOKIE_NAME, '', { maxAge: 0, path: '/auth/x/callback', secure }),
  ];

  if (!env?.X_CLIENT_ID || !env?.X_CLIENT_SECRET || !env?.SESSION_SECRET) {
    return redirectWithError(url.origin, '/', 'config_missing', [clearOauthHeader]);
  }

  const error = url.searchParams.get('error');
  if (error) {
    const code = error === 'access_denied' ? 'cancelled' : 'oauth_failed';
    return redirectWithError(url.origin, '/', code, [clearOauthHeader]);
  }

  const code = url.searchParams.get('code');
  const state = url.searchParams.get('state');
  const cookies = parseCookies(request.headers.get('Cookie'));
  const rawOauthCookie = cookies.get(OAUTH_COOKIE_NAME);
  if (!code || !state || !rawOauthCookie) {
    return redirectWithError(url.origin, '/', 'invalid_state', [clearOauthHeader]);
  }

  const oauthState = await verifyPayload(rawOauthCookie, env.SESSION_SECRET);
  if (!oauthState || !timingSafeEqualStrings(state, oauthState.state) || typeof oauthState.codeVerifier !== 'string') {
    return redirectWithError(url.origin, '/', 'invalid_state', [clearOauthHeader]);
  }

  const redirectUri = `${url.origin}/auth/x/callback`;
  const basicAuth = btoa(`${env.X_CLIENT_ID}:${env.X_CLIENT_SECRET}`);
  const tokenBody = new URLSearchParams({
    grant_type: 'authorization_code',
    code,
    redirect_uri: redirectUri,
    code_verifier: oauthState.codeVerifier,
  });

  const tokenRes = await fetchImpl(X_TOKEN_URL, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/x-www-form-urlencoded',
      Authorization: `Basic ${basicAuth}`,
    },
    body: tokenBody.toString(),
  });

  if (!tokenRes.ok) {
    return redirectWithError(url.origin, '/', 'token_exchange_failed', [clearOauthHeader]);
  }

  const tokenData = await tokenRes.json().catch(() => null);
  const accessToken = tokenData?.access_token;
  if (typeof accessToken !== 'string' || !accessToken) {
    return redirectWithError(url.origin, '/', 'token_exchange_failed', [clearOauthHeader]);
  }

  const userRes = await fetchImpl(X_USER_ME_URL, {
    headers: {
      Authorization: `Bearer ${accessToken}`,
    },
  });

  if (!userRes.ok) {
    return redirectWithError(url.origin, '/', 'profile_fetch_failed', [clearOauthHeader]);
  }

  const userJson = await userRes.json().catch(() => null);
  const user = userJson?.data;
  if (!user || typeof user.id !== 'string' || typeof user.username !== 'string' || !user.username) {
    return redirectWithError(url.origin, '/', 'profile_fetch_failed', [clearOauthHeader]);
  }

  const now = Math.floor(Date.now() / 1000);
  const sessionToken = await signPayload(
    {
      v: 1,
      sub: user.id,
      username: user.username,
      name: typeof user.name === 'string' && user.name ? user.name : user.username,
      avatarUrl: typeof user.profile_image_url === 'string' ? user.profile_image_url : null,
      iat: now,
      exp: now + SESSION_TTL_SECONDS,
    },
    env.SESSION_SECRET,
  );

  const next = sanitizeNextPath(oauthState.next ?? '/');
  const headers = new Headers({
    Location: next,
    'Cache-Control': 'no-store',
  });
  headers.append(clearOauthHeader[0], clearOauthHeader[1]);
  headers.append(
    'Set-Cookie',
    serializeCookie(SESSION_COOKIE_NAME, sessionToken, {
      maxAge: SESSION_TTL_SECONDS,
      path: '/',
      secure,
    }),
  );

  return new Response(null, { status: 302, headers });
}

export function handleLogout(request) {
  const url = new URL(request.url);
  if (!isSameOriginPost(request, url)) {
    return new Response(JSON.stringify({ error: 'forbidden' }), {
      status: 403,
      headers: {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
      },
    });
  }

  const clearSession = serializeCookie(SESSION_COOKIE_NAME, '', {
    maxAge: 0,
    path: '/',
    secure: isSecureRequest(url),
  });

  const accept = request.headers.get('Accept') ?? '';
  if (accept.includes('application/json')) {
    const headers = new Headers({
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    });
    headers.append('Set-Cookie', clearSession);
    return new Response(JSON.stringify({ ok: true }), { status: 200, headers });
  }

  const headers = new Headers({
    Location: '/',
    'Cache-Control': 'no-store',
  });
  headers.append('Set-Cookie', clearSession);
  return new Response(null, { status: 303, headers });
}
