"""Gelar buat semua warga, cuma dari daftar yang dipertahankan Hafizh dan aturan yang tertulis di sana.
gelar(M) mengisi m['gl'] = [[nama, jenis, jumlah warga, fakta], ...]; yang pertama = gelar utama (paling cocok)."""
import math,datetime,collections
T=lambda n:f"{n:,}".replace(',','.')
BLN='Jan Feb Mar Apr Mei Jun Jul Agu Sep Okt Nov Des'.split()
def gelar(M):
    N=len(M);rk={}
    def pos(k,f):
        L=sorted(((f(m),m['id']) for m in M if f(m)>0),reverse=True);rk[k]={i:(j+1,v) for j,(v,i) in enumerate(L)}
    rc=lambda e:lambda m:(m.get('rcv') or {}).get(e,0)
    gv=lambda e:lambda m:(m.get('giv') or {}).get(e,0)
    def tgl(m,f): return sum(v for k,v in (m.get('hm') or {}).items() if f(int(k[:2]),int(k[3:])))
    kembar=lambda a,b:a==b
    gajian=lambda a,b:24<=b<=27
    akhir=lambda a,b:datetime.date(2026,a,b).weekday()>=5
    subuh=lambda m:sum((m.get('jam') or [0]*24)[4:7])
    pos('c',lambda m:m.get('c',0));pos('rcvt',lambda m:m.get('rcvt',0));pos('rs',lambda m:m.get('rs',0));pos('m0',lambda m:m.get('m0',0));pos('dawn',lambda m:m.get('dawn',0))
    pos('tawa',rc('🤣'));pos('batu',rc('🗿'));pos('nangis',gv('😭'));pos('api',gv('🔥'));pos('jempol',gv('👍'));pos('givt',lambda m:m.get('givt',0));pos('catat',rc('✍'))
    pos('kembar',lambda m:tgl(m,kembar));pos('gaji',lambda m:tgl(m,gajian));pos('akhir',lambda m:tgl(m,akhir));pos('subuh',subuh)
    pos('lat',lambda m:1/(1+m['lat'][1]) if m.get('lat') and m['lat'][0]>=20 else 0)
    # gelar lama yang ada angkanya: nama -> (ukuran, kalimat fakta)
    UK={'Tukang Yapping Handal':('c','{} pesan'),'seleb df':('rcvt','{} reaksi'),'komika df':('tawa','{} 🤣'),'yg bnr ajh bg 🗿':('batu','{} 🗿'),'Penangis Handal':('nangis','{} 😭'),'lebih sering nyaut':('rs','{} balasan'),'nongol pas jam 00':('m0','{} pesan pas 00.00'),'masih melek jam 3':('dawn','{} pesan jam 3 pagi'),'nongol pas tanggal kembar':('kembar','{} pesan'),'nongol pas gajian':('gaji','{} pesan'),'nongol pas weekend':('akhir','{} pesan'),'early bird':('subuh','{} pesan subuh'),'tim riek api':('api','{} 🔥'),'tukang jempol':('jempol','{} 👍'),'dikit-dikit react':('givt','{} reaksi'),'tim nyimak':('givt','{} reaksi'),'catatan penting ✍️':('catat','{} ✍️'),'react kilat':('lat','')}
    cnt=collections.Counter();tambah={}
    for m in M:
        c,d=m.get('c',0),m.get('d',0);J=m.get('jam') or [0]*24;B=m.get('bln') or [0]*12;g=m.get('givt',0);giv=m.get('giv') or {};rcv={k:v for k,v in (m.get('rcv') or {}).items() if k!='custom'}
        join=str(m.get('join') or '');A=[]
        def add(n,k,ok): 
            if ok: A.append([n,'bersama',0,k])
        add('Tukang Yapping Handal',T(c)+' pesan',c>1500)
        mx=max([t[2] for t in m.get('top',[])] or [0]);add('Pemenang JP',T(mx)+' reaksi di satu chat',mx>=80)
        add('Kapan Tidur?',f'aktif di {sum(1 for x in J if x)} jam berbeda',sum(1 for x in J if x)>=22)
        k=tgl(m,kembar);add('nongol pas tanggal kembar',T(k)+' pesan',k>=3 and k/c>=.2)
        k=m.get('m0',0);add('nongol pas jam 00',T(k)+' pesan pas 00.00',k>=2 and k/c>=.2)
        k=m.get('dawn',0);add('masih melek jam 3',T(k)+' pesan jam 3 pagi',k>=2 and k/c>=.2)
        k=subuh(m);add('early bird',T(k)+' pesan subuh',k>=3 and k/c>=.25)
        k=tgl(m,gajian);add('nongol pas gajian',T(k)+' pesan',k>=4 and k/c>=.35)
        k=tgl(m,akhir);add('nongol pas weekend',T(k)+' pesan',k>=5 and k/c>=.5)
        k=m.get('rs',0);add('lebih sering nyaut',T(k)+' balasan',c>=5 and k/c>=.6)
        gp=(m.get('gap') or [0])[0];add('ngilang lama terus balik',T(gp)+' hari hilang',gp>=21 and d>=4)
        add('Pensiun Diam-Diam','rame sampai '+BLN[max((i for i,x in enumerate(B) if x>=sum(B)*.08),default=0)],c>=40 and sum(B[9:])<=c*.04)
        if giv:
            e=max(giv,key=giv.get);s=giv[e]/max(1,g)
            add('Penangis Handal',T(giv[e])+' 😭',e=='😭' and giv[e]>=5 and s>=.4);add('tim riek api',T(giv[e])+' 🔥',e=='🔥' and giv[e]>=5 and s>=.5);add('Tukang Jempol',T(giv[e])+' 👍',e=='👍' and giv[e]>=5 and s>=.5)
        add('tim nyimak',f'{T(g)} reaksi, {T(c)} pesan',g>=5 and g>c)
        if rcv:
            e=max(rcv,key=rcv.get);s=rcv[e]/sum(rcv.values())
            for em,n in(('🤣','komika df'),('🗿','yg bnr ajh bg 🗿'),('💯','Seratus Buat Kamu'),('🤝','Relatable Bgt'),('👎','knp ak didislek 👎'),('✍','catatan penting ✍️')): add(n,T(rcv[e])+' '+em,e==em and rcv[e]>=5 and s>=.5)
        add('Jarang React',T(g)+' reaksi setahun',1<=g<=3)
        add('Mampir Sekali',f'{d} hari' if d else '',1<=d<=2)
        baru=join.startswith('2026');add('Tahun Pertamaku di DF','sejak '+str(int(join[8:10]))+' '+BLN[int(join[5:7])-1] if baru and len(join)>=10 else '',baru)
        add('Warga Lama','ada dari 2025',join[:4]<='2025' and join[:2]=='20' and sum(B[9:])>0)
        tambah[m['id']]=A
    low=lambda s:s.lower()
    for m in M:
        G=[list(g[:3])+[''] for g in (m.get('gl') or []) if g[1]!='v5'];ada={low(g[0]) for g in G};asli=len(G)
        if asli<4: G+=[a for a in tambah[m['id']] if low(a[0]) not in ada]
        if not G: G=[['anak df','dasar',0,'']]
        m['_a']=asli;m['gl']=G
        for g in G: cnt[low(g[0])]+=1
    st=collections.Counter()
    UL={low(k):v for k,v in UK.items()}
    LEMAH={'warga lama':9e3,'tahun pertamaku di df':8e3,'jarang react':6e3,'mampir sekali':5e3,'anak df':1e4,'pensiun diam-diam':900,'ngilang lama terus balik':1500}
    for m in M:
        for g in m['gl']:
            g[2]=cnt[low(g[0])];u=UL.get(low(g[0]));r=None
            if u:
                p=rk[u[0]].get(m['id']);
                if p:
                    r=p[0]
                    if not g[3] and u[1]: g[3]=u[1].format(T(p[1]))
                    if u[0]=='lat': g[3]=f"{round(m['lat'][1])} detik"
            nk=low(g[0]);s=0 if g[1]=='unik' else .5 if g[1]=='khusus' else LEMAH.get(nk) or (min(r,g[2]) if r else g[2]*1.2)
            g.append(s)
        m['gl'].sort(key=lambda g:g[4]);m['gl']=[g[:4] for g in m['gl'][:9]]
        k=m.pop('_a');st['asli' if k else 'dasar' if m['gl'][0][1]=='dasar' else 'dari aturan']+=1;st['n%d'%min(9,len(m['gl']))]+=1
    return st
if __name__=='__main__':
    import json,sys
    M=[json.loads(l) for l in open(sys.argv[1])];print(gelar(M))
    C=collections.Counter(m['gl'][0][0] for m in M);print(C.most_common(45))
    for m in M[:12]:print(m['n'],m.get('c'),m['gl'])
