import {
  ADMIN_USERNAMES,
  handleLogout,
  handleXCallback,
  readSession,
  startXLogin,
} from './auth.mjs';
import { renderAdminDashboard, renderAdminForbidden } from './admin-page.mjs';
import { handleCommunity } from './community.mjs';

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    },
  });
}

function htmlResponse(html, status = 200) {
  return new Response(html, {
    status,
    headers: {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Frame-Options': 'DENY',
      'X-Content-Type-Options': 'nosniff',
    },
  });
}

function methodNotAllowed(allowed) {
  return new Response('Method Not Allowed', {
    status: 405,
    headers: {
      Allow: allowed.join(', '),
      'Cache-Control': 'no-store',
    },
  });
}

export function createWorkerHandler({ fetchImpl = fetch } = {}) {
  return async function handleRequest(request, env) {
    const url = new URL(request.url);
    const { pathname } = url;

    const board = pathname.match(/^\/api\/community\/(showcase|howto)(?:\/(preview|[0-9]{1,20}))?$/);
    if (board) {
      return handleCommunity(request, env, board[1], board[2], fetchImpl);
    }

    if (pathname === '/auth/x/login') {
      if (request.method !== 'GET') return methodNotAllowed(['GET']);
      return startXLogin(request, env);
    }

    if (pathname === '/auth/x/callback') {
      if (request.method !== 'GET') return methodNotAllowed(['GET']);
      return handleXCallback(request, env, fetchImpl);
    }

    if (pathname === '/auth/logout') {
      if (request.method !== 'POST') return methodNotAllowed(['POST']);
      return handleLogout(request);
    }

    if (pathname === '/api/auth/me') {
      if (request.method !== 'GET') return methodNotAllowed(['GET']);
      const session = await readSession(request, env);
      if (!session) {
        return jsonResponse({ authenticated: false, user: null, isAdmin: false });
      }
      return jsonResponse({
        authenticated: true,
        user: session.user,
        isAdmin: session.isAdmin,
      });
    }

    if (pathname === '/api/admin/status') {
      if (request.method !== 'GET') return methodNotAllowed(['GET']);
      const session = await readSession(request, env);
      if (!session) {
        return jsonResponse({ error: 'unauthorized' }, 401);
      }
      if (!session.isAdmin) {
        return jsonResponse({ error: 'forbidden' }, 403);
      }
      return jsonResponse({
        ok: true,
        user: session.user,
        isAdmin: true,
        admins: ADMIN_USERNAMES,
        issuedAt: session.issuedAt,
        expiresAt: session.expiresAt,
      });
    }

    if (pathname === '/admin' || pathname === '/admin/') {
      if (request.method !== 'GET') return methodNotAllowed(['GET']);
      const session = await readSession(request, env);
      if (!session) {
        const loginUrl = new URL('/auth/x/login', url.origin);
        loginUrl.searchParams.set('next', '/admin');
        return new Response(null, {
          status: 302,
          headers: {
            Location: loginUrl.pathname + loginUrl.search,
            'Cache-Control': 'no-store',
          },
        });
      }
      if (!session.isAdmin) {
        return htmlResponse(renderAdminForbidden(session), 403);
      }
      return htmlResponse(renderAdminDashboard(session), 200);
    }

    if (pathname.startsWith('/admin/')) {
      const session = await readSession(request, env);
      if (!session) {
        return new Response(null, {
          status: 302,
          headers: {
            Location: '/auth/x/login?next=%2Fadmin',
            'Cache-Control': 'no-store',
          },
        });
      }
      if (!session.isAdmin) {
        return htmlResponse(renderAdminForbidden(session), 403);
      }
      return new Response('Not Found', {
        status: 404,
        headers: { 'Cache-Control': 'no-store' },
      });
    }

    if (env?.ASSETS) {
      return env.ASSETS.fetch(request);
    }

    return new Response('Not Found', { status: 404 });
  };
}

const handler = createWorkerHandler();

export default {
  fetch: handler,
};
