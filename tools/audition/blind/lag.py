import sys,json,numpy as np
from kicks import kicks
for n in sys.argv[1:]:
    s=json.load(open(f'r{n}/{n}.s'));p=json.load(open(f'r{n}/{n}.p'));L=p['overlapDurationMs']/1000
    try:a,b=kicks(n,s)
    except Exception as e:print(n,'ERR',e);continue
    g=[(t,1000*(t-a[np.argmin(abs(a-t))])) for t in b if t<L-.5 and len(a) and min(abs(a-t))<.2];v=np.array([x for _,x in g])
    m=(p.get('acousticVerification')or{}).get('metrics',{})
    print(n,'shared kicks',len(v),'of',int((b<L-.5).sum()),'median',None if not len(v) else round(float(np.median(v))),'p80|.|',None if not len(v) else round(float(np.percentile(abs(v),80))),'all',[(round(float(t),1),round(x)) for t,x in g][:16],'| lag metric',m.get('kickLagMs'),'dip',round(m.get('energyDipLu',0),1))
