import test from 'node:test';
import assert from 'node:assert/strict';

import {
  ADMIN_USERNAMES,
  OAUTH_COOKIE_NAME,
  SESSION_COOKIE_NAME,
  isAdminUsername,
  sanitizeNextPath,
  sha256Base64Url,
  signPayload,
  verifyPayload,
} from './auth.mjs';
import { createWorkerHandler } from './index.mjs';

const TEST_ENV = {
  X_CLIENT_ID: 'test-client-id',
  X_CLIENT_SECRET: 'test-client-secret',
  SESSION_SECRET: '0123456789abcdef0123456789abcdef0123456789abcdef',
};

function getSetCookies(response) {
  if (typeof response.headers.getSetCookie === 'function') {
    return response.headers.getSetCookie();
  }
  const single = response.headers.get('Set-Cookie');
  return single ? [single] : [];
}

function extractCookiePair(response, cookieName) {
  for (const header of getSetCookies(response)) {
    const firstPart = header.split(';')[0];
    if (firstPart.startsWith(`${cookieName}=`)) {
      return firstPart;
    }
  }
  return null;
}

function createMockXFetch(profile) {
  const calls = [];
  const mockFetch = async (url, options = {}) => {
    calls.push({ url: String(url), options });
    if (String(url) === 'https://api.x.com/2/oauth2/token') {
      const expectedBasic = `Basic ${btoa(`${TEST_ENV.X_CLIENT_ID}:${TEST_ENV.X_CLIENT_SECRET}`)}`;
      assert.equal(options.method, 'POST');
      assert.equal(options.headers.Authorization, expectedBasic);
      const body = new URLSearchParams(options.body);
      assert.equal(body.get('grant_type'), 'authorization_code');
      assert.ok(body.get('code'));
      assert.ok(body.get('code_verifier'));
      return new Response(JSON.stringify({ token_type: 'bearer', access_token: 'mock-access-token' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }
    if (String(url).startsWith('https://api.x.com/2/users/me')) {
      assert.equal(options.headers.Authorization, 'Bearer mock-access-token');
      return new Response(JSON.stringify({ data: profile }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    }
    throw new Error(`Unexpected fetch URL: ${url}`);
  };
  mockFetch.calls = calls;
  return mockFetch;
}

async function performLogin(handler, profile, next = '/') {
  const loginReq = new Request(`https://echo-muse.dev/auth/x/login?next=${encodeURIComponent(next)}`);
  const loginRes = await handler(loginReq, TEST_ENV);
  assert.equal(loginRes.status, 302);
  const authorizeUrl = new URL(loginRes.headers.get('Location'));
  assert.equal(authorizeUrl.origin + authorizeUrl.pathname, 'https://x.com/i/oauth2/authorize');
  assert.equal(authorizeUrl.searchParams.get('client_id'), TEST_ENV.X_CLIENT_ID);
  assert.equal(authorizeUrl.searchParams.get('redirect_uri'), 'https://echo-muse.dev/auth/x/callback');
  assert.equal(authorizeUrl.searchParams.get('code_challenge_method'), 'S256');
  assert.equal(authorizeUrl.searchParams.get('scope'), 'users.read tweet.read');

  const state = authorizeUrl.searchParams.get('state');
  const codeChallenge = authorizeUrl.searchParams.get('code_challenge');
  const oauthCookie = extractCookiePair(loginRes, OAUTH_COOKIE_NAME);
  assert.ok(oauthCookie, 'em_oauth cookie should be issued');

  const callbackReq = new Request(
    `https://echo-muse.dev/auth/x/callback?code=auth-code-123&state=${encodeURIComponent(state)}`,
    { headers: { Cookie: oauthCookie } },
  );
  const callbackRes = await handler(callbackReq, TEST_ENV);
  return { loginRes, authorizeUrl, codeChallenge, callbackRes };
}

test('hardcoded admin username check recognizes nuits_jp case-insensitively', () => {
  assert.deepEqual([...ADMIN_USERNAMES], ['nuits_jp']);
  assert.equal(isAdminUsername('nuits_jp'), true);
  assert.equal(isAdminUsername('NUITS_JP'), true);
  assert.equal(isAdminUsername('@Nuits_Jp'), true);
  assert.equal(isAdminUsername('nuitsjp'), false);
  assert.equal(isAdminUsername('other_user'), false);
  assert.equal(isAdminUsername(''), false);
  assert.equal(isAdminUsername(null), false);
});

test('signPayload and verifyPayload reject tampered, wrong-secret, and expired tokens', async () => {
  const token = await signPayload({ sub: '1', exp: 2000 }, TEST_ENV.SESSION_SECRET);
  assert.deepEqual(await verifyPayload(token, TEST_ENV.SESSION_SECRET, 1500), { sub: '1', exp: 2000 });
  assert.equal(await verifyPayload(token, TEST_ENV.SESSION_SECRET, 2000), null);
  assert.equal(await verifyPayload(token, 'wrong-secret', 1500), null);

  const [data, sig] = token.split('.');
  const tampered = `${data.slice(0, -1)}${data.endsWith('A') ? 'B' : 'A'}.${sig}`;
  assert.equal(await verifyPayload(tampered, TEST_ENV.SESSION_SECRET, 1500), null);
});

test('sanitizeNextPath prevents open redirects', () => {
  assert.equal(sanitizeNextPath('/admin'), '/admin');
  assert.equal(sanitizeNextPath('/notes/1?a=b'), '/notes/1?a=b');
  assert.equal(sanitizeNextPath('https://evil.example/phish'), '/');
  assert.equal(sanitizeNextPath('//evil.example/phish'), '/');
  assert.equal(sanitizeNextPath('/\\evil.example'), '/');
  assert.equal(sanitizeNextPath('/auth/logout'), '/');
});

test('full X OAuth 2.0 PKCE flow grants admin access to hardcoded nuits_jp', async () => {
  const mockFetch = createMockXFetch({
    id: '42',
    username: 'nuits_jp',
    name: 'Nuits <Admin>',
    profile_image_url: 'https://pbs.twimg.com/profile_images/42/avatar.jpg',
  });
  const handler = createWorkerHandler({ fetchImpl: mockFetch });

  const { codeChallenge, callbackRes } = await performLogin(handler, null, '/admin');
  assert.equal(callbackRes.status, 302);
  assert.equal(callbackRes.headers.get('Location'), '/admin');

  // Verify PKCE S256 challenge matched the verifier sent to X token endpoint
  const tokenCall = mockFetch.calls[0];
  const sentVerifier = new URLSearchParams(tokenCall.options.body).get('code_verifier');
  assert.equal(await sha256Base64Url(sentVerifier), codeChallenge);

  const sessionCookie = extractCookiePair(callbackRes, SESSION_COOKIE_NAME);
  assert.ok(sessionCookie, 'em_session cookie should be issued');

  // /api/auth/me
  const meRes = await handler(new Request('https://echo-muse.dev/api/auth/me', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  assert.equal(meRes.status, 200);
  assert.equal(meRes.headers.get('Cache-Control'), 'no-store');
  const meJson = await meRes.json();
  assert.equal(meJson.authenticated, true);
  assert.equal(meJson.isAdmin, true);
  assert.equal(meJson.user.username, 'nuits_jp');

  // /api/admin/status
  const statusRes = await handler(new Request('https://echo-muse.dev/api/admin/status', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  assert.equal(statusRes.status, 200);
  const statusJson = await statusRes.json();
  assert.equal(statusJson.ok, true);
  assert.deepEqual(statusJson.admins, ['nuits_jp']);

  // /admin dashboard HTML escapes user fields
  const adminRes = await handler(new Request('https://echo-muse.dev/admin', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  assert.equal(adminRes.status, 200);
  assert.equal(adminRes.headers.get('Cache-Control'), 'no-store');
  const adminHtml = await adminRes.text();
  assert.match(adminHtml, /Echo Muse 管理画面/);
  assert.match(adminHtml, /@nuits_jp/);
  assert.match(adminHtml, /Nuits &lt;Admin&gt;/);
  assert.doesNotMatch(adminHtml, /Nuits <Admin>/);
});

test('regular X user can log in but is blocked from /admin and /api/admin/status', async () => {
  const mockFetch = createMockXFetch({
    id: '999',
    username: 'regular_user',
    name: 'Regular User',
  });
  const handler = createWorkerHandler({ fetchImpl: mockFetch });

  const { callbackRes } = await performLogin(handler, null, '/');
  assert.equal(callbackRes.status, 302);
  assert.equal(callbackRes.headers.get('Location'), '/');

  const sessionCookie = extractCookiePair(callbackRes, SESSION_COOKIE_NAME);
  assert.ok(sessionCookie);

  const meRes = await handler(new Request('https://echo-muse.dev/api/auth/me', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  const meJson = await meRes.json();
  assert.equal(meJson.authenticated, true);
  assert.equal(meJson.isAdmin, false);
  assert.equal(meJson.user.username, 'regular_user');

  const statusRes = await handler(new Request('https://echo-muse.dev/api/admin/status', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  assert.equal(statusRes.status, 403);

  const adminRes = await handler(new Request('https://echo-muse.dev/admin', {
    headers: { Cookie: sessionCookie },
  }), TEST_ENV);
  assert.equal(adminRes.status, 403);
  const html = await adminRes.text();
  assert.match(html, /管理者権限が必要です/);
  assert.match(html, /@regular_user/);
});

test('unauthenticated requests are handled properly on auth and admin routes', async () => {
  const handler = createWorkerHandler();

  const meRes = await handler(new Request('https://echo-muse.dev/api/auth/me'), TEST_ENV);
  assert.equal(meRes.status, 200);
  assert.deepEqual(await meRes.json(), { authenticated: false, user: null, isAdmin: false });

  const statusRes = await handler(new Request('https://echo-muse.dev/api/admin/status'), TEST_ENV);
  assert.equal(statusRes.status, 401);

  const adminRes = await handler(new Request('https://echo-muse.dev/admin'), TEST_ENV);
  assert.equal(adminRes.status, 302);
  assert.equal(adminRes.headers.get('Location'), '/auth/x/login?next=%2Fadmin');
});

test('OAuth callback rejects mismatched state, handles user cancellation, and checks config', async () => {
  const handler = createWorkerHandler();

  // Missing config
  const noCfgRes = await handler(new Request('https://echo-muse.dev/auth/x/login'), {});
  assert.equal(noCfgRes.status, 302);
  assert.equal(noCfgRes.headers.get('Location'), '/?auth_error=config_missing');

  // Cancelled
  const cancelRes = await handler(
    new Request('https://echo-muse.dev/auth/x/callback?error=access_denied'),
    TEST_ENV,
  );
  assert.equal(cancelRes.status, 302);
  assert.equal(cancelRes.headers.get('Location'), '/?auth_error=cancelled');

  // Mismatched state
  const loginRes = await handler(new Request('https://echo-muse.dev/auth/x/login'), TEST_ENV);
  const oauthCookie = extractCookiePair(loginRes, OAUTH_COOKIE_NAME);
  const badStateRes = await handler(
    new Request('https://echo-muse.dev/auth/x/callback?code=abc&state=wrong-state', {
      headers: { Cookie: oauthCookie },
    }),
    TEST_ENV,
  );
  assert.equal(badStateRes.status, 302);
  assert.equal(badStateRes.headers.get('Location'), '/?auth_error=invalid_state');
  assert.equal(extractCookiePair(badStateRes, SESSION_COOKIE_NAME), null);
});

test('logout requires same-origin POST and clears session cookie', async () => {
  const handler = createWorkerHandler();

  const getRes = await handler(new Request('https://echo-muse.dev/auth/logout'), TEST_ENV);
  assert.equal(getRes.status, 405);

  const crossOriginRes = await handler(
    new Request('https://echo-muse.dev/auth/logout', {
      method: 'POST',
      headers: { Origin: 'https://evil.example' },
    }),
    TEST_ENV,
  );
  assert.equal(crossOriginRes.status, 403);

  const jsonLogoutRes = await handler(
    new Request('https://echo-muse.dev/auth/logout', {
      method: 'POST',
      headers: {
        Origin: 'https://echo-muse.dev',
        Accept: 'application/json',
      },
    }),
    TEST_ENV,
  );
  assert.equal(jsonLogoutRes.status, 200);
  assert.deepEqual(await jsonLogoutRes.json(), { ok: true });
  const cleared = getSetCookies(jsonLogoutRes).find(c => c.startsWith(`${SESSION_COOKIE_NAME}=`));
  assert.match(cleared, /Max-Age=0/);

  const formLogoutRes = await handler(
    new Request('https://echo-muse.dev/auth/logout', {
      method: 'POST',
      headers: { Origin: 'https://echo-muse.dev' },
    }),
    TEST_ENV,
  );
  assert.equal(formLogoutRes.status, 303);
  assert.equal(formLogoutRes.headers.get('Location'), '/');
});
