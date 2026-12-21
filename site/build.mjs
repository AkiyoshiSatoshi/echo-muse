import { mkdirSync, readFileSync, writeFileSync, copyFileSync, rmSync } from 'node:fs';
import { updates, promptFor, commitUrl } from './updates.mjs';

const origin = 'https://echo-muse.dev';
const root = new URL('./',import.meta.url);
const out = new URL('../build/site/',root);
const read = name => readFileSync(new URL(name,root),'utf8');
const write = (name, text) => writeFileSync(new URL(name,out),text);
const escape = text => text.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;');
const notes = updates.toSorted((a,b)=>b.date.localeCompare(a.date));
const layout = read('layout.html');

function page(path,title,description,content) {
 const fields = {title:escape(title),description:escape(description),canonical:origin+path,content};
 const navPath=path.startsWith('/notes/')?'/':path;
 const html = layout.replace(/{{(\w+)}}/g,(_,name)=>fields[name])
   .replace(`class="navlink" href="${navPath}"`, `class="navlink" aria-current="${navPath===path?'page':'location'}" href="${navPath}"`);
 write(path==='/'?'index.html':path.slice(1)+'.html',html);
}

const icon=name=>`<svg class="icon" aria-hidden="true"><use href="#${name}"/></svg>`;
function meta(n){
 const stamp= `<time datetime="${n.date}" title="公開日時（日本時間）">${n.date.slice(0,10).replaceAll('-','.')} ${n.date.slice(11,16)} JST</time>`;
 return `<div class="meta">${stamp}<span class="tag ${n.kind==='改善'?'':'add'}">${n.kind}</span></div>`;
}
const thumb=n=>n.picture.startsWith('#')
 ? `<svg class="thumb" aria-hidden="true" viewBox="0 0 120 120"><use href="${n.picture}"/></svg>`
 : `<img class="thumb" src="${n.picture}" alt="">`;
const entry=n=>`<article class="entry" data-kind="${n.kind}">${thumb(n)}
<div class="info">${meta(n)}<h3><a class="title" href="/notes/${n.id}">${n.title}</a></h3><p>${n.summary}</p></div>
<span class="action" aria-hidden="true">${icon('spark')}記事とプロンプト${icon('arrow')}</span></article>`;

function article(n){
 const refs=n.commits?.map(sha=>`<a href="${commitUrl(sha)}">${sha.slice(0,7)}</a>`).join('、');
 return `<main id="detail">
 <div class="paper"><div class="wrap">
 <a class="back" href="/#updates">${icon('arrow')}更新履歴に戻る</a>
 <button class="jump">プロンプトへ ↓</button>
 <div class="headline">${thumb(n)}<div>${meta(n)}<h1 tabindex="-1">${n.title}</h1></div></div>
 </div></div>
 <div class="columns wrap">
   <div class="content">${n.body}${refs?`<p class="references">変更の記録（GitHub）　${refs}</p>`:''}</div>
   <section class="prompt" aria-labelledby="promptTitle">
    <div class="bar">
     <div class="prompt-head">
      <h2 id="promptTitle" tabindex="-1">${icon('spark')}AI用プロンプト</h2>
      <button class="edit" aria-label="プロンプトを編集">${icon('pen')}編集</button>
     </div>
     <div class="transfer">
      <button class="action" id="copyBtn">
       <svg class="icon" aria-hidden="true"><use class="initial" href="#copy"/><use class="done" href="#check"/></svg>
       <span aria-live="polite">コピー</span>
      </button>
      ${icon('next')}<span class="destination">${icon('chat')}<span><span class="qualifier">お使いの</span>AIに貼り付け</span></span>
     </div>
     <p class="feedback" role="status"></p>
    </div>
    <textarea aria-labelledby="promptTitle" spellcheck="false">${escape(promptFor(n))}</textarea>
   </section>
 </div></main>`;
}

// Rebuild the public directory from approved files only, excluding previous articles and drafts.
rmSync(out, {recursive:true, force:true});
mkdirSync(new URL('notes/',out),{recursive:true});
for(const name of ['style.css','site.js','morning.webp','afternoon.webp','evening.webp','screen.png','lake.webp']){
 copyFileSync(new URL(name,root),new URL(name,out));
}
const filters=[...new Set(notes.map(n=>n.kind))].map(kind=>
 `<button aria-pressed="false">${escape(kind)}</button>`).join('');
const home=read('index.html')
 .replace('{{filters}}',()=>filters)
 .replace('{{entries}}',()=>notes.map(entry).join(''));
page('/','Echo Muse 開発ノート','Echo Show 5 で AI「Muse」を使うための更新記録。気になる改善は、お使いのAIにプロンプトを貼って反映できます。',home);
page('/about','Echo Museとは？ | Echo Muse 開発ノート','Echo Show 5 の画面にいるアバターと声で会話できる、Meta の AI「Muse」向けの個人プロジェクトです。',read('about.html'));
page('/devices','使える機種 | Echo Muse 開発ノート','Echo Muse の動作確認済み機種、OS を入れ替えられる候補、標準の Fire OS のまま使える可能性をまとめています。',read('devices.html'));
for(const n of notes){
 page('/notes/'+n.id,n.title+' | Echo Muse 開発ノート',n.summary,article(n));
}

const feed=notes.map(n=>({
 id:n.id, url:origin+'/notes/'+n.id, date:n.date, kind:n.kind, title:n.title,
 summary:n.summary, html:n.body, commits:(n.commits??[]).map(commitUrl), prompt:promptFor(n)
}));
write('updates.json',JSON.stringify(feed,null,2)+'\n');
write('rss.xml',`<?xml version="1.0" encoding="UTF-8"?>
<rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">
<channel>
<title>Echo Muse 開発ノート</title>
<link>${origin}/</link>
<atom:link href="${origin}/rss.xml" rel="self" type="application/rss+xml"/>
<description>Echo Muse の更新記録と、お使いの AI に貼って反映できるプロンプト</description>
<language>ja</language>
${feed.map(n=>`<item>
<title>${escape(n.title)}</title>
<link>${n.url}</link>
<guid>${n.url}</guid>
<pubDate>${new Date(n.date).toUTCString()}</pubDate>
<category>${escape(n.kind)}</category>
<description>${escape(n.summary)}</description>
</item>`).join('\n')}
</channel>
</rss>
`);
