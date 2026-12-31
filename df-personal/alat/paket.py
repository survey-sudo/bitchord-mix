"""members.jsonl (privat) -> d1.sql (privat) + preview.
pakai: python3 -I paket.py members.jsonl stories.json flags.jsonl|- avatars_dir|- out_dir"""
import sys,json,re,base64,os,bisect,collections
src,stories,flags,avd,out=sys.argv[1:6];os.makedirs(out,exist_ok=True)
H=re.compile(r"""(?ix)\b(sea\s?bank|sibeng|blu(?:\s?bca)?|bca|bri|brimo|bni|btn|bsi|byond|bsya|btpn|jenius|mandiri|livin|allo(?:\s?bank)?|jago|krom|neo\s?bank|bank\s?neo|bnc|saqu|super\s?bank|subank|line\s?bank|cimb|octo|bank\s?permata|danamon|d-bank|maybank|ocbc|uob|tmrw|wondr|muamalat|aladin|hibank|bank|kartu\s?kredit|credit\s?card|cc|debit
|spay\s?later|s?pay\s?later|spl|sp[ei]?later|gopay\s?later|gplater|gopaylater|paylater|kredivo|akulaku|indodana|atome|home\s?credit|hci|finmas|easycash|ada\s?kami|kredit|cicil\w*|nyicil|pinjol|pinjam\w*|pinjem\w*|ngutang|utang|hutang|spinjam|goto\s?finansial|tring|pegadaian|gadai|emas\s?digital|bunga\s\d|riba
|judi|judol|slot|togel|taruhan|kasino|casino|gacha\s?uang|crypto|kripto|saham|trading|forex
|bikini|lingerie|bra|bh|cd|seksi|sexy|bugil|telanjang|kondom|sange\w*|ngewe|kontol|memek|bokep|vcs|open\s?bo|coli|horny|desah)\b""")
P=re.compile(r"https?://|t\.me/|www\.|@\w{4,}|\b(?:\+?62|0)8\d[\d\s-]{6,}|\b\d{9,}\b|[\w.]+@[\w.]+\.\w+")
bersih=lambda t:bool(t) and not H.search(t) and not P.search(t)
F=collections.defaultdict(set);N0={}
if flags!='-':
    for l in open(flags):
        a=json.loads(l)
        if a[0]=='name': N0[a[1]]=a[2];continue
        F[a[0]].add((a[1],a[2] if len(a)>2 else 0))
S={x['m']:x for x in json.load(open(stories))} if stories!='-' else None
M=[json.loads(l) for l in open(src) if l.strip()];stat=collections.Counter()
seen=set();M=[m for m in M if not(m['id'] in seen or seen.add(m['id']))]
nama=lambda s:' '.join(re.sub(r'[\u034f\u115f\u1160\u3164\uffa0\u2800\u00ad\U0001f595\u200b-\u200f\u202a-\u202e\u2060-\u206f\ufeff]','',s or '').split())[:40]
for m in M:
    fl=F.get(m['id'],set())
    m['n']=nama(m.get('n') or N0.get(m['id']));m['_n']=m['n'] if m['n'] and bersih(m['n']) and ('n',0) not in fl else 'warga df'
    def ok(k,i,t):
        r=bersih(t) and (k,i) not in fl and (k,None) not in fl
        if not r: stat['dibuang_'+k]+=1
        return r
    if m.get('first') and not ok('first',0,m['first'][0]): m.pop('first')
    for k in('top','q','plog'):
        if m.get(k): m[k]=[x for i,x in enumerate(m[k]) if ok(k,i,x[0])]
        if not m.get(k): m.pop(k,None)
    if m.get('st'):
        s=S.get(m['st'][3]) if S is not None else {'t':'Judul contoh cerita','b':'x'}
        if s and ok('st',0,m['st'][0]) and bersih(s['t']) and bersih(s['b']): m['st']=[*m['st'][:3],0,s['t']]
        else: m.pop('st')
    if m.get('fr'): m['fr']=[f for f in m['fr'] if bersih(nama(f[1])) and nama(f[1]) and ('n',0) not in F.get(f[0],())]
    if m.get('gl'): m['gl']=[g[:3]+([g[3]] if len(g)>3 and g[3] and bersih(str(g[3])) and len(str(g[3]))<90 and False else []) for g in m['gl'] if g[1]!='v5' and bersih(g[0])]
