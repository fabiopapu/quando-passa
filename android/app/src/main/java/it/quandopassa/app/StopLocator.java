package it.quandopassa.app;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Trova le coordinate delle fermate. Gli orari di Quando Passa hanno solo i nomi delle fermate,
 * quindi si prendono le coordinate dal GTFS di BusOne (busone.app, dati SIT Vallée / Arriva) e si
 * abbinano per nome. L'abbinamento è approssimato: le fermate senza abbinamento sicuro restano
 * senza coordinate e il servizio le annuncia con l'orario.
 */
final class StopLocator {
    private static final String URL_GTFS = "https://proxy.busone.app/aosta/gtfs.zip";
    private static final long VALIDITA_MS = 7L * 24 * 3600 * 1000;

    private static final class Fermata {
        final Set<String> tok;
        final double lat;
        final double lon;

        Fermata(Set<String> tok, double lat, double lon) {
            this.tok = tok;
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static final Set<String> PAROLE_VUOTE = new HashSet<>(Arrays.asList(
            "di", "del", "della", "dello", "dei", "degli", "delle", "da", "la", "il", "lo", "le",
            "i", "gli", "e", "d", "l", "al", "alla", "in", "a"));

    private static final Map<String, String> ABBREVIAZIONI = new HashMap<>();

    static {
        ABBREVIAZIONI.put("ple", "piazzale");
        ABBREVIAZIONI.put("pza", "piazza");
        ABBREVIAZIONI.put("pzza", "piazza");
        ABBREVIAZIONI.put("vle", "viale");
        ABBREVIAZIONI.put("cso", "corso");
        ABBREVIAZIONI.put("fraz", "frazione");
        ABBREVIAZIONI.put("loc", "localita");
        ABBREVIAZIONI.put("str", "strada");
    }

    private StopLocator() {
    }

    /** Per ogni nome restituisce {lat, lon}, oppure {NaN, NaN} se non c'è un abbinamento sicuro. */
    static double[][] localizza(Context ctx, String[] nomi) {
        double[][] out = new double[nomi.length][];
        for (int i = 0; i < nomi.length; i++) out[i] = new double[]{Double.NaN, Double.NaN};

        List<Fermata> elenco = new ArrayList<>();
        try {
            File cache = new File(ctx.getFilesDir(), "stops.tsv");
            if (!cache.isFile() || System.currentTimeMillis() - cache.lastModified() > VALIDITA_MS) {
                try {
                    scarica(cache);
                } catch (Exception e) {
                    // si usa la copia vecchia, se c'è
                }
            }
            if (cache.isFile()) elenco = leggi(cache);
        } catch (Exception e) {
            // senza coordinate: solo orari
        }
        if (elenco.isEmpty()) return out;

        for (int i = 0; i < nomi.length; i++) {
            Set<String> a = token(nomi[i]);
            if (a.isEmpty()) continue;
            double meglio = 0;
            Fermata trovata = null;
            for (Fermata f : elenco) {
                int comuni = 0;
                for (String x : a) if (f.tok.contains(x)) comuni++;
                if (comuni == 0) continue;
                boolean valido = comuni >= 2 || (a.size() == 1 && f.tok.size() == 1);
                if (!valido) continue;
                double dice = 2.0 * comuni / (a.size() + f.tok.size());
                if (dice > meglio) {
                    meglio = dice;
                    trovata = f;
                }
            }
            if (trovata != null && meglio >= 0.7) {
                out[i][0] = trovata.lat;
                out[i][1] = trovata.lon;
            }
        }
        scartaLontani(out);
        return out;
    }

    /** Un abbinamento sbagliato finisce di solito lontano dalle altre fermate del viaggio: si scarta. */
    private static void scartaLontani(double[][] p) {
        ArrayList<Double> la = new ArrayList<>();
        ArrayList<Double> lo = new ArrayList<>();
        for (double[] x : p) {
            if (!Double.isNaN(x[0])) {
                la.add(x[0]);
                lo.add(x[1]);
            }
        }
        if (la.size() < 3) return;
        Collections.sort(la);
        Collections.sort(lo);
        double mla = la.get(la.size() / 2);
        double mlo = lo.get(lo.size() / 2);
        for (double[] x : p) {
            if (!Double.isNaN(x[0]) && km(x[0], x[1], mla, mlo) > 40.0) {
                x[0] = Double.NaN;
                x[1] = Double.NaN;
            }
        }
    }

    private static double km(double la1, double lo1, double la2, double lo2) {
        double dx = Math.toRadians(lo2 - lo1) * Math.cos(Math.toRadians((la1 + la2) / 2));
        double dy = Math.toRadians(la2 - la1);
        return 6371.0 * Math.sqrt(dx * dx + dy * dy);
    }

    // ---- scaricamento e lettura

    private static void scarica(File cache) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL_GTFS).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(90000);
        c.setRequestProperty("X-BusOne-Client", "QuandoPassa-APK (github.com/fabiopapu/quando-passa)");
        c.setRequestProperty("X-BusOne-Use", "personal");
        if (c.getResponseCode() != 200) {
            c.disconnect();
            throw new Exception("http " + c.getResponseCode());
        }
        File tmp = new File(cache.getPath() + ".tmp");
        int righe = 0;
        ZipInputStream zin = new ZipInputStream(c.getInputStream());
        try {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (!e.getName().equals("stops.txt")) continue;
                righe = convertiStops(zin, tmp);
                break;
            }
        } finally {
            zin.close();
            c.disconnect();
        }
        if (righe > 0 && tmp.renameTo(cache)) return;
        tmp.delete();
    }

    private static int convertiStops(InputStream in, File tmp) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), "UTF-8"));
        int n = 0;
        try {
            String riga = br.readLine();
            if (riga == null) return 0;
            if (riga.startsWith("﻿")) riga = riga.substring(1);
            List<String> h = campi(riga);
            for (int i = 0; i < h.size(); i++) h.set(i, h.get(i).trim());
            int iN = h.indexOf("stop_name");
            int iA = h.indexOf("stop_lat");
            int iO = h.indexOf("stop_lon");
            if (iN < 0 || iA < 0 || iO < 0) return 0;
            int massimo = Math.max(iN, Math.max(iA, iO));
            while ((riga = br.readLine()) != null) {
                List<String> c = campi(riga);
                if (c.size() <= massimo) continue;
                try {
                    double la = Double.parseDouble(c.get(iA).trim());
                    double lo = Double.parseDouble(c.get(iO).trim());
                    String nome = c.get(iN).replace('\t', ' ').trim();
                    if (nome.isEmpty()) continue;
                    bw.write(nome + "\t" + la + "\t" + lo + "\n");
                    n++;
                } catch (NumberFormatException e) {
                    // riga senza coordinate valide
                }
            }
        } finally {
            bw.close();
        }
        return n;
    }

    private static List<Fermata> leggi(File f) throws Exception {
        List<Fermata> out = new ArrayList<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        try {
            String riga;
            while ((riga = br.readLine()) != null) {
                String[] p = riga.split("\t");
                if (p.length < 3) continue;
                try {
                    Set<String> t = token(p[0]);
                    if (t.isEmpty()) continue;
                    out.add(new Fermata(t, Double.parseDouble(p[1]), Double.parseDouble(p[2])));
                } catch (NumberFormatException e) {
                    // riga rovinata
                }
            }
        } finally {
            br.close();
        }
        return out;
    }

    private static List<String> campi(String riga) {
        ArrayList<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean virgolette = false;
        for (int i = 0; i < riga.length(); i++) {
            char ch = riga.charAt(i);
            if (virgolette) {
                if (ch == '"') {
                    if (i + 1 < riga.length() && riga.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        virgolette = false;
                    }
                } else {
                    cur.append(ch);
                }
            } else if (ch == '"') {
                virgolette = true;
            } else if (ch == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        out.add(cur.toString());
        return out;
    }

    /** Parole significative di un nome: minuscole, senza accenti né punteggiatura, abbreviazioni espanse. */
    static Set<String> token(String s) {
        String t = Normalizer.normalize(s.toLowerCase(Locale.ITALY), Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        t = t.replace(".", "");
        t = t.replaceAll("[^a-z0-9]+", " ").trim();
        Set<String> out = new HashSet<>();
        if (t.isEmpty()) return out;
        for (String w : t.split(" ")) {
            if (PAROLE_VUOTE.contains(w)) continue;
            String m = ABBREVIAZIONI.get(w);
            out.add(m != null ? m : w);
        }
        return out;
    }
}
