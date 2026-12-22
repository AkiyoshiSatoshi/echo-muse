import test from 'node:test';
import assert from 'node:assert/strict';
import { signPayload } from './auth.mjs';
import { createWorkerHandler } from './index.mjs';

const origin = 'https://echo-muse.dev';
const secret = 'community-tests-only';
const url = 'https://x.com/alice/status/1234567890123456789?s=20';

function setup(fetchImpl = async () => Response.json({ author_url: 'https://x.com/Alice' })) {
  const handler = createWorkerHandler({ fetchImpl });
  const boards = { showcase: new Map(), howto: new Map() };
  const env = {
    SESSION_SECRET: secret,
    COMMUNITY: {
      getByName(name) {
        const rows = boards[name];
        return {
          list: () => [...rows.values()],
          add(row) {
            if (rows.has(row.id)) return false;
            rows.set(row.id, row);
            return true;
          },
          remove(id, userId, isAdmin) {
            return (isAdmin || rows.get(id)?.userId === userId) && rows.delete(id);
          },
        };
      },
    },
  };
  return async (method, path, username, body, source = origin) => {
    const headers = { Origin: source, 'Content-Type': 'application/json' };
    if (username) {
      const payload = { v: 1, sub: 'uid-' + username, username, exp: Math.floor(Date.now()/1000) + 600 };
      headers.Cookie = 'em_session=' + await signPayload(payload, secret);
    }
    return handler(new Request(origin + '/api/community/' + path, {
      method, headers, body: JSON.stringify(body),
    }), env);
  };
}

test('community reads are public, mutations require login and same origin', async () => {
  const call = setup();
  assert.deepEqual(await (await call('GET', 'showcase')).json(), []);
  for (const [method, path] of [['POST', 'showcase'], ['POST', 'howto/preview'], ['DELETE', 'howto/123']]) {
    assert.equal((await call(method, path)).status, 401);
    assert.equal((await call(method, path, 'alice', undefined, 'https://example.com')).status, 403);
  }
  assert.equal((await call('GET', 'showcase/preview')).status, 405);
  assert.equal((await call('POST', 'other', 'alice', { url })).status, 404);
});

test('preview uses X author, ignores forged handles and does not publish', async () => {
  const call = setup(async input => {
    const endpoint = new URL(input);
    assert.equal(endpoint.origin, 'https://publish.twitter.com');
    assert.equal(endpoint.searchParams.get('url'), 'https://twitter.com/i/status/1234567890123456789');
    return Response.json({ author_url: 'https://x.com/Bob' });
  });
  const preview = await call('POST', 'showcase/preview', 'alice', { url, own: true, postedBy: 'Bob' });
  assert.equal(preview.status, 200);
  const data = await preview.json();
  assert.equal(data.own, false);
  assert.equal(data.author, 'Bob');
  assert.equal(data.postedBy, 'alice');
  assert.deepEqual(await (await call('GET', 'showcase')).json(), []);
});

test('categories isolate posts and duplicates, reads omit private account IDs', async () => {
  const call = setup();
  const res = await call('POST', 'howto', 'alice', { url, comment: '  手順  ' });
  assert.equal(res.status, 201);
  const post = await res.json();
  assert.equal(post.own, true);
  assert.equal(post.comment, '手順');
  assert.equal(post.canDelete, true);
  assert.equal((await call('POST', 'howto', 'bob', { url })).status, 409);
  assert.deepEqual(await (await call('GET', 'showcase')).json(), []);
  assert.equal((await call('POST', 'showcase', 'bob', { url })).status, 201);
  const publicList = await call('GET', 'howto');
  assert.equal(publicList.headers.get('cache-control'), 'no-store');
  assert.deepEqual(await publicList.json(), [{ id: post.id, author: 'Alice', postedBy: 'alice',
    comment: '手順', own: true, canDelete: false }]);
  assert.equal((await call('DELETE', 'howto/' + post.id, 'bob')).status, 404);
  assert.equal((await call('DELETE', 'howto/' + post.id, 'alice')).status, 200);
  assert.equal((await call('DELETE', 'showcase/' + post.id, 'nuits_jp')).status, 200);
});

test('invalid, nonpublic and unavailable posts are not saved', async () => {
  const call = setup(async () => new Response(null, { status: 404 }));
  for (const input of [{ url: 'https://example.net/alice/status/123' }, { url: 'javascript:alert(1)' },
    { url, comment: 'x'.repeat(281) }, { url, comment: {} }, null]) {
    assert.equal((await call('POST', 'showcase', 'alice', input)).status, 400);
  }
  assert.equal((await call('POST', 'showcase', 'alice', { url })).status, 422);
  assert.deepEqual(await (await call('GET', 'showcase')).json(), []);
  const offline = setup(async () => new Response(null, { status: 503 }));
  assert.equal((await offline('POST', 'showcase', 'alice', { url })).status, 503);
});
