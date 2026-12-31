/* Pintu masuk. Telegram kasih initData bertanda tangan, server yang ngecek.
   Halaman ini nggak pernah ngirim atau nerima ID orang lain. */
(()=>{
 const T=()=>window.Telegram?.WebApp,hash=new URLSearchParams(location.hash.slice(1));let init=hash.get('tgWebAppData')||'';
 try{if(init)sessionStorage.setItem('df-init',init);else init=sessionStorage.getItem('df-init')||''}catch{}
 const G=document.createElement('section');G.className='s';G.style.cssText='background-image:url(a/bukit.webp);animation:none;z-index:90';
 const layar=h=>{G.innerHTML=h;if(!G.isConnected)P.append(G);return G};
 const bot=document.querySelector('meta[name=df-bot]')?.content||'';
 const kom=`<a class="btn g" style="display:grid;place-items:center;text-decoration:none;margin-top:1rem" href="${KOMUNITAS}">Wrapped komunitas</a>`;
 const kartu=(j,p,a='')=>layar(`<div class="pop y"><img src="a/kunci.webp" alt="" style="height:15rem;margin:-9rem auto 0;display:block"><b style="font:800 2.3rem/1.15 GSF;display:block">${j}</b><p style="margin:1rem 0 1.6rem">${p}</p>${a}</div>`);
 const lewatBot=()=>kartu('Buka lewat Telegram','Telegram yang mastiin ini kamu. Nggak ada password.',(bot?`<a class="btn" style="display:grid;place-items:center;text-decoration:none" href="https://t.me/${encodeURIComponent(bot)}?startapp">Buka Telegram</a>`:'')+kom);
 const satuFoto=async i=>{const r=await fetch('/api/foto',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({initData:init,i}),cache:'no-store',credentials:'omit'});return r.ok?URL.createObjectURL(await r.blob()):null};
 function mulai(res,fotoku){pasang(res,res.p?i=>res.p[i]:init?satuFoto:null,fotoku);G.remove();paket(()=>desktop())}
 async function masuk(){
  if(!init)return lewatBot();layar(tunggu());
  try{const r=await fetch('/api/me',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({initData:init}),cache:'no-store',credentials:'omit'});
   if(r.status===404)return kartu('Belum ada jejakmu','Akun ini belum pernah kirim pesan atau react di DF tahun ini.',kom);
   if(r.status===401){try{sessionStorage.removeItem('df-init')}catch{}return lewatBot()}
   if(!r.ok)throw 0;const res=await r.json();let f=0;try{const u=JSON.parse(new URLSearchParams(init).get('user')||'{}');if(/^https:\/\/t\.me\//.test(u.photo_url||''))f=u.photo_url;if(!res.m.n)res.m.n=u.first_name||''}catch{}
   mulai(res,f);
  }catch{const g=layar(xp('Oops!','Terlalu banyak pembeli. Coba lagi dalam 5 detik.','Coba lagi'));$('button',g).onclick=masuk}
 }
 window.DFmulai=mulai;requestAnimationFrame(detak);
 if(document.querySelector('meta[name=df-preview]'))return;
 if(init){const s=document.createElement('script');s.src='https://telegram.org/js/telegram-web-app.js';s.async=true;s.onload=()=>{try{const t=T();t.ready();t.expand();t.disableVerticalSwipes?.();t.setHeaderColor?.('#1f66d1');t.setBackgroundColor?.('#1f66d1')}catch{}};document.head.append(s)}
 masuk();
})();
