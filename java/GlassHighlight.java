package com.stevi2k.atvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * The single Liquid Glass focus highlight. Drawn directly so moving it
 * never triggers a layout pass: a soft outer glow, a specular fill that
 * is brightest at the top edge, and a bright rim. Obvious from the couch
 * over any wallpaper, with no live blur.
 */
final class GlassHighlight extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private float radius;
    private final float glowPad;

    GlassHighlight(Context c) {
        super(c);
        glowPad = Ui.dp(c, 10);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Ui.dp(c, 2.5f));
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(Ui.dp(c, 8));
        glow.setColor(0x33FFFFFF);
        glow.setMaskFilter(new android.graphics.BlurMaskFilter(Ui.dp(c, 8),
                android.graphics.BlurMaskFilter.Blur.NORMAL));
    }

    void set(RectF r, float radius) {
        rect.set(r);
        this.radius = radius;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (rect.isEmpty()) return;
        c.drawRoundRect(rect.left - glowPad / 2, rect.top - glowPad / 2,
                rect.right + glowPad / 2, rect.bottom + glowPad / 2,
                radius + glowPad / 2, radius + glowPad / 2, glow);
        fill.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                new int[]{0x59FFFFFF, 0x26FFFFFF, 0x33FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawRoundRect(rect, radius, radius, fill);
        fill.setShader(null);
        rim.setShader(new LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                new int[]{0xFFFFFFFF, 0x99FFFFFF, 0xCCFFFFFF},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        float h = rim.getStrokeWidth() / 2f;
        c.drawRoundRect(rect.left + h, rect.top + h, rect.right - h, rect.bottom - h, radius, radius, rim);
        rim.setShader(null);
    }
}
