/* Pintu masuk. Telegram kasih initData bertanda tangan, server yang ngecek.
   Halaman ini nggak pernah ngirim atau nerima ID orang lain. */
(()=>{
 const G=document.querySelector('#gerbang'),T=()=>window.Telegram?.WebApp;
 const hash=new URLSearchParams(location.hash.slice(1));let init=hash.get('tgWebAppData')||'';
 try{if(init)sessionStorage.setItem('df-init',init);else init=sessionStorage.getItem('df-init')||''}catch{}
 const kartu=(judul,isi,aksi='')=>{G.hidden=false;G.innerHTML='<div class="gCard"><img src="key/front.webp" alt="" width="200" height="200"><h1></h1><p></p><div class="gAksi">'+aksi+'</div></div>';G.querySelector('h1').textContent=judul;G.querySelector('p').textContent=isi};
 const kom='<a class="gBtn sec" href="'+KOMUNITAS+'">buka wrapped komunitas</a>';
 const bot=document.querySelector('meta[name=df-bot]')?.content||'';
 const lewatBot=()=>kartu('paketmu dikirim lewat Telegram.','buka botnya, ketuk tombolnya, dan Telegram yang bilang ke kami ini memang kamu. kamu nggak perlu ngetik password atau nomor HP.',(bot?'<a class="gBtn" href="https://t.me/'+encodeURIComponent(bot)+'?startapp">buka di Telegram</a>':'')+kom);
 const satuFoto=async i=>{const r=await fetch('/api/foto',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({initData:init,i}),cache:'no-store',credentials:'omit'});return r.ok?URL.createObjectURL(await r.blob()):null};
 function mulai(res,foto){if(res.p)res.foto=i=>res.p[i];else if(init)res.foto=satuFoto;pasang(res,foto);G.hidden=true;G.innerHTML='';document.body.classList.add('siap');showcase()}
 async function masuk(){
  if(!init)return lewatBot();
  kartu('sebentar, paketmu lagi dicari.','');
  try{
   const r=await fetch('/api/me',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({initData:init}),cache:'no-store',credentials:'omit'});
   if(r.status===404)return kartu('kami belum nemu jejakmu di DF 2026.','akun Telegram ini belum pernah ngirim pesan atau react di grup tahun ini, jadi paketnya kosong. wrapped komunitas tetap bisa kamu buka.',kom);
   if(r.status===401){try{sessionStorage.removeItem('df-init')}catch{}return lewatBot()}
   if(!r.ok)throw 0;
   let foto=0;try{const u=JSON.parse(new URLSearchParams(init).get('user')||'{}').photo_url;if(/^https:\/\/t\.me\//.test(u||''))foto=u}catch{}
   mulai(await r.json(),foto)
  }catch{kartu('paketmu belum kebuka.','sinyalnya putus atau lagi rame banget. tunggu sebentar, terus coba lagi.','<button class="gBtn">coba lagi</button>');G.querySelector('button').onclick=masuk}
 }
 window.DFmulai=mulai;
 if(document.querySelector('meta[name=df-preview]'))return;
 if(init){const s=document.createElement('script');s.src='https://telegram.org/js/telegram-web-app.js';s.async=true;s.onload=()=>{try{const t=T();t.ready();t.expand();t.disableVerticalSwipes?.();t.setHeaderColor?.('#2f6fc0');t.setBackgroundColor?.('#2f6fc0')}catch{}};document.head.append(s)}
 masuk();
})();
