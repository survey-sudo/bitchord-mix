/* data kosong = babnya dilewati */
const KOMUNITAS='https://2026.dfwrapped.id/';
function buatBab(){
 const m=R,b=[],t=(id,nm,ik,ok,...s)=>ok&&s.length&&b.push({id,nm,ik,s});
 t('awal','Pesan awal','a/i-bales.webp',m.first,pertama);
 t('hari','Hari nongol','a/pohon.webp',m.d>=2,hari);
 t('jam','Jam war','a/asleep.webp',m.min&&m.min[1]>=2,jamWar);
 t('telur','Getok reaksi','a/telur.webp',m.rcvt||m.givt,telur);
 t('peti','Peringkat','a/peti-tutup.webp',(m.bd||[]).length,peti);
 t('gercep','Gercep','a/i-kilat.webp',m.lat&&m.lat[1]<21600,gercep);
 t('teman','Teman','a/ayam.webp',(m.fr||[]).length>=2,teman);
 t('momen','Gift Mania','a/kado.webp',(m.ev||[]).length,kado);
 t('foto','Foto','a/i-foto.webp',(m.ph||[]).length,foto);
 t('cerita','Cerita','a/i-toa.webp',m.st||(m.top&&m.top[0][2])||(!m.c&&(m.rp||[]).length),cerita);
 t('kuis','Kuis','a/kuis.webp',m.c>=8&&soal().length>=2,kuis);
 t('gelar','Gelar','a/kunci.webp',true,geser);
 t('resi','Resi','a/i-resi.webp',true,resi);
 return b;
}
/* res = {m, a}; ambilFoto(i) -> url gambar */
function pasang(res,fotoFn,fotoku){
 R=res.m;A=res.a||[];gelarC=null;ambilFoto=fotoFn;for(const k in kantong)delete kantong[k];nama=(R.n||'warga df').trim();if(!A[R.af??-1]&&fotoku)A[R.af??(R.af=A.length)]=fotoku;
 lihat.clear();klip.clear();$('#rng b').textContent='0';ke_=-1;susun(buatBab());kini?.remove();kini=null;
}
