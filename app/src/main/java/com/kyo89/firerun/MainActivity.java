package com.kyo89.firerun;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home di FireRun in stile Apple TV: in alto il "Top Shelf" dell'app selezionata
 * (nome grande, sfondo del suo colore), sotto la griglia a 5 colonne con prima i
 * preferiti (e il riquadro Aggiungi), poi Tutte le app. Nessuna pubblicità.
 */
public class MainActivity extends Activity {

    private static final String SEC_FAV = "fav:";
    private static final String SEC_ALL = "all:";
    private static final long UPDATE_EVERY_MS = 2L * 60 * 60 * 1000;   // controllo ogni 2 ore
    private static final long REPROMPT_MS = 24L * 60 * 60 * 1000;      // se annulli, riprova dopo 24 h
    private static final int DEFAULT_FAVS = 5;
    private static final int COLUMNS = 5;
    private static final float TILE_R = 14; // dp: angoli appena più morbidi
    private static final float FOCUS_SCALE = 1.12f;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();   // lettura app
    private final ExecutorService net = Executors.newSingleThreadExecutor();  // rete (aggiornamenti)
    private final Map<String, AppEntry> tagApps = new HashMap<>();
    private static final java.util.regex.Pattern MARKS = java.util.regex.Pattern.compile("\\p{M}+");

    private Prefs prefs;
    private List<AppEntry> apps = new ArrayList<>();
    private Map<String, AppEntry> byKey = new HashMap<>();

    private ShelfView shelf;
    private ScrollView scroll;
    private LinearLayout col;
    private GridLayout favGrid, allGrid;
    private TextView allHeader, heroOver, heroTitle, heroMeta, clock, dateView;
    private TextView updatePill;
    private View firstFavView, firstAllView;

    private AppEntry heroApp;
    private String focusTag;
    private String lastSignature;   // per non ricostruire la griglia se non è cambiato nulla
    private int loadGen, tileW, tileH, gap, margin, heroH, screenH;
    /** App installate/rimosse mentre FireRun non era davanti: ricarica al ritorno. */
    private boolean packagesDirty = true;
    private boolean started;
    private java.text.DateFormat timeFormat, dateFormat;

