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
