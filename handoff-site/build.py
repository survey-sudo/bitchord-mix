#!/usr/bin/env python3
"""Build handoff-site/index.html from the nine source .md files, verbatim.

Rendered view: Markdown -> HTML (headings, tables, code, lists, quotes).
Audit copy: every document also carries a <details> with the escaped raw
.md, so no converter behaviour can silently drop a character.
"""
import html, re, pathlib

ROOT = pathlib.Path("/home/boxes/bitchord-mix")
OUT = ROOT / "handoff-site/index.html"

DOCS = [
    ("A", "01", "TRANSCRIPT", ROOT / "ai-studio-transcript/01-automix-engine-deep-dive.md", "#E1EBF7", False),
    ("B", "02", "TRANSCRIPT", ROOT / "ai-studio-transcript/02-apk-audit-feasibility.md", "#FFFDF5", False),
    ("C", "03", "TRANSCRIPT", ROOT / "ai-studio-transcript/03-vc101-defect-audit-and-vc102-blueprint.md", "#FFF6EF", False),
    ("D", "04", "TRANSCRIPT", ROOT / "ai-studio-transcript/04-apple-automix-seven-videos-dissection.md", "#E1EBF7", False),
    ("E", "05", "TRANSCRIPT", ROOT / "ai-studio-transcript/05-gate-a-verdict-and-vc102-handoff-kit.md", "#292B30", True),
    ("F", "06", "SPEC", ROOT / "vc102-spec/00_ORCHESTRATOR_RULES.md", "#FFFDF5", False),
    ("G", "07", "SPEC", ROOT / "vc102-spec/01_VC102_BUGFIX_WORK_ORDERS.md", "#E1EBF7", False),
    ("H", "08", "SPEC", ROOT / "vc102-spec/02_VC102_MUSICAL_ENGINE_SPEC.md", "#FFF6EF", False),
    ("I", "09", "SPEC", ROOT / "vc102-spec/03_VC102_ACCEPTANCE_HARNESS.md", "#FFFDF5", False),
]

def inline(text):
    # protect code spans
    codes = []
    def stash(m):
        codes.append(m.group(1))
        return f"\x00{len(codes)-1}\x00"
    text = re.sub(r"`([^`]+)`", stash, text)
    text = html.escape(text, quote=False)
    # links [text](url) — sources contain no external URLs; keep as text link
    text = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", r'<a href="\2">\1</a>', text)
    text = re.sub(r"\*\*([^*]+)\*\*", r"<strong>\1</strong>", text)
    text = re.sub(r"(?<!\*)\*([^*\n]+)\*(?!\*)", r"<em>\1</em>", text)
    text = re.sub(r"(?<!_)__([^_]+)__(?!_)", r"<strong>\1</strong>", text)
    text = re.sub(r"(?<!\w)_([^_\n]+)_(?!\w)", r"<em>\1</em>", text)
    def restore(m):
        return f"<code>{html.escape(codes[int(m.group(1))], quote=False)}</code>"
    text = re.sub(r"\x00(\d+)\x00", restore, text)
    return text

def slug(s, n):
    s = re.sub(r"[^a-z0-9]+", "-", s.lower()).strip("-")
    return f"{n}-{s[:60]}" if s else f"{n}-x"

def render_list(items):
    """items: list of (indent, ordered, text). Returns nested HTML."""
    out = []
    stack = []  # list of (indent, tag)
    def close_to(level_indent):
        while stack and stack[-1][0] > level_indent:
            ind, tag = stack.pop()
            out.append(f"</li></{tag}>")
    for indent, ordered, text in items:
        tag = "ol" if ordered else "ul"
        # close deeper levels
        while stack and indent < stack[-1][0]:
            ind, t = stack.pop()
            out.append(f"</li></{t}>")
        if not stack or indent > stack[-1][0]:
            out.append(f"<{tag}>")
            stack.append((indent, tag))
        elif indent == stack[-1][0] and stack[-1][1] != tag:
            ind, t = stack.pop()
            out.append(f"</li></{t}>")
            out.append(f"<{tag}>")
            stack.append((indent, tag))
        else:
            out.append("</li>")
        out.append(f"<li>{inline(text)}")
    while stack:
        ind, t = stack.pop()
        out.append(f"</li></{t}>")
    return "".join(out)