met={'pesan':lambda m:m.get('c',0),'hadir':lambda m:m.get('d',0),'streak':lambda m:(m.get('streak')or[0])[0],'malam':lambda m:m.get('night',0),'subuh':lambda m:m.get('dawn',0),'beri':lambda m:m.get('givt',0),'dapat':lambda m:m.get('rcvt',0),'nangis':lambda m:m.get('cry',0),'bales':lambda m:m.get('rs',0),'dibales':lambda m:m.get('rr',0),'nol':lambda m:m.get('m0',0),'gercep':lambda m:-round(m['lat'][1]) if m.get('lat') else 0}
minv={'pesan':5,'hadir':3,'streak':3,'malam':5,'subuh':3,'beri':10,'dapat':10,'nangis':5,'bales':5,'dibales':5,'nol':3}
B=collections.defaultdict(list)
for k,f in met.items():
    L=[(f(m),m) for m in M if (m.get('lat') if k=='gercep' else f(m)>0)];L.sort(key=lambda x:(-x[0],x[1]['id']))
    V=[-v for v,_ in L];T=len(L);t3=[[m['_n'],abs(v)] for v,m in L[:3]]
    for i,(v,m) in enumerate(L):
        r=bisect.bisect_left(V,-v)+1
        if k=='gercep': m['lr']=[r,T]
        if k!='gercep' and v<minv[k]: continue
        if r>max(300,T*.4): continue
        lo=max(0,min(i-2,T-5));N=[[bisect.bisect_left(V,-a)+1,(x['n'] if x is m else x['_n']),abs(a),int(x is m)] for a,x in L[lo:lo+5]]
        B[m['id']].append((r/T,r,[k,r,T,abs(v),t3,N]))
keep='id n join c d hm jam bln streak gap min m0 twin hrf first firstx top q peak plog nfr giv givt rcv rcvt lat lr gl st night dawn rs'.split()
sql=open(out+'/d1.sql','w');sql.write('DROP TABLE IF EXISTS warga;\nDROP TABLE IF EXISTS foto;\nCREATE TABLE warga(id INTEGER PRIMARY KEY,j TEXT NOT NULL,f TEXT NOT NULL) WITHOUT ROWID;\nCREATE TABLE foto(id INTEGER PRIMARY KEY,b TEXT NOT NULL) WITHOUT ROWID;\n')
esc=lambda s:"'"+s.replace("'","''")+"'"
pj={};sz=[];av=set(int(f[:-5]) for f in os.listdir(avd) if f.endswith('.webp')) if avd!='-' else set();need=set()
for m in M:
    p={k:m[k] for k in keep if m.get(k) not in (None,'',[],{},0)};p.pop('id')
    p['bd']=[x[2] for x in sorted(B.get(m['id'],[]),key=lambda x:(x[0],x[1]))[:3]]
    fr=(m.get('fr') or [])[:8];p['fr']=[[nama(f[1]),f[2],f[3]] for f in fr];ids=[f[0] for f in fr][:5];need|=set(ids)&av
    j=json.dumps(p,ensure_ascii=False,separators=(',',':'));sz.append(len(j.encode()));pj[m['id']]=(p,ids)
    sql.write(f"INSERT INTO warga VALUES({m['id']},{esc(j)},{esc(','.join(map(str,ids)))});\n")
    stat['warga']+=1
    for k in('first','top','q','plog','st','lat','gl','bd','fr','min'): stat['ada_'+k]+=bool(p.get(k))
foto={i:base64.b64encode(open(f'{avd}/{i}.webp','rb').read()).decode() for i in need}
for i,b in foto.items(): sql.write(f"INSERT INTO foto VALUES({i},'{b}');\n")
sql.close();sz.sort();stat['foto']=len(foto)
want=[int(x) for x in os.environ.get('PREVIEW','').split(',') if x]
json.dump([{'m':pj[i][0],'a':['data:image/webp;base64,'+foto[k] if k in foto else 0 for k in pj[i][1]]} for i in want if i in pj],open(out+'/preview.json','w'),ensure_ascii=False)
json.dump({i:p for i,(p,_) in pj.items()},open(out+'/semua.json','w'),ensure_ascii=False)
print(json.dumps(stat,indent=0));print('byte p50/p95/max',sz[len(sz)//2],sz[len(sz)*95//100],sz[-1],'sql',os.path.getsize(out+'/d1.sql'))
