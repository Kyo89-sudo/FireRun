package com.kyo89.firerun;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;

/**
 * Grafica "Liquid Glass": preparazione dei riquadri, sfocature leggere
 * (Fire OS non sfoca dal vivo, quindi si sfoca una volta su immagini piccole)
 * e i Drawable in vetro usati da dock, pulsanti e menu.
 */
final class Gfx {
    private Gfx() {}

    static final int SEED_W = 48, SEED_H = 27;     // base della sfocatura del Top Shelf
    static final int BLUR_W = 192, BLUR_H = 108;   // sfocatura finale, disegnata a tutto schermo

    // ================================================================ riquadri

    /**
     * Disegna il riquadro di un'app alla misura esatta della griglia: il banner TV
     * (su fondo colorato, per i banner trasparenti) oppure l'icona grande su uno
     * sfondo sfumato, come Apple TV per le app senza banner.
     */
    static Bitmap renderTile(Drawable banner, Drawable icon, String pkg, int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        int base = Ui.hue(pkg);
        if (banner != null) {
            c.drawColor(base);
            drawCrop(c, banner, w, h);
            return b;
        }
        int col = base;
        if (icon != null) {
            int avg = average(icon);
            if (avg != 0) col = avg;
        }
        float[] hsv = new float[3];
        Color.colorToHSV(col, hsv);
        hsv[1] = Math.min(1f, Math.max(hsv[1], 0.35f));
        float v = Math.min(Math.max(hsv[2], 0.40f), 0.75f);
        hsv[2] = Math.min(1f, v * 1.15f);
        int top = Color.HSVToColor(hsv);
        hsv[2] = v * 0.45f;
        int bottom = Color.HSVToColor(hsv);
        Paint p = new Paint(Paint.DITHER_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        if (icon != null) {
            int sz = Math.round(h * 0.58f);
            icon.setBounds((w - sz) / 2, (h - sz) / 2, (w + sz) / 2, (h + sz) / 2);
            icon.draw(c);
        }
        return b;
    }

    /** Disegna il drawable "riempi e ritaglia" (i banner non sono sempre 16:9 esatti). */
    private static void drawCrop(Canvas c, Drawable d, int w, int h) {
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) {
            d.setBounds(0, 0, w, h);
            d.draw(c);
            return;
        }
        float s = Math.max(w / (float) iw, h / (float) ih);
        int dw = Math.round(iw * s), dh = Math.round(ih * s);
        int x = (w - dw) / 2, y = (h - dh) / 2;
        d.setBounds(x, y, x + dw, y + dh);
        d.draw(c);
    }

    /** Colore medio (pixel non trasparenti) di un drawable; 0 se non si riesce. */
    private static int average(Drawable d) {
        try {
            Bitmap b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, 16, 16);
            d.draw(new Canvas(b));
            int c = average(b, true);
            b.recycle();
            return c;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int average(Bitmap b, boolean skipTransparent) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        long r = 0, g = 0, bl = 0, n = 0;
        for (int c : px) {
            if (skipTransparent && Color.alpha(c) < 128) continue;
            r += Color.red(c);
            g += Color.green(c);
            bl += Color.blue(c);
            n++;
        }
        if (n == 0) return 0;
        return Color.rgb((int) (r / n), (int) (g / n), (int) (bl / n));
    }

    /** Colore del riquadro per Top Shelf e menu: mai grigio spento, mai abbagliante. */
    static int tileColor(Bitmap tile) {
        Bitmap s = Bitmap.createScaledBitmap(tile, 16, 9, true);
        int c = average(s, false);
        if (s != tile) s.recycle();
        float[] hsv = new float[3];
        Color.colorToHSV(c, hsv);
        hsv[1] = Math.max(hsv[1], 0.45f);
        hsv[2] = Math.min(Math.max(hsv[2], 0.35f), 0.62f);
        return Color.HSVToColor(hsv);
    }

    /** Base piccolissima (48×27) per la sfocatura del Top Shelf, già sfocata. */
    static Bitmap seed(Bitmap tile) {
        Bitmap s = Bitmap.createScaledBitmap(tile, SEED_W, SEED_H, true);
        if (s == tile) s = tile.copy(Bitmap.Config.ARGB_8888, true);
        Bitmap out = s.isMutable() ? s : s.copy(Bitmap.Config.ARGB_8888, true);
        if (out != s) s.recycle();
        boxBlur(out, 2, 2);
        return out;
    }

    /**
     * Ingrandisce la base a 192×108 e la sfoca di nuovo: disegnata a tutto schermo
     * (con filtro bilineare) diventa una sfocatura morbida, senza scalini, per
     * pochi microsecondi di lavoro.
     */
    static Bitmap blurred(Bitmap seed) {
        Bitmap big = Bitmap.createScaledBitmap(seed, BLUR_W, BLUR_H, true);
        Bitmap out = big.isMutable() ? big : big.copy(Bitmap.Config.ARGB_8888, true);
        if (out != big) big.recycle();
        boxBlur(out, 6, 3);
        return out;
    }

