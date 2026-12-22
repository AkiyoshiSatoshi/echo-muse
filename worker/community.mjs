import { isSameOriginPost, normalizeUsername, readSession } from './auth.mjs';

function reply(body, status = 200) {
  return Response.json(body, { status, headers: { 'Cache-Control': 'no-store' } });
}

function publicPost({ id, author, postedBy, comment, userId }, session) {
  return {
    id, author, postedBy, comment,
    own: normalizeUsername(author) === normalizeUsername(postedBy),
    canDelete: session?.user.id === userId || session?.isAdmin === true,
  };
}

// X resolves the author by status ID. The handle in a pasted link is not proof of authorship.
async function resolveAuthor(id, fetchImpl) {
  const url = new URL('https://publish.twitter.com/oembed');
  url.searchParams.set('url', 'https://twitter.com/i/status/' + id);
  url.searchParams.set('omit_script', 'true');
  const res = await fetchImpl(url.href, { signal: AbortSignal.timeout(8000) });
  if (res.status === 404 || res.status === 403) return null;
  if (!res.ok) throw new Error('X oEmbed unavailable');
  const { author_url } = await res.json();
  return author_url?.match(/^https:\/\/(?:x|twitter)\.com\/([a-z0-9_]{1,15})\/?$/i)?.[1];
}

export async function handleCommunity(request, env, category, action, fetchImpl) {
  const { method } = request;
  const allowed = !action ? ['GET', 'POST'] : action === 'preview' ? ['POST'] : ['DELETE'];
  if (!allowed.includes(method)) {
    return new Response(null, { status: 405, headers: { Allow: allowed.join(', ') } });
  }
  const session = await readSession(request, env);
  if (method !== 'GET') {
    if (!session) return reply({ error: 'unauthorized' }, 401);
    if (!isSameOriginPost(request, new URL(request.url))) return reply({ error: 'forbidden' }, 403);
  }
  const board = env.COMMUNITY.getByName(category);
  if (method === 'GET') {
    return reply((await board.list()).map(row => publicPost(row, session)));
  }
  if (method === 'DELETE') {
    const removed = await board.remove(action, session.user.id, session.isAdmin);
    return removed ? reply({ removed }) : reply({ error: 'not_found' }, 404);
  }

  if (request.headers.get('content-type')?.split(';')[0] !== 'application/json') {
    return reply({ error: 'invalid_request' }, 415);
  }
  if (Number(request.headers.get('content-length')) > 8192) return reply({ error: 'too_large' }, 413);
  const input = await request.json().catch(() => null);
  const id = typeof input?.url === 'string' && input.url.match(
    /^https:\/\/(?:www\.)?(?:x|twitter)\.com\/(?:[a-z0-9_]{1,15}|i\/web)\/status\/([1-9]\d{0,19})\/?(?:[?#].*)?$/i,
  )?.[1];
  const comment = input?.comment ?? '';
  if (!id || typeof comment !== 'string' || comment.length > 280) {
    return reply({ error: 'invalid_request' }, 400);
  }
  let author;
  try {
    author = await resolveAuthor(id, fetchImpl);
  } catch {
    return reply({ error: 'x_unavailable' }, 503);
  }
  if (!author) return reply({ error: 'not_public' }, 422);
  const row = { id, author, postedBy: session.user.username, userId: session.user.id, comment: comment.trim() };
  const post = publicPost(row, session);
  if (action === 'preview') return reply(post);
  if (!await board.add(row)) return reply({ error: 'duplicate' }, 409);
  return reply(post, 201);
}
