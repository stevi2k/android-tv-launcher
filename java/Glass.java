package com.stevi2k.atvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * Glass over the home wallpaper with no live blur. One quarter-size blurred copy
 * of the wallpaper is made when the wallpaper changes. Each surface bends that
 * copy along its rounded edge once and caches the result; a frame only draws a bitmap.
 * Surfaces sample at their resting (unscrolled) screen position.
 */
final class Glass {
    private static final int DOWN = 4;
    private static Bitmap backdrop;
    private static int generation;

    private Glass() {}

    /** Rebuild from the wallpaper (null = none), center-cropped like the ImageView and darkened like the scrim. */
    static void update(Bitmap wallpaper, int screenW, int screenH) {
        generation++;
        backdrop = null;
        if (wallpaper == null || screenW < DOWN || screenH < DOWN) return;
        int w = screenW / DOWN, h = screenH / DOWN;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float s = Math.max(w / (float) wallpaper.getWidth(), h / (float) wallpaper.getHeight());
        Matrix m = new Matrix();
        m.setScale(s, s);
        m.postTranslate((w - wallpaper.getWidth() * s) / 2f, (h - wallpaper.getHeight() * s) / 2f);
        c.drawBitmap(wallpaper, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        Paint scrim = new Paint();
        scrim.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{0x73000000, 0x80000000, 0xD9000000}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, scrim);
        int[] a = new int[w * h], t = new int[w * h];
        b.getPixels(a, 0, w, 0, 0, w, h);
        int r = Math.max(2, w / 120);
        for (int pass = 0; pass < 2; pass++) {
            blur(a, t, w, h, r, 1, w);   // rows
            blur(t, a, h, w, r, w, 1);   // columns
        }
        b.setPixels(a, 0, w, 0, 0, w, h);
        backdrop = b;
    }

    /** One box-blur direction: {@code lines} lines of {@code len} pixels. */
    private static void blur(int[] in, int[] out, int len, int lines, int r, int step, int lineStep) {
        int n = 2 * r + 1;
        for (int l = 0; l < lines; l++) {
            int base = l * lineStep, sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) {
                int p = in[base + Math.max(0, Math.min(len - 1, i)) * step];
                sr += (p >> 16) & 255;
                sg += (p >> 8) & 255;
                sb += p & 255;
            }
            for (int i = 0; i < len; i++) {
                out[base + i * step] = 0xFF000000 | (sr / n << 16) | (sg / n << 8) | (sb / n);
                int add = in[base + Math.min(len - 1, i + r + 1) * step];
                int sub = in[base + Math.max(0, i - r) * step];
                sr += ((add >> 16) & 255) - ((sub >> 16) & 255);
                sg += ((add >> 8) & 255) - ((sub >> 8) & 255);
                sb += (add & 255) - (sub & 255);
            }
        }
    }

    /** A glass surface for {@code host}. Radius 0 = full-screen frosted backdrop. */
    static Drawable surface(View host, float radiusPx, int tint, int fallback) {
        return new Surface(host, radiusPx, tint, fallback);
    }

    private static final class Surface extends Drawable {
        private final View host;
        private final float radius;
        private final int tint, fallback;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF rect = new RectF();
        private final float hair;
        private Bitmap lens;
        private int gen = -1, x, y, w, h;

        Surface(View host, float radius, int tint, int fallback) {
            this.host = host;
            this.radius = radius;
            this.tint = tint;
            this.fallback = fallback;
            Context c = host.getContext();
            hair = Math.max(1, Ui.dp(c, 1));
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            rect.set(b);
            float r = Math.min(radius, Math.min(b.width(), b.height()) / 2f);
            paint.setStyle(Paint.Style.FILL);
            if (backdrop == null) {
                paint.setShader(null);
                paint.setColor(fallback);
                c.drawRoundRect(rect, r, r, paint);
            } else {
                rebuild(r);
                paint.setColor(0xFF000000);
                c.drawRoundRect(rect, r, r, paint);
            }
            paint.setShader(null);
            paint.setColor(tint);
            c.drawRoundRect(rect, r, r, paint);
        }

        private void rebuild(float r) {
            // getLeft/getTop ignore translation, so this is the resting position
            int px = 0, py = 0;
            for (View v = host; v.getParent() instanceof View; v = (View) v.getParent()) {
                px += v.getLeft();
                py += v.getTop();
            }
            Rect b = getBounds();
            boolean same = gen == generation && px == x && py == y && b.width() == w && b.height() == h;
            if (!same) {
                gen = generation;
                x = px;
                y = py;
                w = b.width();
                h = b.height();
                lens = r > 0 ? refract(px, py, w, h, r) : backdrop;
                BitmapShader s = new BitmapShader(lens, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                Matrix m = new Matrix();
                if (r > 0) m.setScale(w / (float) lens.getWidth(), h / (float) lens.getHeight());
                else {
                    m.setScale(DOWN, DOWN);
                    m.postTranslate(-px, -py);
                }
                s.setLocalMatrix(m);
                shader = s;
            }
            paint.setShader(shader);
        }

        private Shader shader;

        /** Bend the backdrop within an edge band, like the bevel of a thick pane. */
        private static Bitmap refract(int px, int py, int w, int h, float radius) {
            int lw = Math.max(1, w / DOWN), lh = Math.max(1, h / DOWN);
            int bw = backdrop.getWidth(), bh = backdrop.getHeight();
            int[] src = new int[bw * bh], out = new int[lw * lh];
            backdrop.getPixels(src, 0, bw, 0, 0, bw, bh);
            float r = radius / DOWN, bezel = Math.max(2f, r), hw = lw / 2f, hh = lh / 2f;
            for (int j = 0; j < lh; j++) {
                for (int i = 0; i < lw; i++) {
                    float cx = i + .5f - hw, cy = j + .5f - hh;
                    float qx = Math.abs(cx) - (hw - r), qy = Math.abs(cy) - (hh - r);
                    float nx, ny, inside;
                    if (qx > 0 && qy > 0) {
                        float len = (float) Math.sqrt(qx * qx + qy * qy);
                        nx = qx / len;
                        ny = qy / len;
                        inside = r - len;
                    } else if (qx > qy) {
                        nx = 1;
                        ny = 0;
                        inside = r - qx;
                    } else {
                        nx = 0;
                        ny = 1;
                        inside = r - qy;
                    }
                    float k = Math.max(0, 1f - Math.max(0, inside) / bezel);
                    float d = k * k * bezel * 1.5f;
                    int sx = Math.round(px / (float) DOWN + i - Math.signum(cx) * nx * d);
                    int sy = Math.round(py / (float) DOWN + j - Math.signum(cy) * ny * d);
                    sx = Math.max(0, Math.min(bw - 1, sx));
                    sy = Math.max(0, Math.min(bh - 1, sy));
                    out[j * lw + i] = src[sy * bw + sx];
                }
            }
            return Bitmap.createBitmap(out, lw, lh, Bitmap.Config.ARGB_8888);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter f) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
