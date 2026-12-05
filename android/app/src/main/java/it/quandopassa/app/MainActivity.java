package it.quandopassa.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Mostra la web app "Quando Passa" in una WebView (i file stanno dentro l'APK) e offre
 * alla pagina un ponte, "AppNativa", per avviare gli avvisi delle fermate in background.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String ORARI_URL = "https://raw.githubusercontent.com/fabiopapu/quando-passa/main/orari.json";
    private static final int REQ_PERMESSI = 1;
    private static final int REQ_POSIZIONE_PAGINA = 2;

    private WebView web;
    private Aggiornamenti agg;
    private String viaggioInAttesa;
    private GeolocationPermissions.Callback posizioneCallback;
    private String posizioneOrigine;

    @Override
    protected void onCreate(Bundle stato) {
        super.onCreate(stato);
        pulisciOrariVecchi();
        agg = new Aggiornamenti(this);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        web.addJavascriptInterface(new Ponte(), "AppNativa");
        // la mappa dei bus chiede la posizione: la si concede solo alle pagine dell'app, dopo il permesso di Android
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origine, GeolocationPermissions.Callback callback) {
                if (origine == null || !origine.contains(HOST)) {
                    callback.invoke(origine, false, false);
                    return;
                }
                if (ha(Manifest.permission.ACCESS_FINE_LOCATION) || ha(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    callback.invoke(origine, true, false);
                } else {
                    posizioneCallback = callback;
                    posizioneOrigine = origine;
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_POSIZIONE_PAGINA);
                }
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                WebResourceResponse x = servi(r.getUrl());
                return x != null ? x : super.shouldInterceptRequest(v, r);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception e) {
                    // nessuna app per aprire il link
                }
                return true;
            }
        });

        web.loadUrl("https://" + HOST + "/index.html?app=1");
        scaricaOrari();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (agg != null) agg.provaInstallazione();  // dopo aver concesso il permesso di installare
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    // ---- file della web app, serviti dall'APK (e orari.json aggiornato, se scaricato)

    private WebResourceResponse servi(Uri u) {
        if (!HOST.equals(u.getHost())) return null;
        String p = u.getPath();
        if (p == null || p.equals("/")) p = "/index.html";
        String nome = p.substring(1);
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-cache");
        try {
            InputStream in;
            File scaricato = new File(getFilesDir(), "orari.json");
            if (nome.equals("orari.json") && scaricato.isFile()) in = new FileInputStream(scaricato);
            else in = getAssets().open(nome);
            return new WebResourceResponse(tipo(nome), "utf-8", 200, "OK", h, in);
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", h, new ByteArrayInputStream(new byte[0]));
        }
    }

    private static String tipo(String nome) {
        if (nome.endsWith(".html")) return "text/html";
        if (nome.endsWith(".js")) return "application/javascript";
        if (nome.endsWith(".json")) return "application/json";
        if (nome.endsWith(".png")) return "image/png";
        if (nome.endsWith(".css")) return "text/css";
        return "application/octet-stream";
    }

    // ---- orari aggiornati: una copia scaricata dal repo, che vale più di quella nell'APK

    /** Dopo un aggiornamento dell'APK la copia scaricata prima può essere più vecchia di quella nuova: si butta. */
    private void pulisciOrariVecchi() {
        try {
            long ult = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
            SharedPreferences sp = getSharedPreferences("qp", MODE_PRIVATE);
            if (sp.getLong("update", 0) != ult) {
                new File(getFilesDir(), "orari.json").delete();
                sp.edit().putLong("update", ult).putString("etag", "").apply();
            }
        } catch (Exception e) {
            // pazienza: resta quello che c'è
        }
    }

    private void scaricaOrari() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences sp = getSharedPreferences("qp", MODE_PRIVATE);
                    File dest = new File(getFilesDir(), "orari.json");
                    HttpURLConnection c = (HttpURLConnection) new URL(ORARI_URL).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(60000);
                    String etag = sp.getString("etag", "");
                    if (!etag.isEmpty() && dest.isFile()) c.setRequestProperty("If-None-Match", etag);
                    if (c.getResponseCode() != 200) {
                        c.disconnect();
                        return;
                    }
                    File tmp = new File(getFilesDir(), "orari.tmp");
                    long n = 0;
                    InputStream in = c.getInputStream();
                    OutputStream out = new FileOutputStream(tmp);
                    try {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            out.write(buf, 0, r);
                            n += r;
                        }
                    } finally {
                        out.close();
                        in.close();
                    }
                    String et = c.getHeaderField("ETag");
                    c.disconnect();
                    if (n > 100000 && tmp.renameTo(dest)) {
                        sp.edit().putString("etag", et == null ? "" : et).apply();
                    } else {
                        tmp.delete();
                    }
                } catch (Exception e) {
                    // niente rete: si usano gli orari già presenti
                }
            }
        }).start();
    }

    // ---- ponte verso la pagina

    private class Ponte {
        @JavascriptInterface
        public boolean attivo() {
            return TripService.attivo;
        }

        @JavascriptInterface
        public String stato() {
            return TripService.stato;
        }

        @JavascriptInterface
        public void avviaViaggio(final String json) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    viaggioInAttesa = json;
                    avvia();
                }
            });
        }

        @JavascriptInterface
        public String aggiornamento() {
            return agg.json();
        }

        @JavascriptInterface
        public void controllaAggiornamenti() {
            agg.controlla();
        }

        @JavascriptInterface
        public void installaAggiornamento() {
            agg.scaricaEInstalla();
        }

        @JavascriptInterface
        public void fermaViaggio() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    stopService(new Intent(MainActivity.this, TripService.class));
                }
            });
        }
    }

    private boolean ha(String permesso) {
        return checkSelfPermission(permesso) == PackageManager.PERMISSION_GRANTED;
    }

    private void avvia() {
        ArrayList<String> mancanti = new ArrayList<>();
        if (!ha(Manifest.permission.ACCESS_FINE_LOCATION) && !ha(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            mancanti.add(Manifest.permission.ACCESS_FINE_LOCATION);
            mancanti.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && !ha(Manifest.permission.POST_NOTIFICATIONS)) {
            mancanti.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!mancanti.isEmpty()) {
            requestPermissions(mancanti.toArray(new String[0]), REQ_PERMESSI);
            return;
        }
        parti();
    }

    @Override
    public void onRequestPermissionsResult(int codice, String[] permessi, int[] esiti) {
        super.onRequestPermissionsResult(codice, permessi, esiti);
        if (codice == REQ_POSIZIONE_PAGINA) {
            if (posizioneCallback != null) {
                boolean ok = ha(Manifest.permission.ACCESS_FINE_LOCATION) || ha(Manifest.permission.ACCESS_COARSE_LOCATION);
                posizioneCallback.invoke(posizioneOrigine, ok, false);
                posizioneCallback = null;
            }
            return;
        }
        if (codice != REQ_PERMESSI) return;
        if (ha(Manifest.permission.ACCESS_FINE_LOCATION) || ha(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            parti();
        } else {
            Toast.makeText(this, "Senza il permesso di posizione non posso avvisarti delle fermate.", Toast.LENGTH_LONG).show();
        }
    }

    private void parti() {
        if (viaggioInAttesa == null) return;
        Intent i = new Intent(this, TripService.class);
        i.putExtra("viaggio", viaggioInAttesa);
        startForegroundService(i);
    }
}
