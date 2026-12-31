/* Paket personal: satu payload dari server -> satu cerita.
   Data kosong = kartunya dilewati. Tidak ada data warga di berkas publik. */
const q2=s=>es(s).replace(/<br>/g,' ').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
const secLabel=s=>s<60?s+' detik':s<3600?Math.floor(s/60)+' menit'+(s%60?' '+s%60+' detik':''):Math.floor(s/3600)+' jam'+(Math.floor(s%3600/60)?' '+Math.floor(s%3600/60)+' menit':'');
const jamT=t=>t.replace(':','.');
const cut=(t,n)=>[...t].length>n?[...t].slice(0,n-1).join('').trim()+'…':t;
let R0=null,savePick=0,rawName='';
/* urutan acak yang tetap sama buat orang yang sama */
const acak=(L,s)=>L.map((x,i)=>[Math.sin((i+1)*(s%9973+7)*1.37)*1e4%1,x]).sort((a,b)=>a[0]-b[0]).map(x=>x[1]);

const PAPAN={
 pesan:['paling banyak ngirim','pesan','ketik'],hadir:['paling sering nongol','hari','kalender'],streak:['paling lama nggak bolong','hari berturut-turut','piala'],
 malam:['paling rame lewat tengah malam','pesan jam 00–02','ketik'],subuh:['paling rame jam 3 subuh','pesan jam 03–04','ketik'],
 beri:['paling rajin react','reaksi','pesta'],dapat:['paling banyak dapat reaksi','reaksi','piala'],nangis:['paling sering dikasih 😭','reaksi 😭','nangisb'],
 bales:['paling rajin bales chat','balasan','bales'],dibales:['paling sering dibales','balasan','bales'],nol:['paling rame pas 00.00','pesan di 5 menit pertama','mahkota'],
 gercep:['paling cepat react','','kilat']
};
const nilai=(k,v)=>k==='gercep'?secLabel(v):id(v)+' '+PAPAN[k][1];

const IKON=[[/seleb/i,'jempol'],[/komika/i,'ketawa'],[/yapping/i,'bales'],[/kang serok|ngejar tas|\bwt[stb]\b/i,'keranjang'],[/bnr ajh/i,'mata'],[/react|jempol|like/i,'jempol'],[/ketawa|wkwk|lucu|ngakak/i,'ketawa'],[/nangis|sedih|😭|sad/i,'nangis'],[/balsis|sakit|sembuh|kena/i,'perban'],[/malam|begadang|kalong|subuh|dini/i,'kelelawar'],[/00[.:]00|tengah malam|war\b/i,'owl'],[/telat|lupa|kehabisan|habis/i,'pasir'],[/cepat|cepet|kilat|gercep|gesit/i,'kilat'],[/info|share|kabar|spill/i,'toa'],[/marah|kesel|emosi|sambat|ngeluh/i,'kesel'],[/aman|sukses|dapet|dapat|hoki|menang/i,'oke'],[/beli|belanja|keranjang|co\b|checkout|jual|voucher|voc|promo|ongkir/i,'keranjang'],[/nanya|tanya|kepo|liat|mantau|nyari/i,'mata'],[/diam|irit|jarang|sekali/i,'mingkem'],[/bales|balas|ngobrol|cerita|chat/i,'bales'],[/rumah|tiap hari|nongol|hadir/i,'rumah']];
const ikon=n=>(IKON.find(([r])=>r.test(n))||[0,'bintang'])[1];

/* gelar cadangan: cuma menyebut apa yang memang dilakukan orangnya */
function gelarku(m){
 const G=(m.gl||[]).filter(g=>g[1]!=='v5'),ur={unik:0,khusus:1,topik:2,bersama:2};
 G.sort((a,b)=>(ur[a[1]]-ur[b[1]])||((a[2]||1e9)-(b[2]||1e9)));
 if(G.length)return G.map(g=>({n:g[0],k:g[3]||(g[1]==='unik'||g[1]==='khusus'?'cuma kamu yang dapat gelar ini.':id(g[2])+' warga dapat gelar ini.')}));
 const c=m.c||0,L=[],J=m.jam||[],mx=Math.max(0,...J),j=J.indexOf(mx),B=m.bln||[],bm=Math.max(0,...B),b=B.indexOf(bm);
 if(!c&&m.givt)L.push({n:'nggak ngetik, tapi react',k:'kamu kasih '+id(m.givt)+' reaksi tanpa ngirim satu pesan pun.'});
 if(c>=5&&(m.m0||0)/c>=.25)L.push({n:'muncul pas 00.00',k:id(m.m0)+' dari '+id(c)+' pesanmu masuk di lima menit pertama hari itu.'});
 if(c>=8&&((m.night||0)+(m.dawn||0))/c>=.35)L.push({n:'chat lewat tengah malam',k:id((m.night||0)+(m.dawn||0))+' dari '+id(c)+' pesanmu masuk jam 00–04.'});
 if(c&&m.givt>=20&&m.givt>c*4)L.push({n:'lebih sering react daripada ngetik',k:id(m.givt)+' reaksi, '+id(c)+' pesan.'});
 if(c>=6&&(m.rs||0)/c>=.65)L.push({n:'seringnya bales chat orang',k:id(m.rs)+' dari '+id(c)+' pesanmu itu balasan.'});
 if(m.peak&&c>=6&&m.peak[1]/c>=.4)L.push({n:'rame di '+tglp(m.peak[0]),k:id(m.peak[1])+' dari '+id(c)+' pesanmu masuk di hari itu.'});
 if(c>=6&&bm/c>=.45)L.push({n:'ramenya bulan '+NB[b],k:id(bm)+' dari '+id(c)+' pesanmu masuk di bulan itu.'});
 if(c>=6&&mx/c>=.2)L.push({n:'nongolnya jam '+j+'-an',k:id(mx)+' dari '+id(c)+' pesanmu masuk di jam itu.'});
 if(!L.length&&c)L.push(m.d===1?{n:'mampir sehari',k:'kamu ngirim '+id(c)+' pesan di '+tglp(Object.keys(m.hm)[0])+'.'}:{n:'mampir '+id(m.d)+' hari',k:'kamu ngirim '+id(c)+' pesan sepanjang 2026.'});
 return L.slice(0,4);
}

