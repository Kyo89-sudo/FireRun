package com.kyo89.firerun;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Legge le app installate. Da chiamare fuori dal thread UI (un thread alla volta).
 *
 * Tre livelli, dal più veloce: voci già in memoria, riquadri salvati su disco
 * ({@link TileCache}), e solo per le app nuove o aggiornate la lettura vera
 * (nome, banner, icona) dalle risorse dell'app.
 */
final class AppRepository {
    private AppRepository() {}

    private static Map<String, AppEntry> cache = new HashMap<>();
    private static TileCache disk;
    private static int tileW, tileH;

    static synchronized List<AppEntry> load(Context ctx, int w, int h) {
        if (disk == null || w != tileW || h != tileH) {
            tileW = w;
            tileH = h;
            cache = new HashMap<>();
            disk = new TileCache(ctx, w, h);
        }
        PackageManager pm = ctx.getPackageManager();
        String locale = Locale.getDefault().toString();
        Map<String, AppEntry> byPackage = new LinkedHashMap<>();
        // Prima gli ingressi TV (con banner), poi quelli normali per le app solo-telefono.
        collect(pm, byPackage, Intent.CATEGORY_LEANBACK_LAUNCHER, true, locale);
        collect(pm, byPackage, Intent.CATEGORY_LAUNCHER, false, locale);
        byPackage.remove(ctx.getPackageName());
        cache = new HashMap<>(byPackage); // le app disinstallate escono dalla cache

        Set<String> keys = new HashSet<>();
        for (AppEntry e : byPackage.values()) keys.add(e.key);
        disk.commit(keys);

        List<AppEntry> list = new ArrayList<>(byPackage.values());
        final Collator collator = Collator.getInstance();
        collator.setStrength(Collator.PRIMARY);
        Collections.sort(list, (a, b) -> collator.compare(a.label, b.label));
        return list;
    }

    /** Android chiede memoria: via i riquadri (restano su disco) e le icone. */
    static synchronized void dropAll() {
        for (AppEntry e : cache.values()) e.dropAll();
    }

    private static void collect(PackageManager pm, Map<String, AppEntry> out, String category,
                                boolean leanback, String locale) {
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(category);
        List<ResolveInfo> found;
        try {
            found = pm.queryIntentActivities(query, 0);
        } catch (RuntimeException e) {
            return;
        }
        for (ResolveInfo ri : found) {
            ActivityInfo ai = ri.activityInfo;
            if (ai == null || out.containsKey(ai.packageName)) continue;

            // Un aggiornamento cambia il percorso dell'APK: con lo stesso "timbro" si riusa la voce.
            String dir = ai.applicationInfo != null ? ai.applicationInfo.sourceDir : "";
            String stamp = dir + '|' + ai.name + '|' + leanback + '|' + locale;
            String key = new android.content.ComponentName(ai.packageName, ai.name).flattenToShortString();

            AppEntry old = cache.get(ai.packageName);
            if (old != null && old.stamp.equals(stamp)) {
                if (old.art == null) {
                    Bitmap sw = disk.loadArt(old.key);
                    if (sw != null) old.art = Gfx.forDisplay(sw);
                }
                if (old.art != null || old.seed == null) {
                    out.put(ai.packageName, old);
                    continue;
                }
            }

            TileCache.Meta m = disk.get(key, stamp);
            if (m != null) {
                Bitmap sw = disk.loadArt(key);
                if (sw != null) {
                    Bitmap seed = safeSeed(sw);
                    out.put(ai.packageName, new AppEntry(ri, m.label, m.leanback, m.hasBanner, stamp,
                            m.color, seed, Gfx.forDisplay(sw)));
                    continue;
                }
            }

            out.put(ai.packageName, build(pm, ri, ai, leanback, stamp, key));
        }
    }

    /** Lettura completa dalle risorse dell'app (solo app nuove o aggiornate). */
    private static AppEntry build(PackageManager pm, ResolveInfo ri, ActivityInfo ai, boolean leanback,
                                  String stamp, String key) {
        CharSequence labelCs = null;
        try {
            labelCs = ri.loadLabel(pm);
        } catch (RuntimeException ignored) {
        }
        String label = labelCs != null ? labelCs.toString().trim() : ai.packageName;
        if (label.isEmpty()) label = ai.packageName;

        Drawable banner = null;
        try {
            banner = ai.loadBanner(pm);
            if (banner == null && ai.applicationInfo != null) banner = ai.applicationInfo.loadBanner(pm);
        } catch (RuntimeException ignored) {
        }
        Drawable icon = null;
        if (banner == null) {
            try {
                icon = ri.loadIcon(pm);
            } catch (RuntimeException ignored) {
            }
        }

        Bitmap tile = null;
        int color = Ui.hue(ai.packageName);
        Bitmap seed = null;
        try {
            tile = Gfx.renderTile(banner, icon, ai.packageName, tileW, tileH);
            color = Gfx.tileColor(tile);
            seed = Gfx.seed(tile);
            disk.put(key, new TileCache.Meta(stamp, label, leanback, banner != null, color), tile);
        } catch (OutOfMemoryError | RuntimeException e) {
            tile = null; // la griglia mostra il nome su fondo colorato
        }
        return new AppEntry(ri, label, leanback, banner != null, stamp, color, seed, Gfx.forDisplay(tile));
    }

    private static Bitmap safeSeed(Bitmap sw) {
        try {
            return Gfx.seed(sw);
        } catch (OutOfMemoryError | RuntimeException e) {
            return null;
        }
    }
}