    // Registrato per tutta la vita dell'activity: prima veniva tolto in onStop e le app
    // installate mentre si guardava altro comparivano solo ricaricando tutto a ogni ritorno.
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            // Durante l'aggiornamento di un'app Android manda prima «rimossa» e poi «aggiunta».
            // Ricaricare in mezzo faceva sparire l'app per un attimo, e con lei il suo posto
            // nei preferiti, che veniva perso per sempre. Si aspetta l'evento finale.
            if (Intent.ACTION_PACKAGE_REMOVED.equals(i.getAction())
                    && i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return;
            if (started) reload();
            else packagesDirty = true;
        }
    };

    /** Aggiorna l'orologio allo scoccare di ogni minuto (prima poteva restare indietro di 15 s). */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateClock();
            ui.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 50);
        }
    };

    // ================================================================ ciclo di vita

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        computeSizes();
        buildShell();
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        registerReceiver(packageReceiver, f);
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        timeFormat = null; // il formato 12/24 h può essere cambiato nel frattempo
        ui.removeCallbacks(tick);
        ui.post(tick);
        if (packagesDirty || apps.isEmpty()) {
            packagesDirty = false;
            reload();
        } else if (heroApp != null) {
            refreshHero(); // solo "Aperta … fa"
        }
    }

    /** Letto dal servizio Tasto Home (stesso processo). */
    private static volatile boolean visible;

    static boolean isVisible() {
        return visible;
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        // Tornati in FireRun: il tasto Home riprende a funzionare normalmente.
        HomeRedirectService.shown(); // FireRun è davanti: il servizio toglie il velo
        checkUpdate(false); // dopo visible=true: l'auto-aggiornamento parte solo con FireRun davanti
        checkWallpaper();
    }

    @Override
    protected void onPause() {
        visible = false;
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        ui.removeCallbacks(tick);
    }

    /** Android chiede memoria: con FireRun dietro a un'app si liberano icone e sfondo non usati. */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < TRIM_MEMORY_UI_HIDDEN) return;
        for (AppEntry a : apps) a.dropIconIfBanner();
        if (prefs.theme() != ShelfView.THEME_IMAGE) releaseWallpaper();
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(packageReceiver);
        } catch (RuntimeException ignored) {
        }
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        net.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        goTop();
    }

    @Override
    public void onBackPressed() {
        goTop();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            View f = getCurrentFocus();
            AppEntry app = f != null && f.getTag() instanceof String ? tagApps.get(f.getTag()) : null;
            if (app != null) showAppMenu(app);
            else showOptions(0);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            showSearch();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ================================================================ misure

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    /**
     * Proporzioni prese da Apple TV su 1280×720 (margini 93, spazi 36, riquadri 5:3),
     * riportate sullo schermo reale: 5 colonne che entrano esattamente.
     */
    private void computeSizes() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = Math.max(dm.widthPixels, dm.heightPixels);
        screenH = Math.min(dm.widthPixels, dm.heightPixels);
        margin = Math.round(w * 0.072f);
        gap = Math.round(w * 0.028f);
        tileW = (w - 2 * margin - (COLUMNS - 1) * gap) / COLUMNS;
        tileH = tileW * 3 / 5;
    }

    // ================================================================ struttura

    private void buildShell() {
        FrameLayout root = new FrameLayout(this);
        shelf = new ShelfView(this);
        shelf.setTheme(prefs.theme());
        root.addView(shelf, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Lo scorrimento lo decidiamo noi (ensureVisible): quello automatico di Android
        // lascia le icone ingrandite a filo del bordo e non riporta su il Top Shelf.
        scroll = new ScrollView(this) {
            @Override
            protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
                return 0;
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        // Le griglie usano mezzo spazio per lato in ogni cella: il bordo esterno
        // risulta esattamente "margin".
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClipChildren(false);
        col.setClipToPadding(false);
        col.setPadding(margin - gap / 2, dp(18), margin - gap / 2, dp(64));
        scroll.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        col.addView(buildHeader(), insetParams(ViewGroup.LayoutParams.WRAP_CONTENT));

        // La prima riga di app parte a circa il 60 % dello schermo, come su Apple TV.
        heroH = Math.max(dp(150), Math.round(screenH * 0.60f) - dp(18) - dp(42) - dp(16));
        col.addView(buildHero(), insetParams(heroH));

        favGrid = newGrid();
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(16);
        col.addView(favGrid, flp);

        allHeader = Ui.text(this, "Tutte le app", 20, true, Ui.WHITE);
        LinearLayout.LayoutParams hlp = insetParams(ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(18);
        hlp.bottomMargin = dp(14);
        col.addView(allHeader, hlp);

        allGrid = newGrid();
        col.addView(allGrid);

        scroll.getViewTreeObserver().addOnScrollChangedListener(() ->
                shelf.setReveal(1f - scroll.getScrollY() / (float) Math.max(1, heroH)));

        setContentView(root);
        updateClock();
    }

    /** Parametri per gli elementi allineati al margine (non alle celle della griglia). */
    private LinearLayout.LayoutParams insetParams(int height) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height);
        lp.leftMargin = gap / 2;
        lp.rightMargin = gap / 2;
        return lp;
    }

    private GridLayout newGrid() {
        GridLayout g = new GridLayout(this);
        g.setColumnCount(COLUMNS);
        g.setUseDefaultMargins(false);
        g.setClipChildren(false);
        g.setClipToPadding(false);
        return g;
    }

    private View buildHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        bar.setMinimumHeight(dp(42));
        bar.setClipChildren(false);

        updatePill = Ui.pill(this, "Aggiornamento", R.drawable.ic_download, Ui.ACCENT, false);
        updatePill.setVisibility(View.GONE);
        updatePill.setOnClickListener(v -> Updater.downloadAndInstall(this, net, ui));
        LinearLayout.LayoutParams ulp = wrap();
        ulp.rightMargin = dp(14);
        bar.addView(updatePill, ulp);

        bar.addView(roundButton(R.drawable.ic_search, "Cerca", 0x24FFFFFF, v -> showSearch()), roundParams());
        View settings = roundButton(R.drawable.ic_settings, "Impostazioni del Fire Stick", 0x24FFFFFF,
                v -> openSystemSettings());
        settings.setOnLongClickListener(v -> {
            showOptions(0);
            return true;
        });
        bar.addView(settings, roundParams());
        bar.addView(appIconButton(), roundParams());

        // Orologio minimale: "dom 8 nov   05:34" su una riga, con un'ombra leggera per
        // restare leggibile su qualsiasi sfondo (anche le immagini chiare).
        dateView = Ui.text(this, "", 14, false, 0xD9FFFFFF);
        clock = Ui.text(this, "", 18, true, Ui.WHITE);
        clock.setTypeface(Ui.MEDIUM);
        for (TextView t : new TextView[]{dateView, clock}) t.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        LinearLayout.LayoutParams dlp = wrap();
        dlp.leftMargin = dp(8);
        bar.addView(dateView, dlp);
        LinearLayout.LayoutParams clp = wrap();
        clp.leftMargin = dp(10);
        bar.addView(clock, clp);
        return bar;
    }

    private LinearLayout.LayoutParams roundParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(38), dp(38));
        lp.rightMargin = dp(10);
        return lp;
    }

    /** Pulsante rotondo in alto a destra: a riposo vetro (o arancio), selezionato bianco. */
    private View roundButton(int icon, String description, int normalFill, View.OnClickListener click) {
        FrameLayout b = new FrameLayout(this);
        GradientDrawable normal = new GradientDrawable();
        normal.setShape(GradientDrawable.OVAL);
        normal.setColor(normalFill);
        GradientDrawable focused = new GradientDrawable();
        focused.setShape(GradientDrawable.OVAL);
        focused.setColor(Ui.WHITE);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{android.R.attr.state_pressed}, focused);
        bg.addState(new int[]{}, normal);
        b.setBackground(bg);
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription(description);
        b.setOnClickListener(click);

        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setDuplicateParentStateEnabled(true);
        iv.setImageTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}},
                new int[]{Ui.INK, Ui.INK, Ui.WHITE}));
        b.addView(iv, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));

        b.setOnFocusChangeListener((v, has) -> {
            float s = has ? 1.12f : 1f;
            v.animate().scaleX(s).scaleY(s).setDuration(120).start();
            if (has) scroll.smoothScrollTo(0, 0);
        });
        return b;
    }

    /** Pulsante Opzioni: l'icona di FireRun, con l'anello bianco quando è selezionata. */
    private View appIconButton() {
        FrameLayout b = new FrameLayout(this);
        ImageView iv = new ImageView(this);
        iv.setImageResource(R.drawable.ic_launcher);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription("Opzioni FireRun");
        b.setOnClickListener(v -> showOptions(0));
        final GradientDrawable ring = Ui.ring(this, 10);
        b.setOnFocusChangeListener((v, has) -> {
            float sc = has ? 1.14f : 1f;
            v.animate().scaleX(sc).scaleY(sc).setDuration(120).start();
            b.setForeground(has ? ring : null);
            if (has) scroll.smoothScrollTo(0, 0);
        });
        return b;
    }

    private View buildHero() {
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.BOTTOM);
        hero.setPadding(0, 0, 0, dp(6));

        heroOver = Ui.text(this, "", 11, true, 0xB8FFFFFF);
        heroOver.setLetterSpacing(0.16f);
        heroTitle = Ui.oneLine(Ui.text(this, "FireRun", 46, true, Ui.WHITE));
        heroTitle.setShadowLayer(dp(10), 0, dp(2), 0x4D000000); // più leggibile sugli sfondi chiari
        heroTitle.setLetterSpacing(-0.03f);
        heroTitle.setPadding(0, dp(6), 0, dp(6));
        heroMeta = Ui.oneLine(Ui.text(this, "Caricamento app…", 14, false, 0xC7FFFFFF));

        hero.addView(heroOver);
        hero.addView(heroTitle);
        hero.addView(heroMeta);
        return hero;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // ================================================================ dati

    private void reload() {
        final int gen = ++loadGen;
        final Context app = getApplicationContext();
        try {
            io.execute(() -> {
                final List<AppEntry> list;
                try {
                    list = AppRepository.load(app);
                } catch (RuntimeException e) {
                    // Meglio tenere la griglia di prima che chiudere FireRun.
                    return;
                }
                ui.post(() -> {
                    if (gen != loadGen || isFinishing() || isDestroyed()) return;
                    if (signature(list).equals(lastSignature)) {
                        // Nulla di cambiato: niente ricostruzione (niente sfarfallio), solo il Top Shelf aggiornato.
                        refreshHero();
                        return;
                    }
                    apps = list;
                    rebuildAll();
                });
            });
        } catch (RuntimeException ignored) {
        }
    }

    /** Impronta di ciò che si vede in griglia: app installate (e nomi), preferiti, app nascoste. */
    private String signature(List<AppEntry> list) {
        StringBuilder b = new StringBuilder();
        for (AppEntry a : list) b.append(a.key).append('=').append(a.label).append('|');
        b.append("#").append(prefs.dock()).append("#").append(new java.util.TreeSet<>(prefs.hidden()));
        return b.toString();
    }

    private void refreshHero() {
        if (heroApp != null) showHero(heroApp, focusTag != null && focusTag.startsWith(SEC_ALL) ? SEC_ALL : SEC_FAV);
    }

    private void rebuildAll() {
        tagApps.clear();
        byKey = new HashMap<>();
        for (AppEntry a : apps) byKey.put(a.key, a);
        if (!apps.isEmpty()) {
            // Preferiti, app nascoste e date seguono l'app anche se un aggiornamento cambia
            // il nome della sua schermata iniziale, e restano se l'app è solo momentaneamente
            // assente dall'elenco. Si tolgono solo le app davvero disinstallate.
            List<String> dockKeys = prefs.dock();
            List<String> fixedDock = resolveKeys(dockKeys);
            if (!fixedDock.equals(dockKeys)) prefs.setDock(fixedDock);
            Set<String> hiddenKeys = prefs.hidden();
            Set<String> fixedHidden = new java.util.HashSet<>(resolveKeys(new ArrayList<>(hiddenKeys)));
            if (!fixedHidden.equals(hiddenKeys)) prefs.setHidden(fixedHidden);
            Set<String> keepLaunch = new java.util.HashSet<>(byKey.keySet());
            for (String k : prefs.launchKeys()) if (isInstalled(pkgOf(k))) keepLaunch.add(k);
            prefs.pruneLaunches(keepLaunch);
        }
        lastSignature = signature(apps);
        firstFavView = null;
        firstAllView = null;

        // Primo avvio: alcune app TV come preferite.
        if (!prefs.hasDock() && !apps.isEmpty()) {
            List<String> start = new ArrayList<>();
            for (AppEntry a : apps) if (a.leanback && start.size() < DEFAULT_FAVS) start.add(a.key);
            for (AppEntry a : apps) if (!start.contains(a.key) && start.size() < DEFAULT_FAVS) start.add(a.key);
            prefs.setDock(start);
        }

        // --- preferiti + Aggiungi ---
        favGrid.removeAllViews();
        int i = 0;
        for (String k : visibleDock()) {
            AppEntry a = byKey.get(k);
            View cell = appCell(a, SEC_FAV, i < COLUMNS);
            if (firstFavView == null) firstFavView = cell.findViewWithTag(SEC_FAV + a.key);
            favGrid.addView(cell, cellParams());
            i++;
        }
        View add = addCell(i < COLUMNS);
        favGrid.addView(add, cellParams());
        if (firstFavView == null) firstFavView = add.findViewWithTag("act:add");

        // --- tutte le app ---
        allGrid.removeAllViews();
        Set<String> hidden = prefs.hidden();
        int n = 0;
        for (AppEntry a : apps) {
            if (hidden.contains(a.key)) continue;
            View cell = appCell(a, SEC_ALL, false);
            if (firstAllView == null) firstAllView = cell.findViewWithTag(SEC_ALL + a.key);
            allGrid.addView(cell, cellParams());
            n++;
        }
        allHeader.setText("Tutte le app (" + n + ")");

        // Dopo ogni ricarica le AppEntry sono nuove: aggancia il Top Shelf a quella aggiornata.
        if (heroApp != null) heroApp = byKey.get(heroApp.key);
        if (heroApp == null) {
            List<String> d = prefs.dock();
            heroApp = !d.isEmpty() ? byKey.get(d.get(0)) : (apps.isEmpty() ? null : apps.get(0));
        }
        if (heroApp != null) showHero(heroApp, SEC_FAV);

        // La selezione va ripristinata DOPO il layout: prima le posizioni sono tutte 0
        // e lo scorrimento riporterebbe in cima anche se l'app era in fondo alla griglia.
        col.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                col.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                restoreFocus();
            }
        });
        col.requestLayout();
    }

    private static String pkgOf(String key) {
        int slash = key.indexOf('/');
        return slash > 0 ? key.substring(0, slash) : key;
    }

    private boolean isInstalled(String pkg) {
        try {
            getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Aggiorna un elenco di app salvate: chiave cambiata (stessa app, altra schermata
     * iniziale) → nuova chiave; app installata ma ora assente dall'elenco → resta;
     * app disinstallata → via. Niente doppioni.
     */
    private List<String> resolveKeys(List<String> keys) {
        Map<String, String> byPkg = new HashMap<>();
        for (AppEntry a : apps) if (!byPkg.containsKey(a.pkg)) byPkg.put(a.pkg, a.key);
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String k : keys) {
            if (byKey.containsKey(k)) {
                out.add(k);
                continue;
            }
            String moved = byPkg.get(pkgOf(k));
            if (moved != null) out.add(moved);
            else if (isInstalled(pkgOf(k))) out.add(k);
        }
        return new ArrayList<>(out);
    }

    /** Preferiti che si vedono davvero (le app momentaneamente assenti restano salvate ma non compaiono). */
    private List<String> visibleDock() {
        List<String> out = new ArrayList<>();
        for (String k : prefs.dock()) if (byKey.containsKey(k) && !out.contains(k)) out.add(k);
        return out;
    }

    /** Salva l'ordine dei preferiti visibili, tenendo in coda quelli momentaneamente assenti. */
    private void saveDock(List<String> visible) {
        List<String> all = new ArrayList<>(visible);
        for (String k : prefs.dock()) if (!byKey.containsKey(k) && !all.contains(k)) all.add(k);
        prefs.setDock(all);
    }

    /** Ogni cella occupa un riquadro più mezzo spazio per lato: 5 colonne = larghezza esatta. */
    private GridLayout.LayoutParams cellParams() {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = tileW;
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.setMargins(gap / 2, 0, gap / 2, dp(14));
        return lp;
    }

    // ================================================================ riquadri

    /** Riquadro di un'app: banner TV (o icona e nome) e, sotto, il nome visibile solo se selezionato. */
    private View appCell(final AppEntry app, final String section, final boolean firstRow) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setClipChildren(false);

        FrameLayout tile = new FrameLayout(this);
        tile.setBackground(Ui.round(this, TILE_R, Ui.hue(app.pkg)));
        tile.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        tile.setClipToOutline(true);
        tile.setElevation(dp(2));

        if (app.banner != null) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setImageDrawable(copy(app.banner));
            tile.addView(iv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            // Come Apple TV per le app senza banner: sfondo sfumato dal colore dell'icona e
            // icona grande al centro; il nome compare sotto quando il riquadro è selezionato.
            int c = appColor(app);
            float[] hsv = new float[3];
            Color.colorToHSV(c, hsv);
            float v = hsv[2];
            hsv[2] = Math.min(1f, v * 1.18f);
            int top = Color.HSVToColor(hsv);
            hsv[2] = v * 0.42f;
            int bottom = Color.HSVToColor(hsv);
            GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
            bg.setCornerRadius(dp(TILE_R));
            tile.setBackground(bg);
            GradientDrawable gloss = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x33FFFFFF, 0x00FFFFFF, 0x00FFFFFF});
            View glossView = new View(this);
            glossView.setBackground(gloss);
            tile.addView(glossView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            Drawable icon = app.icon(getPackageManager());
            if (icon != null) {
                ImageView iv = new ImageView(this);
                iv.setImageDrawable(copy(icon));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int sz = Math.round(tileH * 0.58f);
                tile.addView(iv, new FrameLayout.LayoutParams(sz, sz, Gravity.CENTER));
            } else {
                TextView name = Ui.text(this, app.label, 15, true, Ui.WHITE);
                name.setGravity(Gravity.CENTER);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.END);
                name.setPadding(dp(10), 0, dp(10), 0);
                tile.addView(name, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            }
        }
        cell.addView(tile, new LinearLayout.LayoutParams(tileW, tileH));

        TextView label = Ui.oneLine(Ui.text(this, app.label, 13, true, Ui.WHITE));
        label.setGravity(Gravity.CENTER);
        label.setAlpha(0f);
        cell.addView(label, labelParams());

        bindTile(tile, label, section + app.key, firstRow, app, section, v -> launch(app));
        tile.setLongClickable(true);
        tile.setOnLongClickListener(v -> {
            showAppMenu(app);
            return true;
        });
        return cell;
    }

    /** Riquadro tratteggiato «Aggiungi» in fondo ai preferiti. */
    private View addCell(boolean firstRow) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setClipChildren(false);

        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        GradientDrawable bg = Ui.round(this, TILE_R, 0x0FFFFFFF);
        bg.setStroke(dp(2), 0x73FFFFFF, dp(7), dp(5));
        tile.setBackground(bg);
        ImageView plus = new ImageView(this);
        plus.setImageResource(R.drawable.ic_plus);
        tile.addView(plus, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView t = Ui.text(this, "Aggiungi", 13, true, 0xD9FFFFFF);
        LinearLayout.LayoutParams tlp = wrap();
        tlp.topMargin = dp(6);
        tile.addView(t, tlp);
        tile.setContentDescription("Aggiungi ai preferiti");
        cell.addView(tile, new LinearLayout.LayoutParams(tileW, tileH));

        TextView label = Ui.oneLine(Ui.text(this, "Aggiungi ai preferiti", 13, true, Ui.WHITE));
        label.setGravity(Gravity.CENTER);
        label.setAlpha(0f);
        cell.addView(label, labelParams());

        bindTile(tile, label, "act:add", firstRow, null, null, v -> showAddApps());
        return cell;
    }

    /** L'etichetta può essere più larga del riquadro (occupa anche gli spazi) senza allargare la colonna. */
    private LinearLayout.LayoutParams labelParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(tileW + gap, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(-gap / 2, dp(14), -gap / 2, 0);
        return lp;
    }

    /**
     * Comportamento della selezione, come su Apple TV: il riquadro si solleva
     * (più grande, ombra, riflesso in alto), compare il nome sotto, il Top Shelf
     * mostra l'app e la pagina scorre per tenerlo ben visibile.
     */
    private void bindTile(final ViewGroup tile, final TextView label, final String tag, final boolean firstRow,
                          final AppEntry app, final String section, View.OnClickListener click) {
        tile.setTag(tag);
        if (app != null) {
            tagApps.put(tag, app);
            tile.setContentDescription(app.label);
        }
        tile.setFocusable(true);
        tile.setClickable(true);
        tile.setOnClickListener(click);
        final Drawable sheen = sheen();
        tile.setOnFocusChangeListener((v, has) -> {
            float s = has ? FOCUS_SCALE : 1f;
            // withLayer: durante l'ingrandimento il riquadro è un'unica texture, più leggera da animare.
            v.animate().scaleX(s).scaleY(s).translationZ(has ? dp(16) : 0).setDuration(140).withLayer().start();
            v.setForeground(has ? sheen : null);
            label.animate().alpha(has ? 1f : 0f).setDuration(140).start();
            if (!has) return;
            focusTag = tag;
            if (app != null) showHero(app, section);
            if (firstRow) scroll.smoothScrollTo(0, 0);
            else ensureVisible(v);
        });
    }

    /** Riflesso chiaro in alto + bordo sottile: l'effetto "vetro" dei riquadri selezionati. */
    private Drawable sheen() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x4DFFFFFF, 0x0DFFFFFF, 0x00FFFFFF});
        g.setCornerRadius(dp(TILE_R));
        g.setStroke(Math.max(1, dp(1.5f)), 0x99FFFFFF);
        return g;
    }

    /** Scorre la pagina quanto basta perché il riquadro (ingrandito) e il suo nome restino ben dentro lo schermo. */
    private void ensureVisible(View v) {
        int top = 0;
        View p = v;
        while (p != null && p != col) {
            top += p.getTop();
            p = p.getParent() instanceof View ? (View) p.getParent() : null;
        }
        int bottom = top + v.getHeight() + dp(36);   // spazio per il nome sotto
        int y = scroll.getScrollY();
        int h = scroll.getHeight();
        int pad = dp(40);
        if (bottom + pad > y + h) scroll.smoothScrollTo(0, bottom + pad - h);
        else if (top - pad < y) scroll.smoothScrollTo(0, Math.max(0, top - pad));
    }

    private void showHero(AppEntry app, String section) {
        heroApp = app;
        heroOver.setText(SEC_FAV.equals(section) ? "PREFERITO" : "APP");
        heroTitle.setText(app.label);
        long ts = prefs.lastLaunch(app.key);
        String meta = "Premi OK per aprire  ·  ≡ per le opzioni";
        if (ts > 0) {
            long now = System.currentTimeMillis();
            CharSequence when = now - ts < DateUtils.MINUTE_IN_MILLIS ? "adesso"
                    : DateUtils.getRelativeTimeSpanString(ts, now, DateUtils.MINUTE_IN_MILLIS);
            meta = "Aperta " + when + "   ·   " + meta;
        }
        heroMeta.setText(meta);
        shelf.setAppColor(appColor(app));
    }

    /**
     * Colore medio del banner (o dell'icona) per tingere il Top Shelf, come fa Apple TV.
     * Di norma è già pronto (lo calcola AppRepository fuori dal thread UI).
     */
    private int appColor(AppEntry a) {
        if (a.hasColor()) return a.color();
        int color = Ui.averageColor(copy(a.banner != null ? a.banner : a.icon(getPackageManager())),
                Ui.hue(a.pkg));
        a.setColor(color);
        return color;
    }

    private void restoreFocus() {
        View target = focusTag != null ? col.findViewWithTag(focusTag) : null;
        if (target == null) target = firstFavView != null ? firstFavView : firstAllView;
        if (target != null) target.requestFocus();
    }

    private void goTop() {
        focusTag = null;
        if (scroll != null) scroll.smoothScrollTo(0, 0);
        if (firstFavView != null) firstFavView.requestFocus();
    }

    // ================================================================ azioni sulle app

    private static final String APPSTORE = "com.amazon.venezia";

    private void launch(AppEntry app) {
        prefs.markLaunched(app.key);
        HomeRedirectService.arrived(this); // un ritorno a FireRun in coda non deve interrompere l'app
        try {
            startActivity(launchIntentFor(app));
        } catch (RuntimeException e) {
            toast("Impossibile aprire " + app.label);
        }
    }

    /**
     * Su Fire OS 8 l'ingresso dell'Appstore apre la home Amazon con la griglia delle app, che il
     * Tasto Home sostituirebbe subito: apriamo direttamente il negozio. (Da dumbtv, MIT.)
     */
    private Intent launchIntentFor(AppEntry app) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && APPSTORE.equals(app.pkg)) {
            Intent store = new Intent(Intent.ACTION_MAIN)
                    .setClassName(APPSTORE, APPSTORE + ".ade.ADEHomeActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            if (store.resolveActivity(getPackageManager()) != null) return store;
        }
        return app.launchIntent();
    }

    /** min_futurity=0 (impostato da deploy.ps1): il ritorno a FireRun dopo Home parte senza attese. */
    private boolean fastHomeEnabled() {
        try {
            String c = Settings.Global.getString(getContentResolver(), "alarm_manager_constants");
            if (c == null) return false;
            for (String kv : c.split(",")) {
                if (kv.trim().equals("min_futurity=0")) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private void showAppMenu(final AppEntry app) {
        // Indici sui preferiti visibili: prima contavano anche app non mostrate, e «Sposta»
        // poteva scambiare il riquadro con uno invisibile (sembrava non fare nulla).
        final List<String> dock = visibleDock();
        final int idx = dock.indexOf(app.key);
        final Set<String> hidden = prefs.hidden();
        List<GlassMenu.Item> items = GlassMenu.list();

        items.add(new GlassMenu.Item("Apri", () -> launch(app)).icon(R.drawable.ic_play));
        if (idx < 0) {
            items.add(new GlassMenu.Item("Aggiungi ai preferiti", () -> {
                dock.add(app.key);
                saveDock(dock);
                focusTag = SEC_FAV + app.key;
                rebuildAll();
            }).icon(R.drawable.ic_star));
        } else {
            if (idx > 0) items.add(new GlassMenu.Item("Sposta a sinistra",
                    () -> moveDock(dock, idx, idx - 1, app)).icon(R.drawable.ic_arrow_left));
            if (idx < dock.size() - 1) items.add(new GlassMenu.Item("Sposta a destra",
                    () -> moveDock(dock, idx, idx + 1, app)).icon(R.drawable.ic_arrow_right));
            items.add(new GlassMenu.Item("Rimuovi dai preferiti", () -> {
                dock.remove(app.key);
                saveDock(dock);
                if ((SEC_FAV + app.key).equals(focusTag)) focusTag = null;
                rebuildAll();
            }).icon(R.drawable.ic_star_off));
        }
        if (hidden.contains(app.key)) {
            items.add(new GlassMenu.Item("Mostra in «Tutte le app»", () -> {
                hidden.remove(app.key);
                prefs.setHidden(hidden);
                rebuildAll();
            }).divider().icon(R.drawable.ic_eye));
        } else {
            items.add(new GlassMenu.Item("Nascondi da «Tutte le app»", () -> {
                hidden.add(app.key);
                prefs.setHidden(hidden);
                if ((SEC_ALL + app.key).equals(focusTag)) focusTag = null;
                rebuildAll();
            }).divider().icon(R.drawable.ic_eye_off));
        }
        items.add(new GlassMenu.Item("Informazioni app", () -> startSafe(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.pkg)))).icon(R.drawable.ic_info));
        items.add(new GlassMenu.Item("Disinstalla", () -> startSafe(new Intent(
                Intent.ACTION_DELETE, Uri.parse("package:" + app.pkg)))).divider().danger().icon(R.drawable.ic_trash));

        GlassMenu.show(this, copy(app.icon(getPackageManager())), Ui.hue(app.pkg), app.label, app.pkg, items);
    }

    private void moveDock(List<String> dock, int from, int to, AppEntry app) {
        String k = dock.remove(from);
        dock.add(to, k);
        saveDock(dock);
        focusTag = SEC_FAV + app.key;
        rebuildAll();
    }

    // ================================================================ Aggiungi: scegli i preferiti

    private void showAddApps() {
        final List<String> dock = visibleDock();
        final List<String> before = new ArrayList<>(dock);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.sheet(this, 24));
        panel.setPadding(dp(24), dp(20), dp(24), dp(16));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(Ui.round(this, 10, Ui.ACCENT));
        ImageView plus = new ImageView(this);
        plus.setImageResource(R.drawable.ic_plus);
        badge.addView(plus, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        head.addView(badge, new LinearLayout.LayoutParams(dp(30), dp(30)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(this, "Aggiungi ai preferiti", 19, true, Ui.WHITE));
        TextView sub = Ui.text(this, "Premi OK per aggiungere o togliere un'app", 12, false, Ui.TEXT_FAINT);
        sub.setPadding(0, dp(3), 0, 0);
        texts.addView(sub);
        LinearLayout.LayoutParams tlp = wrap();
        tlp.leftMargin = dp(12);
        head.addView(texts, tlp);
        panel.addView(head);

        int cols = 7;
        GridLayout g = new GridLayout(this);
        g.setColumnCount(cols);
        g.setClipChildren(false);
        g.setClipToPadding(false);
        g.setPadding(dp(6), dp(10), dp(6), dp(10));
        final TextView count = Ui.text(this, "", 12, false, Ui.TEXT_FAINT);
        final Runnable refreshCount = () -> count.setText(dock.size() + " app nei preferiti  ·  Per riordinarle usa «Sposta» nel menu dell'app");
        refreshCount.run();

        View first = null;
        for (final AppEntry a : apps) {
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setClipChildren(false);

            final FrameLayout icon = new FrameLayout(this);
            icon.setBackground(Ui.round(this, 15, Ui.hue(a.pkg)));
            icon.setClipChildren(false);
            Drawable ic = a.icon(getPackageManager());
            if (ic != null) {
                ImageView iv = new ImageView(this);
                iv.setImageDrawable(copy(ic));
                icon.addView(iv, new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER));
            }
            // Segno di spunta disegnato (il carattere ✓ può mancare nei font di Fire OS)
            final ImageView check = new ImageView(this);
            check.setImageResource(R.drawable.ic_check);
            check.setPadding(dp(4), dp(4), dp(4), dp(4));
            GradientDrawable cb = Ui.round(this, 999, Ui.ACCENT);
            cb.setStroke(dp(2), 0xFF20232A);
            check.setBackground(cb);
            check.setTranslationX(dp(6));
            check.setTranslationY(-dp(6));
            check.setVisibility(dock.contains(a.key) ? View.VISIBLE : View.INVISIBLE);
            icon.addView(check, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.TOP | Gravity.END));

            icon.setFocusable(true);
            icon.setClickable(true);
            icon.setContentDescription(a.label);
            final GradientDrawable ring = Ui.ring(this, 15);
            icon.setOnFocusChangeListener((v, has) -> {
                Ui.focusScale(v, has, 1.1f);
                icon.setForeground(has ? ring : null);
            });
            icon.setOnClickListener(v -> {
                if (dock.contains(a.key)) dock.remove(a.key);
                else dock.add(a.key);
                check.setVisibility(dock.contains(a.key) ? View.VISIBLE : View.INVISIBLE);
                refreshCount.run();
            });
            cell.addView(icon, new LinearLayout.LayoutParams(dp(63), dp(63)));
            TextView name = Ui.oneLine(Ui.text(this, a.label, 11, false, Ui.WHITE));
            name.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(6);
            cell.addView(name, nlp);

            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.setMargins(dp(2), dp(8), dp(2), dp(8));
            g.addView(cell, glp);
            if (first == null) first = icon;
        }
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        sv.addView(g);
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
        svlp.topMargin = dp(8);
        panel.addView(sv, svlp);

        View line = new View(this);
        line.setBackgroundColor(0x1FFFFFFF);
        panel.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        foot.setPadding(0, dp(12), 0, 0);
        foot.addView(count, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView done = Ui.pill(this, "Fine", 0, 0x24FFFFFF, true);
        foot.addView(done, wrap());
        panel.addView(foot);

        final Dialog d = GlassMenu.frame(this, panel, dp(720), Gravity.CENTER, 0);
        done.setOnClickListener(v -> d.dismiss());
        d.setOnDismissListener(di -> {
            for (AppEntry a : apps) a.dropIconIfBanner(); // le icone servivano solo a questa finestra
            if (dock.equals(before)) return;              // niente cambiato: niente ricostruzione
            saveDock(dock);
            focusTag = null;
            rebuildAll();
        });
        if (GlassMenu.showSafe(this, d) && first != null) first.requestFocus();
    }

    // ================================================================ cerca

    private void showSearch() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.sheet(this, 22));
        panel.setPadding(dp(16), dp(16), dp(16), dp(12));

        final EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint("Cerca tra le tue app");
        field.setHintTextColor(Ui.TEXT_FAINT);
        field.setTextColor(Ui.WHITE);
        field.setTextSize(18);
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        GradientDrawable fbg = Ui.round(this, 12, 0x1FFFFFFF);
        fbg.setStroke(Math.max(1, dp(1)), 0x33FFFFFF);
        field.setBackground(fbg);
        field.setPadding(dp(14), dp(10), dp(14), dp(10));
        Drawable lens = getDrawable(R.drawable.ic_search).mutate();
        lens.setBounds(0, 0, dp(18), dp(18));
        field.setCompoundDrawablesRelative(lens, null, null, null);
        field.setCompoundDrawablePadding(dp(10));
        panel.addView(field);

        final LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        results.setPadding(0, dp(8), 0, 0);
        panel.addView(results);

        final Dialog d = GlassMenu.frame(this, panel, dp(600), Gravity.TOP | Gravity.CENTER_HORIZONTAL, dp(64));
        final List<AppEntry> matches = new ArrayList<>();
        final Runnable refresh = () -> {
            results.removeAllViews();
            matches.clear();
            String q = fold(field.getText().toString().trim());
            if (q.isEmpty()) {
                TextView hint = Ui.text(this, "Scrivi il nome di un'app", 13, false, Ui.TEXT_FAINT);
                hint.setPadding(dp(8), dp(10), 0, dp(6));
                results.addView(hint);
                return;
            }
            for (AppEntry a : apps) {
                if (fold(a.label).contains(q) || a.pkg.contains(q)) matches.add(a);
                if (matches.size() >= 8) break;
            }
            if (matches.isEmpty()) {
                TextView none = Ui.text(this, "Nessuna app trovata", 13, false, Ui.TEXT_FAINT);
                none.setPadding(dp(8), dp(10), 0, dp(6));
                results.addView(none);
            }
            for (final AppEntry a : matches) {
                TextView row = GlassMenu.menuRow(this, a.label, false);
                Drawable ic = copy(a.icon(getPackageManager()));
                if (ic != null) {
                    ic.setBounds(0, 0, dp(24), dp(24));
                    row.setCompoundDrawablesRelative(ic, null, null, null);
                    row.setCompoundDrawablePadding(dp(12));
                }
                row.setOnClickListener(v -> {
                    d.dismiss();
                    launch(a);
                });
                results.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        };
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { refresh.run(); }
        });
        field.setOnEditorActionListener((v, actionId, ev) -> {
            if (!matches.isEmpty()) {
                d.dismiss();
                launch(matches.get(0));
                return true;
            }
            return false;
        });
        refresh.run();
        if (d.getWindow() != null) {
            d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        }
        if (GlassMenu.showSafe(this, d)) field.requestFocus();
    }

    private static String fold(String s) {
        String n = Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        return MARKS.matcher(n).replaceAll("");
    }

    // ================================================================ opzioni

    private interface RowAction {
        void run(int rowIndex);
    }

    private void showOptions(final int focusIndex) {
        final boolean svc = isRedirectServiceEnabled();
        final int theme = Math.floorMod(prefs.theme(), ShelfView.themeCount());
        final int hiddenCount = prefs.hidden().size();
        final int latest = prefs.latestVersion();

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Ui.sheet(this, 24));
        panel.setPadding(dp(22), dp(20), dp(22), dp(20));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        head.addView(logo, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView title = Ui.text(this, "Opzioni FireRun", 19, true, Ui.WHITE);
        LinearLayout.LayoutParams tlp = wrap();
        tlp.leftMargin = dp(10);
        head.addView(title, tlp);
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        head.addView(Ui.text(this, "v" + BuildConfig.VERSION_NAME, 12, false, Ui.TEXT_FAINT));
        panel.addView(head);

        final Dialog[] holder = new Dialog[1];
        final List<View> rows = new ArrayList<>();

        LinearLayout g1 = group(panel);
        addRow(g1, rows, "Tasto Home → FireRun", svc ? "Attivo" : "Da attivare", svc ? Ui.OK_GREEN : Ui.ACCENT_LIGHT,
                holder, i -> openAccessibilitySettings());
        addRow(g1, rows, "Sostituisci la home Amazon", prefs.redirectEnabled() ? "Sì" : "No", Ui.TEXT_DIM,
                holder, i -> {
                    prefs.setRedirectEnabled(!prefs.redirectEnabled());
                    showOptions(i);
                });
        addRow(g1, rows, "Apri la home Amazon", "Apri ›", Ui.TEXT_DIM, holder, i -> openAmazonHome());
        final boolean fast = fastHomeEnabled();
        addRow(g1, rows, "Tasto Home istantaneo", fast ? "Attivo" : "deploy.ps1 -AttivaTastoHome",
                fast ? Ui.OK_GREEN : Ui.ACCENT_LIGHT, holder, i -> {
                    if (!fast) GlassMenu.message(this, "Tasto Home istantaneo",
                            "Dopo il tasto Home, Android ritarda di qualche secondo l'apertura delle app. "
                                    + "FireRun lo aggira, ma serve un'impostazione che si attiva solo dal PC:\n\n"
                                    + "powershell -ExecutionPolicy Bypass -File .\\deploy.ps1 -FireStick <IP> -AttivaTastoHome");
                });

        final boolean privOn = Privacy.isOn(this);
        final boolean privCan = Privacy.canWrite(this);
        addRow(g1, rows, "Privacy (niente tracciamento)",
                privOn ? "Attiva" : (privCan ? "Disattiva" : "deploy.ps1 -AttivaTastoHome"),
                privOn ? Ui.OK_GREEN : (privCan ? Ui.TEXT_DIM : Ui.ACCENT_LIGHT), holder, i -> {
                    if (!privCan) {
                        GlassMenu.message(this, "Privacy",
                                "Spegne tracciamento pubblicitario, annunci personalizzati, invio dei dati "
                                        + "di utilizzo, video automatici in primo piano e notifiche a comparsa. "
                                        + "Gli aggiornamenti di Fire OS restano attivi.\n\n"
                                        + "Serve un permesso che si concede solo dal PC, una volta:\n\n"
                                        + "powershell -ExecutionPolicy Bypass -File .\\deploy.ps1 -FireStick <IP> -AttivaTastoHome");
                        return;
                    }
                    if (!Privacy.set(this, !privOn)) {
                        Toast.makeText(this, "Alcune impostazioni non sono state cambiate", Toast.LENGTH_LONG).show();
                    }
                    showOptions(i);
                });
        addRow(g1, rows, "Pulizia pacchetti Amazon", "dal PC ›", Ui.TEXT_DIM, holder, i ->
                GlassMenu.message(this, "Pulizia pacchetti Amazon",
                        "Disattiva (non disinstalla) 34 pacchetti Amazon di pubblicità, riconoscimento dei "
                                + "contenuti (ACR) e telemetria. Gli aggiornamenti di Fire OS non vengono toccati.\n\n"
                                + "Dalla cartella tools, in PowerShell:\n"
                                + "deploy.ps1 -FireStick <IP> -Pulizia -Anteprima   (solo mostra)\n"
                                + "deploy.ps1 -FireStick <IP> -Pulizia\n"
                                + "deploy.ps1 -FireStick <IP> -PuliziaProfonda\n"
                                + "deploy.ps1 -FireStick <IP> -Ripristina   (torna com'era)"));

        LinearLayout g2 = group(panel);
        final boolean hasImage = wallpaperFile().isFile();
        addRow(g2, rows, "Sfondo", ShelfView.NAMES[theme], Ui.TEXT_DIM, holder, i -> {
            int next = (theme + 1) % ShelfView.themeCount();
            if (next == ShelfView.THEME_IMAGE && !hasImage) next = (next + 1) % ShelfView.themeCount();
            applyTheme(next);
            if (next == ShelfView.THEME_IMAGE) checkWallpaper(); // la carica solo ora
            else releaseWallpaper();
            showOptions(i);
        });
        addRow(g2, rows, "Immagine di sfondo", hasImage ? "Rimuovi" : "dal PC: deploy.ps1 -Sfondo", Ui.TEXT_DIM,
                holder, i -> {
                    if (hasImage) removeWallpaper();
                    else GlassMenu.message(this, "Immagine di sfondo dal PC",
                            "Dalla cartella tools di FireRun, in PowerShell:\n\n"
                                    + "powershell -ExecutionPolicy Bypass -File .\\deploy.ps1 -FireStick <IP> "
                                    + "-Sfondo \"C:\\percorso\\immagine.jpg\"\n\n"
                                    + "Va bene un JPG o PNG, meglio se 1920×1080.");
                    if (hasImage) showOptions(i);
                });
        addRow(g2, rows, "App nascoste", hiddenCount + (hiddenCount > 0 ? "  ·  Ripristina" : ""), Ui.TEXT_DIM,
                holder, i -> {
                    prefs.setHidden(new java.util.HashSet<String>());
                    rebuildAll();
                    showOptions(i);
                });

        LinearLayout g3 = group(panel);
        addRow(g3, rows, "Aggiornamenti automatici", prefs.autoUpdate() ? "Sì" : "No", Ui.TEXT_DIM,
                holder, i -> {
                    prefs.setAutoUpdate(!prefs.autoUpdate());
                    showOptions(i);
                });
        String upd = latest > BuildConfig.VERSION_CODE ? "Versione " + latest + " disponibile" : "Controlla ›";
        addRow(g3, rows, "Aggiorna FireRun", upd, latest > BuildConfig.VERSION_CODE ? Ui.ACCENT_LIGHT : Ui.TEXT_DIM,
                holder, i -> checkUpdate(true));
        addRow(g3, rows, "Diagnostica finestre Amazon", "›", Ui.TEXT_DIM, holder, i -> showDiagnostics());
        addRow(g3, rows, "Launcher predefinito (Android TV)", "›", Ui.TEXT_DIM, holder,
                i -> startSafe(new Intent(Settings.ACTION_HOME_SETTINGS)));

        // Le voci sono più di quante ne entrino in altezza su un TV (540 dp): la parte con i
        // gruppi scorre, e la voce selezionata viene sempre portata in vista.
        LinearLayout header = (LinearLayout) panel.getChildAt(0);
        panel.removeView(header);
        LinearLayout groups = panel;
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(groups.getBackground());
        outer.setPadding(groups.getPaddingLeft(), groups.getPaddingTop(), groups.getPaddingRight(), dp(12));
        groups.setBackground(null);
        groups.setPadding(0, 0, 0, dp(8));
        outer.addView(header);
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setClipToPadding(false);
        sv.setFillViewport(false);
        sv.addView(groups, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        int maxH = screenH - dp(48) - dp(70);
        groups.measure(View.MeasureSpec.makeMeasureSpec(dp(556), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        outer.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.min(maxH, groups.getMeasuredHeight())));

        holder[0] = GlassMenu.frame(this, outer, dp(600), Gravity.CENTER, 0);
        if (GlassMenu.showSafe(this, holder[0])) {
            rows.get(Math.max(0, Math.min(focusIndex, rows.size() - 1))).requestFocus();
        }
    }

    private LinearLayout group(LinearLayout panel) {
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = Ui.round(this, 14, 0x12FFFFFF);
        bg.setStroke(Math.max(1, dp(1)), 0x14FFFFFF);
        g.setBackground(bg);
        g.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        panel.addView(g, lp);
        return g;
    }

    private void addRow(LinearLayout group, final List<View> rows, String label, String value, int valueColor,
                        final Dialog[] holder, final RowAction action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setMinimumHeight(dp(40));
        row.setFocusable(true);
        row.setClickable(true);
        row.setBackground(Ui.rowBackground(this, 0x2EFFFFFF, true));
        row.addView(Ui.text(this, label, 14, false, Ui.WHITE),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.text(this, value, 13, true, valueColor));
        final int index = rows.size();
        row.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            action.run(index);
        });
        rows.add(row);
        group.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private boolean isRedirectServiceEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) return false;
        ComponentName me = new ComponentName(this, HomeRedirectService.class);
        for (String s : enabled.split(":")) {
            if (me.equals(ComponentName.unflattenFromString(s))) return true;
        }
        return false;
    }

    private void openAccessibilitySettings() {
        try {
            // Senza NEW_TASK: la schermata entra nel "contenitore" di FireRun e Indietro torna qui.
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            startActivity(i);
            toast("Attiva «FireRun – Tasto Home» nell'elenco");
        } catch (RuntimeException e) {
            GlassMenu.message(this, "Accessibilità non raggiungibile",
                    "Questa versione di Fire OS non apre il menu. Attivalo dal PC con lo script deploy.ps1 "
                            + "(opzione -AttivaTastoHome) oppure con ADB:\n\n"
                            + "adb shell settings put secure enabled_accessibility_services "
                            + getPackageName() + "/.HomeRedirectService\n"
                            + "adb shell settings put secure accessibility_enabled 1");
        }
    }

    /** Apre la home Amazon e la lascia sullo schermo finché non apri un'altra app. */
    private void openAmazonHome() {
        HomeRedirectService.pause();
        Intent i = getPackageManager().getLaunchIntentForPackage(HomeRedirectService.AMAZON_LAUNCHER);
        if (i == null) {
            i = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(HomeRedirectService.AMAZON_LAUNCHER);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            toast("Home Amazon non trovata (forse è disattivata)");
        }
    }

    private void showDiagnostics() {
        List<String> w = HomeRedirectService.recentWindows();
        GlassMenu.message(this, "Ultime finestre Amazon", w.isEmpty()
                ? "Nessuna finestra registrata. Attiva il servizio Tasto Home e premi Home."
                : TextUtils.join("\n", w));
    }

    // ================================================================ immagine di sfondo dal PC

    private static final String WALLPAPER_NAME = "sfondo";
    /** Nome con cui deploy.ps1 -Sfondo mette l'immagine nella cartella Download del Fire Stick. */
    private static final String IMPORT_NAME = "FireRun-sfondo";
    private static final String[] IMPORT_EXT = {"jpg", "jpeg", "png", "webp"};
    private volatile long loadedWallpaperStamp;

    /** Copia privata dell'immagine di sfondo (memoria interna di FireRun). */
    private java.io.File wallpaperFile() {
        return new java.io.File(getFilesDir(), WALLPAPER_NAME);
    }

    /**
     * Fire OS non lascia scrivere ad ADB nella cartella privata delle app: lo script
     * mette l'immagine in Download (e concede il permesso di leggere le immagini),
     * qui la importiamo nella memoria privata e proviamo a togliere la copia.
     */
    private boolean importWallpaperFromDownload() {
        java.io.File dl = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        for (String ext : IMPORT_EXT) {
            java.io.File src = new java.io.File(dl, IMPORT_NAME + "." + ext);
            if (!src.isFile() || !src.canRead()) continue;
            long stamp = src.lastModified() ^ (src.length() << 20);
            if (stamp == prefs.importStamp()) continue; // già importata (la copia non si è potuta cancellare)
            java.io.File tmp = new java.io.File(getFilesDir(), WALLPAPER_NAME + ".tmp");
            try (java.io.InputStream in = new java.io.FileInputStream(src);
                 java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (java.io.IOException e) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                continue;
            }
            java.io.File dest = wallpaperFile();
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
            if (!tmp.renameTo(dest)) continue;
            prefs.setImportStamp(stamp);
            //noinspection ResultOfMethodCallIgnored
            src.delete();
            return true;
        }
        return false;
    }

    /** Toglie dalla memoria l'immagine di sfondo (resta il file, la si ricarica quando serve). */
    private void releaseWallpaper() {
        loadedWallpaperStamp = 0;
        shelf.setImage(null);
    }

    private void checkWallpaper() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        final int sw = Math.max(dm.widthPixels, dm.heightPixels);
        final int sh = Math.min(dm.widthPixels, dm.heightPixels);
        final boolean wanted = prefs.theme() == ShelfView.THEME_IMAGE;
        try {
            io.execute(() -> {
                try {
                    loadWallpaper(wanted, sw, sh);
                } catch (RuntimeException ignored) {
                    // un file illeggibile non deve chiudere FireRun
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private void loadWallpaper(final boolean wanted, final int sw, final int sh) {
        final boolean imported = importWallpaperFromDownload();
        final java.io.File f = wallpaperFile();
        if (!f.isFile()) {
            ui.post(() -> {
                if (isDestroyed()) return;
                releaseWallpaper();
                if (prefs.theme() == ShelfView.THEME_IMAGE) applyTheme(0);
            });
            return;
        }
        // Con un altro sfondo scelto l'immagine non si tiene in memoria.
        if (!imported && !wanted) return;
        final long stamp = f.lastModified() ^ (f.length() << 20);
        if (!imported && stamp == loadedWallpaperStamp) return;
        final Bitmap b = decodeFill(f, sw, sh);
        ui.post(() -> {
            if (isDestroyed()) return;
            if (b == null) {
                toast("L'immagine di sfondo non è valida (usa un JPG o PNG)");
                return;
            }
            loadedWallpaperStamp = stamp;
            shelf.setImage(b);
            if (imported) {
                applyTheme(ShelfView.THEME_IMAGE);
                toast("Nuovo sfondo applicato");
            }
        });
    }

    /**
     * Legge l'immagine già ritagliata e ridotta esattamente alla misura dello schermo
     * ("riempi e ritaglia"). Prima poteva restare in memoria fino al doppio della
     * risoluzione per lato (4 volte i pixel) e veniva ridimensionata a ogni fotogramma.
     */
    private static Bitmap decodeFill(java.io.File f, int w, int h) {
        Bitmap b = null;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0 || w <= 0 || h <= 0) return null;
            int sample = 1;
            while (o.outWidth / (sample * 2) >= w && o.outHeight / (sample * 2) >= h) sample *= 2;
            android.graphics.BitmapFactory.Options d = new android.graphics.BitmapFactory.Options();
            d.inSampleSize = sample;
            b = android.graphics.BitmapFactory.decodeFile(f.getPath(), d);
            if (b == null) return null;
            int iw = b.getWidth(), ih = b.getHeight();
            if (iw == w && ih == h) return b;
            float scale = Math.max(w / (float) iw, h / (float) ih);
            int cw = Math.min(iw, Math.round(w / scale)), ch = Math.min(ih, Math.round(h / scale));
            Rect src = new Rect((iw - cw) / 2, (ih - ch) / 2, (iw - cw) / 2 + cw, (ih - ch) / 2 + ch);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            new Canvas(out).drawBitmap(b, src, new Rect(0, 0, w, h),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            b.recycle();
            return out;
        } catch (OutOfMemoryError | RuntimeException e) {
            if (b != null) b.recycle();
            return null;
        }
    }

    private void removeWallpaper() {
        //noinspection ResultOfMethodCallIgnored
        wallpaperFile().delete();
        releaseWallpaper();
        applyTheme(0);
    }

    /**
     * Cambia sfondo. Tornando a «Colore dell'app» il Top Shelf restava del colore del tema
     * precedente finché non si spostava la selezione: ora riprende subito quello dell'app.
     */
    private void applyTheme(int t) {
        prefs.setTheme(t);
        shelf.setTheme(t);
        if (heroApp != null) shelf.setAppColor(appColor(heroApp));
    }

    // ================================================================ aggiornamenti

    private void checkUpdate(final boolean manual) {
        long now = System.currentTimeMillis();
        if (!manual && now - prefs.lastUpdateCheck() < UPDATE_EVERY_MS) {
            applyUpdateUi(prefs.latestVersion());
            maybeAutoInstall(prefs.latestVersion());
            return;
        }
        if (manual) toast("Controllo aggiornamenti…");
        Updater.fetchLatest(net, ui, latest -> {
            if (isDestroyed()) return;
            prefs.setLastUpdateCheck(System.currentTimeMillis());
            if (latest > 0) prefs.setLatestVersion(latest);
            applyUpdateUi(latest);
            if (!manual) {
                maybeAutoInstall(latest);
                return;
            }
            if (latest < 0) toast("Controllo non riuscito: verifica la connessione");
            else if (latest > BuildConfig.VERSION_CODE) Updater.downloadAndInstall(this, net, ui);
            else toast("FireRun è aggiornato (v" + BuildConfig.VERSION_NAME + ")");
        });
    }

    /**
     * Aggiornamento automatico: se c'è una versione nuova la scarica e apre subito
     * la richiesta di installazione (Android 11 richiede sempre una conferma).
     * Se la richiesta viene annullata, non la ripropone per 24 ore.
     */
    private void maybeAutoInstall(int latest) {
        if (latest <= BuildConfig.VERSION_CODE || !prefs.autoUpdate() || !visible) return;
        if (android.os.Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            return; // senza permesso resta il pulsante «Aggiornamento», che spiega cosa attivare
        }
        long now = System.currentTimeMillis();
        if (prefs.promptedVersion() == latest && now - prefs.promptedAt() < REPROMPT_MS) return;
        prefs.setPrompted(latest, now);
        Updater.downloadAndInstall(this, net, ui);
    }

    private void applyUpdateUi(int latest) {
        updatePill.setVisibility(latest > BuildConfig.VERSION_CODE ? View.VISIBLE : View.GONE);
    }

    // ================================================================ varie

    /**
     * Su Fire OS il comando generico ACTION_SETTINGS apre uno "stub" che riapre la home Amazon
     * (per questo prima con Indietro si finiva lì). L'ingresso LEANBACK_SETTINGS apre la vera
     * schermata delle Impostazioni. (Soluzione trovata da dumbtv, MIT.)
     */
    private void openSystemSettings() {
        Intent tv = new Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.LEANBACK_SETTINGS");
        startSafe(tv.resolveActivity(getPackageManager()) != null ? tv : new Intent(Settings.ACTION_SETTINGS));
    }

    /**
     * Apre una schermata di sistema (Impostazioni, Info app, Disinstalla…) sopra FireRun, nel suo
     * stesso task: con Indietro si torna a FireRun. Il Tasto Home sostituisce solo la home Amazon
     * vera e propria, quindi queste schermate restano aperte.
     */
    private void startSafe(Intent i) {
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            toast("Funzione non disponibile su questo dispositivo");
        }
    }

    private void updateClock() {
        if (clock == null) return;
        if (timeFormat == null) {
            timeFormat = android.text.format.DateFormat.getTimeFormat(this);
            dateFormat = new java.text.SimpleDateFormat("EEE d MMM", Locale.getDefault());
        }
        Date now = new Date();
        clock.setText(timeFormat.format(now));
        // "dom 8 nov": giorno e mese abbreviati, senza il punto che alcune lingue aggiungono
        dateView.setText(dateFormat.format(now).replace(".", ""));
    }

    /**
     * Una Drawable può stare in una sola vista alla volta: la stessa icona usata
     * nei preferiti, nella griglia e nei menu va duplicata, altrimenti sparisce
     * o si deforma.
     */
    private Drawable copy(Drawable d) {
        if (d == null) return null;
        // newDrawable condivide la bitmap: nessuna copia in memoria (mutate() non serve,
        // le icone non vengono mai ricolorate).
        Drawable.ConstantState cs = d.getConstantState();
        return cs != null ? cs.newDrawable(getResources()) : d;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
