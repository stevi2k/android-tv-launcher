package com.stevi2k.atvhome;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * Liquid Glass material (26.3.0 overhaul), drawn, never blurred live.
 *
 * Layers, back to front:
 *  1. Optional pre-blurred wallpaper backdrop (GlassBackdrop, cached once
 *     per wallpaper at 160x90, ~57 KB) sampled through the panel rect, so
 *     the glass refracts the photo behind it with zero per-frame cost.
 *  2. Translucent tint gradient, lighter at the top where light enters.
 *  3. Specular band along the top edge + a soft diagonal sheen.
 *  4. Inner bottom glow (light pooling at the lower rim).
 *  5. Rim light: a gradient stroke, bright at top, fading down the sides,
 *     plus a 1px chromatic fringe (cyan left / magenta right, very low
 *     alpha) for the refraction edge Apple ships.
 * Selected state is the tvOS white glass: near-opaque white gradient with
 * its own specular band, so dark text keeps >7:1 contrast on any photo.
 *
 * No RenderEffect / live backdrop blur: on TV GPUs that halves the frame
 * rate while focus moves (see Ui history). Everything here is static
 * gradients; Android caches the layer, focus moves cost one redraw.
 */
final class LiquidGlass extends Drawable {
    private final float radius;
    private final int tint;          // base tint colour (alpha included)
    private final boolean selected;
    private final boolean circle;
    private boolean backdrop;        // sample GlassBackdrop behind this panel
    private float srcL, srcT, srcR, srcB; // backdrop source rect, 0..1 of screen

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fringe = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private int alpha = 255;

    LiquidGlass(float radiusPx, int tint, boolean selected, boolean circle) {
        this.radius = radiusPx;
        this.tint = tint;
        this.selected = selected;
        this.circle = circle;
        rim.setStyle(Paint.Style.STROKE);
        fringe.setStyle(Paint.Style.STROKE);
    }

    /** Sample the cached blurred wallpaper through this panel (dock band). */
    LiquidGlass withBackdrop(float l, float t, float r, float b) {
        backdrop = true;
        srcL = l; srcT = t; srcR = r; srcB = b;
        return this;
    }

    private static int withAlpha(int color, int a) {
        return (a << 24) | (color & 0x00FFFFFF);
    }

    private static int lighten(int color, float f) {
        int r = Math.min(255, (int) (((color >> 16) & 0xFF) + (255 - ((color >> 16) & 0xFF)) * f));
        int g = Math.min(255, (int) (((color >> 8) & 0xFF) + (255 - ((color >> 8) & 0xFF)) * f));
        int b = Math.min(255, (int) ((color & 0xFF) + (255 - (color & 0xFF)) * f));
        return (color & 0xFF000000) | (r << 16) | (g << 8) | b;
    }

    @Override
    public void draw(Canvas c) {
        Rect bounds = getBounds();
        if (bounds.isEmpty()) return;
        rect.set(bounds);
        float rad = circle ? Math.min(rect.width(), rect.height()) / 2f : radius;
        int save = c.save();
        android.graphics.Path clip = new android.graphics.Path();
        clip.addRoundRect(rect, rad, rad, android.graphics.Path.Direction.CW);
        c.clipPath(clip);

        // 1. pre-blurred wallpaper refraction
        Bitmap blur = backdrop ? GlassBackdrop.current() : null;
        if (blur != null && !blur.isRecycled()) {
            Rect src = new Rect(
                    (int) (srcL * blur.getWidth()), (int) (srcT * blur.getHeight()),
                    Math.max(1, (int) (srcR * blur.getWidth())),
                    Math.max(1, (int) (srcB * blur.getHeight())));
            fill.setShader(null);
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(alpha);
            c.drawBitmap(blur, src, rect, fill);
        }

        // 2. tint gradient, light entering at the top
        int base = selected ? 0xFFFFFFFF : tint;
        int top = selected ? 0xFFFFFFFF : lighten(base, 0.22f);
        int mid = base;
        int bot = selected ? 0xFFE8ECF2 : withAlpha(base, Math.min(255, ((base >>> 24) & 0xFF) + 28));
        fill.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                new int[]{top, mid, bot}, new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        fill.setAlpha(alpha);
        c.drawRoundRect(rect, rad, rad, fill);

        // 3. specular band + diagonal sheen
        float bandH = Math.max(2f, rect.height() * 0.38f);
        fill.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.top + bandH,
                new int[]{selected ? 0x66FFFFFF : 0x3DFFFFFF, 0x00FFFFFF},
                null, Shader.TileMode.CLAMP));
        fill.setAlpha(alpha);
        c.drawRect(rect.left, rect.top, rect.right, rect.top + bandH, fill);
        fill.setShader(new LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                new int[]{0x14FFFFFF, 0x00FFFFFF, 0x0AFFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        fill.setAlpha(alpha);
        c.drawRect(rect, fill);

        // 4. inner bottom glow
        float glowH = Math.max(2f, rect.height() * 0.30f);
        fill.setShader(new LinearGradient(rect.left, rect.bottom - glowH, rect.left, rect.bottom,
                new int[]{0x00FFFFFF, selected ? 0x1A9DB8D8 : 0x26FFFFFF},
                null, Shader.TileMode.CLAMP));
        fill.setAlpha(alpha);
        c.drawRect(rect.left, rect.bottom - glowH, rect.right, rect.bottom, fill);
        fill.setShader(null);
        c.restoreToCount(save);

        // 5. chromatic fringe, then rim light over it
        float w = Math.max(1f, rect.height() * 0.012f);
        fringe.setStrokeWidth(w);
        fringe.setColor(selected ? 0x3300C8FF : 0x2E00C8FF);
        fringe.setAlpha(alpha);
        c.drawRoundRect(rect.left + w, rect.top, rect.right + w, rect.bottom, rad, rad, fringe);
        fringe.setColor(selected ? 0x33FF5AC8 : 0x2EFF5AC8);
        fringe.setAlpha(alpha);
        c.drawRoundRect(rect.left - w, rect.top, rect.right - w, rect.bottom, rad, rad, fringe);

        rim.setStrokeWidth(Math.max(1f, w * 1.4f));
        rim.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                new int[]{selected ? 0xFFFFFFFF : 0xB3FFFFFF,
                        selected ? 0xCCFFFFFF : 0x40FFFFFF,
                        selected ? 0x99D8E2F0 : 0x59FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        rim.setAlpha(alpha);
        float inset = rim.getStrokeWidth() / 2f;
        c.drawRoundRect(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset,
                Math.max(0f, rad - inset), Math.max(0f, rad - inset), rim);
        rim.setShader(null);
    }

    @Override
    public void setAlpha(int a) {
        alpha = a;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        fill.setColorFilter(cf);
        rim.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
