import numpy as np,glob
def part(n,k,start,L):
 """Stem k of song n for L frames from start; neighbouring windows are crossfaded."""
 y=np.zeros((L,2),'f4');cnt=np.zeros(L,'f4')
 for path in sorted(glob.glob(f'parts/{n}.*.{k}'),key=lambda s:int(s.split('.')[1])):
  p=int(path.split('.')[1])*48000-start;v=np.memmap(path,'f4','r').reshape(-1,2);a=max(0,p);b=min(L,p+len(v))
  if b<=a:continue
  w=np.ones(b-a,'f4');l=np.count_nonzero(cnt[a:b]);w[:l]=np.linspace(0,1,l)
  y[a:b]+=(v[a-p:b-p]-y[a:b])*w[:,None];cnt[a:b]=1
 return y,cnt
