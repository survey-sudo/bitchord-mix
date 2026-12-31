const st=$('#st'),home=$('#home'),v=$('#v'),sc=$('#sc'),hd=$('#hd');let w=-1,n=0,cur=null,kl=0;
/* 1rem = 10 satuan desain (lebar acuan 390) */
const skala=()=>{const r=st.getBoundingClientRect();document.documentElement.style.fontSize=Math.min(r.width/39,(r.height-parseFloat(getComputedStyle(hd).paddingTop||0)+10-parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--safe')||0))/76)+'px'};document.documentElement.style.fontSize='10px';skala();skala();
let frontier=0;function buka(i,k=0){ensureDeck(i);frontier=0;w=i;paused=calm;state();sc.innerHTML='';cur=null;$('#pb').innerHTML=W[i].bab.map(()=>'<s><i></i></s>').join('');document.body.classList.add('buka');v.hidden=false;n=-1;ke(k)}
function ke(k){if(k<0||k>frontier+1||k>=W[w].s.length)return;frontier=Math.max(k,frontier);resetClock();const X=W[w],s=X.s[k],mun=k<n,BA=X.bab,bi=BA.findLastIndex(x=>x[1]<=k);barNode=$('#pb').children[bi].firstChild;barOffset=k-BA[bi][1];
 barLength=(BA[bi+1]?.[1]??X.s.length)-BA[bi][1];
 const awl=n<0;n=k;sc.dataset.num=k;$('#bab').hidden=true;
 $('#wn').innerHTML=`${av(X.uid,X.nama,X.foto)}<span>${BA[bi][0]}</span><small>${k-BA[bi][1]+1}/${(BA[bi+1]?.[1]??X.s.length)-BA[bi][1]}</small>${ic('chevron_down')}`;
 $$('#pb i').forEach((e,i)=>{const a=BA[i][1],z=BA[i+1]?.[1]??X.s.length;e.style.transform=`scaleX(${cl((k+1-a)/(z-a))})`});
 [...sc.children].forEach(e=>{if(e.classList.contains('on')){e.classList.remove('on','mundur');e.up&&e.up();e.releaseAssets?.();e.classList.add('off');mun&&e.classList.add('mundur');setTimeout(()=>e.remove(),calm?0:235)}else e.remove()});
 const e=document.createElement('section');e.className=`s ${s.c||''} ${mun?'mundur':''} ${awl?'awl':''}`;e.style.cssText=s.st||'';e.innerHTML=s.h;sc.append(e);cur=e;e.classList.add('on');hd.classList.toggle('dk',e.classList.contains('dk'));const b=$('.sheet .btn',e);if(b)b.onclick=maju;
elapsed=0;duration=s.ms|| (e.matches('.mapx')?4400:e.matches('.akh')?Infinity:Math.min(15500,7000+e.textContent.length*23));
s.on?.(e);wire(e);updateHint();guard=performance.now()+135;if(e.matches('.akh')){$('.btn',e).textContent='kembali ke paket';$('.btn',e).onclick=tutup}
e.addEventListener('pointerdown',ev=>{if(!e.advance&&ev.target.closest('[data-x],button')&&isFinite(duration))elapsed=0});
state();tickBar();prefetchNext(e);
}
let paused=false,q=null,elapsed=0,duration=Infinity,last=0,biHold=false;
const playBtn=$('#play'),menu=$('#bab');
function frozen(){return paused||!!q||biHold||!menu.hidden||document.hidden||w<0}
function state(){
 if(playBtn.dataset.paused!==String(paused)){playBtn.dataset.paused=String(paused);playBtn.innerHTML=paused?'<svg viewBox="0 0 24 24"><path d="M6 4Q6 2 8 3L21 11Q23 12 21 13L8 21Q6 22 6 20Z"/></svg>':'<svg viewBox="0 0 24 24"><rect x="5" y="3" width="5" height="18" rx="1.6"/><rect x="14" y="3" width="5" height="18" rx="1.6"/></svg>';
 playBtn.setAttribute('aria-label',paused?'putar':'jeda');}
 sc.classList.toggle('frozen',frozen()&&!q?.s?.dataset.tahan);wakeClock()
}
function resumeAfter(e,ms){if(e!==cur)return;cancelQueued();updateHint();elapsed=0;duration=ms;wakeClock();guard=performance.now()+160}
function resetClock(){cancelQueued();clearTimeout(q?.h);q=null;biHold=false;$('#pauseHint').hidden=true;last=performance.now()}
// No background RAF on the home screen, menu, paused story or receipt.
let clock=0,barNode,barOffset,barLength,barTime=-Infinity;
function tickBar(){
 if(!barNode)return;
 const t=cl(elapsed/duration);
 const f=!isFinite(duration)?1:cur.gameProgress?cur.gameProgress(t):cur.roundProgress?cur.roundProgress()+t/7:t;
 barNode.style.transform='scaleX('+cl((barOffset+f)/barLength)+')'
}
function needsFrame(){
 return cur&&w>=0&&!document.hidden&&!biHold&&!q&&menu.hidden&&
   ((!paused&&Number.isFinite(duration))||cur.animating?.())
}
function wakeClock(){
 if(!clock&&needsFrame()){last=performance.now();clock=requestAnimationFrame(frame)}
}
function frame(t){
 if(!needsFrame()){clock=0;return}
 const dt=cl(t-last,0,120);last=t;
 cur.visual?.(dt);
 if(!frozen()&&cur&&Number.isFinite(duration)){
  elapsed+=dt;cur.step?.(dt);
  if(t-barTime>=30){tickBar();barTime=t}
  if(elapsed>=duration&&performance.now()>=guard)maju()
 }
 clock=needsFrame()?requestAnimationFrame(frame):0
}
let guard=0,pending=0;
function cancelQueued(){clearTimeout(pending);pending=0}
function maju(){
 if(w<0||document.hidden)return;
 // Keep at most one intentional tap while a card is settling. Never carry it into another card.
 const remaining=guard-performance.now();
 if(remaining>0){
   if(!pending){
    const card=cur;
    pending=setTimeout(()=>{
     pending=0;
     if(card===cur&&!document.hidden&&menu.hidden&&!q&&!biHold)maju()
    },Math.ceil(remaining));
   }
   return
 }
 cancelQueued();
 if(!menu.hidden){menu.hidden=true;state();return}if(cur?.closePhoto){cur.shiftPhoto(1);return}
 guard=performance.now()+100;if(cur?.advance?.())return;if(n<W[w].s.length-1)ke(n+1);else tutup()}
function mundur(){cancelQueued();if(w<0)return;if(!menu.hidden){menu.hidden=true;state();return}if(cur?.closePhoto)return cur.shiftPhoto(-1);if(cur?.back?.())return;if(n)ke(n-1);else tutup()}
function tutup(){if(w<0)return;updateHint();menu.hidden=true;let i=w;resetClock();cur?.classList.remove('on');cur?.up?.();cur?.releaseAssets?.();cur=null;w=-1;v.hidden=true;sc.innerHTML='';document.body.classList.remove('buka');parcel(i)}
$('#x').innerHTML=ic('xmark');$('#x').onclick=tutup;
playBtn.onclick=()=>{cancelQueued();paused=!paused;state();updateHint()};
$('#wn').onclick=()=>{let A=W[w].bab;menu.hidden=!menu.hidden;
menu.scrollTop=0;
const quick=W[w].s.map((s,i)=>s.jump&&i<=frontier?`<button class="shortcut" data-i="${i}">${s.jump}${ic('chevron_right')}</button>`:'').join('');
menu.innerHTML=themePicker()+A.map(([t,i,k],j)=>`<button ${i<=frontier?'data-i="'+i+'"':'disabled'}>${pic('small/'+k,'d3')}${t}<em>${i>frontier?'belum dibuka':j===A.findLastIndex(x=>x[1]<=n)?'sekarang':'lihat lagi'}</em></button>`).join('')+quick+
'<small>dihitung dari arsip df 1 januari sampai 31 desember 2026 siang. sebagian reaksi nggak terekam, jadi angkanya bisa lebih kecil dari aslinya.</small>';
$$('button[data-i]',menu).forEach(b=>b.onclick=()=>ke(+b.dataset.i));$$('[data-style]',menu).forEach(b=>b.onclick=()=>applyMode(b.dataset.style));state()};
document.addEventListener('pointerdown',cancelQueued,true);
$('#nx').onclick=maju;$('#pv').onclick=mundur;
v.addEventListener('pointerdown',e=>{
 if(!cur||!e.isPrimary||e.target.closest('#hd,#bab'))return;
 if(!menu.hidden){menu.hidden=true;state();return}
 if(e.target.closest('[data-x],button,input,a')&&!e.target.closest('.dk0')){
 biHold=true;state();return}
 q={x:e.clientX,y:e.clientY,s:cur,id:e.pointerId};
 q.h=setTimeout(()=>{if(!q)return;q.long=true;state();if(cur.dataset.tahan)cur.dw();else $('#pauseHint').hidden=false},210)
});
function release(e){
 if(!e.isPrimary)return;biHold=false;if(!q||e.pointerId!==q.id){state();return}
 let a=q;clearTimeout(q.h);q=null;state();$('#pauseHint').hidden=true;
 if(a.long){a.s.up?.();return}if(e.type=='pointercancel'||cur!==a.s)return;
 let dx=e.clientX-a.x,dy=e.clientY-a.y;
 if(dy>100&&dy>Math.abs(dx))return tutup();
 if(Math.abs(dx)>42)return dx<0?maju():mundur();
 if(Math.max(Math.abs(dx),Math.abs(dy))<14){let r=st.getBoundingClientRect();(e.clientX-r.left)/r.width<.325?mundur():maju()}
}
addEventListener('pointerup',release);addEventListener('pointercancel',release);
document.addEventListener('visibilitychange',()=>{if(document.hidden){if(q?.long)cur?.up?.();resetClock()}state()});
addEventListener('keydown',e=>{
 if(e.target.closest('input')||e.repeat)return;
 if(!showroom.hidden){if(e.key==="Escape")hidePeek();if(e.key==="ArrowRight"&&!peek)launch();return} if(w<0){if(opening)return;if(e.key==='Escape')return showcase();if((e.key==='Enter'||e.key===' '||e.key==='ArrowRight')&&!e.target.closest('button')){e.preventDefault();openAuto()}return}
 if(cur?.closePhoto){if(e.key==='Escape')cur.closePhoto();if(e.key.startsWith('Arrow'))cur.shiftPhoto(e.key==='ArrowLeft'?-1:1);return}
 if(e.key==='ArrowRight')maju();else if(e.key==='ArrowLeft')mundur();else if(e.key===' '&&!e.target.closest('button')){e.preventDefault();playBtn.click()}else if(e.key==='Escape'){if(menu.hidden)tutup();else{menu.hidden=true;state()}}
});
document.addEventListener('contextmenu',e=>{if(!e.target.closest('.simpan'))e.preventDefault()});
let resizeJob;addEventListener('resize',()=>{cancelAnimationFrame(resizeJob);resizeJob=requestAnimationFrame(skala)});

let mode='auto',os=matchMedia('(prefers-color-scheme: dark)');
const themes=['auto','light','dark'],words=['otomatis','terang','gelap'];
function themePicker(){return '<div class="themeBar">'+themes.map((m,j)=>'<button data-style="'+m+'" aria-pressed="'+(mode===m)+'">'+words[j]+'</button>').join('')+'</div>'}
function applyMode(m){
 mode=m;const dark=m==='auto'?os.matches:m==='dark';
 document.documentElement.dataset.theme=dark?'dark':'light';
 document.querySelector('meta[name=theme-color]').content=dark?'#18181a':'#e6e6e2';
 $$('[data-style]').forEach(b=>b.setAttribute('aria-pressed',m===b.dataset.style));
 $('#theme').innerHTML='<svg viewBox="0 0 24 24" width="23" height="23" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 3v18a9 9 0 0 0 0-18" fill="currentColor"/></svg>'+words[themes.indexOf(m)];
}
$('#theme').onclick=()=>applyMode(themes[(themes.indexOf(mode)+1)%3]);os.addEventListener('change',()=>applyMode(mode));applyMode(mode);
function wire(e){
 e.style.setProperty('--profile',W[w].pr);
 if(e.matches('.gsk,.klk')||$('.eg,.tgl0,.hsk',e)){
   resumeAfter(e,7500);e.advance=()=>{
    if(e.reveal&&!e.bk)e.reveal();
    else if($('.eg',e)){$('.eg',e).click();if($('.eg',e))resumeAfter(e,990)}
    else if($('.tgl0:not(.of)',e))$('.tgl0',e).click();
    else if($('.hsk:empty',e))$('.btn',e).click();
    else if($('.kc',e)&&!$('.kc .ya',e))$('.kc button',e).click();
    else return false;return true
   }
 }
 if(e.matches('.mapx'))$('.sheet .btn',e)?.remove();
 if(e.matches('.pst0'))$('.btn',e).remove();
 if(e.matches('.ims'))$('.pcr',e)?.remove()
}


/* Rim refraction. A short inward displacement at the edge of each control
   leaves the middle of the label clear. WebKit uses the blur-only fallback. */
if(matchMedia('(min-width: 900px) and (pointer: fine)').matches&&window.chrome&&CSS.supports('backdrop-filter','url("#lens")')){
 const ns='http://www.w3.org/2000/svg',svg=document.createElementNS(ns,'svg');
 svg.setAttribute('width','0');svg.setAttribute('height','0');svg.style.position='fixed';document.body.append(svg);
 const obs=new ResizeObserver(entries=>{
 for(const {target:t} of entries){
  const W=t.offsetWidth,H=t.offsetHeight;if(!W||!H)continue;
  let id='lens'+t.id;if(!t.id)id='lensbar';
  const r=H/2,canvas=document.createElement('canvas');canvas.width=W;canvas.height=H;
  const ctx=canvas.getContext('2d'),buf=ctx.createImageData(W,H);
  for(let y=0;y<H;y++)for(let x=0;x<W;x++){
    let dx=x+.5-Math.min(W-r,Math.max(r,x+.5)),dy=y+.5-r,l=Math.hypot(dx,dy),u=(r-l)/8;
    let bend=(u>=0&&u<1)?Math.sin(Math.PI*Math.sqrt(u))*110/(l||1):0;
    let k=4*(W*y+x);buf.data[k]=128-bend*dx;buf.data[k+1]=128-bend*dy;buf.data[k+3]=255
  }
  ctx.putImageData(buf,0,0);document.getElementById(id)?.remove();
  let filter=document.createElementNS(ns,'filter');filter.id=id;
  for(const [k,v] of Object.entries({x:'0',y:'0',width:'100%',height:'100%','color-interpolation-filters':'sRGB'}))filter.setAttribute(k,v);
  filter.innerHTML='<feImage href="'+canvas.toDataURL()+'" width="'+W+'" height="'+H+'" result="lens"/><feDisplacementMap in="SourceGraphic" in2="lens" scale="17" xChannelSelector="R" yChannelSelector="G"/>';
  svg.appendChild(filter);
  t.style.backdropFilter='url(#'+id+') blur(6px) saturate(165%)';
 }});
 $$('#wn,.transport,#easy,#theme,#choose').forEach(t=>obs.observe(t))
}



// A short look-ahead keeps thumbnails decoded without retaining an entire album.
const limitedLink=()=>navigator.connection?.saveData||/2g/.test(navigator.connection?.effectiveType||'');
const warmImages=new Map();
function warmImage(src){
 if(warmImages.has(src))return warmImages.get(src);
 const img=new Image();img.decoding='async';img.fetchPriority='low';img.src=src;
 warmImages.set(src,img);if(warmImages.size>9)warmImages.delete(warmImages.keys().next().value);
 img.decode().catch(()=>warmImages.delete(src));return img
}
function prepareParcel(i){
 // During the gift animation, prepare only this parcel.
 ['small/paper.webp','blade.webp','small/box.webp'].forEach(warmImage);
 setTimeout(()=>{if(selected===i)ensureDeck(i)},80)
}
function prefetchNext(e){
 if(limitedLink())return;
 const i=w,next=W[i].s[n+1];
 if(!next)return;
 setTimeout(()=>{
  if(cur!==e||document.hidden)return;
  const urls=new Set([...next.h.matchAll(/\bsrc="([^"]+)"/g)].map(m=>m[1]));
  if(next.c?.includes('alarmGame'))['rub','awake'].forEach(k=>urls.add('teriak-merdeka/'+k+'.webp'));
  [...urls].slice(0,7).forEach(warmImage)
 },310)
}
