#!/usr/bin/env python3
"""Raccoglie i ritardi dei bus Arriva in Valle d'Aosta e ne ricava le statistiche di puntualità.

Ogni esecuzione legge i dati in tempo reale (TripUpdates) di BusOne, confronta l'orario previsto
con quello programmato della prossima fermata di ogni corsa e lo salva nel file del giorno.
Poi ricalcola il riepilogo degli ultimi 30 giorni (riepilogo.json), che legge puntualita.html.

Solo libreria standard. Dati: BusOne (https://busone.app) e fonte originale (SIT Vallée / Arriva).
"""
import argparse, csv, io, json, os, sys, time, urllib.request, zipfile
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

BASE = "https://proxy.busone.app/aosta/"
ARRIVA_COLOR = "006F7B"
HEADERS = {"X-BusOne-Client": "QuandoPassa (github.com/fabiopapu/quando-passa)", "X-BusOne-Use": "personal",
           "User-Agent": "QuandoPassa-puntualita/1.0 (github.com/fabiopapu/quando-passa)"}
TZ = ZoneInfo("Europe/Rome")
GIORNI_TENUTI = 30
MAX_RITARDO_S = 3 * 3600   # oltre è quasi certamente un dato sbagliato


def scarica(url, dest=None):
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=60) as r:
        dati = r.read()
    if dest:
        with open(dest, "wb") as f:
            f.write(dati)
    return dati


def minuti(hms):
    p = (hms or "").split(":")
    if len(p) < 2:
        return None
    try:
        return int(p[0]) * 60 + int(p[1]) + (int(p[2]) / 60 if len(p) > 2 and p[2] else 0)
    except ValueError:
        return None


def leggi_gtfs(percorso):
    """Ritorna (linee, corse, orari): linee[route_id]=nome, corse[trip_id]=(route_id, verso), orari[trip_id][stop_id]=minuti."""
    z = zipfile.ZipFile(percorso)
    def righe(nome):
        return csv.DictReader(io.TextIOWrapper(z.open(nome), encoding="utf-8-sig"))
    agenzie = {a["agency_id"]: (a.get("agency_name") or "").lower() for a in righe("agency.txt")} if "agency.txt" in z.namelist() else {}
    linee = {}
    for r in righe("routes.txt"):
        if (r.get("route_color") or "").upper() == ARRIVA_COLOR or "arriva" in agenzie.get(r.get("agency_id"), ""):
            linee[r["route_id"]] = r.get("route_short_name") or r["route_id"]
    corse = {t["trip_id"]: (t["route_id"], t.get("trip_headsign") or "") for t in righe("trips.txt") if t["route_id"] in linee}
    orari = {}
    for r in righe("stop_times.txt"):
        tid = r["trip_id"]
        if tid not in corse:
            continue
        m = minuti(r.get("arrival_time") or r.get("departure_time"))
        if m is not None:
            orari.setdefault(tid, {})[r["stop_id"]] = m
    return linee, corse, orari


def ora_evento(u, chiave):
    x = u.get(chiave) or {}
    try:
        return int(x.get("time")), x.get("delay")
    except (TypeError, ValueError):
        return None, x.get("delay")


def osservazioni(rt, linee, corse, orari, adesso):
    """Una osservazione per corsa: la prossima fermata ancora da fare, con il suo ritardo in secondi."""
    out = {}
    for e in rt.get("entity", []):
        tu = e.get("trip_update")
        if not tu or not tu.get("trip"):
            continue
        tid = tu["trip"].get("trip_id")
        if tid not in corse:
            continue
        data = tu["trip"].get("start_date") or ""
        if len(data) == 8 and data.isdigit():
            giorno = datetime(int(data[:4]), int(data[4:6]), int(data[6:]), tzinfo=TZ)
        else:
            giorno = datetime.now(TZ).replace(hour=0, minute=0, second=0, microsecond=0)
            data = giorno.strftime("%Y%m%d")
        for u in tu.get("stop_time_update", []):
            sid = u.get("stop_id")
            prog = orari.get(tid, {}).get(sid)
            t, ritardo = ora_evento(u, "arrival")
            if t is None:
                t, ritardo = ora_evento(u, "departure")
            if prog is None or t is None or t < adesso - 60:
                continue
            sched = int(giorno.timestamp()) + round(prog * 60)  # ora legale: si somma ai minuti dalla mezzanotte locale
            r = t - sched
            if abs(r) > MAX_RITARDO_S:
                break
            route = corse[tid][0]
            out[f"{data}|{tid}|{sid}"] = [r, round(prog), linee[route], adesso]
            break  # solo la prossima fermata
    return out


