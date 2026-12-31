const porch=$('#porch'),pick=$('#choose'),options=$('#profiles');
let selected=0,opening=false,openAuto;
function pulse(n=12){navigator.vibrate?.(n)}
const barcode=Array.from({length:105},(_,j)=>'<i style="flex:'+([1,3,2,1,1,4,2,1,2][(j*j+Math.floor(j/7))%9])+'"></i>').join('');
const fragile='<svg viewBox="0 0 60 76" fill="currentColor"><path d="M5 3h23L14 20l12 1-8 17L40 16H28L40 3h14v20q0 22-21 24v19l17 4v3H9v-3l17-4V47Q5 45 5 23z"/></svg>';
function parcel(i){
 selected=i;opening=false;options.hidden=true;porch.hidden=false;porch.className='';
 const who=W[i],p=D.P[who.uid],name=who.nama;
 pick.hidden=true;
 const tape='<div class="tape"><div>'+Array(6).fill('<strong>df</strong><i>✦</i>').join('')+'</div></div>';
 const photo=(j,cls)=>`<div class="snap ${cls}"><img alt="" src="key/mini-${['oke','owl','keranjang','ketawa'][(j+4)%4]}.webp"></div>`;
 const surat=[...p.top,...p.q].slice(0,3).map(x=>x[0]);while(surat.length<3)surat.push(['wrapped 2026','paket untuk '+rawName,'31 desember 2026'][surat.length]);
 home.innerHTML=`<div id="pack">
 <div class="well"><div class="innerSky"></div><div class="mail">${[2,1,0].map(j=>`<div><b>df</b> ${emo(cut(surat[j],70))}</div>`).join('')}</div></div>
 <div class="flap north">
 <div class="label"><div class="word"><b>df</b><strong>wrapped<br>2026</strong><em>01<br>/01</em></div>
 <div class="to"><span>paket untuk</span><b>${name}</b></div>
 <div class="lines">${barcode}</div><div class="digits">${p.n?id(p.n)+' pesan &nbsp; · &nbsp; '+p.hari+' hari':id(p.berit)+' reaksi'}</div></div>
 <div class="frag">${fragile}<strong>fragile<small>handle with care</small></strong></div>
 ${photo(0,'high')}<div class="sticker big">${pic('small/pesta','d3')}</div>
 ${tape}</div>
 <div class="flap south">${tape}
 ${photo(1,'low')}${photo(2,'low2')}
 <img class="tease" alt="" src="key/front.webp">
 <div class="cargo"><span>↑↑</span><span>☂</span><b>01 / 01<br>2026</b></div>
 </div>
 <div class="seam"></div><div class="slit"></div>
 <button id="cut" aria-label="geser cutter ke kanan atau ketuk untuk membuka paket"><span class="trail"><i>›››</i></span>
 <span id="knife"><span class="knifePic"></span><span class="dot"></span></span></button>
 </div><div class="guide">geser cutter ke kanan</div>`;
 const track=$('#cut'),blade=$('#knife'),slit=$('.slit',home);
 let cutWidth=track.offsetWidth;
 let drag=null,value=0;
 function show(t){
 value=cl(t);slit.style.transform='scaleX('+value+')';blade.style.transform='translate3d('+(.85*cutWidth*value)+'px,0,0)';
 }
 function open(){
 if(opening)return;updateHint();opening=true;ensureDeck(i);drag=null;options.hidden=true;porch.classList.add('finishing');show(1);pulse([16,28,22]);
 setTimeout(()=>{porch.classList.add('opened');},calm?5:180);
 setTimeout(()=>{buka(i,0);porch.classList.add('gone')},calm?12:880);
 setTimeout(()=>{if(porch.classList.contains('gone')){porch.hidden=true;home.replaceChildren();openAuto=null}},calm?40:1230)
 }
 openAuto=open;
 track.onpointerdown=e=>{if(opening||!e.isPrimary)return;options.hidden=true;track.setPointerCapture(e.pointerId);cutWidth=track.offsetWidth;drag={x:e.clientX,a:value,moved:0,width:cutWidth};porch.classList.add('dragging');pulse(6)};
 track.onpointermove=e=>{if(!drag||opening)return;let dx=e.clientX-drag.x;drag.moved=Math.max(drag.moved,Math.abs(dx));let z=drag.a+dx/(drag.width*.76);if(Math.floor(z*9)>Math.floor(value*9))pulse(5);show(z);if(value>=.88)open()};
 track.onpointerup=()=>{if(!drag)return;let tap=drag.moved<7;drag=null;porch.classList.remove('dragging');if(tap||value>.64)open()};
 track.onpointercancel=()=>{drag=null;porch.classList.remove('dragging')};track.onclick=e=>{if(!e.detail)open()};
}
$('#easy').onclick=()=>openAuto();
porch.addEventListener('pointerdown',e=>{if(!e.target.closest('#options'))options.hidden=true});