def md_to_html(md, docid):
    lines = md.split("\n")
    out = []
    i = 0
    n = len(lines)
    heading_n = 0
    while i < n:
        line = lines[i]
        stripped = line.strip()
        # fenced code
        if stripped.startswith("```"):
            lang = stripped[3:].strip()
            buf = []
            i += 1
            while i < n and not lines[i].strip().startswith("```"):
                buf.append(lines[i]); i += 1
            i += 1
            out.append(f'<pre class="codeblock" data-lang="{html.escape(lang, quote=True)}"><code>{html.escape(chr(10).join(buf), quote=False)}</code></pre>')
            continue
        if not stripped:
            i += 1; continue
        # heading
        m = re.match(r"^(#{1,6})\s+(.*)$", stripped)
        if m:
            lvl = len(m.group(1)); txt = m.group(2).strip()
            heading_n += 1
            out.append(f'<h{lvl} id="{slug(txt, docid+"-h"+str(heading_n))}">{inline(txt)}</h{lvl}>')
            i += 1; continue
        # hr
        if re.match(r"^([-*_])(\s*\1){2,}\s*$", stripped):
            out.append('<div class="stars" aria-hidden="true">* * *</div>')
            i += 1; continue
        # table
        if stripped.startswith("|") and i + 1 < n and re.match(r"^\|?[\s:|-]+\|[\s:|-]*$", lines[i+1].strip()) and "-" in lines[i+1]:
            def cells(s):
                s = s.strip()
                if s.startswith("|"): s = s[1:]
                if s.endswith("|"): s = s[:-1]
                return [c.strip() for c in s.split("|")]
            head = cells(stripped); i += 2; rows = []
            while i < n and lines[i].strip().startswith("|"):
                rows.append(cells(lines[i].strip())); i += 1
            th = "".join(f"<th>{inline(c)}</th>" for c in head)
            trs = "".join("<tr>" + "".join(f"<td>{inline(c)}</td>" for c in r) + "</tr>" for r in rows)
            out.append(f'<div class="tablewrap"><table><thead><tr>{th}</tr></thead><tbody>{trs}</tbody></table></div>')
            continue
        # blockquote
        if stripped.startswith(">"):
            buf = []
            while i < n and lines[i].strip().startswith(">"):
                buf.append(re.sub(r"^\s*>\s?", "", lines[i])); i += 1
            # split into paragraphs on blank quote lines
            paras, cur = [], []
            for b in buf:
                if not b.strip():
                    if cur: paras.append(" ".join(cur)); cur = []
                else:
                    cur.append(b.strip())
            if cur: paras.append(" ".join(cur))
            inner = "".join(f"<p>{inline(p)}</p>" for p in paras)
            out.append(f"<blockquote>{inner}</blockquote>")
            continue
        # list block
        lm = re.match(r"^(\s*)(?:([-+*])|(\d+)[.)])\s+(.*)$", line)
        if lm:
            items = []
            while i < n:
                mm = re.match(r"^(\s*)(?:([-+*])|(\d+)[.)])\s+(.*)$", lines[i])
                if not mm:
                    # continuation line indented under item
                    if lines[i].strip() and lines[i].startswith(" ") and items:
                        items[-1] = (items[-1][0], items[-1][1], items[-1][2] + " " + lines[i].strip())
                        i += 1; continue
                    break
                indent = len(mm.group(1).expandtabs(4))
                items.append((indent, bool(mm.group(3)), mm.group(4).strip()))
                i += 1
            out.append(render_list(items))
            continue
        # paragraph: accumulate until blank/block
        buf = [stripped]; i += 1
        while i < n:
            s = lines[i].strip()
            if not s: break
            if re.match(r"^(#{1,6})\s+", s): break
            if s.startswith("```") or s.startswith(">") or s.startswith("|"): break
            if re.match(r"^(\s*)(?:([-+*])|(\d+)[.)])\s+", lines[i]): break
            if re.match(r"^([-*_])(\s*\1){2,}\s*$", s): break
            buf.append(s); i += 1
        out.append(f"<p>{inline(' '.join(buf))}</p>")
    return "\n".join(out)

