// Avvisi di servizio (scioperi, deviazioni, strade chiuse). Li raccoglie da soli, ogni mezz'ora, tools/raccogli_avvisi.py dal feed
// ufficiale di Arriva Aosta (ramo dati-avvisi); quelli scritti a mano in avvisi.json vi vengono uniti. Salvati sul dispositivo per quando manca la rete.
var QPAvvisi = (function () {
  var URL = "https://raw.githubusercontent.com/fabiopapu/quando-passa/dati-avvisi/avvisi.json";
  var CHIAVE = "qp-avvisi";
  function ymd(d) { return d.getFullYear() + "-" + ("0" + (d.getMonth() + 1)).slice(-2) + "-" + ("0" + d.getDate()).slice(-2); }
  function attivi(d) {
    var oggi = ymd(new Date());
    return ((d && d.avvisi) || []).filter(function (a) { return a && a.testo && (!a.da || a.da <= oggi) && (!a.a || a.a >= oggi); });
  }
  function testo(a) { return (a.testo && (a.testo[QPL.lang] || a.testo.it)) || ""; }
  function perLinea(lista, linea) {  // gli avvisi che riguardano quella linea (o tutte)
    return lista.filter(function (a) { return !a.linee || !a.linee.length || a.linee.map(String).indexOf(String(linea)) >= 0; });
  }
  // cb(avvisiAttivi, dataSalvataSeSenzaRete)
  function carica(cb) {
    fetch(URL, { cache: "no-cache" }).then(function (r) { if (!r.ok) throw new Error(r.status); return r.json(); }).then(function (d) {
      try { localStorage.setItem(CHIAVE, JSON.stringify({ salvato: Date.now(), dati: d })); } catch (e) {}
      cb(attivi(d), null);
    }).catch(function () {
      var s = null;
      try { s = JSON.parse(localStorage.getItem(CHIAVE)); } catch (e) {}
      if (s && s.dati) cb(attivi(s.dati), new Date(s.salvato).toLocaleDateString(QPL.locale));
      else cb([], null);
    });
  }
  return { carica: carica, testo: testo, perLinea: perLinea, attivi: attivi };
})();
