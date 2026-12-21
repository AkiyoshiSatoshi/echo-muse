import { ADMIN_USERNAMES } from './auth.mjs';

function escapeHtml(text) {
  return String(text ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

function formatJst(unixSeconds) {
  if (typeof unixSeconds !== 'number') return '不明';
  return new Intl.DateTimeFormat('ja-JP', {
    timeZone: 'Asia/Tokyo',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(new Date(unixSeconds * 1000)) + ' JST';
}

function safeAvatarUrl(url) {
  if (typeof url !== 'string') return null;
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'https:' ? parsed.toString() : null;
  } catch {
    return null;
  }
}

function renderShell({ title, heading, eyebrow, bodyHtml }) {
  return `<!doctype html>
<html lang="ja">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="robots" content="noindex,nofollow">
<title>${escapeHtml(title)}</title>
<link rel="icon" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 36 36'%3E%3Cpath d='M3 15v6m7.5-12v18M18 4v28m7.5-22v16M33 15v6' stroke='%23186357' stroke-width='4.3' stroke-linecap='round'/%3E%3C/svg%3E">
<style>
*{box-sizing:border-box}
:root{--ink:#1f302d;--muted:#495751;--line:#dadfd6;--accent:#186357;--pale:#eaf1ea;--bg:#fffcf6;--width:1180px;--serif:"Yu Mincho","Hiragino Mincho ProN","Noto Serif CJK JP",serif}
body{margin:0;min-height:100dvh;display:flex;flex-direction:column;background:var(--bg);color:var(--ink);font-family:"Segoe UI","Yu Gothic Medium","Hiragino Sans",Meiryo,sans-serif;line-height:1.7;-webkit-font-smoothing:antialiased}
main{flex:1}
h1,h2,h3{font-family:var(--serif);font-weight:600;letter-spacing:-.035em;line-height:1.4}
h1,h2,h3,p,dl,dt,dd{margin:0}
a{color:inherit;text-decoration:none}
button{font:inherit;color:inherit;cursor:pointer;background:none;border:0;padding:0}
:focus-visible{outline:3px solid var(--accent);outline-offset:4px}
.wrap{width:min(86%,var(--width));margin-inline:auto}
header{background:#fffdf9;border-bottom:1px solid var(--line)}
header .wrap{height:83px;display:flex;align-items:center;justify-content:space-between;gap:20px}
.logo{display:flex;align-items:center;gap:10px;font:750 24px/1 Arial,sans-serif;letter-spacing:-.9px}
.logo svg{color:var(--accent);width:34px;height:34px;stroke:currentColor;fill:none;stroke-linecap:round;stroke-width:3.2}
.top-links{display:flex;align-items:center;gap:18px;font-size:14px;font-weight:600}
.top-links a:hover{color:var(--accent)}
.hero-bar{background:linear-gradient(120deg,#faf1e3,#f2e6d3);padding:38px 0 42px;border-bottom:1px solid var(--line)}
.eyebrow{display:flex;align-items:center;gap:14px;font:700 12px/1.4 Arial,sans-serif;letter-spacing:.19em;color:var(--accent);margin-bottom:12px}
.eyebrow:before{content:"";width:40px;height:1px;background:currentColor}
h1{font-size:clamp(26px,2.8vw,38px)}
.content{padding:38px 0 64px;display:grid;gap:24px}
.card{background:#fff;border:1px solid var(--line);border-radius:18px;padding:24px 26px}
.card h2{font-size:20px;margin-bottom:16px}
.profile{display:flex;align-items:center;gap:18px;flex-wrap:wrap}
.avatar{width:56px;height:56px;border-radius:50%;object-fit:cover;background:var(--pale);border:2px solid var(--line);flex:none}
.avatar-fallback{display:grid;place-items:center;font-weight:700;color:var(--accent);font-size:20px}
.badge{display:inline-flex;align-items:center;gap:6px;padding:3px 12px;border-radius:999px;font-size:12px;font-weight:700;background:#dcece1;color:#0e5d4d}
.badge.denied{background:#f9e6df;color:#8a331d}
.handle{color:var(--muted);font-size:14px}
dl.meta{display:grid;grid-template-columns:minmax(140px,220px) 1fr;gap:12px 20px;margin-top:18px;padding-top:18px;border-top:1px solid var(--line);font-size:14px}
dt{color:var(--muted);font-weight:600}
dd{font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
code{font-family:Consolas,"Courier New",monospace;font-size:.92em;background:var(--pale);padding:2px 7px;border-radius:6px}
.actions{display:flex;align-items:center;gap:12px;flex-wrap:wrap;margin-top:20px}
.btn{display:inline-flex;align-items:center;justify-content:center;gap:8px;min-height:42px;padding:9px 18px;border-radius:999px;font-size:14px;font-weight:650;transition:background-color .16s,color .16s}
.btn.primary{background:var(--accent);color:#fff}
.btn.primary:hover{background:#104639}
.btn.subtle{background:var(--pale);color:var(--accent)}
.btn.subtle:hover{background:#d7e6da}
.btn.danger{background:#f7e8e3;color:#8a331d}
.btn.danger:hover{background:#efd5cc}
.notice{padding:16px 20px;border-radius:14px;background:#faefdb;color:#614017;font-size:14px}
footer{border-top:1px solid var(--line);padding:24px 0 32px;color:var(--muted);font-size:13px}
footer .wrap{display:flex;align-items:center;justify-content:space-between;gap:16px;flex-wrap:wrap}
@media(max-width:660px){
 .wrap{width:calc(100% - 40px)}
 dl.meta{grid-template-columns:1fr;gap:4px}
 dt{margin-top:10px}
 .card{padding:20px}
}
</style>
</head>
<body>
<header><div class="wrap">
<a class="logo" href="/"><svg viewBox="0 0 36 34" aria-hidden="true"><path d="M3 14v6m7.5-12v18M18 3v28m7.5-22v16M33 14v6"/></svg>Echo Muse</a>
<div class="top-links"><a href="/">開発ノートへ戻る</a></div>
</div></header>
<div class="hero-bar"><div class="wrap">
<div class="eyebrow">${escapeHtml(eyebrow)}</div>
<h1>${escapeHtml(heading)}</h1>
</div></div>
<main class="wrap content">${bodyHtml}</main>
<footer><div class="wrap"><span>Echo Muse 管理エリア</span><a href="/">echo-muse.dev トップ</a></div></footer>
</body>
</html>`;
}

export function renderAdminDashboard(session) {
  const { user, issuedAt, expiresAt } = session;
  const avatar = safeAvatarUrl(user.avatarUrl);
  const avatarHtml = avatar
    ? `<img class="avatar" src="${escapeHtml(avatar)}" alt="" referrerpolicy="no-referrer">`
    : `<div class="avatar avatar-fallback" aria-hidden="true">${escapeHtml(user.username.slice(0, 1).toUpperCase())}</div>`;

  const adminsList = ADMIN_USERNAMES.map(u => `<code>@${escapeHtml(u)}</code>`).join(' ');

  const bodyHtml = `<section class="card">
<h2>認証済み管理者アカウント</h2>
<div class="profile">
${avatarHtml}
<div>
<div><strong>${escapeHtml(user.name)}</strong> <span class="badge">管理者</span></div>
<div class="handle">@${escapeHtml(user.username)}</div>
</div>
</div>
<dl class="meta">
<dt>X ユーザーID</dt><dd><code>${escapeHtml(user.id)}</code></dd>
<dt>管理者許可リスト</dt><dd>${adminsList}</dd>
<dt>ログイン日時</dt><dd>${escapeHtml(formatJst(issuedAt))}</dd>
<dt>セッション有効期限</dt><dd>${escapeHtml(formatJst(expiresAt))}</dd>
<dt>認証状態 API</dt><dd><a href="/api/auth/me"><code>/api/auth/me</code></a> / <a href="/api/admin/status"><code>/api/admin/status</code></a></dd>
</dl>
<div class="actions">
<a class="btn subtle" href="/">サイトを見る</a>
<form method="post" action="/auth/logout"><button class="btn danger" type="submit">ログアウト</button></form>
</div>
</section>`;

  return renderShell({
    title: '管理画面 | Echo Muse',
    eyebrow: 'ADMINISTRATION',
    heading: 'Echo Muse 管理画面',
    bodyHtml,
  });
}

export function renderAdminForbidden(session) {
  const bodyHtml = `<section class="card">
<h2>アクセス権限がありません</h2>
<p class="notice">このページは管理者のみ閲覧できます。現在ログイン中のアカウント <strong>@${escapeHtml(session.user.username)}</strong> には管理者権限が付与されていません。</p>
<div class="actions">
<a class="btn primary" href="/">トップページへ戻る</a>
<form method="post" action="/auth/logout"><button class="btn subtle" type="submit">ログアウト</button></form>
</div>
</section>`;

  return renderShell({
    title: 'アクセス拒否 | Echo Muse',
    eyebrow: 'FORBIDDEN',
    heading: '管理者権限が必要です',
    bodyHtml,
  });
}
