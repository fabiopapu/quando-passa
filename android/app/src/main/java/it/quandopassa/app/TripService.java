package it.quandopassa.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Servizio in primo piano: durante il viaggio segue il GPS e annuncia a voce le fermate,
 * anche con l'app in background o lo schermo spento. Per le fermate senza coordinate
 * usa gli orari del programma.
 */
public class TripService extends Service implements LocationListener {
    static volatile boolean attivo = false;
    static volatile String stato = "";

    private static final String CANALE = "viaggio";
    private static final int NOTIFICA_ID = 42;

    private static final class Tappa {
        String nome = "";
        double minuti;
        boolean scendi;
        String nota = "";
        double lat = Double.NaN;
        double lon = Double.NaN;
        boolean annunciata;
        boolean passata;
        float minDist = Float.MAX_VALUE;

        boolean haCoord() {
            return !Double.isNaN(lat);
        }
    }

    private Tappa[] tappe = new Tappa[0];
    private String linea = "";
    private long giornoMs;
    private boolean inCorso;  // già a bordo: non c'è una fermata di salita da annunciare
    private int prossima = 1;
    private String lingua = "it";
    private final java.util.HashMap<String, String> frasi = new java.util.HashMap<>();

    /** Frase nella lingua scelta nell'app: il modello arriva dalla pagina, qui si sostituiscono i {segnaposto}. */
    private String f(String chiave, String predefinita, String... coppie) {
        String m = frasi.get(chiave);
        if (m == null || m.isEmpty()) m = predefinita;
        for (int i = 0; i + 1 < coppie.length; i += 2) m = m.replace("{" + coppie[i] + "}", coppie[i + 1]);
        return m;
    }

