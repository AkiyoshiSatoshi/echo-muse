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