def percentile(v, p):
    v = sorted(v)
    if not v:
        return None
    k = (len(v) - 1) * p
    a = int(k)
    b = min(a + 1, len(v) - 1)
    return round(v[a] + (v[b] - v[a]) * (k - a))


def statistiche(lista):
    r = [x[0] for x in lista]
    n = len(r)
    if not n:
        return None
    return {"n": n,
            "puntuali": round(100 * sum(1 for x in r if -60 <= x <= 180) / n),   # da 1 min prima a 3 min dopo
            "anticipo": round(100 * sum(1 for x in r if x < -60) / n),
            "oltre3": round(100 * sum(1 for x in r if x > 180) / n),
            "oltre10": round(100 * sum(1 for x in r if x > 600) / n),
            "media_s": round(sum(r) / n), "mediana_s": percentile(r, .5), "p90_s": percentile(r, .9)}


def fascia(prog_min):
    h = int(prog_min // 60) % 24
    return "mattina (5-9)" if 5 <= h < 9 else "giorno (9-16)" if 9 <= h < 16 else "sera (16-20)" if 16 <= h < 20 else "notte (20-5)"


def riepilogo(cartella, adesso):
    giorni = sorted(f for f in os.listdir(cartella) if f.endswith(".json") and f[:2] == "20" and f != "riepilogo.json")
    per_linea, per_fascia, tutte = {}, {}, []
    for f in giorni[-GIORNI_TENUTI:]:
        with open(os.path.join(cartella, f), encoding="utf-8") as fh:
            for v in json.load(fh).get("osservazioni", {}).values():
                per_linea.setdefault(v[2], []).append(v)
                per_fascia.setdefault(fascia(v[1]), []).append(v)
                tutte.append(v)
    return {"aggiornato": datetime.fromtimestamp(adesso, TZ).isoformat(timespec="minutes"),
            "giorni": len(giorni[-GIORNI_TENUTI:]), "totale": statistiche(tutte),
            "linee": {k: statistiche(v) for k, v in sorted(per_linea.items(), key=lambda kv: (len(kv[0]), kv[0]))},
            "fasce": {k: statistiche(v) for k, v in per_fascia.items()},
            "fonte": "BusOne (https://busone.app) e fonte originale: SIT Vallée / Arriva. Dati in tempo reale non ufficiali."}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dati", required=True, help="cartella dove salvare i file giornalieri")
    ap.add_argument("--gtfs", required=True, help="percorso dove tenere gtfs.zip (si riscarica se più vecchio di 24 ore)")
    ap.add_argument("--base", default=BASE)
    a = ap.parse_args()
    os.makedirs(a.dati, exist_ok=True)
    adesso = int(time.time())

    if not os.path.isfile(a.gtfs) or adesso - os.path.getmtime(a.gtfs) > 86400:
        os.makedirs(os.path.dirname(os.path.abspath(a.gtfs)), exist_ok=True)
        scarica(a.base + "gtfs.zip", a.gtfs)
    linee, corse, orari = leggi_gtfs(a.gtfs)
    rt = json.loads(scarica(a.base + "gtfs-rt/trip-updates.json"))
    nuove = osservazioni(rt, linee, corse, orari, adesso)

    oggi = datetime.fromtimestamp(adesso, TZ).strftime("%Y-%m-%d")
    nome = os.path.join(a.dati, oggi + ".json")
    cur = {"data": oggi, "osservazioni": {}}
    if os.path.isfile(nome):
        with open(nome, encoding="utf-8") as f:
            cur = json.load(f)
    cur["osservazioni"].update(nuove)   # l'ultima osservazione di una fermata è la più vicina al passaggio vero
    with open(nome, "w", encoding="utf-8") as f:
        json.dump(cur, f, separators=(",", ":"))

    # niente file più vecchi di 30 giorni
    limite = (datetime.fromtimestamp(adesso, TZ) - timedelta(days=GIORNI_TENUTI)).strftime("%Y-%m-%d")
    for f in os.listdir(a.dati):
        if f.endswith(".json") and f[:2] == "20" and f[:10] < limite:
            os.remove(os.path.join(a.dati, f))

    with open(os.path.join(a.dati, "riepilogo.json"), "w", encoding="utf-8") as f:
        json.dump(riepilogo(a.dati, adesso), f, ensure_ascii=False, separators=(",", ":"))
    print(f"{len(nuove)} osservazioni nuove, {len(cur['osservazioni'])} oggi")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # una corsa a vuoto non deve far fallire tutto con rumore: si riprova al giro dopo
        print("Errore:", e, file=sys.stderr)
        sys.exit(1)
