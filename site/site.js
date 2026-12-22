// @section auth
{
const slot=document.querySelector('[data-auth-slot]');
const params=new URLSearchParams(location.search);
const err=params.get('auth_error');
if(err){
 const msgs={cancelled:'X でのログインをキャンセルしました。',config_missing:'X 認証の設定が未完了のためログインできません。'};
 const bar=document.createElement('div');
 bar.className='auth-banner';
 bar.setAttribute('role','alert');
 const wrap=document.createElement('div');
 wrap.className='wrap';
 const msg=document.createElement('span');
 msg.textContent=msgs[err]||'X でのログインに失敗しました。もう一度お試しください。';
 const close=document.createElement('button');
 close.type='button';
 close.textContent='閉じる';
 close.onclick=()=>bar.remove();
 wrap.append(msg,close);
 bar.append(wrap);
 const header=document.querySelector('header');
 if(header)header.after(bar);
 params.delete('auth_error');
 const q=params.toString();
 history.replaceState(null,'',location.pathname+(q?'?'+q:'')+location.hash);
}
if(slot){
 const loginLink=slot.querySelector('.auth-btn');
 if(loginLink){
  const next=location.pathname+location.search;
  if(next&&next!=='/')loginLink.href='/auth/x/login?next='+encodeURIComponent(next);
 }
 fetch('/api/auth/me',{credentials:'same-origin',headers:{Accept:'application/json'}})
  .then(r=>r.ok?r.json():null)
  .then(data=>{
   if(!data||!data.authenticated||!data.user)return;
   slot.dataset.authState='in';
   const add=document.querySelector('#add');
   if(add)add.hidden=false;
   slot.textContent='';
   const trigger=document.createElement('button');
   trigger.type='button';
   trigger.className='auth-trigger';
   trigger.setAttribute('aria-haspopup','menu');
   trigger.setAttribute('aria-expanded','false');
   trigger.setAttribute('aria-label','アカウントメニュー (@'+data.user.username+')');
   trigger.title='@'+data.user.username;
   if(typeof data.user.avatarUrl==='string'&&data.user.avatarUrl.startsWith('https://')){
    const img=document.createElement('img');
    img.className='auth-avatar';
    img.src=data.user.avatarUrl;
    img.alt='';
    img.referrerPolicy='no-referrer';
    trigger.append(img);
   }else{
    const initial=document.createElement('span');
    initial.className='auth-initial';
    initial.setAttribute('aria-hidden','true');
    initial.textContent=(data.user.username||'?').slice(0,1).toUpperCase();
    trigger.append(initial);
   }
   const menu=document.createElement('div');
   menu.className='auth-menu';
   menu.setAttribute('role','menu');
   menu.hidden=true;
   const head=document.createElement('div');
   head.className='auth-menu-head';
   const nameRow=document.createElement('div');
   nameRow.className='auth-menu-name';
   const nameText=document.createElement('span');
   nameText.textContent=data.user.name||data.user.username;
   nameRow.append(nameText);
   if(data.isAdmin){
    const badge=document.createElement('span');
    badge.className='auth-badge';
    badge.textContent='管理者';
    nameRow.append(badge);
   }
   const handle=document.createElement('div');
   handle.className='auth-menu-handle';
   handle.textContent='@'+data.user.username;
   head.append(nameRow,handle);
   menu.append(head);
   if(data.isAdmin){
    const admin=document.createElement('a');
    admin.className='auth-item';
    admin.setAttribute('role','menuitem');
    admin.href='/admin';
    admin.textContent='管理画面';
    menu.append(admin);
   }
   const logout=document.createElement('button');
   logout.type='button';
   logout.className='auth-item auth-item-logout';
   logout.setAttribute('role','menuitem');
   logout.textContent='ログアウト';
   logout.onclick=async()=>{
    logout.disabled=true;
    try{
     const res=await fetch('/auth/logout',{method:'POST',credentials:'same-origin',headers:{Accept:'application/json'}});
     if(res.ok)location.reload();
     else logout.disabled=false;
    }catch{
     logout.disabled=false;
    }
   };
   menu.append(logout);
   const setOpen=open=>{
    menu.hidden=!open;
    trigger.setAttribute('aria-expanded',String(open));
   };
   trigger.onclick=e=>{
    e.stopPropagation();
    setOpen(menu.hidden);
   };
   document.addEventListener('click',e=>{
    if(!menu.hidden&&!slot.contains(e.target))setOpen(false);
   });
   document.addEventListener('keydown',e=>{
    if(e.key==='Escape'&&!menu.hidden){
     setOpen(false);
     trigger.focus();
    }
   });
   slot.append(trigger,menu);
  })
  .catch(()=>{});
}
}

