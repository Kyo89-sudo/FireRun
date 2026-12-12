package com.kyo89.firerun;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Cache su disco dei riquadri già pronti (PNG alla misura della griglia) e dei dati
 * che costano caro da leggere (nome, banner sì/no, colore). Quando Fire OS chiude
 * FireRun per fare spazio, al ritorno la home si ricompone da qui senza aprire le
 * risorse di ogni app.
 *
 * Sicura per costruzione: ogni voce vale solo se il "timbro" dell'app (percorso
 * dell'APK, attività, lingua) è identico; altrimenti si rilegge dall'app. Un file
 * rovinato o mancante viene semplicemente ignorato. Usata da un solo thread (io).
 */
final class TileCache {
    private static final String VERSION = "1";

    static final class Meta {
        final String stamp, label;
        final boolean leanback, hasBanner;
        final int color;

        Meta(String stamp, String label, boolean leanback, boolean hasBanner, int color) {
            this.stamp = stamp;
            this.label = label;
            this.leanback = leanback;
            this.hasBanner = hasBanner;
            this.color = color;
        }
    }

    private final File dir, index;
    private final String size;
    private final Map<String, Meta> meta = new HashMap<>();
    private boolean dirty;

    TileCache(Context ctx, int w, int h) {
        dir = new File(ctx.getCacheDir(), "tiles");
        index = new File(dir, "index.txt");
        size = w + "x" + h;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        read();
    }

    private void read() {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(index), StandardCharsets.UTF_8))) {
            String head = r.readLine();
            // Misura dei riquadri diversa (altro schermo) o formato vecchio: si riparte da zero.
            if (!(VERSION + "\t" + size).equals(head)) {
                dirty = true;
                return;
            }
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t", 6);
                if (f.length < 6) continue;
                try {
                    meta.put(f[0], new Meta(f[1], f[5], "1".equals(f[2]), "1".equals(f[3]),
                            (int) Long.parseLong(f[4], 16)));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (IOException | RuntimeException e) {
            meta.clear();
            dirty = true;
        }
    }

    /** Dati salvati per l'app, solo se il timbro coincide. */
    Meta get(String key, String stamp) {
        Meta m = meta.get(key);
        return m != null && m.stamp.equals(stamp) ? m : null;
    }

    /** Riquadro salvato (bitmap normale, modificabile dal chiamante); null se manca o è rovinato. */
    Bitmap loadArt(String key) {
        File f = file(key);
        if (!f.isFile()) return null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getPath(), o);
        } catch (OutOfMemoryError | RuntimeException e) {
            return null;
        }
    }

    void put(String key, Meta m, Bitmap tile) {
        File f = file(key);
        File tmp = new File(dir, f.getName() + ".tmp");
        boolean ok = false;
        if (tile != null) {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                ok = tile.compress(Bitmap.CompressFormat.PNG, 100, out);
            } catch (IOException | RuntimeException ignored) {
            }
        }
        if (ok && tmp.renameTo(f)) {
            meta.put(key, m);
        } else {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            meta.remove(key);
        }
        dirty = true;
    }

    /** Toglie le app che non ci sono più e salva l'indice se è cambiato. */
    void commit(Set<String> keep) {
        if (meta.keySet().retainAll(keep)) dirty = true;
        if (!dirty) return;
        File tmp = new File(dir, "index.tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            w.write(VERSION + "\t" + size + "\n");
            for (Map.Entry<String, Meta> e : meta.entrySet()) {
                Meta m = e.getValue();
                w.write(e.getKey() + "\t" + m.stamp + "\t" + (m.leanback ? "1" : "0") + "\t"
                        + (m.hasBanner ? "1" : "0") + "\t" + Integer.toHexString(m.color) + "\t"
                        + m.label.replace('\t', ' ').replace('\n', ' ') + "\n");
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(index)) return;
        dirty = false;
        // Via i PNG orfani (app disinstallate o vecchie misure)
        File[] files = dir.listFiles();
        if (files == null) return;
        Set<String> names = new java.util.HashSet<>();
        for (String k : meta.keySet()) names.add(file(k).getName());
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".png") && !names.contains(n)) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private File file(String key) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            b.append(Character.isLetterOrDigit(c) || c == '.' || c == '_' ? c : '_');
        }
        // Hash in coda: due nomi che diventano uguali dopo la pulizia restano distinti.
        return new File(dir, b + "-" + Integer.toHexString(key.hashCode()) + ".png");
    }
}