/* payload server -> bentuk yang dipakai kartu */
function pasang(res,foto){
 const m=res.m,A=res.a||[];R0=m;for(const k in kantong)delete kantong[k];DFfoto=res.foto||null;savePick=0;rawName=(m.n||'kamu').trim();
 const warna=['#0a7cff','#e0521c','#12a37a'][m.id?m.id%3:rawName.length%3],pr=['#164fce','#ae3119','#007258'][m.id?m.id%3:rawName.length%3];
 const c=m.c||0,G=gelarku(m),tp=(m.top||[]);
 const fr=(m.fr||[]).map((f,i)=>[i*3+1,f[0],f[1]+f[2],A[i]||0,f[2],f[1]]).sort((a,b)=>b[2]-a[2]);
 const p={n:c,hari:m.d||0,hm:m.hm||{},bulan:m.bln||Array(12).fill(0),jam:m.jam||Array(24).fill(0),streak:m.streak||[0,''],hilang:m.gap||[0,'',''],
  pertama:m.first?[m.first[1],m.first[0],null]:null,kembar:m.twin||Array(12).fill(0),m0:m.m0||0,join:[m.join||'2025'],
  beri:Object.entries(m.giv||{}).sort((a,b)=>b[1]-a[1]),berit:m.givt||0,terima:Object.entries(m.rcv||{}).sort((a,b)=>b[1]-a[1]),terimat:m.rcvt||0,
  graf:{balas:fr},wajah:A,orang:[m.nfr||0],minute:m.min||null,peak:m.peak||null,huruf:m.hrf||0,gelar:G,title:G[0]?.n||'warga df',top:tp,q:m.q||[],bd:m.bd||[]};
 W=[{uid:0,nama:q2(rawName),foto:A[m.af??-1]||foto||0,warna,pr,wp:'var(--profile)',kartu:'var(--profile)'}];D.P={0:p};
 selected=0;
}

/* 1 · paketmu */
function mailroom(a,p){
 const L=p.top.slice(0,3);
 return {c:'mailroom',ms:14500,h:`
 <h1 class="k">paket! atas nama<br> <em>${a.nama}</em>, kan?</h1>
 <div class="dispatch"><header><strong>df</strong><b>${L.length} chat paling ramai<br>di paketmu</b></header>${L.map(([t,d,r,b],j)=>`
 <article style="--delay:${.34+j*.44}s;--angle:${[-2,1.5,-1][j]}deg">
 <div><b>${tgl(d.slice(0,5))} · ${jamT(d.slice(-5))}</b><span>${id(r)} reaksi${b?` &nbsp; ${id(b)} balasan`:''}</span></div>
 <p>${emo(cut(t,110))}</p></article>`).join('')}<footer><div class="lines">${Array.from({length:87},(_,j)=>`<i style="flex:${[1,3,2,1,1,4,2,1,2][(j*j+Math.floor(j/7))%9]}"></i>`).join('')}</div></footer></div>
 <button class="gls" data-x>iya, itu aku</button>
 <small>ketuk kanan untuk lanjut · tahan untuk jeda</small>`,on(e){$('button',e).onclick=maju}}
}
function dayGame(){
 const [k,n]=R0.peak,log=R0.plog;
 return {c:'dk newPage dayPage',jump:'hari teramaimu',h:`<div class="miniCap">${pic('small/kalender')}${tglp(k)} 2026</div>
 <h1>${id(n)} pesan dalam sehari.</h1>
 <p>nggak ada hari lain yang serame ini buat kamu.</p>
 <div class="timeline">${log.map(([t,time])=>`<article><time>${jamT(time)}</time><b>${emo(cut(t,90))}</b></article>`).join('')}</div>
 <button data-x class="nextTime">lihat chat berikutnya ${glyph(3)}</button>`,
 on(e){
 let j=0;const rows=$$('article',e),go=$('button',e);
 function reveal(){if(j===log.length)return false;rows[j++].classList.add('arrived');if(j===log.length)go.hidden=true;resumeAfter(e,j===log.length?5200:2900);return true}
 go.onclick=reveal;e.advance=reveal;e.roundProgress=()=>((j-1)*2)/7;reveal()
 }}
}