def first_title(md):
    for line in md.split("\n"):
        s = line.strip()
        if s:
            return re.sub(r"^#+\s*", "", s)
    return ""

CSS = r"""
:root{
  --field:#E1EBF7; --paper:#FFFDF5; --peach:#FFF6EF; --slate:#292B30;
  --ink:#1B322D; --lime:#CBE25B; --yellow:#FFD330; --pink:#FA6D80;
  --c1:#FD4955; --c2:#FF7A78; --c3:#FFA593; --c4:#FFF1C4;
  --measure:70ch; --ease:cubic-bezier(.22,1,.36,1);
}
*{box-sizing:border-box}
html{scroll-behavior:smooth}
body{margin:0;background:var(--field);color:var(--ink);font-family:"Onest",system-ui,sans-serif;font-size:17px;line-height:1.75;transition:background .3s var(--ease)}
::selection{background:var(--lime);color:var(--ink)}
a{color:inherit;text-underline-offset:3px}
.mono{font-family:"Geist Mono",monospace;text-transform:uppercase;letter-spacing:.08em}
.rail{position:fixed;left:0;top:0;bottom:0;width:64px;z-index:40;display:flex;flex-direction:column;align-items:center;border-right:1px solid var(--ink);background:var(--paper)}
.rail .rail-top{font-family:"Geist Mono",monospace;font-size:10px;letter-spacing:.1em;writing-mode:vertical-rl;padding:16px 0;color:var(--ink)}
.rail nav{display:flex;flex-direction:column;gap:2px;margin-top:8px}
.rail button{font-family:"Geist Mono",monospace;font-size:13px;width:44px;height:44px;border:1px solid transparent;background:transparent;color:var(--ink);cursor:pointer;transition:transform .3s var(--ease),opacity .3s var(--ease),background .3s var(--ease)}
.rail button:hover{background:var(--lime)}
.rail button:active{transform:translateY(1px) scale(.985)}
.rail button[aria-current="true"]{background:var(--lime);border-color:var(--ink)}
.rail .rail-foot{margin-top:auto;font-family:"Geist Mono",monospace;font-size:9px;writing-mode:vertical-rl;padding:16px 0}
main{margin-left:64px}
/* hero */
.hero{min-height:100dvh;display:grid;grid-template-columns:64px minmax(0,1fr) 300px;border-bottom:1px solid var(--ink);background:var(--paper)}
.hero-eyebrow{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.12em;text-transform:uppercase;writing-mode:vertical-rl;padding:24px 0;border-right:1px solid var(--ink)}
.hero-main{padding:clamp(24px,6vw,72px);display:flex;flex-direction:column;justify-content:center;max-width:900px}
.hero-main .eyebrow{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.12em;text-transform:uppercase;margin:0 0 24px}
.hero h1{font-family:"Instrument Serif",serif;font-style:italic;font-weight:400;font-size:clamp(44px,8vw,96px);line-height:1.02;margin:0 0 28px;letter-spacing:-.01em;animation:heroReveal 1.4s steps(24,end) both}
@keyframes heroReveal{from{opacity:0;clip-path:inset(0 100% 0 0)}to{opacity:1;clip-path:inset(0 0 0 0)}}
.hero-sub{max-width:52ch;margin:0 0 36px;font-size:17px}
.hero-meta{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.08em;text-transform:uppercase;border-top:1px dashed var(--ink);padding-top:16px;display:flex;gap:24px;flex-wrap:wrap}
.hero-side{border-left:1px solid var(--ink);padding:24px;display:flex;flex-direction:column;gap:24px;align-items:flex-start}
.bloom{position:relative;width:132px;height:132px;flex:none}
.bloom .core{position:absolute;left:50%;top:50%;width:22px;height:22px;margin:-11px 0 0 -11px;border-radius:50%;background:var(--lime);border:1px solid var(--ink);z-index:2}
.bloom .petal{position:absolute;left:50%;top:50%;width:56px;height:56px;border:1px solid var(--ink);transition:transform .3s var(--ease),opacity .3s var(--ease)}
.bloom .p1{border-radius:100% 4px 100% 4px;background:var(--c1);transform:translate(-8%,-92%) rotate(0deg)}
.bloom .p2{border-radius:4px 100% 4px 100%;background:var(--c2);transform:translate(8%,-92%) rotate(0deg)}
.bloom .p3{border-radius:100% 4px 4px 100%;background:var(--c3);transform:translate(-8%,8%) rotate(0deg)}
.bloom .p4{border-radius:4px 4px 4px 100%;background:var(--c4);transform:translate(8%,8%) rotate(0deg)}
.bloom:hover .p1{transform:translate(-38%,-122%) rotate(-18deg)}
.bloom:hover .p2{transform:translate(38%,-122%) rotate(18deg)}
.bloom:hover .p3{transform:translate(-38%,22%) rotate(-12deg)}
.bloom:hover .p4{transform:translate(38%,22%) rotate(12deg)}
.side-note{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.06em;text-transform:uppercase;line-height:1.9}
.stars{font-family:"Geist Mono",monospace;letter-spacing:.6em;text-align:center;padding:8px 0;color:var(--ink)}
.dash{border:none;border-top:1px dashed var(--ink);margin:0}
/* document sections */
.doc{border-bottom:1px solid var(--ink);padding:clamp(32px,5vw,64px) clamp(16px,4vw,48px);animation:docIn .6s var(--ease) both;animation-delay:calc(var(--i) * 80ms)}
@keyframes docIn{from{opacity:0;transform:translateY(12px)}to{opacity:1;transform:translateY(0)}}
.doc-grid{display:grid;grid-template-columns:96px minmax(0,1fr) 300px;gap:40px;max-width:1280px;margin:0 auto}
.doc-num{font-family:"Instrument Serif",serif;font-style:italic;font-size:72px;line-height:.9}
.doc-letter{font-family:"Geist Mono",monospace;font-size:12px;letter-spacing:.14em;text-transform:uppercase}
.doc-body{max-width:var(--measure);min-width:0}
.doc-body h1{font-family:"Instrument Serif",serif;font-weight:400;font-size:clamp(30px,4vw,44px);line-height:1.12;margin:0 0 20px}
.doc-body h2{font-family:"Instrument Serif",serif;font-weight:400;font-size:28px;line-height:1.2;margin:40px 0 12px}
.doc-body h3{font-size:19px;margin:32px 0 8px}
.doc-body h4,.doc-body h5,.doc-body h6{font-size:16px;margin:24px 0 8px}
.doc-body p{margin:0 0 16px}
.doc-body ul,.doc-body ol{margin:0 0 20px;padding-left:26px}
.doc-body li{margin:0 0 8px}
.doc-body blockquote{margin:0 0 20px;padding:4px 0 4px 20px;border-left:3px solid var(--lime)}
.doc-body blockquote p{margin:0 0 8px}
.doc-body code{font-family:"Geist Mono",monospace;font-size:.86em;background:var(--peach);border:1px solid var(--ink);padding:1px 5px}
.doc-body .codeblock{background:var(--slate);color:var(--paper);border:1px solid var(--ink);padding:20px;overflow-x:auto;font-family:"Geist Mono",monospace;font-size:13px;line-height:1.7;margin:0 0 20px}
.doc-body .codeblock code{background:transparent;border:none;padding:0;color:inherit}
.tablewrap{overflow-x:auto;margin:0 0 24px;border:1px solid var(--ink);background:var(--paper)}
.doc-body table{border-collapse:collapse;width:100%;font-size:12.5px;line-height:1.6}
.doc-body th,.doc-body td{border:1px solid var(--ink);padding:8px 10px;text-align:left;vertical-align:top}
.doc-body th{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.06em;text-transform:uppercase;background:var(--peach)}
.doc-body td{font-family:"Geist Mono",monospace}
.doc-side{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.06em;text-transform:uppercase;line-height:2;border-top:1px dashed var(--ink);padding-top:16px;align-self:start;position:sticky;top:24px}
.doc-side .k{opacity:.65}
.raw{margin-top:40px;border-top:1px dashed var(--ink)}
.raw summary{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.1em;text-transform:uppercase;cursor:pointer;padding:14px 0;transition:opacity .3s var(--ease)}
.raw summary:active{transform:translateY(1px) scale(.985)}
.raw pre{background:var(--slate);color:var(--paper);border:1px solid var(--ink);padding:20px;overflow:auto;max-height:560px;font-family:"Geist Mono",monospace;font-size:12px;line-height:1.7;white-space:pre-wrap;word-break:break-word}
.doc.dark{background:var(--slate);color:var(--paper)}
.doc.dark .doc-body code{background:var(--ink);color:var(--paper)}
.doc.dark .tablewrap{background:var(--slate)}
.doc.dark .doc-body th{background:var(--ink);color:var(--paper)}
.doc.dark .doc-body .codeblock{background:var(--ink)}
.doc.dark .raw pre{background:var(--ink)}
.doc.dark .stars,.doc.dark .dash{color:var(--paper);border-color:var(--paper)}
footer{padding:48px clamp(16px,4vw,48px);background:var(--paper);border-top:1px solid var(--ink)}
footer .cols{display:grid;grid-template-columns:1fr 1fr 1fr;gap:32px;max-width:1280px;margin:0 auto}
footer p{font-family:"Geist Mono",monospace;font-size:11px;letter-spacing:.06em;text-transform:uppercase;line-height:2;margin:0}
@media (max-width:1100px){
  .hero{grid-template-columns:64px minmax(0,1fr)}
  .hero-side{display:none}
  .doc-grid{grid-template-columns:72px minmax(0,1fr)}
  .doc-side{grid-column:2;position:static}
}
@media (max-width:768px){
  body{font-size:16px}
  .rail{width:auto;height:auto;left:0;right:0;bottom:auto;flex-direction:row;align-items:center;border-right:none;border-bottom:1px solid var(--ink);padding:0 8px;position:sticky;top:0}
  .rail .rail-top,.rail .rail-foot{display:none}
  .rail nav{flex-direction:row;overflow-x:auto;margin:0;width:100%}
  .rail button{flex:none;width:40px;height:40px}
  main{margin-left:0}
  .hero{grid-template-columns:minmax(0,1fr);min-height:100dvh;padding:16px}
  .hero-eyebrow{display:none}
  .hero-main{padding:16px}
  .doc{padding:32px 16px}
  .doc-grid{grid-template-columns:minmax(0,1fr);gap:16px}
  .doc-num{font-size:48px}
  .doc-side{grid-column:1}
  footer .cols{grid-template-columns:1fr}
}
@media (prefers-reduced-motion:reduce){
  html{scroll-behavior:auto}
  *,*::before,*::after{animation-duration:.01ms !important;animation-iteration-count:1 !important;transition-duration:.01ms !important}
  .hero h1{animation:none}
  .doc{animation:none}
}
"""

