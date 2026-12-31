/* cuma buat pratinjau: baca preview.json, bisa ganti orang. Nggak ikut di-deploy. */
(async()=>{const L=await (await fetch('preview.json')).json();let k=0;
 window.DF_PREVIEW={roster(r){r.innerHTML=L.map((x,i)=>'<button>'+q2(x.m.n||'kamu')+(i===k?' ✓':'')+'</button>').join('');$$('button',r).forEach((b,i)=>b.onclick=()=>{k=i;r.hidden=true;DFmulai(L[i],0)})}};
 window.dfOrang=i=>{k=i;DFmulai(L[i],0)};DFmulai(L[0],0)})();