/* 2 · jam war: kuis dari arsip sendiri */
function kuisku(p){
 const Q=[],s=p.n+p.hari;
 if(p.peak){const [k,n]=p.peak,L=Object.entries(p.hm).filter(([a,v])=>a!==k&&v<n).sort((a,b)=>b[1]-a[1]).slice(0,6);
  if(n>=5&&L.length>=2)Q.push(['tanggal berapa kamu paling banyak ngirim pesan?',tglp(k),acak([k,L[0][0],L[L.length-1][0]],s).map(tglp),id(n)+' pesan dalam sehari.','hari teramai'])}
 const J=p.jam,jx=Math.max(...J),j=J.indexOf(jx),K=J.map((v,i)=>[v,i]).filter(([v])=>v>0&&v<jx).sort((a,c)=>c[0]-a[0]);
 if(jx>=8&&J.filter(v=>v===jx).length===1&&K.length>=2)Q.push(['jam berapa kamu paling rame?','jam '+J2(j),acak([j,K[0][1],K[K.length-1][1]],s+3).map(i=>'jam '+J2(i)),id(jx)+' pesan di jam itu.','jam teramai']);
 const T=p.top;if(Q.length<2&&T.length>=2&&T[0][2]>T[1][2]){const o=[T[0],T[1],T[2]].filter(Boolean).map(x=>cut(x[0].replace(/\s+/g,' '),46));
  if(new Set(o).size===o.length)Q.push(['chat mana yang paling banyak dapat reaksi?',o[0],acak(o,s+3),id(T[0][2])+' reaksi, tanggal '+tglp(T[0][1].slice(0,5))+'.','chat paling ramai'])}
 const mx=Math.max(...p.bulan),b=p.bulan.indexOf(mx),O=p.bulan.map((v,i)=>[v,i]).filter(([v,i])=>v>0&&v<mx).sort((a,c)=>c[0]-a[0]);
 if(mx>=8&&p.bulan.filter(v=>v===mx).length===1&&O.length>=2)Q.push(['bulan apa kamu paling rame?',NB[b],acak([b,O[0][1],O[O.length-1][1]],s+5).map(i=>NB[i]),id(mx)+' pesan di bulan itu.','bulan teramai']);
 return Q;
}
function arcade(p){
 const q=kuisku(p),N=q.length;
 return {c:'war26',jump:'kuis df',ms:12000,h:`
 <div class="podium"><img src="key/game0.webp" alt="kuis df"></div>
 <div class="sheetQ"><div class="level"><b></b><span></span></div>
 <div class="meter"><i></i></div><h2></h2><div class="answers"></div>
 <p role="status"></p></div>`,
 on(e){
 let j=0,round,shown=false,picks=[],im=$('.podium img',e);
 const ans=$('.answers',e),title=$('h2',e),hint=$('p',e),meter=$('.meter i',e),label=$('.level b',e),count=$('.level span',e);
 const number=()=>picks.filter((b,z)=>b===q[z][1]).length;
 function step(){
  const done=j===N;shown=false;round=q[j];resumeAfter(e,done?8100:12000);e.classList.toggle('results',done);im.src='key/game'+(done?3:j)+'.webp';
  if(!calm)im.animate([{transform:'translateY(.8rem) rotate(-5deg)'},{transform:'translateY(-.6rem) rotate(2deg)'},{transform:'none'}],{duration:450});
  label.textContent=done?'hasil kuis':'ronde '+(j+1)+' dari '+N;count.textContent=number()+' benar';
  if(done){const played=picks.filter(Boolean).length;title.textContent=played?number()+' dari '+played+' tebakanmu benar.':'ini kunci jawabannya.';
   ans.innerHTML='<dl>'+q.map(a=>'<div><dt>'+a[4]+'</dt><dd>'+emo(a[1])+'</dd></div>').join('')+'</dl>';hint.innerHTML='<button data-x>main lagi</button>';
   $('button',hint).onclick=()=>{j=0;picks=[];step()};return}
  title.textContent=round[0];ans.innerHTML=round[2].map((s,z)=>`<button data-x data-z="${z}"><i>${'abc'[z]}</i><span>${emo(s)}</span><strong></strong></button>`).join('');
  hint.textContent='pilih jawaban atau ketuk kanan buat lihat hasil.';$$('button',ans).forEach((b,z)=>b.onclick=()=>reveal(round[2][z]));meter.style.transform='scaleX(1)'
 }
 function reveal(pick){
  if(shown)return;shown=true;picks[j]=pick||null;const ok=pick===round[1];
  $$('button',ans).forEach((b,z)=>{const v=round[2][z],good=v===round[1],bad=v===pick&&!good;b.className=good?'right':bad?'wrong':'fade';$('strong',b).textContent=good?'✓':bad?'×':'';b.setAttribute('aria-disabled','true')});
  im.src='key/game'+Math.min(3,j+1)+'.webp';count.textContent=number()+' benar';hint.textContent=(ok?'bener! ':'')+round[3];
  if(ok){pulse(15);if(!calm)pesta(e)}meter.style.transform='scaleX(1)';resumeAfter(e,3900)
 }
 e.roundProgress=()=>j===N?6/7:(2*j+(shown?1:0))/(2*N+1);
 e.advance=()=>{if(j===N)return false;if(!shown)reveal();else{j++;step()}return true};
 e.step=()=>{if(!shown&&j<N)meter.style.transform='scaleX('+cl(1-elapsed/12000)+')'};step()
 }}
}