JS = r"""
(function(){
  var buttons=[].slice.call(document.querySelectorAll('.rail button'));
  var sections=[].slice.call(document.querySelectorAll('.doc'));
  var reduced=window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  function activate(id, color, push){
    document.body.style.setProperty('--field', color);
    buttons.forEach(function(b){ b.setAttribute('aria-current', b.dataset.target===id ? 'true' : 'false'); });
    if(push){ history.replaceState(null,'','#'+id); }
  }
  buttons.forEach(function(btn){
    btn.addEventListener('click', function(){
      var id=btn.dataset.target, el=document.getElementById(id);
      if(!el) return;
      activate(id, el.dataset.field, true);
      el.scrollIntoView({behavior: reduced ? 'auto' : 'smooth', block:'start'});
    });
  });
  if('IntersectionObserver' in window){
    var io=new IntersectionObserver(function(entries){
      entries.forEach(function(e){ if(e.isIntersecting){ activate(e.target.id, e.target.dataset.field, false); } });
    }, {rootMargin:'-30% 0px -55% 0px'});
    sections.forEach(function(s){ io.observe(s); });
  }
  var start=(location.hash||'').replace('#','');
  var init=document.getElementById(start);
  if(init){ activate(start, init.dataset.field, false); }
})();
"""

def main():
    total = 0
    sections_html = []
    rail_buttons = []
    for letter, num, kind, path, field, dark in DOCS:
        raw_bytes = path.read_bytes()
        total += len(raw_bytes)
        md = raw_bytes.decode("utf-8")
        title = first_title(md)
        lines = md.count("\n") + 1
        words = len(md.split())
        body = md_to_html(md, f"{letter.lower()}")
        docid = f"doc-{letter.lower()}"
        cls = "doc dark" if dark else "doc"
        rail_buttons.append(f'<button type="button" data-target="{docid}" aria-current="false" aria-label="Document {letter}, {html.escape(path.name, quote=True)}">{letter}</button>')
        raw_esc = html.escape(md, quote=False)
        sections_html.append(f"""
<section class="{cls}" id="{docid}" data-field="{field}" style="--i:{len(sections_html)}" aria-label="{html.escape(path.name, quote=True)}">
  <div class="doc-grid">
    <div><div class="doc-letter">Doc {letter} — {num} / {kind}</div><div class="doc-num" aria-hidden="true">{num}</div></div>
    <div class="doc-body">
      {body}
      <details class="raw"><summary>Raw source — verbatim .md (audit copy)</summary><pre>{raw_esc}</pre></details>
    </div>
    <aside class="doc-side" aria-label="Document facts">
      <div><span class="k">File</span><br>{html.escape(path.name, quote=False)}</div>
      <div><span class="k">Bytes</span><br>{len(raw_bytes):,}</div>
      <div><span class="k">Lines</span><br>{lines:,}</div>
      <div><span class="k">Words</span><br>{words:,}</div>
      <div><span class="k">Field</span><br>{field}</div>
      <div * * *</div>
      <div><span class="k">Title</span><br>{html.escape(title, quote=False)}</div>
    </aside>
  </div>
</section>""")
    index = f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>AI Studio — Saved Work, Kept Whole</title>
