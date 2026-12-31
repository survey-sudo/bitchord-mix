/* mesin kecil: layar geser, bar waktu, tap kiri/kanan, tahan buat jeda */
const $=(s,e=document)=>e.querySelector(s),$$=(s,e=document)=>[...e.querySelectorAll(s)];
const es=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/\n/g,'<br>');
const id=n=>Number(n).toLocaleString('id-ID'),J2=n=>String(n).padStart(2,'0'),cl=(x,a=0,b=1)=>Math.min(b,Math.max(a,x));
const potong=(t,n)=>[...t].length>n?[...t].slice(0,n-1).join('').trim()+'…':t;
const BLN='Jan Feb Mar Apr Mei Jun Jul Agu Sep Okt Nov Des'.split(' '),tgl=k=>+k.slice(3,5)+' '+BLN[k.slice(0,2)-1];
const getar=n=>{try{(window.Telegram?.WebApp?.initData?Telegram.WebApp.HapticFeedback.impactOccurred(n>12?'medium':'light'):navigator.vibrate?.(n))}catch{}};
let S=[],ke_=-1,kini=null,lama=0,durasi=1e9,akhir=0,tahan=false,kunci=0;
const P=$('#p'),B=$('#bar');
function susun(L){S=L;B.innerHTML=L.map(()=>'<i><u></u></i>').join('')}
function ke(k){
 if(k<0||k>=S.length)return;const s=S[k](),kiri=k<ke_,e=document.createElement('section');
 e.className='s'+(kiri?' kiri':'');e.style.backgroundImage=`url(a/${s.bg||'langit'}.webp)`;e.innerHTML=s.h;
 kini?.tutup?.();const dulu=kini;P.append(e);if(ke_<0)e.style.animation='none';setTimeout(()=>dulu?.remove(),dulu?290:0);
 kini=e;ke_=k;lama=0;durasi=s.ms||7000;kunci=performance.now()+260;
 $$('#bar u').forEach((u,i)=>u.style.transform=`scaleX(${i<k?1:0})`);s.on?.(e);
}
const ulangi=(e,ms)=>{if(e===kini){lama=0;durasi=ms}};
function maju(){if(performance.now()<kunci)return;kunci=performance.now()+140;if(kini?.lanjut?.())return;ke(ke_+1)}
function mundur(){if(performance.now()<kunci)return;ke(ke_-1)}
function detak(t){const d=cl(t-akhir,0,100);akhir=t;if(kini&&!tahan&&!document.hidden){lama+=d;kini.detak?.(d);const u=B.children[ke_]?.firstChild;if(u)u.style.transform=`scaleX(${durasi>1e8?1:cl(lama/durasi)})`;if(lama>=durasi){if(!kini.lanjut?.()){if(ke_<S.length-1)ke(ke_+1);else durasi=1e9}}}requestAnimationFrame(detak)}
let q=null;
P.addEventListener('pointerdown',e=>{if(!e.isPrimary)return;tahan=true;q=e.target.closest('button,a,.gsr,.drw,.pop')?null:{x:e.clientX,y:e.clientY,t:performance.now()}});
addEventListener('pointerup',e=>{if(!e.isPrimary)return;tahan=false;const a=q;q=null;if(!a||performance.now()-a.t>350)return;const dx=e.clientX-a.x,r=P.getBoundingClientRect();
 if(Math.abs(dx)>45)return dx<0?maju():mundur();if(Math.abs(dx)<14&&Math.abs(e.clientY-a.y)<14)(e.clientX-r.left)/r.width<.3?mundur():maju()});
addEventListener('pointercancel',()=>{tahan=false;q=null});
addEventListener('keydown',e=>{if(e.repeat)return;if(e.key==='ArrowRight')maju();if(e.key==='ArrowLeft')mundur()});
document.addEventListener('contextmenu',e=>{if(!e.target.closest('.simpan'))e.preventDefault()});
/* potongan UI aplikasi */
const centang=(w='#2eb35d',i='#fff')=>`<svg viewBox="0 0 44 44"><circle cx="22" cy="22" r="22" fill="${w}"/><path d="M13 22.5l6.5 6.5L32 16.5" fill="none" stroke="${i}" stroke-width="3.6" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
const SPIN='<div class="spn"><i></i><i></i><i></i><i></i></div>';
function toast(e,t,ms=1600){const o=document.createElement('div');o.className='tos';o.innerHTML=centang('#fff','#2d2d2d')+es(t);e.append(o);requestAnimationFrame(()=>o.classList.add('y'));setTimeout(()=>{o.classList.remove('y');setTimeout(()=>o.remove(),200)},ms)}
