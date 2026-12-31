/* cuma buat ngetes: uji.json di folder yang sama (nggak ikut dikirim). ?u=urutan&s=bab&x=langkah&k=klip */
(async()=>{const U=new URLSearchParams(location.search),L=await(await fetch('uji.json')).json(),d=L[+U.get('u')||0],s=U.get('s');
 if(s==='paket'){DFmulai(d);if(U.get('x'))setTimeout(()=>paket.buka(),600);return}
 pasang(d,i=>(d.p||[])[i]);const k=+U.get('k')||0;for(let i=0;i<k;i++)klip.add(100+i);$('#rng b').textContent=k;
 if(s==='desktop'){for(let i=0;i<(+U.get('x')||0);i++)lihat.add(i);return desktop()}
 if(s==='tunggu')return pasangLayar({bg:'bukit',ms:1e9,h:tunggu()});if(s==='oops')return pasangLayar({bg:'bukit',ms:1e9,h:xp('Oops!','Terlalu banyak pembeli. Coba lagi dalam 5 detik.','Coba lagi')});
 ke(S.findIndex(x=>BAB[x.b].id===s));durasi=1e9;let X=+U.get('x')||0;const f=()=>{if(X-->0){kunci=0;maju();durasi=1e9;setTimeout(f,900)}};setTimeout(f,700)})();
