import json,os,re,secrets,subprocess,numpy as np
from pathlib import Path
from scipy.signal import correlate
from scipy.ndimage import maximum_filter1d
SR=48000;OLD=Path(os.environ['OLD_CLIPS']);OUT=Path('../listen');OUT.mkdir(exist_ok=True)
SETS={2:[('BitChord AUTO',OLD/'Pair2D.m4a'),('old pick 2A',OLD/'Pair2A.m4a'),('old pick 2B',OLD/'Pair2B.m4a'),('new: 14-bar blend, A 2:05 to B first verse','n1'),('new: staggered stems, A 2:19 to B chorus','n2'),('new: instrumental bed, A 2:05 to B chorus','n4')],
 6:[('BitChord AUTO',OLD/'Pair6A.m4a'),('old pick 6B',OLD/'Pair6B.m4a'),('old pick 6C',OLD/'Pair6C.m4a'),('buried 14-bar blend exactly as planned (crosses SMB slowdown)','n6'),('same blend moved to A 1:26, before the slowdown','n7')]}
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
  src=dec(f"{s['outRegion']['trackId']}.wav");o,k,r=match(src,x[:4800],round(g['out']['regionStartSec']*SR+g['out']['knotPositions'][0]));print(' lead',round(r,3),round(k,2));x=join(src[o-pre:o+1440]*k,x)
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
