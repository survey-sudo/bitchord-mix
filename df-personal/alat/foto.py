"""foto semua kartu: python3 foto.py <folder pratinjau> <folder hasil> [lebar tinggi]"""
import sys,threading,functools,http.server,json,os
from playwright.sync_api import sync_playwright
d,o=sys.argv[1:3]
W,H=(int(sys.argv[3]),int(sys.argv[4])) if len(sys.argv)>4 else (390,844)
os.makedirs(o,exist_ok=True)
class Q(http.server.SimpleHTTPRequestHandler):
    def log_message(self,*a): pass
s=http.server.ThreadingHTTPServer(('127.0.0.1',0),functools.partial(Q,directory=d))
threading.Thread(target=s.serve_forever,daemon=True).start()
u=f'http://127.0.0.1:{s.server_port}/'
OVER="""()=>{const r=cur.getBoundingClientRect();return [...cur.querySelectorAll('h1,p,b,small,button,strong,article,a')].filter(e=>{const q=e.getBoundingClientRect();return q.width&&getComputedStyle(e).visibility!='hidden'&&(q.right>r.right+2||q.left<r.left-2||q.bottom>r.bottom+2)}).slice(0,3).map(e=>e.tagName+'.'+e.className+':'+e.textContent.slice(0,30))}"""
with sync_playwright() as p:
    b=p.chromium.launch(executable_path=os.environ.get('CHROME') or None,args=['--no-sandbox'])
    c=b.new_context(viewport={'width':W,'height':H},device_scale_factor=1,is_mobile=True,has_touch=True)
    g=c.new_page();err=[];log=[]
    g.on('pageerror',lambda e:err.append(str(e)))
    g.on('response',lambda r:r.status>=400 and err.append(f'{r.status} {r.url}'))
    g.goto(u);g.wait_for_selector('body.siap')
    n=g.evaluate("fetch('preview.json').then(r=>r.json()).then(x=>x.length)")
    shot=lambda i,k:g.screenshot(path=f'{o}/{i}-{k}.jpg',type='jpeg',quality=72)
    for i in range(n):
        g.evaluate(f'tutup();dfOrang({i})');g.wait_for_timeout(700);shot(i,'00-home')
        g.evaluate('showroom.hidden=true;parcel(0)');g.wait_for_timeout(600);shot(i,'01-parcel')
        N=g.evaluate('ensureDeck(0),W[0].s.length')
        g.evaluate('porch.hidden=true;buka(0,0);paused=true;state()')
        for k in range(N):
            g.evaluate(f'frontier=99;ke({k});paused=true;state()');g.wait_for_timeout(1900);shot(i,f'{k+2:02d}a')
            over=g.evaluate(OVER)
            adv=g.evaluate("!cur.matches('.stubPage')&&!!cur.advance?.()")
            if adv and g.evaluate('n')==k:
                g.wait_for_timeout(1500);shot(i,f'{k+2:02d}b')
            log.append([i,k,g.evaluate('W[0].s[%d].c||""'%k),over])
    json.dump({'err':err,'kartu':log},open(o+'/log.json','w'),indent=0)
    print('error',err[:10])
    for x in log:
        if x[3]: print(x)
    b.close()
