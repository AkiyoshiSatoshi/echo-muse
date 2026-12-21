const $=s=>document.querySelector(s);
const filters=$('.filters');
if(filters){
filters.onclick=e=>{
 const selected=e.target.closest('button');
 if(!selected)return;
 filters.querySelectorAll('button').forEach(b=>b.setAttribute('aria-pressed',String(b===selected)));
 document.querySelectorAll('#notes .entry').forEach(row=>row.hidden=selected.textContent!=='すべて'&&row.dataset.kind!==selected.textContent);
};
}

const detail=$('#detail');
if(detail){
function fitPrompt(){
 const area=detail.querySelector('textarea');
 if(!area)return;
 area.style.height='auto';
 area.style.height=(area.scrollHeight+2)+'px';
}
 const area=detail.querySelector('textarea');
 $('.edit').onclick=()=>{
   area.focus({preventScroll:true});
   area.scrollIntoView({block:'start'});
 };
 const transfer=$('.transfer');
 const feedback=$('.feedback');
 const copy=$('#copyBtn'),caption=copy.querySelector('span');
 copy.disabled=!area.value.trim();
 area.oninput=()=>{
   transfer.classList.remove('copied');
   caption.textContent='コピー';
   feedback.textContent='';
   copy.disabled=!area.value.trim();
   fitPrompt();
 };
 copy.onclick=async()=>{
   try{
     await navigator.clipboard.writeText(area.value);
     feedback.textContent='';
     transfer.classList.add('copied');
     caption.textContent='コピー済み';
   }
   catch{area.focus();area.select();feedback.textContent='選択したプロンプトを手動でコピーしてください。'}
 };
 $('.jump').onclick=()=>{ $('.prompt').scrollIntoView(); $('#promptTitle').focus({preventScroll:true}) };
 fitPrompt();
 window.addEventListener('resize',fitPrompt);
}

const scenes=$('.scenes');
if(scenes){
 const title=scenes.querySelector('h1'),clock=scenes.querySelector('.display span');
 const choices=scenes.querySelectorAll('.picker button');
 const titles=[title.innerHTML,'手が離せない時も、<br>声ひとつで。','眠る前に、<br>もう少し話そう。'];
 choices.forEach((button,i)=>button.addEventListener('click',()=>{
   if(button.getAttribute('aria-pressed')==='true')return;
   scenes.dataset.time=i;
   title.innerHTML=titles[i];
   clock.textContent=['','14:30','22:08'][i];
   choices.forEach((btn,n)=>btn.setAttribute('aria-pressed',i===n));
   if(!matchMedia('(prefers-reduced-motion: reduce)').matches){
     title.animate([{opacity:.3,transform:'translateY(8px)'},{opacity:1,transform:'none'}],{duration:650});
   }
 }));
 const copy=$('#copyIntro');
 copy.addEventListener('click',async()=>{
   const message=$('#message'),label=copy.querySelector('span');
   try{
     await navigator.clipboard.writeText(message.innerText);
     label.textContent='コピーしました';
   }
   catch{
     window.getSelection().selectAllChildren(message);
     label.textContent='選択した文をコピーしてください';
   }
   setTimeout(()=>label.textContent='相談文をコピー',3200);
 });
}
