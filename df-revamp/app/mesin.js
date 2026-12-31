/* mesin: bab, layar, bar waktu, tap kiri/kanan, tahan buat jeda */
const $=(s,e=document)=>e.querySelector(s),$$=(s,e=document)=>[...e.querySelectorAll(s)];
const es=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/\n/g,'<br>').replace(/^[^]*$/,emo);
const id=n=>Number(n).toLocaleString('id-ID'),J2=n=>String(n).padStart(2,'0'),cl=(x,a=0,b=1)=>Math.min(b,Math.max(a,x));
const potong=(t,n)=>[...t].length>n?[...t].slice(0,n-1).join('').trim()+'…':t;
const BLN='Jan Feb Mar Apr Mei Jun Jul Agu Sep Okt Nov Des'.split(' '),tgl=k=>+k.slice(3,5)+' '+BLN[k.slice(0,2)-1];
const calm=matchMedia('(prefers-reduced-motion:reduce)').matches;
const getar=n=>{try{window.Telegram?.WebApp?.initData?Telegram.WebApp.HapticFeedback.impactOccurred(n>12?'medium':'light'):navigator.vibrate?.(n)}catch{}};
if((navigator.deviceMemory||8)<=3||navigator.connection?.saveData)document.documentElement.classList.add('irit');
/* R: data orangnya · A: avatar teman · BAB: [{id,nm,ik,s:[layar]}] */
let R={},A=[],nama='',ambilFoto=null,BAB=[],S=[],ke_=-1,kini=null,lama=0,durasi=1e9,akhir=0,tahan=false,kunci=0;
const P=$('#p'),B=$('#bar'),lihat=new Set,klip=new Set;
function susun(L){BAB=L;S=L.flatMap((b,i)=>b.s.map((f,j)=>({f,b:i,j,n:b.s.length})));B.innerHTML=L.map(()=>'<i><u></u></i>').join('')}
function pasangLayar(s,kiri){
 const e=document.createElement('section');e.className='s '+(s.c||'')+(kiri?' kiri':'');e.style.backgroundImage=`url(a/${s.bg||'langit'}.webp)`;e.innerHTML=s.h;
 kini?.tutup?.();const dulu=kini;P.append(e);if(!dulu)e.style.animation='none';setTimeout(()=>dulu?.remove(),dulu?290:0);
 kini=e;lama=0;durasi=s.ms||7000;kunci=performance.now()+260;s.on?.(e);
}
function ke(k){
 if(k<0)return desktop();if(k>=S.length)return;const x=S[k],kiri=k<ke_,bd=ke_>=0&&k>ke_?S[ke_].b:-1;
 P.classList.remove('dsk');ke_=k;lihat.add(x.b);if(bd>=0&&bd!==x.b)jepit(bd);
 $('#kmb span').textContent=BAB[x.b].nm;pasangLayar(x.f(),kiri);
}
const ulangi=(e,ms)=>{if(e===kini){lama=0;durasi=ms}};
function maju(){if(performance.now()<kunci)return;kunci=performance.now()+140;if(kini?.lanjut?.())return;if(ke_<0)return;ke(ke_+1)}
function mundur(){if(performance.now()<kunci||ke_<0)return;ke(ke_-1)}
function detak(t){const d=cl(t-akhir,0,100);akhir=t;
 if(kini&&!tahan&&!document.hidden){lama+=d;kini.detak?.(d);
  if(ke_>=0){const x=S[ke_],f=(x.j+(durasi>1e8?1:cl(lama/durasi)))/x.n;[...B.children].forEach((c,i)=>c.firstChild.style.transform=`scaleX(${i===x.b?f:i<x.b?1:0})`)}
  if(lama>=durasi&&!kini.lanjut?.()){if(ke_>=0&&ke_<S.length-1)ke(ke_+1);else durasi=1e9}}
 requestAnimationFrame(detak)}
