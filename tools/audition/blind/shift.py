import json,os
# Slide an existing plan on both songs so its handover lands where asked (nearest tracked beat). Nothing else changes.
W=os.environ['W'];bt=lambda n,t:min(json.load(open(f'{W}/lyr/set/3910{n}.json'))['beatsMs'],key=lambda x:abs(x-t))
for name,src,ta,tb in [('n1','a142-20',125325,14761),('n2','a142-3',138840,53133),('n4','a142-14',125325,53155),('n5','a142-27',125325,14743)]:
 p=json.load(open(src+'.plan'));q=p['recipeParams'];A,B=[t if abs(b-t)>15 else b for b,t in((bt(71,ta),ta),(bt(49,tb),tb))];da,db=round(A-q['strikeOutSourceMs']),round(B-q['strikeInSourceMs'])
 for k in('frozenExitMs','swapDownbeatMs','lastPhraseDownbeatMs'):p[k]+=da
 p['frozenEntryMs']+=db;q['strikeOutSourceMs']+=da;q['strikeInSourceMs']+=db;q['firstAudibleInSourceMs']+=db;p['planId']+='-'+name;p['acousticVerification']=None
 print(name,'A',A,'B',B,'exit',p['frozenExitMs'],'entry',p['frozenEntryMs'],'len',p['overlapDurationMs']);json.dump(p,open(name+'.plan','w'))
p=json.load(open('p6-7.plan'));json.dump(p,open('n6.plan','w'))