<meta name="description" content="Nine saved documents rendered in full, verbatim. No summaries, no excerpts.">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Geist+Mono:wght@400;500;600&family=Instrument+Serif:ital@0;1&family=Onest:wght@400;500;600;700&display=swap" rel="stylesheet">
<style>{CSS}</style>
</head>
<body>
<div class="rail" role="navigation" aria-label="Document index">
  <div class="rail-top">Saved work — index</div>
  <nav>{''.join(rail_buttons)}</nav>
  <div class="rail-foot">A to I — 9 files</div>
</div>
<main>
<header class="hero">
  <div class="hero-eyebrow">AI Studio — Saved Work</div>
  <div class="hero-main">
    <p class="eyebrow">Saved work · 9 documents · {total:,} bytes, verbatim</p>
    <h1>Nine files, kept whole.</h1>
    <p class="hero-sub">Every document below is rendered in full — every heading, table row, code block and sentence. A raw audit copy sits under each document. Nothing is summarised. Nothing is trimmed.</p>
    <div class="hero-meta"><span>01–05 Transcript</span><span>06–09 Spec</span><span>Static page — no loading state</span></div>
  </div>
  <div class="hero-side">
    <div class="bloom" aria-hidden="true"><span class="petal p1"></span><span class="petal p2"></span><span class="petal p3"></span><span class="petal p4"></span><span class="core"></span></div>
    <p class="side-note">Field changes<br>per document.<br>Click A to I<br>in the rail.<br><br>* * *<br>Hover the bloom.</p>
  </div>
</header>
<div class="stars" aria-hidden="true">* * *</div>
{''.join(sections_html)}
<div class="stars" aria-hidden="true">* * *</div>
</main>
<footer>
  <div class="cols">
    <p>How to read this page<br>Start at A. The rail<br>index recolours the<br>page field per document.</p>
    <p>States<br>Static content only.<br>No fetching, so loading,<br>empty and error states<br>do not apply here.</p>
    <p>Source of record<br>Nine .md files, 188,259 bytes.<br>Rendered view plus a raw<br>verbatim copy per document.</p>
  </div>
</footer>
<script>{JS}</script>
</body>
</html>
"""
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(index, encoding="utf-8")
    print(f"wrote {OUT} bytes={len(index.encode('utf-8'))} source_total={total}")

if __name__ == "__main__":
    main()
