package com.kyo89.firerun;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;

/**
 * Un'app installata mostrata nel launcher.
 *
 * Il riquadro ({@link #art}) è già pronto alla misura della griglia: banner TV oppure,
 * per le app senza banner, l'icona su uno sfondo sfumato. Viene salvato su disco
 * (vedi {@link TileCache}) e al riavvio di FireRun si rilegge da lì invece di aprire
 * le risorse di ogni app: home visibile molto prima.
 */
final class AppEntry {
    final String key;          // "pacchetto/attività"
    final String pkg;
    final String label;
    final ComponentName component;
    final boolean leanback;    // ha un ingresso pensato per la TV
    final boolean hasBanner;   // il riquadro è il banner TV dell'app
    final String stamp;        // cambia quando l'app viene aggiornata
    final int color;           // colore medio del riquadro (Top Shelf, menu)
    final Bitmap seed;         // 48×27 già sfocata: base del Top Shelf (pochi kB)
    private final ResolveInfo info;

    /** Riquadro alla misura della griglia. Può tornare null se Android chiede memoria. */
    volatile Bitmap art;

    // Usati solo dal thread UI dopo la creazione.
    private Drawable icon;
    private boolean iconLoaded;

    AppEntry(ResolveInfo info, String label, boolean leanback, boolean hasBanner, String stamp,
             int color, Bitmap seed, Bitmap art) {
        this.info = info;
        this.component = new ComponentName(info.activityInfo.packageName, info.activityInfo.name);
        this.pkg = component.getPackageName();
        this.key = component.flattenToShortString();
        this.label = label;
        this.leanback = leanback;
        this.hasBanner = hasBanner;
        this.stamp = stamp;
        this.color = color;
        this.seed = seed;
        this.art = art;
    }

    /** Icona caricata alla prima richiesta (menu, Cerca, Aggiungi): la griglia non la usa. */
    Drawable icon(PackageManager pm) {
        if (!iconLoaded) {
            iconLoaded = true;
            try {
                icon = info.loadIcon(pm);
            } catch (RuntimeException ignored) {
            }
        }
        return icon;
    }

    /** Libera l'icona (serve solo a menu e finestre): si ricarica quando serve. */
    void dropExtras() {
        icon = null;
        iconLoaded = false;
    }

    /** Libera tutto ciò che è in memoria: il riquadro si rilegge dal disco. */
    void dropAll() {
        dropExtras();
        art = null;
    }

    Intent launchIntent() {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(leanback ? Intent.CATEGORY_LEANBACK_LAUNCHER : Intent.CATEGORY_LAUNCHER);
        i.setComponent(component);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return i;
    }
}
