import numpy as np,json,sys,os
sys.path.insert(0,os.environ['W']+'/real');from rend import host;from stems import part
# bind.py PROBE : gives the compiled script its audio, the stems from parts/, and the rack form the host renderer reads
s=host(json.load(open('s.json')));s['standaloneAudition']=True;s['acousticProbeOnly']=sys.argv[1]=='1'
for side,key,g in [('OUT','outRegion','out'),('IN','inRegion','inbound')]:
 r=s[key];r['pcmPath']=os.path.abspath(side+'.f32');n=r['trackId'][-2:];dry=np.fromfile(r['pcmPath'],'f4').reshape(-1,2);start=round(s['renderGeometry'][g]['regionStartSec']*48000)
 print(side,n,start/48000,(start+len(dry))/48000)
 if not any(t['deck']==side for t in s['stems']):continue
 res=dry.copy()
 for k in ['VOCALS','BASS','DRUMS']:
  v,cov=part(n,k,start,len(dry));res-=v;v.tofile(side+'.'+k+'.f32')
 res.tofile(side+'.OTHER.f32');print('uncovered s',float((cov==0).sum()/48000))
json.dump(s,open('bound.json','w'))
