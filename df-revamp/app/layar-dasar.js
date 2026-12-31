/* tiga layar contoh yang pertama, sekarang dari data orangnya */
const EMO={'😭':'et0','🔥':'et1','🤣':'et2','❤':'et3','👍':'ea1f44d'},gEmo=k=>EMO[k]?`<img src="a/${EMO[k]}.webp">`:`<span>${es(k)}</span>`,pilEmo=(k,n)=>`<span class="pil" style="padding-right:1.2rem">${EMO[k]?`<img src="a/${EMO[k]}.webp">`:`<span style="font-size:2.4rem;padding-left:.5rem">${es(k)}</span>`}${id(n)}</span>`;
const hurufan=s=>s.length>6?10.2:11.6;
function hari(){
 const B=R.bln||Array(12).fill(0),mx=Math.max(...B),P=[[16,56.5],[39,54.8],[62,54.6],[85,56.2],[16,69],[39,67.6],[62,67.6],[85,68.6],[16,83.5],[39,82],[62,82],[85,83]],r=(R.streak||[0])[0];
 return {bg:'bukit',ms:8000,h:`<div class="abs c" style="top:9.6rem"><div class="num">${id(R.d)}</div><div class="lab" style="margin-top:1.4rem">hari nongol</div></div>
 ${B.map((v,i)=>v?`<div class="t ${v===mx?'m':''}" style="left:${P[i][0]}%;top:${P[i][1]+4}%;--w:${(2.7+6*v/mx)*[.8,.95,1.12][i/4|0]}rem;animation-delay:${.15+i*.07}s"><img src="a/pohon.webp">${v===mx?'<img class="kn" src="a/koin.webp">':''}<b>${BLN[i]}</b></div>`:'').join('')}
 ${r>1?`<div class="pils"><span class="pil"><img src="a/koin.webp">${id(r)} <small style="font:600 1.35rem system-ui;color:#333">hari beruntun</small></span></div>`:''}`}
}
function telur(){
 const dpt=(R.rcvt||0)>=(R.givt||0)/20&&R.rcvt>0,T=dpt?R.rcvt:R.givt,E=Object.entries((dpt?R.rcv:R.giv)||{}).filter(([k])=>k!=='custom').sort((a,b)=>b[1]-a[1]),K=E.slice(0,4).map(x=>x[0]);
 const TT=[[12,34,7.4,-14],[30,41.5,5.6,8],[47,33.5,5.2,6],[9,48,5.4,-10],[91,53,6.4,12],[10,62,5.2,10],[89,66,4.8,-8],[90,32.5,5,10]],U=[0,1,0,2,0,1,0,3];
 return {bg:'tengah',ms:7000,h:`<div class="bk"><div class="abs c" style="top:13rem"><div class="lab" style="font-size:3.4rem">ketuk</div></div><div class="sh" style="top:63rem;width:27rem"></div><button class="tlr gy" aria-label="pecahkan telur"><img src="a/telur.webp"></button><img class="abs" src="a/tangan.webp" style="width:13rem;left:24.6rem;top:47rem;pointer-events:none"></div>`,
 on(e){let y=0;const buka=()=>{if(y)return false;y=1;getar(18);$('.bk',e).innerHTML=`<div class="abs c" style="top:9.6rem"><div class="num" style="font-size:${hurufan(id(T))}rem">${id(T)}</div><div class="lab" style="margin-top:1.4rem">${dpt?'reaksi buatmu':'reaksi dari kamu'}</div></div>
  ${TT.slice(0,Math.min(8,Math.max(3,T))).map(([x,t,w,r],i)=>`<span class="em" style="left:${x}%;top:${t}%;--w:${w}rem;--r:${r}deg;animation-delay:${i*.03}s">${gEmo(K[U[i]]||K[0]||'❤')}</span>`).join('')}
  <div class="sh" style="top:66.8rem;width:28rem"></div><img class="abs" src="a/telur-atas.webp" style="width:25rem;top:31.4rem;left:14.6rem;transform:rotate(31deg);transform-origin:50% 18%"><i class="abs" style="left:8.2rem;top:44.6rem;width:22.4rem;height:9rem;border-radius:50%;background:#a35200"></i>
  ${[[8.4,42.6,1],[18.4,42.4,-1],[13.4,39.6,1],[10.6,45,1],[16.6,45,-1]].map(([l,t,f])=>`<img class="abs" src="a/koin.webp" style="width:12.4rem;left:${l}rem;top:${t}rem;transform:scaleX(${f})">`).join('')}
  <img class="abs" src="a/telur-bawah.webp" style="width:25rem;top:38rem;left:7rem"><div class="pils">${E.slice(0,3).map(x=>pilEmo(...x)).join('')}</div>`;ulangi(e,6500);return true};$('.tlr',e).onclick=buka;e.lanjut=buka}}
}
function koleksi(){
 const J=R.jam||[],b=(R.bd||[])[0],c=R.c||0,G=[c&&['awake',id(c),'pesan'],R.rcvt&&['telur',id(R.rcvt),'reaksi dapat'],R.d&&['pohon',id(R.d),'hari nongol'],R.nfr>1&&['ayam',id(R.nfr),'teman ngobrol'],b&&['peti','#'+id(b[1]),PAPAN[b[0]]],c>=5&&['rub',J2(J.indexOf(Math.max(...J)))+'.00','jam rame'],R.evn>1&&['kado',id(R.evn),'momen'],R.givt&&['merah',id(R.givt),'reaksi dikasih']].filter(Boolean),L=G.slice(0,G.length>5?6:G.length>3?4:G.length>1?2:1);
 return {bg:'langit',ms:1e9,h:`<div class="nmk">${es(nama)}</div><img class="rib" src="a/selamat.webp"><div class="pan"><div class="grid" ${L.length<2?'style="grid-template-columns:1fr"':''}>${L.map(([o,n,l],i)=>`<div class="g0" style="animation-delay:${.1+i*.06}s"><img class="o" src="a/${o}.webp"><b style="${n.length>6?'font-size:2.8rem':''}">${n}</b><small>${es(l)}</small></div>`).join('')}</div></div>`}
}
