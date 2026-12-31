/* layar yang bentuknya diambil dari rekaman layar warga: jam war, kado, peti, kuis, geser */
let R={},A=[],nama='';
const ACARA=[['01-11','voc famima 5 ribu'],['01-18','voc scroll shopee'],['01-26','MOCHIDUBAI'],['01-29','matahari salah harga'],['02-02','2.2'],['02-11','getok beduk shopee'],['02-11','nego neko'],['03-03','3.3'],['03-09','bug kopken'],['03-09','ketupat toped'],['04-03','tangga mr diy'],['04-04','4.4'],['04-16','bug hokben'],['05-05','voc toped 1 juta'],['05-08','hotel 5.5 traveloka'],['05-12','klikidm 50%'],['05-15','sour sally 18 ribu'],['06-01','HIPDUTMENDUNIA'],['06-06','CIEDAPETMOTORBARU'],['06-06','emas 10 gram'],['06-18','voc idm di gojek'],['06-24','tv tcl dateng'],['06-25','pc rp1'],['07-07','kunci toped 7.7'],['07-20','fesbol'],['07-24','xxi goceng'],['07-24','CHEESEPLATTER'],['08-08','getok telur'],['08-11','pilok 81%'],['08-15','teriak merdeka'],['08-17','grab 81%'],['08-25','goceng isi 25 ribu'],['09-01','saff & co'],['09-08','voc naik level'],['09-09','live 999 ribu'],['09-29','fold8 3 juta'],['10-05','bug uno'],['10-22','hari caps lock'],['10-23','bangor rp5'],['10-24','bug paragon'],['11-02','dandils'],['11-03','pizza box tts'],['11-11','voc pesawat 10 juta'],['11-25','tumbler 10 ribu'],['11-28','kuis nona'],['12-02','cfc sama pc rp12'],['12-09','tts wrapped'],['12-12','voc mudik 12.12'],['12-30','tukpo tsel']];
const detikan=s=>s<60?s+' detik':s<3600?Math.floor(s/60)+' menit':Math.floor(s/3600)+' jam';
const PAPAN={pesan:'pesan terbanyak',hadir:'paling sering nongol',streak:'nongol beruntun',malam:'pesan tengah malam',subuh:'pesan jam 3 subuh',beri:'paling rajin react',dapat:'reaksi terbanyak',nangis:'😭 terbanyak',bales:'paling rajin bales',dibales:'paling sering dibales',nol:'pesan pas 00.00',gercep:'react tercepat'};

