package it.quandopassa.app;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aggiornamento dell'app dal telefono: legge l'ultima versione pubblicata su GitHub
 * (release "apk-latest"), la scarica e la passa all'installatore di Android.
 */
class Aggiornamenti {
    static final String RELEASE = "https://api.github.com/repos/fabiopapu/quando-passa/releases/tags/apk-latest";

    private final Activity a;
    private volatile String stato = "idle";
    private volatile String messaggio = "";
    private volatile int perc = 0;
    private volatile int nuova = 0;
    private volatile String url = "";
    private volatile boolean occupato = false;
    private volatile boolean installaAppenaPuoi = false;

    Aggiornamenti(Activity a) {
        this.a = a;
    }

    int versioneAttuale() {
        try {
            PackageInfo p = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
            return (int) p.getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    String nomeVersione() {
        try {
            return a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    String json() {
        try {
            JSONObject o = new JSONObject();
            o.put("stato", stato);
            o.put("msg", messaggio);
            o.put("perc", perc);
            o.put("attuale", versioneAttuale());
            o.put("nuova", nuova);
            o.put("versione", nomeVersione());
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    void controlla() {
        if (occupato) return;
        occupato = true;
        stato = "controllo";
        messaggio = "Cerco aggiornamenti…";
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(RELEASE).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(30000);
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    c.setRequestProperty("User-Agent", "QuandoPassa-app");
                    if (c.getResponseCode() != 200) throw new Exception("risposta " + c.getResponseCode());
                    String testo = leggi(c.getInputStream());
                    c.disconnect();
                    JSONObject r = new JSONObject(testo);
                    Matcher m = Pattern.compile("versionCode:\\s*(\\d+)").matcher(r.optString("body", ""));
                    JSONArray assets = r.optJSONArray("assets");
                    if (!m.find() || assets == null || assets.length() == 0) throw new Exception("release incompleta");
                    nuova = Integer.parseInt(m.group(1));
                    url = assets.getJSONObject(0).getString("browser_download_url");
                    if (nuova > versioneAttuale()) {
                        stato = "nuovo";
                        messaggio = "È disponibile una versione più recente dell'app.";
                    } else {
                        stato = "aggiornato";
                        messaggio = "L'app è aggiornata.";
                    }
                } catch (Exception e) {
                    stato = "errore";
                    messaggio = "Non riesco a controllare gli aggiornamenti (serve la connessione).";
                } finally {
                    occupato = false;
                }
            }
        }).start();
    }

    void scaricaEInstalla() {
        if (occupato || url.isEmpty()) return;
        occupato = true;
        stato = "scarico";
        perc = 0;
        messaggio = "Scarico l'aggiornamento…";
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File dest = ApkProvider.file(a);
                    File tmp = new File(dest.getParentFile(), "scarico.tmp");
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(60000);
                    c.setRequestProperty("User-Agent", "QuandoPassa-app");
                    if (c.getResponseCode() != 200) throw new Exception("risposta " + c.getResponseCode());
                    long tot = c.getContentLengthLong(), n = 0;
                    InputStream in = c.getInputStream();
                    OutputStream out = new FileOutputStream(tmp);
                    try {
                        byte[] buf = new byte[32768];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            out.write(buf, 0, r);
                            n += r;
                            if (tot > 0) perc = (int) (100 * n / tot);
                        }
                    } finally {
                        out.close();
                        in.close();
                        c.disconnect();
                    }
                    if (n < 100000 || !tmp.renameTo(dest)) throw new Exception("file non valido");
                    perc = 100;
                    installaAppenaPuoi = true;
                    occupato = false;
                    a.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            provaInstallazione();
                        }
                    });
                } catch (Exception e) {
                    stato = "errore_dl";
                    messaggio = "Download non riuscito: riprova.";
                    occupato = false;
                }
            }
        }).start();
    }

    /** Va chiamata sul thread dell'interfaccia; si richiama anche al ritorno dalle impostazioni di Android. */
    void provaInstallazione() {
        if (!installaAppenaPuoi) return;
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            stato = "permesso";
            messaggio = "Android chiede di consentire a Quando Passa di installare app. Attiva l'interruttore e torna indietro.";
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
            return;
        }
        installaAppenaPuoi = false;
        stato = "pronto";
        messaggio = "Conferma l'installazione nella schermata di Android.";
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(ApkProvider.uri(a), "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        a.startActivity(i);
    }

    private static String leggi(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) b.write(buf, 0, r);
        in.close();
        return b.toString("utf-8");
    }
}
