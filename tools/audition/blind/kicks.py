import json,sys,os,numpy as np
from stems import part
from scipy.signal import butter,sosfilt
SR=48000
def kicks(n,s):
 """Kick times of each song on the mix clock, from its separated drums."""
 R=[]
 for k,h in(('out','outRegion'),('inbound','inRegion')):
  q=s['renderGeometry'][k];i=s[h]['trackId'][-2:];f=np.arange(0,45,.002);pos=np.interp(f*SR,q['knotFrames'],q['knotPositions'])/SR+q['regionStartSec'];a=int(pos[0]);x=part(i,'DRUMS',a*SR,int(pos[-1]-a+1)*SR)[0].mean(1)
  y=np.abs(sosfilt(butter(2,[35,140],'band',fs=SR,output='sos'),x));y=y[:len(y)//240*240].reshape(-1,240).mean(1);o=y-np.maximum.reduce([np.roll(y,j) for j in range(4,12)])
  t=[j*.005+a for j in range(12,len(o)-12) if o[j]==o[j-12:j+13].max() and o[j]>.15*np.percentile(y,99)];R.append(np.array([f[np.argmin(abs(pos-u))] for u in t if pos.min()<u<pos.max()]))
 return R
for n in (sys.argv[1:] if __name__=="__main__" else []):
 s=json.load(open(f'r{n}/{n}.s'));L=json.load(open(f'r{n}/{n}.p'))['overlapDurationMs']/1000;a,b=kicks(n,s);b=b[b<L-1]
 print(n,'gap at each incoming kick that has an outgoing one within 120 ms',[(round(float(t),1),int(1000*(t-a[np.argmin(abs(a-t))]))) for t in b if len(a) and min(abs(a-t))<.12],'of',len(b));print('   outgoing kick spacing',np.round(np.diff(a),2)[::4])
