/* pembuka: kardus, cutter, isi keluar (dari intro Hafizh) */
const FRG='<svg viewBox="0 0 60 76" fill="currentColor"><path d="M5 3h23L14 20l12 1-8 17L40 16H28L40 3h14v20q0 22-21 24v19l17 4v3H9v-3l17-4V47Q5 45 5 23z"/></svg>',BRK=n=>Array.from({length:n},(_,j)=>`<i style="flex:${[1,3,2,1,1,4,2,1,2][(j*j+Math.floor(j/7))%9]}"></i>`).join('');
function paket(selesai){
 const o=document.createElement('div');o.id='porch';const T='<img src="a/tas.webp" alt="">',tape=`<div class="tape"><div>${Array(6).fill(`<strong>${T}</strong>`).join('')}</div></div>`;
 const surat=[...(R.top||[]),...(R.q||[])].slice(0,3).map(x=>x[0]);while(surat.length<3)surat.push(['wrapped 2026',nama,'31 Desember 2026'][surat.length]);
 const g=gelarku(),snap=(i,c)=>`<div class="snap ${c}"><img alt="" src="g/${(g[i]||{i:['oke','bintang','dada'][i]}).i}.webp"></div>`;
 o.innerHTML=`<div id="home"><div id="pack"><div class="well"><div class="innerSky"></div><div class="mail">${[2,1,0].map(j=>`<div>${es(potong(surat[j],90))}</div>`).join('')}</div></div>
 <div class="flap north"><div class="label"><div class="word"><b>${T}</b><strong>wrapped<br>2026</strong><em>01<br>/01</em></div><div class="to"><span>paket untuk</span><b>${es(nama)}</b></div><div class="lines">${BRK(105)}</div><div class="digits">${R.c?id(R.c)+' pesan · '+id(R.d)+' hari':id(R.givt||0)+' reaksi'}</div></div>
 <div class="frag">${FRG}<strong>fragile<small>handle with care</small></strong></div>${snap(0,'high')}${tape}</div>
 <div class="flap south">${tape}${snap(1,'low')}${snap(2,'low2')}<img class="tease" alt="" src="a/kunci.webp"></div>
 <div class="seam"></div><div class="slit"></div><button id="cut" aria-label="geser cutter buat buka paket"><span class="trail"><i>›››</i></span><span id="knife"><span class="knifePic"></span><span class="dot"></span></span></button></div><div class="guide">geser cutter</div></div>`;
 P.append(o);const track=$('#cut',o),blade=$('#knife',o),slit=$('.slit',o);let w=track.offsetWidth,drag=null,v=0,buka=false;
 slit.style.width='100%';slit.style.transformOrigin='0 50%';const show=t=>{v=cl(t);slit.style.transform=`scaleX(${v})`;blade.style.transform=`translate3d(${.85*w*v}px,0,0)`};show(0);
 const open=()=>{if(buka)return;buka=true;drag=null;o.classList.add('finishing');show(1);getar(22);setTimeout(()=>o.classList.add('opened'),calm?5:180);setTimeout(()=>{selesai();o.classList.add('gone')},calm?12:1050);setTimeout(()=>o.remove(),calm?40:1500)};
 track.onpointerdown=e=>{if(buka||!e.isPrimary)return;track.setPointerCapture(e.pointerId);w=track.offsetWidth;drag={x:e.clientX,a:v,m:0};o.classList.add('dragging');getar(6)};
 track.onpointermove=e=>{if(!drag||buka)return;const dx=e.clientX-drag.x;drag.m=Math.max(drag.m,Math.abs(dx));const z=drag.a+dx/(w*.76);if(Math.floor(z*9)>Math.floor(v*9))getar(5);show(z);if(v>=.88)open()};
 track.onpointerup=()=>{if(!drag)return;const t=drag.m<7;drag=null;o.classList.remove('dragging');if(t||v>.64)open()};track.onpointercancel=()=>{drag=null;o.classList.remove('dragging')};
 $('.guide',o).onclick=open;paket.buka=open;
}
/* desktop: isi paket, satu ikon satu bab */
function desktop(){
 const awal=ke_>=0?S[ke_].b:-1,next=BAB.findIndex((_,i)=>!lihat.has(i)),K=next<0?0:next;ke_=-1;P.classList.add('dsk');
 const d=new Date,jam=J2(d.getHours())+'.'+J2(d.getMinutes());
 pasangLayar({bg:'bukit',c:'dsk',ms:1e9,h:`<div class="hai">${ava(R.af??-1,nama)}<b>${es(nama)}</b></div><div class="ikn ${BAB.length>12?'rapat':''}">${BAB.map((b,i)=>`<button data-i="${i}" class="${lihat.has(i)?'sdh':''} ${i===K?'kini':''}" style="animation-delay:${i*.035}s"><span><img src="${b.ik}" alt=""></span><em>${b.nm}</em></button>`).join('')}</div>
 <div class="dok gl"><button class="mli"><img src="a/tas.webp" alt="">${next<0?'ulang':lihat.size?'lanjut':'mulai'}</button>${klip.size?`<span class="rg"><img src="g/${(jepitan()[klip.size-1]||{}).i}.webp" alt="">${klip.size}</span>`:''}<time>${jam}</time></div>`,
 on(e){const m=i=>ke(S.findIndex(x=>x.b===i));$$('.ikn button',e).forEach(b=>b.onclick=()=>m(+b.dataset.i));$('.mli',e).onclick=()=>m(K);e.lanjut=()=>{m(K);return true}}},awal>=0);
}
const xp=(t,isi,b='OK')=>`<div class="xp"><header>${t}<i>×</i></header><div><svg viewBox="0 0 44 44"><circle cx="22" cy="22" r="20" fill="#d9261c"/><path d="M14 14l16 16M30 14L14 30" stroke="#fff" stroke-width="5" stroke-linecap="round"/></svg><p>${isi}</p><button>${b}</button></div></div>`;
