package com.kyo89.firerun;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.view.View;

/**
 * Sfondo in stile tvOS 26: il "Top Shelf" a tutto schermo con l'immagine dell'app
 * selezionata molto sfocata (dissolvenza incrociata da un'app all'altra), velata a
 * sinistra e in basso per leggere i testi e far risaltare il vetro del dock.
 * Scorrendo verso «Tutte le app» si spegne nel nero.
 *
 * La sfocatura non è calcolata dal vivo: è una bitmap di 192×108 preparata una volta
 * e disegnata ingrandita, quindi costa quanto un'immagine qualsiasi.
 */
final class ShelfView extends View {
    static final String[] NAMES = {"Immagine dell'app", "Sequoia", "Notte", "Prugna", "Grafite", "Immagine dal PC"};
    static final int THEME_IMAGE = 5;
    private static final int[] FIXED = {0, 0xFF0E7A72, 0xFF2A4A9A, 0xFF6A2D7E, 0xFF4A4D55, 0};
    static final int BASE = 0xFF07080B;

    private int theme;
    private int color = 0xFF2A4A9A;
    private float reveal = 1f;
    private ValueAnimator colorAnim, fadeAnim;

    // Top Shelf sfocato: quello che entra e quello che esce.
    private Bitmap cur, prev, curSeed;
    private float mix = 1f;

    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint art = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint veil = new Paint();
    private final Paint left = new Paint(Paint.DITHER_FLAG);
    private final Paint bottom = new Paint(Paint.DITHER_FLAG);
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect(), dst = new Rect();
    private Bitmap image;
    // Il gradiente si ricrea solo se cambiano colore o dimensioni.
    private int glowColor, glowW, glowH;
    private final float[] hsv = new float[3];

    ShelfView(Context c) {
        super(c);
        veil.setColor(0x38000000);
    }

    static int themeCount() {
        return NAMES.length;
    }

    void setTheme(int t) {
        theme = Math.floorMod(t, NAMES.length);
        if (theme > 0 && theme != THEME_IMAGE) animateColor(FIXED[theme]);
        if (theme != 0) {
            cur = prev = null;
            curSeed = null;
        }
        invalidate();
    }

    /** Immagine scelta dal PC (deploy.ps1 -Sfondo); null per toglierla. */
    void setImage(Bitmap b) {
        image = b;
        invalidate();
    }

    /** App selezionata: con il tema «Immagine dell'app» ne mostra il riquadro sfocato. */
    void setApp(Bitmap seed, int appColor) {
        if (theme != 0) return;
        animateColor(appColor);   // ripiego se l'app non ha immagine
        if (seed == curSeed && cur != null) return;
        curSeed = seed;
        Bitmap next = null;
        if (seed != null) {
            try {
                next = Gfx.blurred(seed);
            } catch (OutOfMemoryError | RuntimeException ignored) {
            }
        }
        prev = cur;
        cur = next;
        if (fadeAnim != null) fadeAnim.cancel();
        if (getWidth() == 0 || prev == null) {
            mix = 1f;
            prev = null;
            invalidate();
            return;
        }
        mix = 0f;
        fadeAnim = ValueAnimator.ofFloat(0f, 1f);
        fadeAnim.setDuration(420);
        fadeAnim.addUpdateListener(a -> {
            mix = (Float) a.getAnimatedValue();
            if (mix >= 1f) prev = null; // la vecchia non serve più
            invalidate();
        });
        fadeAnim.start();
    }

    /** Libera le sfocature (si rifanno alla prossima selezione). */
    void release() {
        if (fadeAnim != null) fadeAnim.cancel();
        cur = prev = null;
        curSeed = null;
        image = null;
        invalidate();
    }

    /** 1 = Top Shelf pieno, 0 = scomparso (pagina scorsa verso il basso). */
    void setReveal(float r) {
        float v = Math.max(0f, Math.min(1f, r));
        if (Math.abs(v - reveal) < 0.01f) return;
        reveal = v;
        invalidate();
    }

    private void animateColor(int target) {
        if (colorAnim != null) colorAnim.cancel();
        if (getWidth() == 0 || target == color) {
            color = target;
            invalidate();
            return;
        }
        colorAnim = ValueAnimator.ofObject(new ArgbEvaluator(), color, target);
        colorAnim.setDuration(350);
        colorAnim.addUpdateListener(a -> {
            color = (Integer) a.getAnimatedValue();
            invalidate();
        });
        colorAnim.start();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        int b = BASE & 0x00FFFFFF;
        left.setShader(new LinearGradient(0, 0, 0.62f * w, 0,
                b | 0x99000000, b, Shader.TileMode.CLAMP));
        bottom.setShader(new LinearGradient(0, 0.28f * h, 0, h,
                new int[]{b, b | 0xB3000000, BASE}, new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        canvas.drawColor(BASE);
        if (w == 0) return;

        if (theme == THEME_IMAGE && image != null) {
            int iw = image.getWidth(), ih = image.getHeight();
            float scale = Math.max(w / (float) iw, h / (float) ih);
            int cw = Math.round(w / scale), ch = Math.round(h / scale);
            src.set((iw - cw) / 2, (ih - ch) / 2, (iw - cw) / 2 + cw, (ih - ch) / 2 + ch);
            dst.set(0, 0, w, h);
            imagePaint.setAlpha(Math.round(255 * (0.40f + 0.60f * reveal)));
            canvas.drawBitmap(image, src, dst, imagePaint);
            canvas.drawRect(0, 0, w, h, veil);
            canvas.drawRect(0, 0, w, h, left);
            canvas.drawRect(0, 0, w, h, bottom);
            return;
        }
        if (reveal <= 0f) return;

        if (theme == 0 && cur != null) {
            dst.set(0, 0, w, h);
            if (prev != null) {
                art.setAlpha(Math.round(255 * reveal));
                canvas.drawBitmap(prev, null, dst, art);
            }
            art.setAlpha(Math.round(255 * reveal * mix));
            canvas.drawBitmap(cur, null, dst, art);
        } else {
            if (glow.getShader() == null || glowColor != color || glowW != w || glowH != h) {
                int rgb = color & 0x00FFFFFF;
                Color.colorToHSV(color, hsv);
                hsv[2] *= 0.45f;
                int dark = Color.HSVToColor(hsv) & 0x00FFFFFF;
                glow.setShader(new RadialGradient(0.72f * w, 0.12f * h, 1.1f * w,
                        new int[]{rgb | 0xF2000000, dark | 0xC0000000, BASE & 0x00FFFFFF},
                        new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
                glowColor = color;
                glowW = w;
                glowH = h;
            }
            glow.setAlpha(Math.round(255 * reveal));
            canvas.drawRect(0, 0, w, h, glow);
        }
        canvas.drawRect(0, 0, w, h, veil);
        canvas.drawRect(0, 0, w, h, left);
        canvas.drawRect(0, 0, w, h, bottom);
    }
}
