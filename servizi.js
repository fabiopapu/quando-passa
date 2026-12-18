// Pagina degli orari: riquadro degli avvisi di servizio e aggiornamento dell'app dal telefono.
(function () {
  var $ = function (id) { return document.getElementById(id); };
  var T = QPL.t;

  // ---- avvisi di servizio
  function mostraAvvisi(lista, offlineDal) {
    var ul = $("avs-lista"); ul.textContent = "";
    if (!lista.length) { var l0 = document.createElement("li"); l0.textContent = T("av_nessuno"); ul.appendChild(l0); }
    lista.forEach(function (a) {
      var li = document.createElement("li");
      var t = document.createElement("strong"); t.textContent = T(a.gravita === "alta" ? "av_gravi" : "av_info") + ": "; li.appendChild(t);
      li.appendChild(document.createTextNode(QPAvvisi.testo(a)));
      var extra = [];
      if (a.linee && a.linee.length) extra.push(T("av_linee", { l: a.linee.join(", ") }));
      if (a.a) extra.push(T("av_fino", { d: new Date(a.a + "T12:00:00").toLocaleDateString(QPL.locale) }));
      if (extra.length) li.appendChild(document.createTextNode(" (" + extra.join("; ") + ")"));
      if (a.url && /^https:\/\//.test(a.url)) { var l = document.createElement("a"); l.href = a.url; l.target = "_blank"; l.rel = "noopener"; l.textContent = " " + T("av_fonte", { f: a.fonte || "web" }); li.appendChild(l); }
      ul.appendChild(li);
    });
    $("avs-off").textContent = offlineDal ? T("av_offline", { d: offlineDal }) : "";
    $("avvisi-servizio").hidden = false;
    if (lista.length) { var a = $("annuncio"); if (a) { a.textContent = ""; setTimeout(function () { a.textContent = T("av_banner", { n: lista.length }); }, 100); } }
  }
  if ($("avvisi-servizio")) QPAvvisi.carica(mostraAvvisi);

  // ---- aggiornamento dell'app (solo dentro l'app Android)
  if (!window.AppNativa || !window.AppNativa.aggiornamento || !$("aggiorna")) return;
  var box = $("aggiorna"), stato = $("agg-stato"), binst = $("agg-installa"), bcerca = $("agg-cerca"), ultimo = "";
  box.hidden = false;
  function leggi() { try { return JSON.parse(window.AppNativa.aggiornamento() || "{}"); } catch (e) { return {}; } }
  function mostra() {
    var s = leggi(), msg = "";
    switch (s.stato) {
      case "controllo": msg = T("u_controllo"); break;
      case "nuovo": msg = T("u_nuovo"); break;
      case "aggiornato": msg = T("u_agg"); break;
      case "errore": msg = T("u_err"); break;
      case "scarico": msg = T("u_scarico", { p: s.perc || 0 }); break;
      case "permesso": msg = T("u_permesso"); break;
      case "pronto": msg = T("u_pronto"); break;
      case "errore_dl": msg = T("u_dlerr"); break;
    }
    var testo = (msg ? msg + " " : "") + T("u_ver", { v: s.versione || "?" });
    if (testo !== ultimo) { stato.textContent = testo; ultimo = testo; }
    binst.hidden = !(s.stato === "nuovo" || s.stato === "errore_dl");
    bcerca.disabled = s.stato === "controllo" || s.stato === "scarico";
  }
  bcerca.addEventListener("click", function () { window.AppNativa.controllaAggiornamenti(); mostra(); });
  binst.addEventListener("click", function () { window.AppNativa.installaAggiornamento(); mostra(); });
  window.AppNativa.controllaAggiornamenti();  // a ogni apertura
  mostra();
  setInterval(mostra, 1500);
})();
