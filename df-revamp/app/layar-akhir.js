/* pesan pertama, gercep, teman, foto, cerita, gelar, resi */
const IKG=[[/seleb|suhu(?! sfood| skin| ndog)|pahlawan|ibu peri|ordal/i,'mahkota'],[/komika|ketawa|wkwk|lucu|when yah/i,'ketawa'],[/ndog|telur|getok|tanam|petani/i,'telur'],[/yapping|typing|lowercase|yh gt dh|gw-lo|aku-kamu|cerita|catatan/i,'ketik'],[/nangis|sedih|sambat/i,'nangis'],[/jp|piala|menang/i,'piala'],[/00|early bird|subuh|kapan tidur|begadang/i,'owl'],[/jam 3|malam|kalong/i,'kelelawar'],[/ngilang|lupa|telat|abis|entek|ketiduran|pensiun|nungguin|lama/i,'pasir'],[/kilat|gercep|cepat|cepet|war\b/i,'kilat'],[/weekend|gajian|payday|kembar|tahun|2025/i,'kalender'],[/mampir|jarang react|tumben|makasih|syukur|makasi/i,'dada'],[/nyimak|penanya|nanya|liat|kepo|nyari|worot|bnr ajh/i,'mata'],[/balsis|bau|kena|gemeter/i,'perban'],[/riek api|didislek|marah|misuh|begal|ngaku iri/i,'marah'],[/protes|komplain|ngadu|kompen|error|dibatalin/i,'kesel'],[/jempol|react|relatable|seratus/i,'jempol'],[/aman|wangi|orang baik|sukses|dapet/i,'oke'],[/info|teriak|rekap|ss\b|share|kabar|ngabarin|doain|ngucapin|hibah/i,'toa'],[/nyaut|bales|jawabin|thread|sirkel|chat|ngobrol|ngomongin|link|tautan/i,'bales'],[/beli|belanja|voc|promo|nuker|ngejar|garap|borong|nyetok|wt[stb]|serok|nitip|\bco\b|kopken|toped|sfood|fs|pesen|minyak|gula/i,'keranjang'],[/kuis|misi|main|fesbol|ikut|pesta|box/i,'pesta'],[/rumah|anak|warga|anak df/i,'rumah'],[/diam|irit|mingkem/i,'mingkem'],[/neko|nyamar|oot/i,'nyamar']];
let gelarC=null;
/* dari server: [nama, jenis, jumlah warga, fakta]; urutan pertama = paling cocok */
function gelarku(){return gelarC||(gelarC=(R.gl&&R.gl.length?R.gl:[['anak df','dasar',0,'']]).map(g=>({n:g[0],c:g[1]==='unik'||g[1]==='khusus'?'cuma kamu':g[2]?id(g[2])+' warga':'',f:g[3]||'',i:(IKG.find(([r])=>r.test(g[0]))||[0,'bintang'])[1]})))}
const tagku=`<div class="knc"><img src="a/kunci.webp" alt=""><b></b></div>`,tag=()=>tagku.replace('<b></b>',`<b>${es(potong(nama,14))}</b>`);
/* rantai manik di atas, gelar lain ngegantung, tag nama paling depan */
function rantai(g){
 const L=g.slice(1),n=L.length,Y=n>4?[9.6,43]:[9.6],baris=n>4?[L.slice(0,4),L.slice(4)]:[L],mk=(y,d)=>`<path d="M-1 ${y} Q19.5 ${y+d} 40 ${y}" fill="none" stroke="#5d6473" stroke-width=".62" stroke-linecap="round" stroke-dasharray="0 .78"/><path d="M-1 ${y-.08} Q19.5 ${y+d-.08} 40 ${y-.08}" fill="none" stroke="#f3f6fb" stroke-width=".34" stroke-linecap="round" stroke-dasharray="0 .78"/>`;
 const gant=(B,y,d,s)=>B.map((x,i)=>{const X=(i+.5)*39/B.length,t=(X+1)/41,yy=y+2*t*(1-t)*d;return `<div class="c" style="left:${X}rem;top:${yy-1}rem;width:${s}rem;margin-left:${-s/2}rem;animation-delay:${.15+i*.09}s"><img src="g/${x.i}.webp" alt=""><b>${es(potong(x.n,30))}</b></div>`}).join('');
 return `<div class="rtn"><svg viewBox="0 0 39 60" style="height:60rem">${n?mk(9.6,3):''}${n>4?mk(60.5,2.4):''}</svg>${n?gant(baris[0],9.6,3,n>2?8:9.4):''}${n>4?gant(baris[1],60.5,2.4,n>7?7.4:7.8):''}</div>
 <div class="utama" style="position:absolute;left:0;right:0;top:${n?22.4:11}rem"><div class="knc" style="top:0;width:27rem;margin-left:-13.2rem"><img src="a/kunci.webp" alt=""><b style="font-size:1.2rem">${es(potong(nama,14))}</b></div></div>
 <h1 style="top:${n?49.4:41}rem;font-size:${g[0].n.length>26?3.2:g[0].n.length>15?4:5.2}rem!important">${es(g[0].n)}</h1><div class="abs c" style="top:${n?56.6:52}rem">${[g[0].f,g[0].c].filter(Boolean).map(x=>`<span class="pil t" style="margin:0 .3rem">${es(x)}</span>`).join('')}</div>`;
}
const gbl=(t,o={})=>`<div class="gbl ${o.me?'me':'dia'}" style="${o.s||''};${t.length>160?'font-size:1.55rem':''}">${o.n?`<small>${es(o.n)}</small>`:''}${es(t)}${o.r?`<span class="rx">${o.r}</span>`:''}</div>`,rx=(k,n)=>`${EMO[k]?`<img src="a/${EMO[k]}.webp" alt="">`:es(k||'❤')}${n>1?id(n):''}`;
function pertama(){
 const [t,d]=R.first;return {bg:'bukit',ms:6500,h:`<div class="abs c" style="top:11rem"><div class="num" style="font-size:9.6rem">${tgl(d)}</div><div class="lab" style="margin-top:1.4rem">${R.firstx?'pesan pertama':'pesan awal'}</div></div><div class="chl" style="top:34rem">${gbl(potong(t,240),{me:1})}</div><div class="pils"><span class="pil t">${d.slice(-5).replace(':','.')} WIB</span></div>`}
}
function gercep(){
 const [,med,u10,cpt]=R.lat,rk=R.lr||[],m=Math.round(med),[x,l]=m<60?[m,'detik']:m<3600?[Math.round(m/60),'menit']:[Math.round(m/3600),'jam'];
 return {bg:'tengah',ms:7500,h:`<img class="obj" src="a/i-kilat.webp" style="top:12rem;height:22rem;left:62%"><div class="abs c" style="top:24rem"><div class="num" style="font-size:15rem">${id(x)}</div><div class="lab" style="margin-top:1.6rem">${l} buat react</div></div>
 <button class="gl adu" style="position:absolute;left:3rem;right:3rem;top:49rem;height:10rem;border-radius:3rem;font:800 2.2rem GSF;color:#fff;text-shadow:0 .1rem .5rem #0a2a66">adu cepat</button>
 <div class="pils"><span class="pil t">paling cepat ${detikan(cpt)}</span>${rk[0]?`<span class="pil t">#${id(rk[0])} dari ${id(rk[1])}</span>`:''}${u10?`<span class="pil t">${id(u10)} di bawah 10 detik</span>`:''}</div>`,
 on(e){const b=$('.adu',e);let st=0,tm,t0;b.onclick=()=>{ulangi(e,9000);if(st===1){clearTimeout(tm);st=0;b.textContent='kecepetan';return}if(st===2){const s=(performance.now()-t0)/1e3;st=0;b.innerHTML=s.toFixed(2).replace('.',',')+' detik';b.style.background='';getar(14);return}st=1;b.textContent='tunggu…';tm=setTimeout(()=>{if(kini!==e)return;st=2;t0=performance.now();b.innerHTML='<img src="a/et0.webp" style="height:6rem;vertical-align:middle">';b.style.background='#ee4d2dcc'},900+Math.random()*2200)};e.tutup=()=>clearTimeout(tm)}}
}
function teman(){
 const F=R.fr.map((f,i)=>[f[0],f[1]+f[2],i]).sort((a,b)=>b[1]-a[1]).slice(0,5),[a]=F;
 return {bg:'kiri',ms:7500,h:`<div class="abs c" style="top:10rem"><div class="num" style="font-size:10.4rem">${id(R.nfr||F.length)}</div><div class="lab" style="margin-top:1.4rem">teman ngobrol</div></div>
 <div style="position:absolute;left:2.4rem;right:2.4rem;top:29.6rem;display:grid;gap:1rem">${F.map(([n,c,i],k)=>`<div class="xpu gl" style="animation-delay:${.12+k*.09}s;${k?'':'padding:1.3rem 1.6rem 1.3rem 1.3rem;font-size:0'}">${k?ava(i,n):ava(i,n).replace('class="ava"','class="ava b1"')}<b style="${k?'':'font-size:2.3rem'}">${es(n)}</b><em style="${k?'':'font-size:2.8rem'}">${id(c)}</em></div>`).join('')}</div>`}
}
/* foto diambil lewat server, cuma buat pemiliknya */
const kantong={};const ambil=i=>kantong[i]||(kantong[i]=Promise.resolve().then(()=>ambilFoto&&ambilFoto(i)).then(u=>{if(!u)throw 0;return u}).catch(()=>{delete kantong[i];return null}));
function foto(){
 const L=R.ph.slice(0,3),N=L.length;return {bg:'langit',ms:5200,h:`<div class="abs c" style="top:10rem"><div class="lab" style="font-size:3.2rem">fotomu</div></div>${L.map((x,i)=>`<div class="pol" style="--r:${[-3,3.5,-6][i]}deg"><i></i><small><span>${tgl(x[0])}</span>${x[1]?`<span>${x[2]?rx(x[2],0)+' ':''}${id(x[1])}</span>`:''}</small></div>`).join('')}<div class="chl cp" style="top:64rem"></div>`,
 on(e){let j=0;const Pp=$$('.pol',e),st=()=>{Pp.forEach((x,i)=>{const z=(i-j+N)%N;x.style.zIndex=9-z;x.style.setProperty('--z',z)});$('.cp',e).innerHTML=L[j][3]?gbl(potong(L[j][3],80),{me:1}):'';ulangi(e,5200)};
  Pp.forEach((x,i)=>ambil(i).then(u=>{if(!x.isConnected)return;const w=$('i',x);if(!u){w.textContent='fotonya belum kebuka';return}const g=new Image;g.alt='foto kirimanmu';g.draggable=false;g.onload=()=>{const r=g.width/g.height;if(r<.5||r>1.5)g.className='muat'};g.src=u;w.append(g)}));
  e.lanjut=()=>{if(j>=N-1)return false;j++;getar(8);st();return true};st()}}
}
function cerita(){
 const s=R.st;if(s)return {bg:'bukit',ms:Math.min(14000,7000+s[0].length*30),h:`<div class="abs c" style="top:10.4rem;padding:0 2.4rem"><div class="lab" style="font-size:${s[4].length>34?2.7:3.4}rem">${es(s[4])}</div></div><div class="chl" style="top:22rem">${gbl(potong(s[0],420),{me:1,r:s[2]?rx('❤',s[2]):''})}</div><div class="pils"><span class="pil t">${tgl(s[1])}</span></div>`};
 if(R.top){const x=R.top[R.an||0],b=(R.tr||[])[0];return {bg:'bukit',ms:Math.min(13000,6500+x[0].length*30),h:`<div class="abs c" style="top:10rem"><div class="num" style="font-size:10.4rem">${id(x[2])}</div><div class="lab" style="margin-top:1.4rem">reaksi di satu chat</div></div><div class="chl" style="top:31rem">${gbl(potong(x[0],260),{me:1,r:rx(x[4]||'❤',x[2])})}${b?gbl(potong(b[0],120),{n:b[1],s:'animation-delay:.5s'}):''}</div><div class="pils"><span class="pil t">${tgl(x[1])}</span></div>`}}
 const [t,n,d,e1,r]=R.rp[0];return {bg:'bukit',ms:8000,h:`<div class="abs c" style="top:11rem"><div style="font-size:9rem;line-height:1">${EMO[e1]?`<img src="a/${EMO[e1]}.webp" style="height:9rem">`:es(e1)}</div><div class="lab" style="margin-top:1rem">react kamu</div></div><div class="chl" style="top:31rem">${gbl(potong(t,260),{n:n||'warga df',r:rx(e1,r)})}</div><div class="pils"><span class="pil t">${tgl(d)}</span></div>`};
}
function resi(){
 const g=gelarku(),b=(R.bd||[])[0],D=[R.c&&['Pesan',id(R.c)],R.d&&['Hari nongol',id(R.d)],R.rcvt&&['Reaksi dapat',id(R.rcvt)],R.givt&&['Reaksi dikasih',id(R.givt)],b&&[PAPAN[b[0]],'#'+id(b[1])]].filter(Boolean).slice(0,5);
 return {bg:'bukit',ms:1e9,h:`<div class="rsi"><div class="knc"><img src="a/kunci.webp" alt=""><b>${es(potong(nama,14))}</b></div><h2>${es(nama)}</h2><p>${es(g[0].n)}</p>${g.length>1?`<div class="cm">${g.slice(1).map(x=>`<img src="g/${x.i}.webp" alt="">`).join('')}</div>`:''}<dl>${D.map(([k,v])=>`<div><dt>${es(k)}</dt><dd>${v}</dd></div>`).join('')}</dl><div class="bar">${BRK(80)}</div></div>
 <div class="akb"><button class="utm">Simpan</button><button class="gl ul">Desktop</button><a class="gl km" href="${KOMUNITAS}" target="_blank" rel="noopener">Komunitas</a></div>`,
 on(e){$('.utm',e).onclick=()=>simpan();$('.ul',e).onclick=()=>desktop();$('.km',e).onclick=v=>{const T=window.Telegram?.WebApp;if(T?.initData){v.preventDefault();T.openLink(KOMUNITAS)}}}}
}
/* gambar buat disimpan: dibuat di HP pembaca, nggak diunggah ke mana-mana */
const gmbr=u=>new Promise((y,n)=>{const i=new Image;i.onload=()=>y(i);i.onerror=n;i.src=u});
async function simpan(){
 const g=gelarku(),C=document.createElement('canvas');C.width=1080;C.height=1920;const x=C.getContext('2d'),F=(w,s)=>x.font=`${w} ${s}px GSF, sans-serif`;try{await document.fonts.load('900 80px GSF')}catch{}
 const [bg,k,tas,...m]=await Promise.all([gmbr('a/bukit.webp'),gmbr('a/kunci.webp'),gmbr('a/df.webp'),...g.slice(1).map(z=>gmbr(`g/${z.i}.webp`))]);
 const r=Math.max(1080/bg.width,1920/bg.height);x.drawImage(bg,(1080-bg.width*r)/2,(1920-bg.height*r)/2,bg.width*r,bg.height*r);const gr=x.createLinearGradient(0,0,0,900);gr.addColorStop(0,'#0b4fc2b0');gr.addColorStop(1,'#0b4fc200');x.fillStyle=gr;x.fillRect(0,0,1080,900);
 x.shadowColor='#0a2f7888';x.shadowBlur=40;x.shadowOffsetY=20;x.textAlign='center';x.drawImage(tas,40,40,190,190);
 m.forEach((im,i)=>{const n=m.length,w=n>6?150:180,X=540+(i-(n-1)/2)*Math.min(w*1.02,980/n),Y=235+Math.abs(i-(n-1)/2)*-12;x.drawImage(im,X-w/2,Y,w,w*im.height/im.width)});
 const kw=820;x.drawImage(k,540-kw*.49,m.length?430:300,kw,kw*k.height/k.width);x.shadowColor='transparent';
 const kh=kw*k.height/k.width,ky=m.length?430:300;x.save();x.translate(540-kw*.49+kw*.351,ky+kh*.835);x.rotate(.096);x.fillStyle='#1b1c20';let z=50;do{F(800,z);z-=2}while(x.measureText(potong(nama,14)).width>kw*.3&&z>18);x.textBaseline='middle';x.fillText(potong(nama,14),0,0);x.restore();
 x.fillStyle='#fff';x.shadowColor='#08358acc';x.shadowBlur=34;x.shadowOffsetY=10;let s=118;do{F(900,s);s-=4}while(x.measureText(g[0].n).width>980&&s>46);x.fillText(g[0].n,540,1400);F(800,54);x.fillText(potong(nama,26),540,1490);
 const D=[R.c&&[id(R.c),'pesan'],R.d&&[id(R.d),'hari'],R.rcvt?[id(R.rcvt),'reaksi']:R.givt&&[id(R.givt),'react'],(R.bd||[])[0]&&['#'+id(R.bd[0][1]),PAPAN[R.bd[0][0]]]].filter(Boolean).slice(0,3);D.forEach(([a,b],i)=>{const X=540+(i-(D.length-1)/2)*330;F(900,82);x.fillText(a,X,1650);F(700,34);x.fillText(b,X,1702)});F(700,34);x.fillText('Discountfess Wrapped 2026',540,1840);
 C.toBlob(async b=>{const f=new File([b],'df-wrapped-2026.png',{type:'image/png'});try{if(navigator.canShare?.({files:[f]})&&!window.Telegram?.WebApp?.initData){await navigator.share({files:[f]});return}}catch(v){if(v.name==='AbortError')return}
  const u=URL.createObjectURL(b),o=document.createElement('div');o.className='simpan';o.innerHTML='<img alt="gambar buat disimpan"><p>tahan gambarnya, lalu simpan</p><button>Tutup</button>';$('img',o).src=u;$('button',o).onclick=()=>{o.remove();URL.revokeObjectURL(u)};document.body.append(o)},'image/png');
}
