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