    /** Sfocatura a scatola (orizzontale + verticale) ripetuta: approssima una gaussiana. */
    private static void boxBlur(Bitmap b, int radius, int passes) {
        int w = b.getWidth(), h = b.getHeight();
        int[] a = new int[w * h], t = new int[w * h];
        b.getPixels(a, 0, w, 0, 0, w, h);
        for (int p = 0; p < passes; p++) {
            blurLine(a, t, w, h, radius, true);
            blurLine(t, a, w, h, radius, false);
        }
        b.setPixels(a, 0, w, 0, 0, w, h);
    }

    private static void blurLine(int[] src, int[] dst, int w, int h, int r, boolean horizontal) {
        int lines = horizontal ? h : w, len = horizontal ? w : h;
        int step = horizontal ? 1 : w;
        int div = 2 * r + 1;
        for (int l = 0; l < lines; l++) {
            int start = horizontal ? l * w : l;
            int sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = src[start + clamp(i, len) * step];
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int i = 0; i < len; i++) {
                dst[start + i * step] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8) | (sb / div);
                int out = src[start + clamp(i - r, len) * step];
                int in = src[start + clamp(i + r + 1, len) * step];
                sr += ((in >> 16) & 0xFF) - ((out >> 16) & 0xFF);
                sg += ((in >> 8) & 0xFF) - ((out >> 8) & 0xFF);
                sb += (in & 0xFF) - (out & 0xFF);
            }
        }
    }

    private static int clamp(int i, int len) {
        return i < 0 ? 0 : (i >= len ? len - 1 : i);
    }

    /**
     * Riquadro pronto per lo schermo: su Fire OS 7/8 diventa una bitmap "hardware",
     * che sta solo nella memoria grafica (una copia invece di due).
     */
    static Bitmap forDisplay(Bitmap b) {
        if (b == null || Build.VERSION.SDK_INT < 26) return b;
        try {
            Bitmap hw = b.copy(Bitmap.Config.HARDWARE, false);
            if (hw != null) {
                b.recycle();
                return hw;
            }
        } catch (RuntimeException ignored) {
        }
        return b;
    }

    // ================================================================ vetro

    /**
     * Superficie in vetro: riempimento chiaro tenue (più luminoso in alto) e un bordo
     * sottile che brilla in alto a sinistra e in basso a destra, come Liquid Glass.
     */
    static final class Glass extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float radius, stroke;
        private final int fillTop, fillBottom, rimStrong, rimWeak;
        private int alpha = 255;

        /** radius in px (anche enorme: diventa una capsula). */
        Glass(float radius, float stroke, int fillTop, int fillBottom, int rimStrong, int rimWeak) {
            this.radius = radius;
            this.stroke = stroke;
            this.fillTop = fillTop;
            this.fillBottom = fillBottom;
            this.rimStrong = rimStrong;
            this.rimWeak = rimWeak;
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(stroke);
        }

        @Override
        protected void onBoundsChange(android.graphics.Rect b) {
            float h = stroke / 2f;
            r.set(b.left + h, b.top + h, b.right - h, b.bottom - h);
            fill.setShader(new LinearGradient(0, b.top, 0, b.bottom, fillTop, fillBottom, Shader.TileMode.CLAMP));
            rim.setShader(new LinearGradient(b.left, b.top, b.right, b.bottom,
                    new int[]{rimStrong, rimWeak, rimWeak, Color.argb(Color.alpha(rimStrong) / 2,
                            255, 255, 255)},
                    new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas c) {
            float rr = Math.min(radius, Math.min(r.width(), r.height()) / 2f);
            fill.setAlpha(alpha);
            rim.setAlpha(alpha);
            c.drawRoundRect(r, rr, rr, fill);
            c.drawRoundRect(r, rr, rr, rim);
        }

        @Override
        public void getOutline(android.graphics.Outline outline) {
            android.graphics.Rect b = getBounds();
            outline.setRoundRect(b, Math.min(radius, Math.min(b.width(), b.height()) / 2f));
            outline.setAlpha(alpha / 255f * 0.9f); // l'ombra dei pannelli segue la loro forma
        }

        @Override
        public void setAlpha(int a) {
            alpha = a;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Vetro chiaro per dock e capsule sopra il Top Shelf. */
    static Glass light(float radiusPx, float strokePx) {
        return new Glass(radiusPx, strokePx, 0x29FFFFFF, 0x0DFFFFFF, 0x8CFFFFFF, 0x1AFFFFFF);
    }

    /** Vetro scuro per menu e finestre (Fire OS non sfoca lo sfondo: più coprente). */
    static Glass dark(float radiusPx, float strokePx) {
        return new Glass(radiusPx, strokePx, 0xF2262A33, 0xEB15181E, 0x66FFFFFF, 0x14FFFFFF);
    }

    /** Riflesso del riquadro selezionato: luce in alto a sinistra e bordo luminoso. */
    static Glass focusSheen(float radiusPx, float strokePx) {
        return new Glass(radiusPx, strokePx, 0x40FFFFFF, 0x00FFFFFF, 0xF2FFFFFF, 0x40FFFFFF);
    }

    /** Bordo sottile dei riquadri a riposo: li stacca dal Top Shelf. */
    static Glass restRim(float radiusPx, float strokePx) {
        return new Glass(radiusPx, strokePx, 0x14FFFFFF, 0x00FFFFFF, 0x47FFFFFF, 0x0FFFFFFF);
    }

    static GradientDrawable solid(float radiusPx, int color) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(radiusPx);
        g.setColor(color);
        return g;
    }
}