let q=null;
P.addEventListener('pointerdown',e=>{if(!e.isPrimary)return;tahan=true;q=e.target.closest('button,a,.gsr,.drw,.pop,#atas,#porch')?null:{x:e.clientX,y:e.clientY,t:performance.now()}});
addEventListener('pointerup',e=>{if(!e.isPrimary)return;tahan=false;const a=q;q=null;if(!a||performance.now()-a.t>350)return;const dx=e.clientX-a.x,dy=e.clientY-a.y,r=P.getBoundingClientRect();
 if(dy>90&&dy>Math.abs(dx)&&ke_>=0)return desktop();if(Math.abs(dx)>45)return dx<0?maju():mundur();if(Math.abs(dx)<14&&Math.abs(dy)<14)(e.clientX-r.left)/r.width<.3?mundur():maju()});
addEventListener('pointercancel',()=>{tahan=false;q=null});
addEventListener('keydown',e=>{if(e.repeat)return;if(e.key==='ArrowRight')maju();if(e.key==='ArrowLeft')mundur();if(e.key==='Escape')desktop()});
document.addEventListener('contextmenu',e=>{if(!e.target.closest('.simpan'))e.preventDefault()});
/* potongan UI */
const centang=(w='#2eb35d',i='#fff')=>`<svg viewBox="0 0 44 44"><circle cx="22" cy="22" r="22" fill="${w}"/><path d="M13 22.5l6.5 6.5L32 16.5" fill="none" stroke="${i}" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
const SPIN='<div class="spn"><i></i><i></i><i></i><i></i></div>',WR=['#ff885e','#e99b17','#5f7bff','#3fae58','#1db8a0','#2a9ef1','#b860d6'];
const ava=(i,n)=>{const f=A[i];return `<span class="ava" style="background:${WR[(n||'?').length%7]}">${f?`<img src="${f}" alt="" referrerpolicy="no-referrer">`:es(([...(n||'').replace(/[^\p{L}\p{N}]/gu,'')][0]||'•').toUpperCase())}</span>`};
/* gantungan: tiap bab yang selesai nambah satu gelar */
function jepitan(){return gelarku().slice(1).reverse()}
function jepit(b){const L=jepitan(),i=klip.size;if(klip.has(b)||BAB[b].id==='gelar'||i>=L.length)return;klip.add(b);const g=L[i],o=document.createElement('div');o.className='btk';o.innerHTML=`<img src="g/${g.i}.webp" alt=""><b>${es(potong(g.n,34))}</b>`;P.append(o);getar(12);
 setTimeout(()=>{o.remove();$('#rng b').textContent=klip.size;$('#rng').classList.remove('lt');void $('#rng').offsetWidth;$('#rng').classList.add('lt')},calm?700:1480)}
$('#kmb').onclick=()=>desktop();
$('#rng').onclick=()=>{const i=S.findIndex(x=>BAB[x.b].id==='gelar');if(i<0)return;const L=jepitan().slice(0,klip.size);if(!L.length||$('.lcr',P))return;const o=document.createElement('div');o.className='lcr';o.innerHTML=`<div class="glp y" style="pointer-events:auto;z-index:51"></div><div class="drw" style="z-index:52;background:#ffffffc7;-webkit-backdrop-filter:blur(2rem) saturate(1.8);backdrop-filter:blur(2rem) saturate(1.8);padding:2rem 1.4rem"><div style="display:grid;grid-template-columns:repeat(4,1fr);gap:1.2rem .4rem;text-align:center">${L.map(g=>`<div><img src="g/${g.i}.webp" style="height:8.6rem"><p style="font:700 1.2rem/1.15 GSF">${es(potong(g.n,28))}</p></div>`).join('')}</div></div>`;P.append(o);requestAnimationFrame(()=>requestAnimationFrame(()=>$('.drw',o).classList.add('y')));$('.glp',o).onclick=()=>{o.remove();tahan=false};tahan=true};
