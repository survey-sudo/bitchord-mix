const hint=$('#hint'),helpAct=$('#helpAct');
let hintTimer;
function updateHint(){
 hint.hidden=true;clearTimeout(hintTimer);
 if(!document.hidden)hintTimer=setTimeout(idleHelp,w<0?5500:paused?12500:6800)
}
function showHint(auto){
 const home=!showroom.hidden,parcelView=!home&&w<0;
 if(departing||parcelView&&opening||!roster.hidden||peek||!options.hidden||q||biHold||!menu.hidden&&w>=0||document.hidden)return;
 const view=cur?.closePhoto;
 const specific=cur?.how?.()||(cur?.matches('.casket')?'ketuk peti buat lihat peringkat':cur?.matches('.war26')?'jawab kuis atau lihat jawabannya':null);
 const subject=home?'ketuk kado buat mulai':parcelView?'geser cutter ke kanan':view?'tutup foto buat lanjut':cur?.matches('.stubPage')?'simpan resi atau ulang ceritamu':'tap kanan buat lanjut';
 $('strong',hint).textContent=subject;
 $('small',hint).textContent=home?'atau ketuk di sini untuk buka paket':parcelView?'atau ketuk di sini buat buka paket':view?'geser foto untuk lihat yang lain':specific&&specific!==subject?specific:paused?'cerita dijeda · ketuk ▶ untuk putar':'tap kiri buat kembali · tahan untuk jeda';
 hint.classList.toggle('aboveControls',!!cur?.matches('.wheelPage,.alarmGame,.war26,.casket,.dayPage,.tag26,.stubPage')||!!view);
 clearTimeout(hintTimer);hintTimer=setTimeout(updateHint,auto?4100:6600);hint.hidden=false;
}
document.addEventListener('pointerdown',e=>{if(!e.target.closest('#hint,#assist'))updateHint()},true);
document.addEventListener('keydown',e=>{if(e.key==='Escape'||!e.target.closest('#hint'))updateHint()},true);
document.addEventListener('visibilitychange',updateHint);
$('#assist').onclick=()=>{if(!menu.hidden){menu.hidden=true;state()}if(hint.hidden)showHint(false);else updateHint()};
$('#helpDismiss').onclick=updateHint;
helpAct.onclick=()=>{
 updateHint();
 if(!showroom.hidden)return launch();
 if(w<0)return openAuto();
 if(cur.closePhoto)return cur.closePhoto();
 if(cur.matches('.stubPage'))return $('.takeHome',cur).click();
 maju()
};
function idleHelp(){
 if(document.hidden||cur?.matches('.stubPage'))return;
 if(w>=0&&!paused&&(duration-elapsed<3200||cur?.matches('.tag26')))return;
 if(w>=0&&!paused&&!cur?.advance&&!cur?.closePhoto)return;
 showHint(true)
}
