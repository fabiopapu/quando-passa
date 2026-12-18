#!/usr/bin/env python3
"""Raccoglie gli avvisi di servizio dalle comunicazioni di Arriva Aosta (feed RSS ufficiale) e li unisce
a quelli scritti a mano in avvisi.json. Scrive il risultato in --out (avvisi.json nel formato dell'app).
Solo libreria standard. Una fonte che non risponde non blocca le altre."""
import argparse, datetime as dt, email.utils, html, json, re, sys, urllib.request
import xml.etree.ElementTree as ET

FONTI = [("Arriva Aosta", "https://aosta.arriva.it/notice/feed/")]
UA = "Mozilla/5.0 (compatible; QuandoPassa avvisi; +https://github.com/fabiopapu/quando-passa)"
GRAVI = re.compile(r"sciopero|chius|sospes|soppress|interruz|deviaz|valang|frana|alluvion|neve|emergenz|non effettuat|modifica", re.I)
DATA = re.compile(r"\b(\d{1,2})[./](\d{1,2})[./](\d{4})\b")
LINEA = re.compile(r"\bline[ae]\W{0,3}((?:n\.?\s*)?\d{2,4}[A-Za-z]?(?:\s*[-/,e]\s*\d{2,4}[A-Za-z]?)*)", re.I)
VALIDITA_SENZA_DATE = 10   # giorni di visibilità per gli avvisi senza una data indicata
MAX = 12


def scarica(url):
    r = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(r, timeout=30) as f:
        return f.read()


def pulisci(s):
    s = re.sub(r"<[^>]+>", " ", html.unescape(s or ""))
    s = re.sub(r"[\u200b-\u200f\u2060\ufeff]", "", s)
    s = re.sub(r"The post .*? appeared first on.*", "", s, flags=re.S)
    return " ".join(s.split())


MESI = ["gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio", "agosto", "settembre", "ottobre", "novembre", "dicembre"]
DATA_TXT = re.compile(r"\b(\d{1,2})\s+(%s)\s+(\d{4})\b" % "|".join(MESI), re.I)


def date_in(testo):
    out = []
    for g, m, a in DATA_TXT.findall(testo):
        try: out.append(dt.date(int(a), MESI.index(m.lower()) + 1, int(g)))
        except ValueError: pass
    for g, m, a in DATA.findall(testo):
        try: out.append(dt.date(int(a), int(m), int(g)))
        except ValueError: pass
    return out


def da_feed(nome, url, oggi):
    root = ET.fromstring(scarica(url))
    res = []
    for it in root.iter("item"):
        titolo = pulisci(it.findtext("title"))
        corpo = pulisci(it.findtext("description"))
        link = (it.findtext("link") or "").strip()
        try: pub = email.utils.parsedate_to_datetime(it.findtext("pubDate")).date()
        except Exception: pub = oggi
        date = date_in(titolo + " " + corpo)
        fine = max(date) if date else pub + dt.timedelta(days=VALIDITA_SENZA_DATE)
        if date and fine < pub:  # data nel testo che non è di scadenza: ripiega
            fine = pub + dt.timedelta(days=VALIDITA_SENZA_DATE)
        if fine < oggi:
            continue
        linee = []
        for m in LINEA.findall(titolo):
            linee += re.findall(r"\d{2,4}[A-Za-z]?", m)
        gr = "alta" if GRAVI.search(titolo) else "info"
        res.append({
            "id": "arriva-" + (re.sub(r"\W+", "-", link.rstrip("/").split("/")[-1])[:60] or str(abs(hash(titolo)))),
            "gravita": gr, "linee": sorted(set(l.upper() for l in linee)),
            "da": pub.isoformat(), "a": fine.isoformat(),
            "testo": {"it": titolo}, "fonte": nome, "url": link,
        })
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--manuali", default="avvisi.json")
    ap.add_argument("--out", default="avvisi.json")
    ap.add_argument("--oggi")
    a = ap.parse_args()
    oggi = dt.date.fromisoformat(a.oggi) if a.oggi else dt.date.today()
    avvisi, stato = [], {}
    for nome, url in FONTI:
        try:
            r = da_feed(nome, url, oggi)
            avvisi += r; stato[nome] = "ok, %d attivi" % len(r)
        except Exception as e:
            stato[nome] = "errore: %s" % e
            print("FONTE NON RAGGIUNGIBILE", nome, e, file=sys.stderr)
    try:
        man = json.load(open(a.manuali, encoding="utf-8")).get("avvisi", [])
        avvisi += [m for m in man if not str(m.get("id", "")).startswith("arriva-")]
    except Exception:
        pass
    if all(not s.startswith("ok") for s in stato.values()):
        print("Nessuna fonte ha risposto: lascio il file com'è", file=sys.stderr)
        return 1
    avvisi.sort(key=lambda x: x.get("da", ""), reverse=True)
    avvisi.sort(key=lambda x: x.get("gravita") != "alta")
    json.dump({"aggiornato": dt.datetime.utcnow().strftime("%Y-%m-%dT%H:%MZ"), "fonti": stato, "avvisi": avvisi[:MAX]},
              open(a.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(json.dumps(stato, ensure_ascii=False), len(avvisi[:MAX]), "avvisi")
    return 0


if __name__ == "__main__":
    sys.exit(main())
