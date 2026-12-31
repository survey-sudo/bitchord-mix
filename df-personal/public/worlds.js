const showroom=$('#show'),shelf=$('#exhibits'),roster=$('#roster');
document.documentElement.dataset.world='kaca';
const pic=(path,cls='')=>`<img draggable="false" class="${cls}" src="${path}.webp" alt="">`;
const hut=(name,cls=name)=>pic('voucher-mania/'+name,cls);
const bird=(name,cls=name)=>pic('teriak-merdeka/'+name,cls);
const gift=(name,cls=name)=>pic('gift-mania/'+name,cls);
const userData=i=>D.P[W[i].uid];
const faces=['M4 12h16M12 4v16','M9 4H4v5m11-5h5v5M4 15v5h5m11-5v5h-5','M3 12a9 9 0 1 1 18 0a9 9 0 1 1 -18 0M12 3v18','M6 12h12m-5-5 5 5-5 5','M4 5h16v14H4zM8 2v6m8-6v6M4 10h16','M12 3v3M3 12h3m12 0h3m-9 6v3M6 6l2 2m8 8 2 2M6 18l2-2m8-8 2-2M8 12a4 4 0 1 1 8 0a4 4 0 0 1-8 0','M4 8h16v12H4zM4 12h16M12 8v12M12 8C1 7 6 -3 12 8C18 -3 23 7 12 8','M7 4h10v16H7zM3 6h1v12H3m17-12h1v12h-1','M4 12V4h8l9 9-8 8zM8 8h.1'];
function glyph(i){return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="${faces[i]}"/></svg>`}
function alarmScene(i){
 const p=userData(i);
 return `<div class="morning">${bird('cloud','cloud west')}${bird('cloud','cloud east')}
 <div class="alarmTitle"><b>jam war • ${W[i].nama}</b>
 <h2>${p.minute[0].replace(':','.')}</h2><small>menit paling sibuk kamu di df</small></div>
 <button class="sleeper" data-fire aria-label="bangunkan ayam">${bird('bed')}${bird('asleep','hen')}<span class="zzz">z<sup>z</sup><sup>z</sup></span></button>
 <div class="soundbar">${Array.from({length:23},(_,j)=>`<i style="--size:${15+Math.sin(j*.72)**2*45+Math.cos(j*.32)**2*40}%"></i>`).join('')}</div>
 <button class="wake" data-fire>tahan buat bangunin</button>
 </div>`
}

let departing=false, peek=null;
function hidePeek(){if(peek){peek.remove();peek=null}roster.hidden=true}
function launch(){
 if(departing||showroom.hidden)return;
 departing=true;prepareParcel(selected);hidePeek();pulse(16);updateHint();
 $('.scene',shelf).classList.add('acting');
 setTimeout(()=>{parcel(selected);showroom.hidden=true;departing=false;updateHint()},calm?15:480);
}
function refreshSwitch(){
 $('#switch').innerHTML=glyph(mode==='light'?5:2)+'<span>'+words[themes.indexOf(mode)]+'</span>';
}
function showcase(){
 hidePeek();porch.hidden=true;showroom.hidden=false;refreshSwitch();
 const i=selected,p=userData(i),name=W[i].nama,best=p.bd[0];
 $('#identity').innerHTML=av(W[i].uid,name,W[i].foto)+q2(cut(rawName,11))+(window.DF_PREVIEW?ic('chevron_down'):'');
 if(window.DF_PREVIEW)DF_PREVIEW.roster(roster);
 ensureDeck(i);const ada=c=>W[i].s.some(s=>(s.c||'').includes(c));
 const jam=ada('alarmGame'),pos=ada('casket');
 /* cuma nunjukin yang memang ada di paketnya */
 const apps=[
 ada('war26')&&['kuis','kuis-shopee/bird','kamu hafal chatmu sendiri?','ada kuis dari arsipmu sendiri.'],
 ada('wheelPage')&&['roda','voucher-mania/lucky','tiap nomor nyimpen satu chat.','chat yang kamu tahan nanti ikut tercetak di resi.'],
 pos&&['posisi','small/piala','kamu nomor berapa?','kita pilihin papan yang paling tinggi buat kamu.'],
 ['gelar','key/front','ada namamu di gantungannya.','gelarmu baru kelihatan di akhir cerita.'],
 p.pertama&&['chat','small/bales','masih ingat chat pertamamu?','kami simpan dari tanggal '+tglp(p.pertama[0].slice(0,5))+'.'],
 p.berit&&['reaksi','small/nangisb','kamu paling sering react apa?','nanti dibuka satu-satu.'],
 ['resi','small/pesta','ada resi buat disimpan.','resinya keluar di akhir cerita.'],
 ['struk','small/ketik','semua angkamu jadi satu.','dihitung dari 1 januari sampai 31 desember siang.']
 ].filter(Boolean).slice(0,4);
 const info={
 hari:['hari','small/kalender',p.hari?'kamu nongol '+id(p.hari)+' hari.':'kamu lebih sering react.',p.n?id(p.n)+' pesan terkumpul selama itu.':id(p.berit)+' reaksi kamu kasih tahun ini.'],
 jam:['jam war','teriak-merdeka/awake','alarmnya masih tidur.','nanti tahan ayamnya sampai bangun.'],
 pos:['posisi','small/piala','kamu nomor berapa?','kita pilihin papan yang paling tinggi buat kamu.'],
 gelar:['gelar','small/mahkota','kamu dapat gelar.','digosok dulu nanti.'],
 chat:['chat','small/bales','ada yang kamu lakuin di df.','kita buka dari awal tahun.']};
 shelf.innerHTML=`<div class="scene kaca"><div class="glassHome">
 <div class="introTitle"><small>kamis, 31 desember 2026</small><h2>hai, ${name}.</h2></div>
 <div class="tilesHome">
 <button class="frost activity" data-cue="hari" aria-label="${p.n?'hari aktif':'reaksi'}"><svg viewBox="0 0 120 120"><circle cx="60" cy="60" r="51"/><circle cx="60" cy="60" r="51" pathLength="100" stroke-dasharray="${p.n?p.hari/365*100:100} 100"/></svg><span><b>${id(p.n?p.hari:p.berit||p.terimat)}</b>${p.n?'hari aktif':'reaksi'}</span></button>
 <button class="frost photoWidget" data-cue="${pos?'pos':'gelar'}" aria-label="${pos?'posisimu':'gelarmu'}">${pic(pos?'small/piala':'small/mahkota')}<span>${pos?'posisimu':'gelarmu'}</span></button>
 ${jam?`<button class="frost alarmWidget" data-cue="jam" aria-label="jam war">${bird('bed')}${bird('asleep','sleepy')}<b>z ᶻ</b><span>jam war</span></button>`:`<button class="frost photoWidget" data-cue="chat" aria-label="ceritamu">${pic('small/bales')}<span>ceritamu</span></button>`}
 <button class="frost presentBtn" data-fire aria-label="buka kado">${gift('gift','closedGift')}${gift('opened')}${gift('lid')}<span>buka kado</span><strong>1</strong></button>
 </div>
 <div class="appRow">${apps.map(([label,path],j)=>`<button data-cue="${j}"><i class="frost">${pic(path)}</i>${label}</button>`).join('')}</div>
 <button class="frost letterBox" data-fire><b>df</b><span><strong>paketmu sudah sampai</strong>ketuk buat buka wrapped 2026</span>${glyph(3)}</button>
 </div></div>`;
 $$('[data-fire]',shelf).forEach(b=>b.onclick=launch);
 $$('[data-cue]',shelf).forEach(b=>b.onclick=()=>{
  if(departing)return;hidePeek();pulse(6);
  const c=b.dataset.cue,[label,path,title,copy]=info[c]||apps[+c];
  peek=document.createElement('div');peek.className='peek';
  peek.innerHTML=`<div class="peekCard" role="dialog" aria-label="${label}"><button aria-label="tutup cuplikan">×</button>${pic(path)}<strong>${title}</strong><p>${copy}</p><button class="peekStart">mulai dari paket ${glyph(3)}</button></div>`;
  $('.scene',shelf).append(peek);peek.onclick=e=>{if(e.target===peek)hidePeek()};
  $('button',peek).onclick=hidePeek;$('.peekStart',peek).onclick=launch;
  $('button',peek).focus({preventScroll:true});
 });
 updateHint();
}
$('#switch').onclick=()=>{applyMode(themes[(themes.indexOf(mode)+1)%3]);refreshSwitch()};
$('#identity').onclick=()=>{if(departing)return;if(!window.DF_PREVIEW)return;const open=roster.hidden;hidePeek();roster.hidden=!open};
document.addEventListener('pointerdown',a=>{if(!a.target.closest('#identity,#roster'))roster.hidden=true});
$('#exitShelf').onclick=()=>{if(!opening)showcase()};
function wakeGame(i){
 const p=userData(i);
 return {c:'dk gameChapter alarmGame',jump:'jam war',h:`<div class="scene alarm">${alarmScene(i)}<div class="unlocked" role="status" hidden></div></div>`,
 on(e){
 const bars=$$('.soundbar i',e);let previous=-1;
 const box=$('.scene',e),hen=$('.hen',e),out=$('.unlocked',e);
 let done=false,charge=0,press=false,since,baseCharge=0,timer;
 function light(){
  const count=Math.round(bars.length*charge);
  if(count!==previous){bars.forEach((a,j)=>a.classList.toggle('lit',j<count));previous=count}
  const pose=done?'awake':charge>.15?'rub':'asleep';
  if(hen.dataset.pose!==pose){hen.src='teriak-merdeka/'+pose+'.webp';hen.dataset.pose=pose}
 }
 function wake(){
   if(done)return false;
   done=true;press=false;charge=1;light();pulse([12,50,18]);box.classList.add('acting','prizeOut');hen.classList.add('woke');
   out.hidden=false;out.innerHTML=`<small>pukul ${p.minute[0].replace(':','.')} wib</small><strong>${id(p.minute[1])} pesan</strong><p>kalau semua hari ditumpuk, menit ini yang paling ramai buat kamu.${jamBeda(p)}</p>`;
   resumeAfter(e,5500);return true
 }
 $$('[data-fire]',e).forEach(b=>{
  b.onpointerdown=a=>{if(done||!a.isPrimary)return;a.stopPropagation();press=true;wakeClock();since=performance.now();baseCharge=charge;
    timer=setTimeout(()=>{if(cur===e&&press&&!document.hidden)wake()},850*(1-baseCharge));
    b.setPointerCapture(a.pointerId);elapsed=0};
  b.onpointerup=()=>{if(!press)return;clearTimeout(timer);press=false;charge=cl(baseCharge+Math.max(.26,(performance.now()-since)/850));light();if(charge===1)wake()};
  b.onpointercancel=()=>{clearTimeout(timer);press=false};b.onclick=a=>{if(!a.detail)wake()}
 });
 e.visual=dt=>{if(press&&!done){charge=cl(baseCharge+(performance.now()-since)/850);light();if(charge===1)wake()}};
 e.animating=()=>press; e.advance=wake;e.how=()=>done?'tap kanan buat lanjut':'tahan ayamnya sampai bangun';
 resumeAfter(e,12500)
 }}
}


/* menit dan jam teramai bisa beda: sebut dua-duanya biar nggak kelihatan bertabrakan */
function jamBeda(p){const m=Math.max(...p.jam),j=p.jam.indexOf(m);return m&&j!==+p.minute[0].slice(0,2)?` kalau dihitung per jam, kamu paling rame ${J2(j)}.00–${J2((j+1)%24)}.00.`:''}