// @section home
{
const filters=document.querySelector('.filters');
filters.onclick=e=>{
 const selected=e.target.closest('button');
 if(!selected)return;
 filters.querySelectorAll('button').forEach(b=>b.setAttribute('aria-pressed',String(b===selected)));
 document.querySelectorAll('#notes .entry').forEach(row=>row.hidden=selected.textContent!=='すべて'&&row.dataset.kind!==selected.textContent);
};
}

// @section detail
{
const $=s=>document.querySelector(s);
const area=$('#detail textarea');
const fit=()=>{area.style.height='auto';area.style.height=(area.scrollHeight+2)+'px';};
$('.edit').onclick=()=>{area.focus({preventScroll:true});area.scrollIntoView({block:'start'});};
const transfer=$('.transfer'),feedback=$('.feedback'),copy=$('#copyBtn'),caption=copy.querySelector('span');
copy.disabled=!area.value.trim();
area.oninput=()=>{
 transfer.classList.remove('copied');
 caption.textContent='コピー';
 feedback.textContent='';
 copy.disabled=!area.value.trim();
 fit();
};
copy.onclick=async()=>{
 try{
  await navigator.clipboard.writeText(area.value);
  feedback.textContent='';
  transfer.classList.add('copied');
  caption.textContent='コピー済み';
 }catch{
  area.focus();area.select();
  feedback.textContent='選択したプロンプトを手動でコピーしてください。';
 }
};
$('.jump').onclick=()=>{$('.prompt').scrollIntoView();$('#promptTitle').focus({preventScroll:true});};
fit();
let raf=0;
window.addEventListener('resize',()=>{if(!raf)raf=requestAnimationFrame(()=>{raf=0;fit();});},{passive:true});
}

// @section about
{
const $=s=>document.querySelector(s);
const scenes=$('.scenes'),title=scenes.querySelector('h1'),clock=scenes.querySelector('.display span');
const choices=scenes.querySelectorAll('.picker button'),pics=scenes.querySelectorAll('.room picture');
const titles=[title.innerHTML,'手が離せない時も、<br>声ひとつで。','眠る前に、<br>もう少し話そう。'];
const load=i=>{
 const p=pics[i];
 if(!p||p.dataset.loaded)return Promise.resolve();
 p.dataset.loaded='1';
 p.querySelectorAll('source[data-srcset]').forEach(s=>{s.srcset=s.dataset.srcset;s.removeAttribute('data-srcset');});
 const img=p.querySelector('img');
 if(img.dataset.src){img.src=img.dataset.src;img.removeAttribute('data-src');}
 return img.decode().catch(()=>{});
};
const warm=()=>{if(!navigator.connection?.saveData){load(1);load(2);}};
const schedule=()=>{if('requestIdleCallback'in window)requestIdleCallback(warm,{timeout:1500});else setTimeout(warm,400);};
if(document.readyState==='complete')schedule();else window.addEventListener('load',schedule,{once:true});
let seq=0;
choices.forEach((button,i)=>{
 if(i>0){
  const pre=()=>load(i);
  button.addEventListener('pointerenter',pre,{once:true});
  button.addEventListener('focus',pre,{once:true});
 }
 button.addEventListener('click',async()=>{
  if(button.getAttribute('aria-pressed')==='true')return;
  const id=++seq;
  await load(i);
  if(id!==seq)return;
  scenes.dataset.time=i;
  title.innerHTML=titles[i];
  clock.textContent=['','14:30','22:08'][i];
  choices.forEach((btn,n)=>btn.setAttribute('aria-pressed',String(i===n)));
  if(!matchMedia('(prefers-reduced-motion: reduce)').matches){
   title.animate([{opacity:.3,transform:'translateY(8px)'},{opacity:1,transform:'none'}],{duration:650});
  }
 });
});
const copy=$('#copyIntro');
copy.addEventListener('click',async()=>{
 const message=$('#message'),label=copy.querySelector('span');
 try{
  await navigator.clipboard.writeText(message.innerText);
  label.textContent='コピーしました';
 }catch{
  window.getSelection().selectAllChildren(message);
  label.textContent='選択した文をコピーしてください';
 }
 setTimeout(()=>label.textContent='相談文をコピー',3200);
});
}