function jamWar(){
 const J=R.jam,mx=Math.max(...J),[t,n]=R.min,[hh,mm]=t.split(':').map(Number);
 return {bg:'langit',ms:8500,h:`<div class="jam"><span style="left:2.2rem;top:1.6rem">26ms</span><span style="right:2.2rem;top:1.6rem">WIB</span><b></b><span class="hz" style="left:2.2rem;bottom:1.4rem">60Hz</span><div class="rel" hidden><u></u></div></div>
 <div class="abs c" style="top:31rem"><div class="num" style="font-size:9.6rem">${id(n)}</div><div class="lab" style="margin-top:1.4rem">pesan di menit ini</div></div>
 <img class="cok" src="a/asleep.webp"><div class="btg" style="bottom:calc(2.2rem + env(safe-area-inset-bottom))"><div class="g">${J.map((v,i)=>`<i class="${v===mx?'m':''}" style="height:${Math.max(3,100*v/mx)}%;animation-delay:${i*18}ms"></i>`).join('')}</div><p><span>00</span><span>06</span><span>12</span><span>18</span><span>23</span></p></div>`,
 on(e){const O=$('.jam',e),b=$('b',O),r=$('.rel',O);let ms=-3000;const awal=(hh*3600+mm*60)*1e3;
  const gmb=()=>{let x=awal+ms;if(x<0)x+=864e5;b.innerHTML=`${J2(x/36e5%24|0)}:${J2(x/6e4%60|0)}:${J2(x/1e3%60|0)}.<i>${x/100%10|0}</i>`;const m=ms>=0;if(O.classList.contains('m')!==m){O.classList.toggle('m',m);const C=$('.cok',e);C.src=`a/${m?'awake':'asleep'}.webp`;C.classList.toggle('bgn',m);if(m)getar(16)}r.hidden=m;$('.hz',O).hidden=!m;$('u',r).style.transform=`scaleX(${cl(1+ms/3000)})`};
  gmb();e.detak=d=>{ms+=d;gmb()}}}
}
function kado(){
 const L=R.ev.slice(0,6).sort((a,b)=>a[2]<b[2]?-1:1),T=R.evn||L.length;
 return {bg:'kiri',ms:1e9,h:`<div class="glp"></div><div class="htg"></div><div class="drw kd"><div class="abs c" style="top:1.5rem;font-size:1.6rem;font-weight:600">Discountfess 2026</div><h2>${id(T)} momen</h2><div class="wk">kamu ada di sini</div><img class="kdo" src="a/kado.webp">
 <div class="rw">${L.map((x,i)=>{const [d,n]=ACARA[x[0]];return `<div class="vc" style="animation-delay:${.25+i*.07}s"><small><b>${+d.slice(3)}</b>${BLN[d.slice(0,2)-1]}</small><div><b>${es(n)}</b><p>${x[1]?es(potong(x[1].replace(/\s+/g,' '),60)):'react '+es(x[4])}</p></div><button data-i="${i}">Lihat</button></div>`}).join('')}</div></div>
 <div class="pop"><div class="isi"></div><button class="btn" style="margin-top:2rem">OK</button></div>`,
 on(e){const D=$('.drw',e),G=$('.glp',e),H=$('.htg',e),O=$('.pop',e);let h=3,tm;G.classList.add('y');
  const buka=()=>{clearTimeout(tm);if(D.classList.contains('y'))return false;D.classList.add('y');getar(16);ulangi(e,9000);return true};
  const hit=()=>{if(!h)return buka();H.textContent=h--;H.classList.remove('y');void H.offsetWidth;H.classList.add('y');getar(8);tm=setTimeout(hit,650)};hit();
  e.tutup=()=>clearTimeout(tm);e.lanjut=()=>{if(O.classList.contains('y')){O.classList.remove('y');return true}return buka()};
  $$('.vc button',e).forEach(b=>b.onclick=()=>{const x=L[b.dataset.i];b.classList.add('sdh');$('.isi',O).innerHTML=(x[1]?`<b>${tgl(x[2])}, ${x[2].slice(-5).replace(':','.')}</b><p style="margin-top:.8rem;overflow-wrap:anywhere">${es(potong(x[1],220))}</p>`:`<div style="font-size:5rem">${es(x[4])}</div>`)+(x[3]>1?`<small style="display:block;color:#888;margin-top:1rem">${id(x[3])} pesan</small>`:'');O.classList.add('y');ulangi(e,12000)});
  $('.pop .btn',e).onclick=()=>{O.classList.remove('y');ulangi(e,7000)}}}
}
function peti(){
 const [k,r,t,v]=R.bd[0],L=R.bd.slice(1);
 return {bg:'tengah',ms:9000,h:`<div class="buka" hidden><div class="snr"></div><div class="abs c" style="top:10.4rem"><div class="lab" style="font-size:3.3rem">${es(PAPAN[k])}</div></div></div>
 <button class="pt gy" aria-label="buka peti"><img src="a/peti-tutup.webp"></button>
 <div class="pils" hidden>${L.map(b=>`<span class="pil" style="padding-left:1.4rem">#${id(b[1])}<small style="font:600 1.3rem system-ui;color:#333">${es(PAPAN[b[0]])}</small></span>`).join('')}</div>`,
 on(e){const b=$('.pt',e);let y=false;const buka=()=>{if(y)return false;y=true;getar(18);b.classList.remove('gy');b.innerHTML=`<img src="a/peti-buka.webp"><span class="krt" style="${r>999?'font-size:6.4rem':''}">#${id(r)}</span><span class="klm">${k==='gercep'?detikan(v):id(v)} · dari ${id(t)} warga</span>`;$('.buka',e).hidden=false;$('.pils',e).hidden=false;ulangi(e,6500);return true};b.onclick=buka;e.lanjut=buka}}
}
/* soal dari tahun orangnya sendiri */
const kocok=(L,s)=>L.map((x,i)=>[Math.sin((i+1)*(s%9973+7)*1.37)*1e4%1,x]).sort((a,b)=>a[0]-b[0]).map(x=>x[1]);
function soal(){
 const Q=[],s=(R.c||0)+(R.d||0),puncak=(V,T,min,tx)=>{const m=Math.max(...V),i=V.indexOf(m),O=V.map((v,j)=>[v,j]).filter(([v])=>v>0&&v<m).sort((a,b)=>b[0]-a[0]);if(m<min||V.filter(v=>v===m).length>1||O.length<3)return;const p=[i,O[0][1],O[O.length>>1][1],O.at(-1)[1]];Q.push([T,p[0],kocok(p,s+m).sort((a,b)=>a-b),tx,m])};
 if(R.peak){const [k,n]=R.peak,L=Object.entries(R.hm||{}).filter(([a,v])=>a!==k&&v<n).sort((a,b)=>b[1]-a[1]);if(n>=5&&L.length>=3)Q.push(['Hari kamu paling rame?',k,[k,L[0][0],L[L.length>>1][0],L.at(-1)[0]].sort(),tgl,n])}
 if(R.jam)puncak(R.jam,'Jam kamu paling rame?',8,i=>J2(i)+'.00');if(R.bln)puncak(R.bln,'Bulan kamu paling rame?',8,i=>BLN[i]);
 const f=(R.fr||[]).filter(x=>x[0]);if(f.length>=4&&f[0][1]+f[0][2]>f[1][1]+f[1][2])Q.push(['Siapa yang paling sering ngobrol sama kamu?',f[0][0],kocok([...new Set(f.slice(0,4).map(x=>x[0]))],s),x=>potong(x,24),f[0][1]+f[0][2]]);
 return Q;
}
function kuis(){
 const Q=soal(),N=Q.length;
 return {bg:'langit',ms:1e9,h:`<div class="kh"><img src="a/kuis.webp"></div><div class="kb"><div><small>Benar</small><b class="bn">0</b></div><div><small>Soal</small><b>${N}</b></div></div><div class="kp"><em style="font-style:normal"></em><span>${Q.map(()=>'<i></i>').join('')}</span></div><div class="kk"></div>`,
 on(e){let j=0,bn=0,sdh=false,sisa=10,K=$('.kk',e);
  const tampil=()=>{sdh=false;sisa=10;const [t,,O,f]=Q[j];$('.kp em',e).textContent=`Soal ${j+1}/${N}`;$$('.kp i',e).forEach((x,i)=>x.classList.toggle('y',i<=j));
   K.innerHTML=`<div class="wt"><em>10</em><div>Detik tersisa<u><i></i></u></div></div><h3>${t}</h3>${O.map((o,i)=>`<button class="jw"><em>${'ABCD'[i]}</em><span>${es(f(o))}</span><small></small></button>`).join('')}`;
   $$('.jw',K).forEach((b,i)=>b.onclick=()=>pilih(i));ulangi(e,10000)};
  const pilih=i=>{if(sdh)return;sdh=true;const [,w,O,,n]=Q[j];if(O[i]===w){bn++;getar(18)}$('.bn',e).textContent=bn;$$('.jw',K).forEach((b,z)=>{const y=O[z]===w;b.classList.add(y?'b':z===i?'x':'l');if(y)$('small',b).textContent=id(n)+' pesan';else if(z===i)$('small',b).textContent='Jawabanmu'});ulangi(e,3200)};
  e.detak=d=>{if(sdh)return;sisa=Math.max(0,sisa-d/1e3);$('.wt em',K).textContent=Math.ceil(sisa);$('.wt i',K).style.transform=`scaleX(${sisa/10})`};
  e.lanjut=()=>{if(!sdh){pilih(-1);return true}if(++j<N){tampil();return true}j=N-1;return false};tampil()}}
}
function geser(){
 const g=gelarku();
 return {bg:'bukit',ms:1e9,h:`<div class="rd" style="top:22rem"><div class="jdl"><div class="kot">${A[R.af??-1]?`<img class="av" src="${A[R.af]}">`:`<img src="a/df.webp">`}</div><b>Gelar ${es(nama)}</b></div></div>
 <div class="rd" style="top:35.4rem;padding:1.4rem"><p style="font-size:1.6rem;margin-bottom:1.4rem">Gelar 2026</p><div class="gsr"><div class="isi">Geser Untuk Pakai</div><div class="knp"></div></div></div>
 <div class="glp"></div><div class="pop">Pakai gelar ini?<div class="dua"><button class="btn g">Batal</button><button class="btn ya">Konfirmasi</button></div></div>
 <div class="oke"><div class="cek">${centang()}<b>Berhasil Dipakai!</b></div><div class="glr"><div class="snr"></div><div class="knc"><img src="a/kunci.webp"><b>${es(potong(nama,14))}</b></div><h1>${es(g[0].n)}</h1><div class="pils">${g[0].k?`<span class="pil t">${es(g[0].k)}</span>`:''}${g.slice(1,4).map(x=>`<span class="pil t">${es(potong(x.n,30))}</span>`).join('')}</div></div></div>`,
 on(e){const G=$('.gsr',e),k=$('.knp',e),i=$('.isi',e),O=$('.pop',e),gl=$('.glp',e);let x0=null,x=0,ttp=0;const W=()=>G.clientWidth-k.offsetWidth,set=(v,a)=>{x=v;k.style.transition=i.style.transition=a?'.2s':'none';k.style.transform=`translateX(${v}px)`;i.style.left=v+'px'};
  const tanya=()=>{set(W(),1);getar(14);O.classList.add('y');gl.classList.add('y')},ya=()=>{O.classList.remove('y');gl.classList.remove('y');const o=$('.oke',e);o.classList.add('y');getar(20);ttp=2;ulangi(e,9000);setTimeout(()=>{o.classList.add('z');getar(12)},950)};
  G.onpointerdown=v=>{G.setPointerCapture(v.pointerId);x0=v.clientX-x};G.onpointermove=v=>{if(x0!==null)set(cl(v.clientX-x0,0,W()))};G.onpointerup=G.onpointercancel=()=>{if(x0===null)return;x0=null;x>W()*.72?tanya():set(0,1)};
  $('.ya',O).onclick=ya;$('.g',O).onclick=()=>{O.classList.remove('y');gl.classList.remove('y');set(0,1)};
  e.lanjut=()=>{if(ttp===2)return false;if(O.classList.contains('y'))ya();else tanya();return true}}}
}
/* gelar: yang dari data, atau cuma menyebut apa yang memang dilakukan orangnya */
function gelarku(){
 const m=R,G=(m.gl||[]).filter(g=>g[1]!=='v5'),ur={unik:0,khusus:1,topik:2,bersama:2};G.sort((a,b)=>(ur[a[1]]-ur[b[1]])||((a[2]||1e9)-(b[2]||1e9)));
 if(G.length)return G.map(g=>({n:g[0],k:g[1]==='unik'||g[1]==='khusus'?'cuma kamu':id(g[2])+' warga'}));
 const c=m.c||0,L=[],J=m.jam||[0],mx=Math.max(...J),B=m.bln||[0],bm=Math.max(...B),dr=(a,b)=>id(a)+' dari '+id(b)+' pesan';
 if(!c&&m.givt)L.push({n:'nggak ngetik, tapi react',k:id(m.givt)+' reaksi'});
 if(c>=5&&(m.m0||0)/c>=.25)L.push({n:'muncul pas 00.00',k:dr(m.m0,c)});
 if(c>=8&&((m.night||0)+(m.dawn||0))/c>=.35)L.push({n:'chat lewat tengah malam',k:dr((m.night||0)+(m.dawn||0),c)});
 if(c&&m.givt>=20&&m.givt>c*4)L.push({n:'lebih sering react daripada ngetik',k:id(m.givt)+' reaksi'});
 if(c>=6&&(m.rs||0)/c>=.65)L.push({n:'seringnya bales chat orang',k:dr(m.rs,c)});
 if(m.peak&&c>=6&&m.peak[1]/c>=.4)L.push({n:'rame di '+tgl(m.peak[0]),k:dr(m.peak[1],c)});
 if(c>=6&&bm/c>=.45)L.push({n:'ramenya bulan '+BLN[B.indexOf(bm)],k:dr(bm,c)});
 if(c>=6&&mx/c>=.2)L.push({n:'nongolnya jam '+J.indexOf(mx)+'-an',k:dr(mx,c)});
 if(!L.length)L.push(m.d>1?{n:'mampir '+id(m.d)+' hari',k:id(c)+' pesan'}:{n:'mampir sehari',k:id(c)+' pesan'});
 return L.slice(0,4);
}
const tunggu=()=>`<div class="glp y"></div><div class="pop y">${SPIN}<b style="font-weight:600">Mohon tunggu</b></div>`;
const oops=(t,b='Coba lagi')=>`<div class="ops"><img src="a/tower.webp"><p>${t}</p><button class="btn">${b}</button></div>`;