    private HandlerThread thread;
    private Handler h;
    private TextToSpeech tts;
    private boolean ttsPronto;
    private final ArrayList<String> coda = new ArrayList<>();
    private int inParlato;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private AudioAttributes attrVoce;
    private LocationManager lm;
    private Location ultima;
    private long ultimaMs;
    private PowerManager.WakeLock wl;
    private boolean inChiusura;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "STOP".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        creaCanale();
        Notification n = notifica("Preparo il viaggio...");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICA_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICA_ID, n);
        }

        pulisci();  // un viaggio nuovo sostituisce quello precedente
        if (!carica(intent.getStringExtra("viaggio"))) {
            stopSelf();
            return START_NOT_STICKY;
        }
        attivo = true;
        inChiusura = false;
        prossima = inCorso ? 0 : 1;

        thread = new HandlerThread("viaggio");
        thread.start();
        h = new Handler(thread.getLooper());

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quandopassa:viaggio");
        wl.acquire(4L * 60 * 60 * 1000);

        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        attrVoce = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();

        aggiornaStato();
        avviaVoce();
        avviaPosizione();
        cercaCoordinate();

        h.post(new Runnable() {
            @Override
            public void run() {
                if (inCorso) {
                    parla(f("attivi", "Avvisi attivi. {l}. Ti dico le fermate man mano che ci arrivi.", "l", linea));
                } else {
                    parla(f("avviato", "Viaggio avviato. {l}. Sali alla fermata {n}, alle {h}.", "l", linea, "n", tappe[0].nome, "h", hhmm(tappe[0].minuti)));
                }
            }
        });
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 5000);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        pulisci();
        attivo = false;
        stato = "";
        super.onDestroy();
    }

    // ---- dati del viaggio

    private boolean carica(String json) {
        try {
            JSONObject o = new JSONObject(json);
            linea = o.optString("linea", "");
            giornoMs = o.optLong("giorno", 0L);
            inCorso = o.optBoolean("inCorso", false);
            lingua = o.optString("lang", "it");
            frasi.clear();
            JSONObject fr = o.optJSONObject("frasi");
            if (fr != null) {
                java.util.Iterator<String> it = fr.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    frasi.put(k, fr.optString(k, ""));
                }
            }
            JSONArray a = o.getJSONArray("tappe");
            Tappa[] t = new Tappa[a.length()];
            for (int i = 0; i < t.length; i++) {
                JSONObject x = a.getJSONObject(i);
                Tappa p = new Tappa();
                p.nome = x.optString("n", "");
                p.minuti = x.optDouble("t", 0);
                p.scendi = x.optBoolean("s", false);
                p.nota = x.optString("nota", "");
                // coordinate esatte, se la pagina le ha (viaggio scelto dalla mappa dei bus)
                p.lat = x.optDouble("la", Double.NaN);
                p.lon = x.optDouble("lo", Double.NaN);
                if (Double.isNaN(p.lat) || Double.isNaN(p.lon)) {
                    p.lat = Double.NaN;
                    p.lon = Double.NaN;
                }
                t[i] = p;
            }
            if (t.length < (inCorso ? 1 : 2)) return false;
            tappe = t;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Scarica/legge le coordinate in un thread a parte: può richiedere qualche secondo. */
    private void cercaCoordinate() {
        final Tappa[] mie = tappe;
        final ArrayList<Integer> mancanti = new ArrayList<>();
        for (int i = 0; i < mie.length; i++) if (!mie[i].haCoord()) mancanti.add(i);
        if (mancanti.isEmpty()) return;  // la pagina ha già dato tutte le coordinate
        final String[] nomi = new String[mancanti.size()];
        for (int i = 0; i < nomi.length; i++) nomi[i] = mie[mancanti.get(i)].nome;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final double[][] c = StopLocator.localizza(getApplicationContext(), nomi);
                Handler hh = h;
                if (hh == null) return;
                hh.post(new Runnable() {
                    @Override
                    public void run() {
                        if (tappe != mie) return;  // nel frattempo è partito un altro viaggio
                        for (int i = 0; i < nomi.length; i++) {
                            if (!Double.isNaN(c[i][0])) {
                                Tappa t = mie[mancanti.get(i)];
                                t.lat = c[i][0];
                                t.lon = c[i][1];
                            }
                        }
                        int n = 0;
                        for (Tappa t : mie) if (t.haCoord()) n++;
                        if (n == 0) parla(f("nogps", "Non ho le posizioni delle fermate: ti avviso con gli orari."));
                        else parla(f("trovate", "Fermate trovate con il GPS: {n} su {t}. Per le altre ti avviso con l'orario.", "n", String.valueOf(n), "t", String.valueOf(mie.length)));
                        aggiornaStato();
                    }
                });
            }
        }).start();
    }

    // ---- posizione

    private void avviaPosizione() {
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f, this, thread.getLooper());
        } catch (SecurityException e) {
            // permesso negato
        } catch (IllegalArgumentException e) {
            // GPS non presente
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 0f, this, thread.getLooper());
        } catch (SecurityException e) {
            // permesso negato
        } catch (IllegalArgumentException e) {
            // provider non presente
        }
    }

    @Override
    public void onLocationChanged(Location l) {
        try {
            if (l.hasAccuracy() && l.getAccuracy() > 80f) return;
            ultima = l;
            ultimaMs = SystemClock.elapsedRealtime();
            aggiornaGps();
        } catch (Exception e) {
            // un errore qui non deve fermare il viaggio
        }
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    // ---- logica degli avvisi

    private void aggiornaGps() {
        if (ultima == null || inChiusura) return;
        float vel = ultima.hasSpeed() ? ultima.getSpeed() : 0f;  // metri al secondo
        float[] d = new float[1];
        for (int k = prossima; k < tappe.length; k++) {
            Tappa t = tappe[k];
            if (!t.haCoord()) continue;
            Location.distanceBetween(ultima.getLatitude(), ultima.getLongitude(), t.lat, t.lon, d);
            float dist = d[0];
            if (dist < t.minDist) t.minDist = dist;
            if (k == prossima) {
                double raggio = Math.max(250.0, vel * 25.0);  // circa 25 secondi di anticipo
                if (!t.annunciata && dist <= raggio) annuncia(k);
                if (t.annunciata && !t.passata && (dist < 50f || (t.minDist < 150f && dist > t.minDist + 60f))) {
                    segnaSuperata(k);
                }
            } else if (!t.annunciata && dist <= 60f) {
                annuncia(k);  // sei proprio a una fermata più avanti: le precedenti le hai saltate
            }
        }
    }

    /** Ogni 5 secondi: avvisi a orario per le fermate senza GPS, e chiusura a fine viaggio. */
    private void tick() {
        if (!attivo || inChiusura) return;
        try {
            double ora = (System.currentTimeMillis() - giornoMs) / 60000.0;
            boolean gpsFresco = ultima != null && SystemClock.elapsedRealtime() - ultimaMs < 90000L;
            boolean cambiato;
            do {
                cambiato = false;
                if (prossima >= tappe.length) break;
                Tappa t = tappe[prossima];
                if (t.haCoord() && gpsFresco) break;  // se ne occupa il GPS
                if (!t.annunciata && ora >= t.minuti - 1.0) {
                    if (ora <= t.minuti + 5.0) {
                        annuncia(prossima);
                    } else {
                        t.annunciata = true;  // troppo tardi: la salto senza avviso
                        t.passata = true;
                        prossima++;
                        cambiato = true;
                    }
                } else if (t.annunciata && !t.passata && ora >= t.minuti + 0.5) {
                    segnaSuperata(prossima);
                    cambiato = true;
                }
            } while (cambiato);

            Tappa ultimaTappa = tappe[tappe.length - 1];
            if (ora > ultimaTappa.minuti + 20.0) {
                chiudi();
                return;
            }
        } catch (Exception e) {
            // si riprova al prossimo giro
        }
        Handler hh = h;
        if (hh == null) return;
        hh.postDelayed(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 5000);
    }

    private void annuncia(int k) {
        for (int j = prossima; j < k; j++) {
            tappe[j].annunciata = true;
            tappe[j].passata = true;
        }
        prossima = k;
        Tappa t = tappe[k];
        t.annunciata = true;

        StringBuilder sb = new StringBuilder();
        if (k == tappe.length - 1 && t.scendi) {
            sb.append(f("dest", "Prossima fermata, la tua destinazione: {n}. Preparati a scendere.", "n", t.nome));
        } else if (t.scendi) {
            sb.append(f("scendi", "Prossima fermata: {n}. Qui devi scendere.", "n", t.nome));
        } else {
            sb.append(f("prossima", "Prossima fermata: {n}.", "n", t.nome));
        }
        if (t.scendi && !t.nota.isEmpty()) sb.append(' ').append(t.nota);
        if (!t.scendi && k + 1 < tappe.length && tappe[k + 1].scendi) {
            sb.append(' ').append(f("succ", "La successiva è dove scendi: {n}.", "n", tappe[k + 1].nome));
        }
        parla(sb.toString());
        vibra(t.scendi);
        aggiornaStato();
    }

    private void segnaSuperata(int k) {
        tappe[k].annunciata = true;
        tappe[k].passata = true;
        prossima = k + 1;
        aggiornaStato();
        Handler hh = h;
        if (prossima >= tappe.length && hh != null) {
            inChiusura = true;
            hh.postDelayed(new Runnable() {
                @Override
                public void run() {
                    chiudi();
                }
            }, 20000);
        }
    }

    private void chiudi() {
        stopSelf();
    }

    // ---- voce, vibrazione, notifica

    private void avviaVoce() {
        tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(final int esito) {
                Handler hh = h;
                if (hh == null) return;
                hh.post(new Runnable() {
                    @Override
                    public void run() {
                        if (tts == null) return;
                        if (esito == TextToSpeech.SUCCESS) {
                            tts.setLanguage(new Locale(lingua));
                            tts.setAudioAttributes(attrVoce);
                            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                                @Override
                                public void onStart(String id) {
                                }

                                @Override
                                public void onDone(String id) {
                                    finito();
                                }

                                @Override
                                public void onError(String id) {
                                    finito();
                                }
                            });
                            ttsPronto = true;
                            for (String s : coda) dillo(s);
                            coda.clear();
                        }
                    }
                });
            }
        });
    }

    private void finito() {
        Handler hh = h;
        if (hh == null) return;
        hh.post(new Runnable() {
            @Override
            public void run() {
                if (inParlato > 0) inParlato--;
                if (inParlato == 0 && focus != null && audio != null && Build.VERSION.SDK_INT >= 26) {
                    audio.abandonAudioFocusRequest(focus);
                }
            }
        });
    }

    private void parla(String testo) {
        if (!ttsPronto) {
            coda.add(testo);
            return;
        }
        dillo(testo);
    }

    private void dillo(String testo) {
        if (tts == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focus == null) {
                focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrVoce)
                        .build();
            }
            audio.requestAudioFocus(focus);
        }
        inParlato++;
        tts.speak(testo, TextToSpeech.QUEUE_ADD, null, "qp" + System.nanoTime());
    }

    @SuppressWarnings("deprecation")
    private void vibra(boolean lungo) {
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null) return;
            long[] schema = lungo ? new long[]{0, 400, 150, 400, 150, 400} : new long[]{0, 250};
            v.vibrate(VibrationEffect.createWaveform(schema, -1));
        } catch (Exception e) {
            // senza vibrazione si va avanti lo stesso
        }
    }

    private static String hhmm(double minuti) {
        int m = (int) (((minuti % 1440) + 1440) % 1440);
        return String.format(Locale.ITALY, "%d:%02d", m / 60, m % 60);
    }

    private void aggiornaStato() {
        String s;
        if (prossima >= tappe.length) {
            s = f("arrivato", "Sei arrivato a destinazione.");
        } else {
            Tappa t = tappe[prossima];
            s = f(t.haCoord() ? "statoGps" : "statoOrario", t.haCoord() ? "Prossima fermata: {n}, alle {h} (con il GPS)." : "Prossima fermata: {n}, alle {h} (a orario).", "n", t.nome, "h", hhmm(t.minuti));
        }
        stato = linea + ". " + s;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIFICA_ID, notifica(stato));
        } catch (Exception e) {
            // la notifica è solo un'informazione in più
        }
    }

    private void creaCanale() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel c = new NotificationChannel(CANALE, "Viaggio in corso", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(c);
    }

    @SuppressWarnings("deprecation")
    private Notification notifica(String testo) {
        Intent apri = new Intent(this, MainActivity.class);
        apri.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pa = PendingIntent.getActivity(this, 0, apri, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent ferma = new Intent(this, TripService.class);
        ferma.setAction("STOP");
        PendingIntent pf = PendingIntent.getService(this, 1, ferma, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CANALE)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setContentTitle(f("titolo", "Quando Passa: viaggio in corso"))
                .setContentText(testo)
                .setStyle(new Notification.BigTextStyle().bigText(testo))
                .setContentIntent(pa)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, f("termina", "Termina il viaggio"), pf)
                .build();
    }

    // ---- chiusura

    private void pulisci() {
        try {
            if (lm != null) lm.removeUpdates(this);
        } catch (Exception e) {
            // già tolto
        }
        lm = null;
        if (h != null) h.removeCallbacksAndMessages(null);
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception e) {
                // già chiuso
            }
        }
        tts = null;
        ttsPronto = false;
        coda.clear();
        inParlato = 0;
        if (focus != null && audio != null && Build.VERSION.SDK_INT >= 26) {
            try {
                audio.abandonAudioFocusRequest(focus);
            } catch (Exception e) {
                // già rilasciato
            }
        }
        focus = null;
        if (wl != null && wl.isHeld()) wl.release();
        wl = null;
        if (thread != null) thread.quitSafely();
        thread = null;
        h = null;
        ultima = null;
    }
}