// @section community
{
const $=s=>document.querySelector(s);
const board=$('[data-board]').dataset.board;
const api='/api/community/'+board;
const list=$('#list');
const search=$('#search');
const notice=$('#notice');
const dialog=$('dialog');
const form=$('form');
const urlInput=form.elements.url;
const preview=$('#preview');
const statusText=$('#status');
const group=$('#group');
const submit=$('.submit');
const names={own:'本人の投稿',shared:'第三者の投稿'};
const messages={
 unauthorized:'ログインの有効期限が切れました。再度ログインしてください。',
 invalid_request:'Xの投稿を開き、共有メニューからコピーしたURLを入力してください。',
 duplicate:'この投稿はすでに掲載されています。',
 not_public:'投稿を確認できません。URLと公開範囲をご確認ください。',
 x_unavailable:'Xに接続できません。しばらくしてからお試しください。',
};
async function request(path,options){
 const response=await fetch(api+path,options);
 const data=await response.json();
 if(!response.ok)throw new Error(data.error);
 return data;
}
function send(path,body){
 return request(path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});
}
let widgets;
async function embed(slot,id){
 if(!widgets){
  widgets=new Promise((resolve,reject)=>{
   const script=document.createElement('script');
   script.src='https://platform.x.com/widgets.js';
  script.onload=()=>window.twttr?.ready ? window.twttr.ready(resolve) : reject();
   script.onerror=reject;
   document.head.append(script);
  });
 }
 const x=await widgets;
 if(slot.isConnected)return x.widgets.createTweet(id,slot,{lang:'ja',dnt:true,align:'center'});
}
const observer=new IntersectionObserver(entries=>{
 for(const {target,isIntersecting} of entries){
  if(!isIntersecting)continue;
  observer.unobserve(target);
  embed(target,target.dataset.id).catch(()=>null).then(tweet=>{
   if(!tweet)target.textContent='Xの投稿を表示できません。';
  });
 }
},{rootMargin:'500px'});
function filterPosts(){
 const query=search.value.trim().toLowerCase();
 for(const section of list.children){
  let count=0;
  for(const article of section.querySelectorAll('article')){
   article.hidden=!article.dataset.search.includes(query);
   if(!article.hidden)count++;
  }
  section.querySelector('.count').textContent=count;
  const empty=section.querySelector('.empty');
  empty.hidden=count>0;
  empty.textContent=query?'一致する投稿はありません。':'まだ投稿がありません。';
 }
}
function showPost(post){
 const article=$('#post').content.firstElementChild.cloneNode(true);
 const text=post.comment||'@'+post.author+' さんの投稿';
 article.querySelector('.info span').textContent=(post.own?'本人のひとこと':'紹介コメント')+' · @'+post.postedBy;
 article.querySelector('.open').href='https://x.com/'+post.author+'/status/'+post.id;
 article.querySelector('.note p').textContent=text;
 article.dataset.search=('@'+post.author+' @'+post.postedBy+' '+text).toLowerCase();
 const slot=article.querySelector('.post');
 slot.dataset.id=post.id;
 const remove=article.querySelector('.remove');
 remove.hidden=!post.canDelete;
 remove.onclick=async()=>{
  if(!confirm('このサイトへの掲載を取り消しますか？ Xの投稿は残ります。'))return;
  remove.disabled=true;
  try{
   await request('/'+post.id,{method:'DELETE'});
   observer.unobserve(slot);
   article.remove();
   filterPosts();
   notice.textContent='掲載を取り消しました。';
  }catch(err){
   remove.disabled=false;
   notice.textContent=messages[err.message]||'掲載を取り消せませんでした。';
   notice.scrollIntoView();
  }
 };
 $(post.own?'.own h2':'.shared h2').after(article);
 observer.observe(slot);
}
const icons={
 own:'<circle cx="12" cy="7" r="4"/><path d="M4 21v-2a8 6 0 0 1 16 0v2"/>',
 shared:'<path d="M9 14l6-6m-4-2 2-2a5 5 0 0 1 7 7l-3 3m-4 4-2 2a5 5 0 0 1-7-7l3-3"/>',
};
for(const key in names){
 const section=document.createElement('section');
 section.className=key;
 section.innerHTML='<h2><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-width="1.8" aria-hidden="true">'+icons[key]+'</svg>'+names[key]+'<span class="count" aria-live="polite"></span><button class="jump">'+(key==='own'?'第三者を先に表示':'本人を先に表示')+'</button></h2><p class="empty" hidden></p>';
 section.querySelector('.jump').onclick=()=>list.classList.toggle('reverse');
 list.append(section);
}
search.oninput=filterPosts;
request('').then(posts=>{
 for(const post of posts.reverse())showPost(post);
 filterPosts();
 $('#add').disabled=false;
 notice.textContent=posts.length?'':'Xの投稿URLを貼り付けて、'+(board==='showcase'?'作例':'使い方のコツ')+'を共有できます。';
}).catch(()=>{notice.textContent='投稿を取得できませんでした。ページを再読み込みしてください。';});

