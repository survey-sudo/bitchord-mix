const $=(s,e=document)=>e.querySelector(s),$$=(s,e=document)=>[...e.querySelectorAll(s)],id=n=>Math.round(n).toLocaleString('id-ID'),cl=(x,a=0,b=1)=>Math.min(b,Math.max(a,x)),
calm=matchMedia('(prefers-reduced-motion:reduce)').matches,es=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/\n/g,'<br>');
const ER=new RegExp(Object.keys(D.E).sort((a,b)=>b.length-a.length).join('|'),'gu'),em=c=>`<img class="em" src="e/${D.E[c]}.webp" alt="${c}" draggable="false">`,emo=s=>es(s).replace(ER,em);
const GR=[['#ff885e','#ff516a'],['#ffcd6a','#ffa85c'],['#82b1ff','#665fff'],['#a0de7e','#54cb68'],['#53edd6','#28c9b7'],['#72d5fd','#2a9ef1'],['#e0a2f3','#d669ed']];
const NB=['Januari','Februari','Maret','April','Mei','Juni','Juli','Agustus','September','Oktober','November','Desember'],HA=['Senin','Selasa','Rabu','Kamis','Jumat','Sabtu','Minggu'],BL=NB.map(x=>x=='Agustus'?'Agu':x.slice(0,3)),tgl=k=>+k.slice(3)+' '+BL[k.slice(0,2)-1],tglp=k=>+k.slice(3)+' '+NB[k.slice(0,2)-1],kom=x=>String(x).replace('.',','),pc=(a,b)=>Math.round(100*a/b),J2=x=>String(x).padStart(2,0);
const HR=[];for(let d=new Date(2026,0,1);d<=new Date(2026,11,31);d.setDate(d.getDate()+1))HR.push(J2(d.getMonth()+1)+'-'+J2(d.getDate()));
/* ikon garis & ikon 3D */
const ic=(n,c='')=>`<svg class="ic ${c}" viewBox="${IK[n][0]}" aria-hidden="true"><path d="${IK[n][1]}"/></svg>`,d3=(n,c='')=>`<img class="d3 ${c}" src="small/${n}.webp" alt="" draggable="false">`;
const fav=(u,n,f)=>f?`<img src="${f}" alt="" draggable="false" referrerpolicy="no-referrer">`:`<span style="background:${GR[(+String(u).slice(-6))%7][1]}">${([...n.replace(/[^\p{L}\p{N}]/gu,'')][0]||'•').toUpperCase()}</span>`,av=(u,n,f,c='')=>`<i class="av ${c}">${fav(u,n,f)}</i>`,ava=w=>fav(w.uid,w.nama,w.foto);
/* gelembung Telegram */
const cek='<svg class="ck" viewBox="0 0 18 11"><path d="M1 6l3.500 3.500L11 1.500M7.500 9l.8.700L15.800 1.500" fill="none" stroke="currentColor" stroke-width="1.500" stroke-linecap="round" stroke-linejoin="round"/></svg>';
const bb=(t,j,o={})=>`<div class="b ${o.me?'me':''} ${o.c??'k'}" style="--d:${o.d||0}">${o.f?`<img class="ph" src="${o.f}" alt="${o.alt||''}">`:''}${o.n?`<strong>${o.n}</strong>`:''}${o.q?`<q>${o.q}</q>`:''}<span class="bt">${emo(t)}</span><time>${j||''}${o.me&&j?cek:''}</time>${o.r?`<div class="rx">${em(o.re||'😭')}${o.r}</div>`:''}</div>`;
const naik=(el,to,ms=1100,f=id)=>{if(calm){el.textContent=f(to);return}const t0=performance.now();(function g(t){if(el.stop)return;const p=cl((t-t0)/ms);el.textContent=f(to*(1-(1-p)**4));if(p<1&&el.isConnected&&!el.stop)requestAnimationFrame(g)})(t0)};
const kv=(c,f)=>{const r=c.getBoundingClientRect(),d=Math.min(2,devicePixelRatio||1);c.width=r.width*d;c.height=r.height*d;const x=c.getContext('2d');x.scale(d,d);f(x,r.width,r.height);return x};
const seret=(el,f,up)=>{let a=0;el.dataset.x='';el.addEventListener('pointerdown',e=>{a=1;try{el.setPointerCapture(e.pointerId)}catch{}f(e,1)});el.addEventListener('pointermove',e=>{if(a)f(e,0)});const z=e=>{if(a){a=0;up&&up(e)}};el.addEventListener('pointerup',z);el.addEventListener('pointercancel',z)};
const sisa=k=>String(k).replace(/\s*\/?\s*https?:\S+/g,'').trim();
/* potongan yang dipakai berulang */
const LT=(t,s,c='')=>`<h1 class="lt k ${c}">${t}</h1>${s?`<p class="st k" style="--d:60">${s}</p>`:''}`;
const baris=L=>`<div class="ls">${L.map(([a,b,i,w])=>`<div class="rw">${i?`<i class="ti" style="background:${w}">${ic(i)}</i>`:''}<span>${a}</span><b>${b}</b></div>`).join('')}</div>`;
const seg=(L,c='')=>`<div class="sgm ${c}" data-x><u></u>${L.map((t,i)=>`<button class="${i?'':'ya'}">${t}</button>`).join('')}</div>`,segon=(e,f)=>{const s=$('.sgm',e),b=$$('button',s),u=$('u',s);u.style.width=`calc((100% - .6rem)/${b.length})`;b.forEach((x,i)=>x.onclick=()=>{b.forEach(y=>y.classList.toggle('ya',y==x));u.style.transform=`translateX(${i*100}%)`;f(i)})};
const pesta=e=>{if(calm)return;const d=document.createElement('div');d.className='pst';d.innerHTML=Array.from({length:matchMedia("(max-width:560px)").matches?22:40},(_,i)=>`<i style="--x:${(i*61%100)-50}vw;--y:${-14-(i*37%44)}vh;--r:${i*97%720}deg;--c:${['#ffcc00','#ff2d55','#0088ff','#34c759','#cb30e0','#ff8d28'][i%6]};--l:${i%9*16}ms;--w:${.5+i%3*.2}rem"></i>`).join('');e.append(d);setTimeout(()=>d.remove(),2600)};

