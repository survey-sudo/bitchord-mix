"""members.jsonl (privat) -> d1.sql (privat) + preview.
pakai: python3 -I paket.py members.jsonl stories.json flags.jsonl|- avatars_dir|- out_dir
env: EXTRA=v2extra.jsonl (acara, balasan, post yang di-react)  PHOTOS=folder berisi photos.jsonl + photos/ID_K.webp  PREVIEW=id,id"""
import sys,json,re,base64,os,bisect,collections
src,stories,flags,avd,out=sys.argv[1:6];os.makedirs(out,exist_ok=True)
H=re.compile(r"""(?ix)\b(sea\s?bank|sibeng|blu(?:\s?bca)?|bca|bri|brimo|bni|btn|bsi|byond|bsya|btpn|jenius|mandiri|livin|allo(?:\s?bank)?|jago|krom|neo\s?bank|bank\s?neo|bnc|saqu|super\s?bank|subank|line\s?bank|cimb|octo|bank\s?permata|danamon|d-bank|maybank|ocbc|uob|tmrw|wondr|muamalat|aladin|hibank|bank|kartu\s?kredit|credit\s?card|cc|debit
|spay\s?later|s?pay\s?later|spl|sp[ei]?later|gopay\s?later|gplater|gopaylater|paylater|kredivo|akulaku|indodana|atome|home\s?credit|hci|finmas|easycash|ada\s?kami|kredit|cicil\w*|nyicil|pinjol|pinjam\w*|pinjem\w*|ngutang|utang|hutang|spinjam|goto\s?finansial|tring|pegadaian|gadai|emas\s?digital|bunga\s\d|riba
|dacil|(?:toped|tokped|tokopedia|shopee|traveloka|blibli|grab|gopay)\s?card|dana\s?cic\w*|bina|bina\s?digital|gpl|spl|allo\s?box|briva|gopay\s?next|juday
|bandar|judi|judol|slot|togel|taruhan|kasino|casino|gacha\s?uang|crypto|kripto|saham|trading|forex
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
nama0=lambda s:' '.join(re.sub(r'\U0001f595[\U0001f3fb-\U0001f3ff]?|[\u034f\u115f\u1160\u3164\uffa0\u2800\u00ad\U0001f595\u200b-\u200f\u202a-\u202e\u2060-\u206f\ufeff]','',s or '').split())[:40]
def nama(s):  # tulisan jualan di belakang nama (wtt/wts/wtb ...) nggak ikut
    s=nama0(s);b=re.sub(r'[\s|/,;:(\[~•·–—-]*(?<![A-Za-z])(?:wts|wtt|wtb)(?![A-Za-z]).*$','',s,flags=re.I).strip();return b if re.search(r'\w',b) else s
sys.path.insert(0,os.path.dirname(os.path.abspath(__file__)))
from gelar import gelar
print('gelar',dict(gelar(M)))
orig={m['id']:[t[0] for t in m.get('top',[])] for m in M}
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
        if s and ok('st',0,m['st'][0]) and bersih(s['t']): m['st']=[*m['st'][:3],0,s['t']]
        else: m.pop('st')
    if m.get('fr'): m['fr']=[f for f in m['fr'] if bersih(nama(f[1])) and nama(f[1]) and ('n',0) not in F.get(f[0],())]
    m['gl']=[g for g in m['gl'] if bersih(g[0])] or [['anak df','dasar',0,'']]
X={}
if os.environ.get('EXTRA'):
    for l in open(os.environ['EXTRA']):
        if l.strip(): a=json.loads(l);X[a['id']]=a
PD=os.environ.get('PHOTOS','');PH=collections.defaultdict(list)
if PD:
    for l in open(PD+'/photos.jsonl'):
        if l.strip(): a=json.loads(l);PH[a['id']].append(a)
top0={}
for m in M:
    x=X.get(m['id'],{})
    ev=[[e[0],e[1] if bersih(e[1]) else '',e[2],e[3],e[4] or ''] for e in x.get('ev',[]) if not e[1] or bersih(e[1])]
    ev=[e for e in ev if e[1] or e[4]]
    if ev: m['ev']=ev[:6];m['evn']=max(x.get('evn',0),len(ev))
    rp=[a for a in x.get('rp',[]) if bersih(a[0])]
    if rp: m['rp']=[[a[0],nama(a[1]) if bersih(nama(a[1])) else '',*a[2:]] for a in rp[:1]]
    tr=x.get('tr') or [];o=orig.get(m['id'],[])
    if m.get('top'):  # chat andalan: utamakan yang ada balasannya, ada isinya, dan belum tampil di label paket
        L=[];lain={a.get('cap') for a in PH.get(m['id'],[])}|{e[1] for e in ev}
        for j,t in enumerate(m['top']):
            i=o.index(t[0]) if t[0] in o else -1;b=tr[i] if 0<=i<len(tr) else None
            if not(b and bersih(b[0]) and bersih(nama(b[1]))): b=None
            L.append((2*bool(b)+2*(len(t[0])>=25)+3*(j>=3)-4*(t[0] in lain),-j,b))
        _,j,b=max(L,key=lambda x:x[:2])
        if j: m['an']=-j
        if b: m['tr']=[[b[0],nama(b[1])]]
def polos(v):  # emoji premium cuma punya nomor, bukan gambar
    if isinstance(v,str): return '' if re.match(r'custom:\d|ReactionCustomEmoji',v) else v
    return [polos(x) for x in v] if isinstance(v,list) else v
met={'pesan':lambda m:m.get('c',0),'hadir':lambda m:m.get('d',0),'streak':lambda m:(m.get('streak')or[0])[0],'malam':lambda m:m.get('night',0),'subuh':lambda m:m.get('dawn',0),'beri':lambda m:m.get('givt',0),'dapat':lambda m:m.get('rcvt',0),'nangis':lambda m:m.get('cry',0),'bales':lambda m:m.get('rs',0),'dibales':lambda m:m.get('rr',0),'nol':lambda m:m.get('m0',0),'gercep':lambda m:-round(m['lat'][1]) if m.get('lat') else 0}
minv={'pesan':5,'hadir':3,'streak':3,'malam':5,'subuh':3,'beri':10,'dapat':10,'nangis':5,'bales':5,'dibales':5,'nol':3}
B=collections.defaultdict(list)
for k,f in met.items():
    L=[(f(m),m) for m in M if (m.get('lat') if k=='gercep' else f(m)>0)];L.sort(key=lambda x:(-x[0],x[1]['id']))
    V=[-v for v,_ in L];T=len(L);t3=[[m['_n'],abs(v),m['id']] for v,m in L[:3]]
    for i,(v,m) in enumerate(L):
        r=bisect.bisect_left(V,-v)+1
        if k=='gercep': m['lr']=[r,T]
        if k!='gercep' and v<minv[k]: continue
        if r>max(300,T*.4): continue
        lo=max(0,min(i-2,T-5));N=[[bisect.bisect_left(V,-a)+1,(x['n'] if x is m else x['_n']),abs(a),int(x is m),x['id']] for a,x in L[lo:lo+5]]
        B[m['id']].append((r/T,r,[k,r,T,abs(v),t3,N]))
keep='id n join c d hm jam bln streak gap min m0 twin hrf first firstx top q peak plog nfr giv givt rcv rcvt lat lr gl st night dawn rs ev evn rp tr an'.split()
sql=open(out+'/d1.sql','w');sql.write('DROP TABLE IF EXISTS warga;\nDROP TABLE IF EXISTS foto;\nCREATE TABLE warga(id INTEGER PRIMARY KEY,j TEXT NOT NULL,f TEXT NOT NULL) WITHOUT ROWID;\nCREATE TABLE foto(id INTEGER PRIMARY KEY,b TEXT NOT NULL) WITHOUT ROWID;\n')
esc=lambda s:"'"+s.replace("'","''")+"'"
fsql=open(out+'/foto.sql','w') if PD else None
if fsql: fsql.write('DROP TABLE IF EXISTS fotoku;\nCREATE TABLE fotoku(id INTEGER NOT NULL,k INTEGER NOT NULL,b BLOB NOT NULL,PRIMARY KEY(id,k)) WITHOUT ROWID;\n')
want=[int(x) for x in os.environ.get('PREVIEW','').split(',') if x];PF=collections.defaultdict(list)
pj={};sz=[];av=set(int(f[:-5]) for f in os.listdir(avd) if f.endswith('.webp')) if avd!='-' else set();need=set()
for m in M:
    p={k:m[k] for k in keep if m.get(k) not in (None,'',[],{},0)};p.pop('id')
    p['bd']=[x[2] for x in sorted(B.get(m['id'],[]),key=lambda x:(x[0],x[1]))[:3]]
    ph=[]
    for a in sorted(PH.get(m['id'],[]),key=lambda a:a['k']):
        f=f"{PD}/photos/{m['id']}_{a['k']}.webp"
        if len(ph)==3 or not os.path.exists(f): continue
        b=open(f,'rb').read()
        if len(b)>46000: stat['foto_kebesaran']+=1;continue
        fsql.write(f"INSERT INTO fotoku VALUES({m['id']},{len(ph)},X'{b.hex()}');\n")
        c=a.get('cap') or '';ph.append([a['d'],a['r'],a.get('e') or '',c[:120] if bersih(c) else '']);stat['foto_warga']+=1
        if m['id'] in want: PF[m['id']].append('data:image/webp;base64,'+base64.b64encode(b).decode())
    if ph: p['ph']=ph
    fr=(m.get('fr') or [])[:8];p['fr']=[[nama(f[1]),f[2],f[3]] for f in fr];ids=[f[0] for f in fr]+[m['id']]
    if p.get('bd'):  # foto di papan pertama saja; angka terakhir = urutan foto
        def ke(i):
            if i not in av: return -1
            if i not in ids: ids.append(i)
            return ids.index(i)
        k,r,T,v,t3,N=p['bd'][0];p['bd']=[[k,r,T,v,[[*x[:2],ke(x[2])] for x in t3],[[*x[:4],ke(x[4])] for x in N]]]+[[*b[:4],[],[]] for b in p['bd'][1:]]
    p['af']=len(fr);need|=set(ids)&av
    for k,v in p.items():
        if isinstance(v,list): p[k]=polos(v)
    j=json.dumps(p,ensure_ascii=False,separators=(',',':'));sz.append(len(j.encode()));pj[m['id']]=(p,ids)
    sql.write(f"INSERT INTO warga VALUES({m['id']},{esc(j)},{esc(','.join(map(str,ids)))});\n")
    stat['warga']+=1
    for k in('first','top','q','plog','st','lat','gl','bd','fr','min','ev','rp','tr','ph'): stat['ada_'+k]+=bool(p.get(k))
foto={i:base64.b64encode(open(f'{avd}/{i}.webp','rb').read()).decode() for i in need}
for i,b in foto.items(): sql.write(f"INSERT INTO foto VALUES({i},'{b}');\n")
sql.close();sz.sort();stat['foto']=len(foto)
json.dump([{'m':pj[i][0],'a':['data:image/webp;base64,'+foto[k] if k in foto else 0 for k in pj[i][1]],'p':PF.get(i,[])} for i in want if i in pj],open(out+'/preview.json','w'),ensure_ascii=False)
json.dump({i:p for i,(p,_) in pj.items()},open(out+'/semua.json','w'),ensure_ascii=False)
print(json.dumps(stat,indent=0));print('byte p50/p95/max',sz[len(sz)//2],sz[len(sz)*95//100],sz[-1],'sql',os.path.getsize(out+'/d1.sql'))
