#!/usr/bin/env python3
"""Esplora le fonti ufficiali di avvisi stradali: stampa stato, titolo e link utili di ogni pagina (solo per capire come sono fatte)."""
import re, sys, urllib.request
from html.parser import HTMLParser
URLS = sys.argv[1:]
UA = {"User-Agent": "Mozilla/5.0 (compatible; QuandoPassa-avvisi/1.0; +https://github.com/fabiopapu/quando-passa)", "Accept-Language": "it"}
class P(HTMLParser):
    def __init__(s): super().__init__(); s.links=[]; s.title=""; s._t=False; s._a=None; s.txt=[]
    def handle_starttag(s,t,a):
        a=dict(a)
        if t=="title": s._t=True
        if t=="a" and a.get("href"): s._a=[a["href"],""]
        if t in("link","script") and (a.get("type","").find("rss")>=0 or a.get("type","").find("atom")>=0 or a.get("type","").find("json")>=0): s.links.append(("FEED",a.get("href",""),a.get("type","")))
    def handle_endtag(s,t):
        if t=="title": s._t=False
        if t=="a" and s._a: s.links.append(("A",s._a[0]," ".join(s._a[1].split()))); s._a=None
    def handle_data(s,d):
        if s._t: s.title+=d
        if s._a is not None: s._a[1]+=d
        s.txt.append(d)
KW = re.compile(r"viabil|strad|chius|cantier|evento|comunicat|rss|feed|xml|json|infomobil|traffic|ordinanz|allert|neve", re.I)
for u in URLS:
    print("=====", u)
    try:
        r = urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=40)
        raw = r.read(); ct = r.headers.get("content-type","")
        print("status", r.status, ct, len(raw), "bytes; final url", r.geturl())
        html = raw.decode("utf-8","replace")
        p = P(); p.feed(html)
        print("title:", " ".join(p.title.split())[:120])
        n = 0
        for k,h,t in p.links:
            if k=="FEED" or KW.search(h) or KW.search(t):
                print("  ", k, h[:140], "|", t[:90]); n += 1
                if n>=45: break
        if "xml" in ct or "json" in ct:
            print("INIZIO FILE:", html[:2500])
        txt = " ".join(" ".join(p.txt).split())
        m = re.search(r"chius|criticit|evento in corso|nessun|ultimo aggiornamento|cantier", txt, re.I)
        a = max(0, (m.start() if m else 0) - 300)
        print("testo (finestra):", txt[a:a+1800])
    except Exception as e:
        print("ERRORE", type(e).__name__, str(e)[:200])
