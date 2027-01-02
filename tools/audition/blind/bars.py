import numpy as np,subprocess,json,os
W=os.environ['W']
for n,bpm,ph,spans in [(71,142,.245,[(85,112),(98,139),(125,180)]),(49,150,.333,[(2,33),(15,51),(51,85)]),(77,135,.19,[(61,98)]),(42,130,.153,[(0,24),(24,53)])]:
 x=np.frombuffer(subprocess.check_output(['ffmpeg','-v','error','-i',f'{W}/married/songs/3910{n}.mp3','-ac','1','-ar','12000','-f','f32le','-']),'f4')
 b=60/bpm;N=int(len(x)/12000/b)-2
 F=[]
 for i in range(N):
  s=int((ph+i*b)*12000);y=x[s:s+int(b*12000)];f=np.abs(np.fft.rfft(y*np.hanning(len(y)),8192))
  fr=np.fft.rfftfreq(8192,1/12000);e=[np.log10(1e-3+f[(fr>=a)&(fr<c)].mean()) for a,c in [(30,110),(110,250),(250,500),(500,1000),(1000,2000),(2000,4000),(4000,6000)]];F.append(e)
 F=np.array(F);nov=np.array([np.abs(F[i:i+4].mean(0)-F[i-4:i].mean(0)).sum() if 4<=i<N-4 else 0 for i in range(N)])
 top=np.argsort(-nov)[:400];pk=[i for i in top if nov[i]==nov[max(0,i-3):i+4].max()][:16]
 h=np.bincount([i%4 for i in pk],[nov[i] for i in pk],4)
 d=json.load(open(f'{W}/lyr/set/3910{n}.json'));db=[round((t/1000-ph)/b,1) for t in d['downbeatsMs']]
 print(n,'section jumps by beat mod 4',h.round(1),'peaks',sorted(int(i) for i in pk),'| saved downbeats mod4',np.bincount([int(round(v))%4 for v in db],minlength=4))
 for s in d['structure']['sections']:print('   ',s['type'],s['startMs']/1000,'beat',round((s['startMs']/1000-ph)/b,1),end=';')
 print()