/* 3 · posisimu */
function myChest(p){
 const [k,r,t,v]=p.bd[0];
 return {c:'dk challenge casket',h:`<div class="miniHead">${hut('gold')} <span>${PAPAN[k][0]}</span></div>
 <h1>di antara ${id(t)} warga, kamu nomor berapa?</h1>
 <button data-x class="coffer" aria-label="buka peti">${pic('misi-nonton/closed','shut')}${pic('misi-nonton/lid','topLid')}<b>#${id(r)}</b>${pic('misi-nonton/base','bottomBox')}</button>
 <p class="say" role="status">ketuk peti untuk buka</p>`,
 on(e){function reveal(){if(e.classList.contains('unsealed'))return false;e.classList.add('unsealed');pesta(e);pulse(12);$('.say',e).textContent=k==='gercep'?'separuh reaksimu masuk dalam '+nilai(k,v)+'.':nilai(k,v)+'.';resumeAfter(e,5400);return true}
 e.advance=reveal;$('.coffer',e).onclick=reveal;resumeAfter(e,5400)}}
}
const atas=(r,t)=>{const x=100*r/t;return x<=1?'1% teratas':Math.ceil(x)+'% teratas'};
function posisi(a,p){
 return {c:'gc pos',ms:9500,h:`${LT(p.bd.length>1?p.bd.length+' papan yang paling tinggi buat kamu.':'papan yang paling tinggi buat kamu.')}
 <div class="posL">${p.bd.map(([k,r,t,v],i)=>`<article class="k" style="--d:${160+i*170}">${pic('small/'+PAPAN[k][2],'d3')}<div><b>${emo(PAPAN[k][0])}</b><small>${emo(nilai(k,v))} · ${r<=100?'dari '+id(t)+' warga':atas(r,t)}</small></div><strong>#${id(r)}</strong></article>`).join('')}</div>
 <p class="st tgh">papan ini dihitung dari 1 Januari sampai 31 Desember siang.</p>`}
}
function papan(a,p){
 const [k,r,,,T,N]=p.bd[0],row=(x,me)=>k==='gercep'?secLabel(x):id(x);
 const near=N.filter(x=>x[0]>3),muka=i=>p.wajah[i]||0;
 return {c:'gc',h:`${LT(`Kamu nomor <span class="hl">${id(r)}</span> di papan “${emo(PAPAN[k][0])}”.`)}
 <div class="pd k" style="--d:140">${[1,0,2].map(i=>T[i]&&[i,T[i]]).filter(Boolean).map(([i,x])=>`<div class="p${i+1}">${r===i+1?av(0,a.nama,a.foto):av(i*3+1,x[0],muka(x[2]))}<em>${i+1}</em><b>${es(x[0])}</b><small>${row(x[1])}</small></div>`).join('')}</div>
 ${near.length?`<div class="ls lb">${near.map(([n,nm,v,me,f],i)=>`<div class="rw k ${me?'aku':''}" style="--d:${300+i*60}"><em>${id(n)}</em>${me?av(0,a.nama,a.foto):av(n,nm,muka(f))}<span>${es(nm)}</span><b>${row(v)}</b></div>`).join('')}</div>`:''}`}
}

/* 4 · gercep */
function gercep(){
 const [n,med,u10,cepat]=R0.lat,rk=(R0.lr||[]);
 return {c:'dk newPage gcp',jump:'adu gercep',ms:16000,h:`<div class="miniCap">${pic('small/kilat')}adu gercep</div>
 <h1>separuh reaksimu masuk dalam ${secLabel(Math.round(med))}.</h1>
 <div class="lapL"><div><b>${secLabel(cepat)}</b><small>paling cepat</small></div><div><b>${id(u10)}</b><small>reaksi di bawah 10 detik</small></div>${rk[0]?`<div><b>#${id(rk[0])}</b><small>dari ${id(rk[1])} warga</small></div>`:''}</div>
 <div class="aduan"><div class="aduBox"><span>begitu chatnya masuk, ketuk 😭</span></div><button data-x class="aduBtn">mulai</button></div>
 <p class="say" role="status">coba lagi sekarang, masih secepat itu?</p>`,
 on(e){
 let st=0,tm,t0;const box=$('.aduBox',e),b=$('.aduBtn',e),say=$('.say',e);
 function go(){
  if(st===1){clearTimeout(tm);st=0;b.textContent='ulang';say.textContent='kecepetan, chatnya belum masuk.';box.innerHTML='<span>tunggu chatnya dulu</span>';resumeAfter(e,9000);return}
  if(st===2){const ms=performance.now()-t0;st=0;b.textContent='sekali lagi';box.querySelector('.rx')?.remove();$('.b',box)?.insertAdjacentHTML('beforeend',`<div class="rx">${em('😭')}1</div>`);
   say.textContent=(ms/1000).toFixed(2).replace('.',',')+' detik. '+(ms<350?'jarimu udah hafal.':ms<700?'masih gercep.':'agak telat, sinyal kali.');pulse(12);if(ms<350)pesta(e);resumeAfter(e,7500);return}
  st=1;b.textContent='😭';box.innerHTML='<span>tunggu…</span>';say.textContent='siap-siap';duration=Infinity;
  tm=setTimeout(()=>{if(cur!==e)return;st=2;t0=performance.now();box.innerHTML=bb('udah mulai gaesss','00.00',{c:'z'})},900+Math.random()*2100)
 }
 b.onclick=go;e.up=()=>clearTimeout(tm);e.releaseAssets=()=>clearTimeout(tm);e.how=()=>'ketuk mulai, lalu ketuk 😭 begitu chatnya masuk'
 }}
}
function reaksiSatu(){ /* cuma salah satu arah yang ada datanya */
 const k=R0.givt?0:1,L=Object.entries((k?R0.rcv:R0.giv)||{}).sort((a,b)=>b[1]-a[1]).slice(0,5),T=k?R0.rcvt:R0.givt;
 return {c:'gc pos',h:`${LT(k?`Warga ngasih kamu ${id(T)} reaksi.`:`Kamu ngasih ${id(T)} reaksi.`)}<div class="posL">${L.map(([x,n],i)=>`<article class="k emoR" style="--d:${140+i*110}">${D.E[x]?em(x):`<span class="emt">${x}</span>`}<div><u style="width:${Math.max(6,100*n/L[0][1])}%"></u></div><strong>${id(n)}</strong></article>`).join('')}</div>`}
}

/* 5 · teman sefrekuensi */
function tebakTeman(p){
 const L=acak(p.graf.balas.slice(0,4),p.n),be=p.graf.balas[0];
 return {c:'ims tmn',h:`${LT('Siapa yang paling sering ngobrol sama kamu?')}<div class="pcr k" style="--d:60">${ic('search')}Cari</div><div class="kzo pin4 k" style="--d:120">${L.map((x,i)=>`<button data-x>${av(i*2+1,x[1],x[3])}<span>${es(x[1])}</span><em>${id(x[2])}</em></button>`).join('')}</div><p class="kzr">Kamu bales <b>${es(be[1])}</b> ${id(be[4])} kali, dan dibales ${id(be[5])} kali.</p>`,
 on(e){const O=$('.kzo',e),B=$$('button',O),k=L.indexOf(be);
  const buka=j=>{if(O.classList.contains('buka'))return;O.classList.add('buka');B.forEach((x,i)=>x.classList.add(i===k?'hit':i===j?'slh':'lain'));$('.kzr',e).classList.add('y');resumeAfter(e,5400);if(j===k){pesta(e);pulse(14)}};
  B.forEach((b,i)=>b.onclick=()=>buka(i));e.advance=()=>{if(O.classList.contains('buka'))return false;buka(-1);return true};e.how=()=>'pilih satu orang';resumeAfter(e,10000)}}
}

/* 6 · ceritamu */
function cerita(){
 const s=R0.st,[t,d,r]=s;
 return {c:'tgc crt',jump:'ceritamu',ms:Math.min(15000,7500+t.length*30),h:`${LT(emo(s[4]))}<div class="obr"><div class="tgd">${tglp(d.slice(0,5))}</div>${bb(t,jamT(d.slice(-5)),{d:260,me:1,r:r||0,re:'❤'}).replace(/<div class="rx">[\s\S]*?<\/div>/,r?`<div class="rx">${id(r)} reaksi</div>`:'')}</div>`}
}
function wheelGame(){
 const Q=R0.q.slice(0,6),goal=1+(R0.c%6);
 return {c:'dk newPage wheelPage',jump:'roda chat',h:`
 <div class="miniCap">${hut('gold')}roda chat</div>
 <h1>coba berhenti<br>di angka ${goal}.</h1>
 <p>tiap angka menyimpan satu chatmu.</p>
 <div class="machine"><div class="wheelPointer"></div><div class="wheelTrack">${Array.from({length:6},(_,j)=>`<span style="--turn:${60*j}deg">${j+1}</span>`).join('')}</div>
 <button data-x class="hub" aria-label="tahan roda untuk berhenti"><span></span><strong>1</strong></button></div>
 <button class="brake" data-x>tahan buat berhenti</button>
 <div class="wheelReceipt" hidden aria-live="polite"></div>`,
 on(e){
 const track=$('.wheelTrack',e),hub=$('.hub',e),digit=$('strong',hub),brake=$('.brake',e),ticket=$('.wheelReceipt',e);
 let started,holdTimer,angle=0,holding=false,held=0,done=false,number=1,ms=0;
 function draw(){track.style.transform='rotate('+angle+'deg)';number=(Math.floor((-angle+30)/60)%6+6)%6+1;if(digit.textContent!=number)digit.textContent=number}
 function stop(){
  if(done)return false;done=true;holding=false;pulse([10,40,16]);savePick=number;const [t,d]=Q[number-1];
  e.classList.add('won');brake.hidden=true;ticket.hidden=false;hub.disabled=true;$('h1',e).textContent=number===goal?'pas banget!':'nomor '+number+' buatmu.';$('p',e).textContent='kamu kirim '+tglp(d.slice(0,5));
  ticket.innerHTML=`<small>no. 0${number}  ·  ${jamT(d.slice(-5))} wib</small><b>${emo(t)}</b><div>disimpan di resi akhir<button data-x>putar lagi</button></div>`;$('button',ticket).onclick=()=>ke(n);
  if(number===goal&&!calm)pesta(e);resumeAfter(e,8200);return true
 }
 function hold(a){if(done||holding||!a.isPrimary)return;a.stopPropagation();a.currentTarget.setPointerCapture(a.pointerId);holding=true;wakeClock();held=0;elapsed=0;started=performance.now();holdTimer=setTimeout(()=>{if(cur===e&&holding&&!document.hidden)stop()},480);hub.classList.add('held');brake.textContent='tahan…';pulse(6)}
 function cancel(a){clearTimeout(holdTimer);if(holding&&a.type==='pointerup'&&performance.now()-started>=480)return stop();if(done)return;holding=false;held=0;hub.classList.remove('held');hub.style.setProperty('--fill','0deg');brake.textContent='tahan sedikit lebih lama'}
 for(const b of [brake,hub,track]){b.onpointerdown=hold;b.onpointerup=b.onpointercancel=b.onlostpointercapture=cancel;b.onclick=a=>{if(!a.detail)stop()}}
 e.visual=dt=>{if(done)return;if(holding){held=performance.now()-started;hub.style.setProperty('--fill',cl(held/480)*360+'deg');if(held>=480)stop()}else if(!paused){ms+=dt;angle=calm?-60*Math.floor(ms/950):-(ms*.139)%360;draw()}};
 e.animating=()=>holding;e.advance=stop;e.how=()=>done?'tap kanan buat lanjut':'tahan angka yang kamu incar';resumeAfter(e,14800)
 }}
}
function isian(){
 const top=R0.top||[],tampil=new Set([...top.slice(0,3).map(x=>x[0]),top[R0.an||0]?.[0],R0.first?.[0],R0.st?.[0],R0.ev?.[0]?.[1],...(R0.ph||[]).map(x=>x[3])]);
 const src=[...top.map(x=>[x[0],x[1]]),...(R0.q||[]).slice(1).reverse(),...(R0.ev||[]).slice(1).filter(x=>x[1]).map(x=>[x[1],x[2]])].filter(x=>!tampil.has(x[0])),seen=new Set(),W1=[],bag=new Set();
 const words=t=>t.match(/[a-zA-Z]{4,12}/g)||[];src.forEach(([t])=>words(t).forEach(w=>bag.add(w.toLowerCase())));
 const umum=/^(yang|udah|sudah|juga|buat|kalo|kalau|gais|banget|bisa|dari|sama|tapi|kayak|kayanya|pake|lagi|terus|akhirnya|belum|harus|masih|mana|semua|cuma|allah|alloh|yesus|tuhan|nabi|rasul|quran|babi|anjing|anjir|anjay|bangsat|goblok|tolol|bego|mati|http.*|wkwk.*|haha.*)$/i;
 for(const [t,d] of src){if(t.length>90||/\n/.test(t)||seen.has(t))continue;seen.add(t);const c=words(t).filter(w=>!umum.test(w)&&t.split(w).length===2);if(t.split(/\s+/).length<4||!c.length)continue;
  const w=c[c.length-1],lain=acak([...bag].filter(x=>x!==w.toLowerCase()&&!umum.test(x)&&!t.toLowerCase().includes(x)&&Math.abs(x.length-w.length)<4),t.length).slice(0,2);if(lain.length<2)continue;
  W1.push([t.replace(w,'___'),w,acak([w,...lain],t.length+2),tglp(d.slice(0,5))]);if(W1.length===3)break}
 return W1;
}

/* 6 · kamu ada di sini: nama acara sama dengan halaman komunitas */
const ACARA=[['01-11','voc famima 5 ribu'],['01-18','voc scroll shopee'],['01-26','MOCHIDUBAI'],['01-29','matahari salah harga'],['02-02','2.2'],['02-11','getok beduk shopee'],['02-11','nego neko'],['03-03','3.3'],['03-09','bug kopken'],['03-09','ketupat toped'],['04-03','tangga mr diy'],['04-04','4.4'],['04-16','bug hokben'],['05-05','voc toped 1 juta'],['05-08','hotel 5.5 traveloka'],['05-12','klikidm 50%'],['05-15','sour sally 18 ribu'],['06-01','HIPDUTMENDUNIA'],['06-06','CIEDAPETMOTORBARU'],['06-06','emas 10 gram'],['06-18','voc idm di gojek'],['06-24','tv tcl dateng'],['06-25','pc rp1'],['07-07','kunci toped 7.7'],['07-20','fesbol'],['07-24','xxi goceng'],['07-24','CHEESEPLATTER'],['08-08','getok telur'],['08-11','pilok 81%'],['08-15','teriak merdeka'],['08-17','grab 81%'],['08-25','goceng isi 25 ribu'],['09-01','saff & co'],['09-08','voc naik level'],['09-09','live 999 ribu'],['09-29','fold8 3 juta'],['10-05','bug uno'],['10-22','hari caps lock'],['10-23','bangor rp5'],['10-24','bug paragon'],['11-02','dandils'],['11-03','pizza box tts'],['11-11','voc pesawat 10 juta'],['11-25','tumbler 10 ribu'],['11-28','kuis nona'],['12-02','cfc sama pc rp12'],['12-09','tts wrapped'],['12-12','voc mudik 12.12'],['12-30','tukpo tsel']];
function adaDiSini(){
 const L=R0.ev.slice(0,6).sort((a,b)=>a[2]<b[2]?-1:1),T=R0.evn||L.length;
 return {c:'dk newPage adaP',jump:'kamu ada di sini',ms:Infinity,h:`<div class="miniCap">${pic('small/kalender')}kamu ada di sini</div>
 <h1>${L.length>1?'kamu ikut rame di '+id(T)+' momen DF.':'kamu ikut rame pas '+emo(ACARA[L[0][0]][1])+'.'}</h1>
 ${L.length>1?`<div class="cap6">${L.map(x=>`<button data-x><b>${tglp(ACARA[x[0]][0])}</b><span>${es(ACARA[x[0]][1])}</span></button>`).join('')}</div>`:''}
 <div class="adaB" aria-live="polite"></div>`,
 on(e){let j=-1;const B=$$('.cap6 button',e),O=$('.adaB',e),lihat=new Set;
  const buka=k=>{j=k;lihat.add(k);const [,t,d,c,em1]=L[k];B.forEach((b,i)=>b.classList.toggle('pilih',i===k));
   O.innerHTML=t?`<div class="tgd">${tglp(d.slice(0,5))}</div>${bb(cut(t,200),jamT(d.slice(-5)),{me:1})}${c>1?`<p>kamu ngirim ${id(c)} pesan soal ini.</p>`:''}`:`<p>kamu nggak ngetik, tapi react${em1?' '+emo(em1):''} di chat soal ini.</p>`;resumeAfter(e,t?4200+t.length*25:3400)};
  B.forEach((b,i)=>b.onclick=()=>buka(i));e.advance=()=>{const k=L.findIndex((_,i)=>!lihat.has(i));if(k<0)return false;buka(k);return true};
  e.roundProgress=()=>lihat.size/(L.length+1);e.how=()=>'ketuk tanggal buat lihat chatmu';buka(0)}}
}

/* 7 · ceritamu, kalau nggak ada cerita: chat yang paling banyak dapat reaksi */
const teksAndalan=([t,d,r,b],an)=>{const h=+d.slice(6,8);return b>=5?`dibales ${id(b)} kali, dapet ${id(r)} reaksi.`:h<4?`jam ${h?h+' pagi':'12 malam'}, dapet ${id(r)} reaksi.`:r>=10&&!an?`chatmu yang paling rame, ${id(r)} reaksi.`:`dapet ${id(r)} reaksi.`};
function andalan(){
 const x=R0.top[R0.an||0],[t,d,r]=x,B=(R0.tr||[])[0];
 return {c:'tgc crt',jump:'chat andalanmu',ms:Math.min(15000,7500+t.length*30),h:`${LT(teksAndalan(x,R0.an))}<div class="obr"><div class="tgd">${tglp(d.slice(0,5))}</div>${bb(cut(t,280),jamT(d.slice(-5)),{d:260,me:1,r:id(r),re:D.E[x[4]]?x[4]:'❤'})}${B?bb(cut(B[0],140),'',{d:900,n:es(B[1])}):''}</div>`}
}
function kamuReact(){
 const [t,n,d,e1,r]=R0.rp[0];
 return {c:'tgc crt',jump:'yang kamu react',ms:Math.min(15000,7500+t.length*30),h:`${LT(`Kamu react ${emo(e1)} di chat ini.`,r>1?'total reaksinya '+id(r)+'.':'')}<div class="obr"><div class="tgd">${tglp(d.slice(0,5))}</div>${bb(cut(t,280),jamT(d.slice(-5)),{d:260,n:es(n||'warga df')})}</div>`}
}

/* 8 · foto andalanmu: gambarnya diambil lewat server, cuma buat pemiliknya */
const kantong={};
const ambil=i=>kantong[i]||(kantong[i]=(async()=>{if(DFfoto)return DFfoto(i)})().then(u=>{if(!u)throw 0;return u}).catch(()=>{delete kantong[i];return null}));
let DFfoto=null;
function fotoku(){
 const L=R0.ph.slice(0,3),N=L.length,ada=L[0][1]>0;
 return {c:'dk newPage fotoP',jump:'foto andalanmu',ms:Infinity,h:`<div class="miniCap">${pic('small/pesta')}foto andalanmu</div>
 <h1>${ada?(N>1?'fotomu yang paling rame.':'foto ini dapet '+id(L[0][1])+' reaksi.'):'foto yang kamu kirim di df.'}</h1>
 <button data-x class="tumpuk" aria-label="foto berikutnya">${L.map((x,i)=>`<span class="pol" style="--r:${[-3,3.5,-6][i]}deg"><i></i><small>${tglp(x[0].slice(0,5))}${x[1]?' · '+id(x[1])+' reaksi':''}</small></span>`).join('')}</button>
 <p class="say" role="status"></p>`,
 on(e){let j=0;const P=$$('.pol',e),say=$('.say',e),lihat=new Set([0]);
  const susun=()=>{P.forEach((x,i)=>{const z=(i-j+N)%N;x.style.zIndex=9-z;x.style.setProperty('--z',z)});say.innerHTML=L[j][3]?'“'+emo(cut(L[j][3],90))+'”':N>1?'ketuk fotonya buat lihat yang lain.':'';resumeAfter(e,6200)};
  P.forEach((x,i)=>ambil(i).then(u=>{if(!x.isConnected)return;if(u){const g=new Image;g.alt='foto kirimanmu';g.draggable=false;g.src=u;$('i',x).append(g)}else $('i',x).textContent='fotonya belum kebuka. sinyalnya putus.'}));
  const lagi=()=>{if(N<2)return;j=(j+1)%N;lihat.add(j);pulse(8);susun()};
  $('.tumpuk',e).onclick=lagi;e.advance=()=>{if(lihat.size>=N)return false;lagi();return true};e.roundProgress=()=>lihat.size/(N+1);e.how=()=>'ketuk foto buat ganti';susun()}}
}

/* 9 · gelarmu */
function keychain(a,p){
 return {c:'tag26',jump:'gantungan kunci',ms:9000,h:`
 <div class="inscription">gelar ${a.nama} tahun ini</div><h1 class="lt">${emo(p.title)}</h1>
 <div class="keyArea"><button class="spin flip" data-x aria-label="balik gantungan"><span class="kf"><img draggable="false" src="key/front.webp" alt=""><b>${es(cut(rawName,12))}</b></span><span class="kb2"><img draggable="false" src="key/back.webp" alt=""><i><b>2026</b><b>${id(p.n||p.berit)}</b><s>${p.n?'pesan':'reaksi'}</s><s>di discountfess</s></i></span></button></div>
 <p aria-live="polite">ketuk gantungannya buat balik.</p>
 <button class="save26 gls" data-x>simpan kartu</button>`,
 on(e){const b=$('.spin',e),t=$('p',e),nm=$('.kf b',e);let seen=false;
  requestAnimationFrame(()=>{let s=1;while(nm.scrollWidth>nm.clientWidth&&s>.45){s-=.06;nm.style.fontSize='calc(var(--kk)*'+(s*.062)+')'}});
  function flip(){const x=b.classList.toggle('bk');seen=true;t.textContent=x?p.gelar[0]?.k||'':'ketuk gantungannya buat balik.';pulse();resumeAfter(e,x?8500:7000)}
  b.onclick=flip;e.advance=()=>{if(seen)return false;flip();return true};$('.save26',e).onclick=()=>{kartu(p);duration=Infinity}
 }}
}
function rekapku(a,p){
 const t=p.jam.indexOf(Math.max(...p.jam)),b=p.bulan.indexOf(Math.max(...p.bulan)),d=p.graf.balas[0],A=[],B=[];
 const add=(L,ok,k,v)=>ok&&L.push([k,v]);
 add(A,/^\d{4}-\d\d-\d\d/.test(p.join[0]),'Kamu masuk DF',+p.join[0].slice(8,10)+' '+BL[p.join[0].slice(5,7)-1]+' '+p.join[0].slice(0,4));
 add(A,p.n,'Kamu ngirim',id(p.n)+' pesan');add(A,p.hari,'Kamu nongol',id(p.hari)+' hari');add(A,p.streak[0]>1,'Kamu nongol tanpa putus',id(p.streak[0])+' hari');add(A,p.hilang[0]>2,'Kamu paling lama hilang',id(p.hilang[0])+' hari');
 add(B,p.n>=5,'Kamu paling rame',NB[b]);add(B,p.n>=5,'Jam paling rame kamu',J2(t)+'.00–'+J2((t+1)%24)+'.00');add(B,p.orang[0],'Kamu ngobrol sama',id(p.orang[0])+' orang');add(B,d,'Kamu paling sering sama',d&&es(d[1]));add(B,p.berit,'Kamu ngasih',id(p.berit)+' reaksi');add(B,p.terimat,'Kamu dapat',id(p.terimat)+' reaksi');add(B,p.huruf>50,'Kamu ngetik',id(p.huruf)+' huruf');
 return {c:'pgt',h:`${LT('Ini semua yang kamu lakuin di 2026.')}${A.length?`<div class="k" style="--d:100">${baris(A)}</div>`:''}${B.length?`<div class="k" style="--d:180">${baris(B)}</div>`:''}<div class="gx"></div>`}
}
const resiChat=()=>savePick?R0.q[savePick-1]:R0.st?[R0.st[0],R0.st[1]]:R0.q?.[0]?R0.q[0]:R0.first?[R0.first[0],R0.first[1]]:null;
function stub(a,p){
 return {c:'dk newPage stubPage',jump:'resi kenangan',ms:Infinity,h:`<div class="miniCap">${gift('gift')}paket diterima</div>
 <div class="paperEnd"><header><b>df</b><strong>wrapped 2026</strong></header><h1>${a.nama}</h1><p>${emo(p.title)}</p>
 <div class="chatResi"></div><div class="stubline"></div>
 <dl>${p.n?`<div><dt>hari aktif</dt><dd>${id(p.hari)}</dd></div><div><dt>pesan</dt><dd>${id(p.n)}</dd></div>`:''}${p.bd[0]?`<div><dt>posisi terbaik</dt><dd>#${id(p.bd[0][1])}</dd></div>`:p.berit?`<div><dt>reaksi</dt><dd>${id(p.berit)}</dd></div>`:''}</dl>
 <div class="lines">${barcode}</div>
 <footer>31 des 2026 &nbsp; · &nbsp; discountfess</footer></div>
 <div class="lastActions"><button data-x class="takeHome">simpan resi</button><button data-x class="again">ulang</button></div>
 <a class="komunitas gls" data-x href="${KOMUNITAS}" target="_blank" rel="noopener">buka wrapped komunitas ${glyph(3)}</a>`,
 on(e){
 const c=resiChat();if(c)$('.chatResi',e).innerHTML=`<div class="stubline"></div><small>${savePick?'chat no. 0'+savePick+'  ·  ':''}${tglp(c[1].slice(0,5))}  ·  ${jamT(c[1].slice(-5))}</small><blockquote>${emo(cut(c[0],120))}</blockquote>`;
 $('.again',e).onclick=()=>{tutup();showcase()};$('.takeHome',e).onclick=()=>resi(p);
 $('.komunitas',e).onclick=ev=>{const T=window.Telegram?.WebApp;if(T?.initData){ev.preventDefault();T.openLink(KOMUNITAS)}};
 e.advance=()=>true
 }}
}
/* gambar buat disimpan: dibuat di HP pembaca, nggak diunggah ke mana-mana */
function kanvas(bg){const c=document.createElement('canvas');c.width=1080;c.height=1920;const x=c.getContext('2d');x.fillStyle=bg;x.fillRect(0,0,1080,1920);return [c,x]}
function bungkus(x,t,w){const L=[''];for(const k of t.replace(/\s+/g,' ').split(' ')){const s=(L.at(-1)+' '+k).trim();if(x.measureText(s).width>w&&L.at(-1))L.push(k);else L[L.length-1]=s}return L}
function resi(p){
 const [c,x]=kanvas('#164792');x.fillStyle='#fffaf0';x.beginPath();x.roundRect(65,160,950,1600,48);x.fill();x.fillStyle='#10182c';
 const line=(s,y,z,b=640)=>{x.font=b+' '+z+'px InterV, sans-serif';x.fillText(s,145,y,790)};
 line('df    wrapped 2026',302,50,860);line(rawName,478,104,850);line(p.title,558,48);const q=resiChat();let y=850;
 if(q){line(tglp(q[1].slice(0,5))+'   ·   '+jamT(q[1].slice(-5)),737,37);x.font='700 54px InterV';bungkus(x,q[0],785).slice(0,6).forEach(l=>{line(l,y,54,700);y+=67})}
 line(p.n?id(p.hari)+' hari aktif   /   '+id(p.n)+' pesan':id(p.berit)+' reaksi',1300,48);if(p.bd[0])line('#'+id(p.bd[0][1])+' '+PAPAN[p.bd[0][0]][0],1385,44);
 for(let j=0;j<100;j++)x.fillRect(146+j*7.8,1480,1+(j*j+7)%6,93);line('discountfess    ·    31 desember 2026',1660,36);keluarkan(c,'df-resi-2026.png')
}
async function kartu(p){
 const [c,x]=kanvas(['#e0eaff','#ffe2c8','#d7eee0'][rawName.length%3]),im=new Image;im.src='key/front.webp';await im.decode();
 x.textAlign='center';x.fillStyle='#171719';x.font='750 52px InterV';x.fillText('df wrapped 2026',540,164);x.shadowColor='#201a2844';x.shadowBlur=38;x.shadowOffsetY=46;x.drawImage(im,-50,171,1180,1180);x.shadowColor='transparent';
 x.save();x.translate(-50+1180*.4293,171+1180*.7533);x.rotate(.096);x.fillStyle='#1b1c20';let z=64;do{x.font='860 '+z+'px InterV';z-=3}while(x.measureText(cut(rawName,14)).width>250&&z>22);x.textBaseline='middle';x.fillText(cut(rawName,14),0,0);x.restore();
 x.fillStyle='#171719';x.font='820 84px InterV';const L=bungkus(x,p.title,960);L.forEach((l,i)=>x.fillText(l,540,1470+(i-(L.length-1)/2)*91,1000));x.font='660 54px InterV';x.fillText(rawName,540,1710,960);
 x.font='510 43px InterV';x.fillText(p.n?id(p.n)+' pesan  ·  '+id(p.hari)+' hari':id(p.berit)+' reaksi',540,1785);keluarkan(c,'df-gelar-2026.png')
}
function keluarkan(c,nama){c.toBlob(async b=>{
 const f=new File([b],nama,{type:'image/png'});try{if(navigator.canShare?.({files:[f]})&&!window.Telegram?.WebApp?.initData){await navigator.share({files:[f]});return}}catch(x){if(x.name==='AbortError')return}
 const u=URL.createObjectURL(b),o=document.createElement('div');o.className='simpan';o.innerHTML='<img alt="gambar buat disimpan"><p>tahan gambarnya, lalu pilih simpan</p><button>tutup</button>';$('img',o).src=u;
 $('button',o).onclick=()=>{o.remove();URL.revokeObjectURL(u);if(cur)resumeAfter(cur,9000)};document.body.append(o)},'image/png')}

/* susunan cerita */
function ensureDeck(i){
 const a=W[i];if(a.s)return;const p=D.P[a.uid],m=R0,ok=(c,f)=>c?[f()]:[];
 const kode=isian(),kuis=kuisku(p),nhm=p.hari,fr=p.graf.balas;
 const B=[
 ['paketmu','dada',[...ok(p.top.length>=2,()=>mailroom(a,p)),...ok(p.pertama,()=>U.awal(a,p,m.firstx?'Ini pesan pertamamu di 2026.':'Ini salah satu pesan pertamamu di 2026.')),...ok(m.peak&&(m.plog||[]).length>=3&&m.peak[1]>=5,()=>dayGame())]],
 ['jam war','kalender',[...ok(p.minute&&p.minute[1]>=3,()=>wakeGame(i)),...ok(nhm>=8,()=>U.kalender(a,p,`Kamu nongol ${id(p.hari)} hari.`,p.streak[0]>2?`Paling lama ${id(p.streak[0])} hari tanpa putus.${p.hari>300&&p.hari<364?' Yang merah, kamu libur.':''}`:'Geser jarimu di kalendernya.')),...ok(p.kembar.some(x=>x)&&p.n>=10,()=>U.kembar(a,p)),...ok(kuis.length>=2,()=>arcade(p))]],
 ['posisimu','piala',p.bd.length?[myChest(p),posisi(a,p),papan(a,p)]:[]],
 [m.lat?'gercep':'reaksimu',m.lat?'kilat':'nangisb',[...ok(m.lat,()=>gercep()),...(p.berit>=8&&p.terimat>=8&&p.beri.some(x=>D.E[x[0]])&&p.terima.some(x=>D.E[x[0]])?[U.reaksi(a,p)]:ok(p.berit||p.terimat,()=>reaksiSatu()))]],
 ['satu frekuensi','bales',[...ok(fr.length>=4&&fr[0][2]>fr[1][2]&&fr[0][2]>=5,()=>tebakTeman(p)),...ok(fr.length>=3,()=>U.graf(a,p,`Kamu ngobrol sama ${id(p.orang[0])} orang.`))]],
 ['kamu ada di sini','kalender',(m.ev||[]).length?[adaDiSini()]:[]],
 [m.st||p.top.length||!p.n?'ceritamu':'chatmu','ketik',[...(m.st?[cerita()]:p.top.length&&p.top[0][2]?[andalan()]:ok(!p.n&&(m.rp||[]).length,()=>kamuReact())),...ok((m.q||[]).length>=6,()=>wheelGame()),...ok(kode.length>=2,()=>U.kode(a,kode)),...ok(m.st&&p.top.length>=5,()=>U.top(a,p,p.top.slice(3).map(x=>({t:cut(x[0],150),d:tglp(x[1].slice(0,5)),r:x[2],e:D.E[x[4]]?x[4]:'❤'}))))]],
 ['fotomu','pesta',(m.ph||[]).length?[fotoku()]:[]],
 ['gelarmu','mahkota',[U.gosok(a,emo(p.title),emo(p.gelar[0]?.k||''),'mahkota'),...ok(p.gelar.length>=2,()=>U.koleksi(a,p)),keychain(a,p),...ok(p.n>=5,()=>rekapku(a,p)),stub(a,p)]]
 ];
 a.s=[];a.bab=[];for(const [t,k,d] of B)if(d.length){a.bab.push([t,a.s.length,k]);a.s.push(...d)}
}
