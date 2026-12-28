package com.stevi2k.atvhome;

import android.graphics.Bitmap;

/**
 * Cached pre-blurred wallpaper for Liquid Glass refraction.
 *
 * The current wallpaper is downscaled once to 160x90 and box-blurred
 * (3 passes, radius 6 at that size reads as a heavy frost at full
 * screen). 160*90*4 = ~57 KB, one bitmap, replaced only when the
 * wallpaper itself changes. Glass panels sample the region behind
 * themselves out of it, so the dock band genuinely shows the blurred
 * photo through the glass with no live blur and no per-frame cost.
 */
final class GlassBackdrop {
    private static volatile Bitmap current;
    private static volatile int sourceId;

    private GlassBackdrop() {}

    static Bitmap current() {
        return current;
    }

    /** Call whenever a new wallpaper bitmap lands on screen. Cheap: 14k pixels. */
    static void update(Bitmap wallpaper) {
        if (wallpaper == null || wallpaper.isRecycled()) return;
        int id = System.identityHashCode(wallpaper);
        if (id == sourceId && current != null) return;
        sourceId = id;
        try {
            Bitmap small = Bitmap.createScaledBitmap(wallpaper, 160, 90, true);
            Bitmap argb = small.getConfig() == Bitmap.Config.ARGB_8888
                    ? small : small.copy(Bitmap.Config.ARGB_8888, true);
            if (argb != small) small.recycle();
            if (argb == null) return;
            boxBlur(argb, 6);
            boxBlur(argb, 6);
            boxBlur(argb, 6);
            Bitmap old = current;
            current = argb;
            if (old != null && old != argb && !old.isRecycled()) old.recycle();
        } catch (Exception ignored) {
            // glass still renders its tint/specular layers without a backdrop
        }
    }

    private static void boxBlur(Bitmap bmp, int radius) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int[] tmp = new int[w * h];
        // horizontal
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int r = 0, g = 0, b = 0, n = 0;
                for (int k = -radius; k <= radius; k++) {
                    int xx = Math.max(0, Math.min(w - 1, x + k));
                    int p = px[row + xx];
                    r += (p >> 16) & 0xFF; g += (p >> 8) & 0xFF; b += p & 0xFF; n++;
                }
                tmp[row + x] = 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
            }
        }
        // vertical
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int r = 0, g = 0, b = 0, n = 0;
                for (int k = -radius; k <= radius; k++) {
                    int yy = Math.max(0, Math.min(h - 1, y + k));
                    int p = tmp[yy * w + x];
                    r += (p >> 16) & 0xFF; g += (p >> 8) & 0xFF; b += p & 0xFF; n++;
                }
                px[y * w + x] = 0xFF000000 | ((r / n) << 16) | ((g / n) << 8) | (b / n);
            }
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h);
    }
}
