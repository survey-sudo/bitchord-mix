import json,os,re,secrets,subprocess,numpy as np
from pathlib import Path
from scipy.signal import correlate
from scipy.ndimage import maximum_filter1d
SR=48000;OLD=Path(os.environ['OLD_CLIPS']);OUT=Path('../listen');OUT.mkdir(exist_ok=True)
SETS={1:[('AUTO today',OLD/'Pair1B.m4a'),('AUTO new','k1new')],3:[('AUTO today',OLD/'Pair3A.m4a'),('AUTO new','k3new')]}
SETS.update({6+k:[('AUTO today',f'f{k}old'),('AUTO new',f'f{k}new')] for k in range(1,7)})
def dec(f):return np.frombuffer(subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(f),'-ac','2','-ar','48000','-f','f32le','-']),'f4').reshape(-1,2)
def enc(x,f):subprocess.run(['ffmpeg','-nostdin','-y','-v','error','-f','f32le','-ar','48000','-ac','2','-i','-','-map_metadata','-1','-c:a','aac','-b:a','256k','-aac_pns','0','-aac_tns','0','-threads','1','-movflags','+faststart',str(f)],input=x.astype('f4').tobytes(),check=True)
def lufs(x):
 e=subprocess.run(['ffmpeg','-hide_banner','-nostdin','-f','f32le','-ar','48000','-ac','2','-i','-','-af','ebur128=peak=true:framelog=verbose','-f','null','-'],input=x.astype('f4').tobytes(),capture_output=True,check=True).stderr.decode().split('Summary:')[-1]
 return [float(re.search(t+r':\s+([-\d.]+)',e)[1]) for t in('I','Peak')]
def join(a,b,f=1440):
 u=(np.sin(np.linspace(0,np.pi/2,f))**2)[:,None];return np.concatenate((a[:-f],a[-f:]*(1-u)+b[:f]*u,b[f:]))
def match(src,ref,guess):
 """Where ref (mix audio, one song only) sits in the source, its gain and its similarity."""
 d=4800;z=src[guess-d:guess+len(ref)+d].mean(1);r=ref.mean(1);o=guess-d+int(np.argmax(correlate(z,r,'valid')));y=src[o:o+len(ref)].mean(1);return o,float(np.linalg.norm(r)/np.linalg.norm(y)),float(r@y/np.linalg.norm(r)/np.linalg.norm(y))
def native(n):
 """30 s around the handover; song A alone before the render starts and song B alone after it ends."""
 s=json.load(open(f'r{n}/{n}.s'));p=json.load(open(f'r{n}/{n}.p'));g=s['renderGeometry'];x=dec(f'r{n}/{n}.wav').copy();c=round((p['swapDownbeatMs']-p['frozenExitMs'])*48)
 pre=15*SR-c
 if pre>0:
  # Song A's place is known and the two line up there; later the render is already changing tempo.
  src=dec(f"{s['outRegion']['trackId']}.wav");o=round(g['out']['regionStartSec']*SR+g['out']['knotPositions'][0]);y=src[o:o+2400].mean(1);z=x[:2400].mean(1)
  k=float(np.linalg.norm(z)/np.linalg.norm(y));print(' lead',round(float(z@y/np.linalg.norm(z)/np.linalg.norm(y)),2),round(k,2));x=join(src[o-pre:o+1440]*k,x)
 else:x=x[-pre:]
 if len(x)<30*SR:
  src=dec(f"{s['inRegion']['trackId']}.wav");h=g['inbound'];m=9600;tail=x[-m:];est=round(h['regionStartSec']*SR+h['knotPositions'][-1]+(len(x)-(15*SR-c)*(pre>0)+(0 if pre>0 else -pre)-h['knotFrames'][-1]))-m
  o,k,r=match(src,tail,est);print(' tail',round(r,3),round(k,2));x=join(x,src[o+m-1440:o+m+30*SR]*k)
 return x[:30*SR]
def qc(x):
 q=10*np.log10(1e-12+np.mean(x.reshape(300,-1)**2,1));d=np.abs(np.diff(x,2,axis=0)).max(1);m=maximum_filter1d(d,221);i=np.where((d[120:-120]/(.004+np.maximum(m[:-240],m[240:]))>4.5)&(d[120:-120]>.045))[0]+120
 return dict(quiet=round(float(q.min()),1),clipped=int((abs(x)>=.999).sum()),clicks=np.round(i[:4]/SR,3).tolist())
key={}
for pair,items in SETS.items():
 A=[]
 for name,f in items:
  x=(native(f) if isinstance(f,str) else dec(f)[:30*SR]).copy();assert x.shape==(30*SR,2)
  for z,l in((x,2400),(x[::-1],9600)):z[:l]*=(np.sin(np.linspace(0,np.pi/2,l))**2)[:,None]
  if isinstance(f,str): # same number of encodes as the reused clips
   enc(x*.5,'tmp.m4a');x=dec('tmp.m4a')[:30*SR]*2
  A.append((name,x,*lufs(x)))
  if isinstance(f,str):
   p=json.load(open(f'r{f}/{f}.p'));q=15*SR-round((p['swapDownbeatMs']-p['frozenExitMs'])*48)
   if q>SR:
    e=lambda a:10*np.log10(np.mean(x[a:a+SR//2]**2)+1e-9);d=np.abs(np.diff(x[q-3000:q+3000].mean(1),2));print('  seam dB before/after',round(float(e(q-SR//2)),1),round(float(e(q)),1),'sharpest step there',round(float(d.max()),3),'vs usual',round(float(np.percentile(np.abs(np.diff(x[:q+SR].mean(1),2)),99.9)),3))
 target=min(-16.5,min(l-p-2.3 for _,_,l,p in A));order=secrets.SystemRandom().sample(range(len(A)),len(A));rep=[]
 for slot,j in enumerate(order):
  name,x,l,_=A[j];L='ABCDEF'[slot];f=OUT/f'Pair{pair}{L}.m4a';g=target-l
  for _ in range(3):
   enc(x*10**(g/20),f);y=dec(f)[:30*SR];a,pk=lufs(y)
   if abs(a-target)<.13:break
   g+=target-a
  key[f'{pair}{L}']=name;os.utime(f,(1798887600,)*2);q=qc(y);rep.append((a,pk,len(y)/SR,q))
 print(pair,'target',round(target,1));[print('  ',r) for r in sorted(rep,key=str)]
json.dump(key,open('../private.json','w'),indent=1)