let timer;
function updatePreview(){
 clearTimeout(timer);
 preview.replaceChildren();
 group.hidden=true;
 submit.disabled=true;
 statusText.textContent='Xの投稿URLを入力すると、ここに投稿が表示されます。';
 if(!urlInput.value)return;
 if(!urlInput.validity.valid){statusText.textContent=messages.invalid_request;return;}
 const slot=document.createElement('div');
 slot.className='post';
 preview.append(slot);
 statusText.textContent='投稿を読み込んでいます…';
 timer=setTimeout(async()=>{
  try{
   const post=await send('/preview',{url:urlInput.value});
   if(!slot.isConnected)return;
   group.className=post.own?'own':'shared';
   group.textContent=names[group.className];
   group.hidden=false;
   const tweet=await embed(slot,post.id);
   if(!slot.isConnected)return;
   if(!tweet)throw new Error('not_public');
   statusText.textContent='';
   submit.disabled=false;
  }catch(err){
   if(slot.isConnected)statusText.textContent=messages[err.message]||messages.x_unavailable;
  }
 },300);
}
urlInput.oninput=updatePreview;
$('#add').onclick=()=>{updatePreview();dialog.showModal();};
$('.close').onclick=$('.cancel').onclick=()=>dialog.close();
dialog.onclose=()=>{
 clearTimeout(timer);
 preview.replaceChildren();
 form.reset();
 $('.fields').scrollTop=0;
};
dialog.oncancel=e=>{if(form.inert)e.preventDefault();};
form.onsubmit=async event=>{
 event.preventDefault();
 if(submit.disabled)return;
 form.inert=true;
 statusText.textContent='投稿しています…';
 try{
  const post=await send('',{url:urlInput.value,comment:form.elements.comment.value});
  dialog.close();
  search.value='';
  showPost(post);
  list.classList.toggle('reverse',!post.own);
  filterPosts();
  notice.textContent='投稿しました。';
  window.scrollTo(0,0);
 }catch(err){
  statusText.textContent=messages[err.message]||'投稿できませんでした。しばらくしてからお試しください。';
  statusText.scrollIntoView({block:'nearest'});
 }finally{
  form.inert=false;
 }
};
}
