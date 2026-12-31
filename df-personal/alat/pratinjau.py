"""python3 pratinjau.py <preview.json> <folder baru>: salinan halaman + data pratinjau (privat)"""
import sys,shutil,pathlib
A=pathlib.Path(__file__).resolve().parent.parent;o=pathlib.Path(sys.argv[2])
shutil.copytree(A/'public',o,ignore=shutil.ignore_patterns('_headers'),dirs_exist_ok=True)
shutil.copy(sys.argv[1],o/'preview.json');shutil.copy(A/'preview/pratinjau.js',o/'pratinjau.js')
t=(o/'index.html').read_text()
t=t.replace('<meta name="df-bot" content="">','<meta name="df-preview" content="1">').replace('</body>','<script defer src="pratinjau.js"></script></body>')
(o/'index.html').write_text(t)
