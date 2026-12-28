package com.stevi2k.atvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * The single focus ring. Pills/profile: clean 2.5dp white stroke.
 * App tiles: plain thick 5dp white stroke hugging the tile edge.
 * No dark edge, no shadow, no padding gap.
 */
final class GlassHighlight extends View {
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float dp1;
    private float radius;
    private boolean app;

    GlassHighlight(Context c) {
        super(c);
        dp1 = Ui.dp(c, 1f);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(0xFFFFFFFF);
    }

    void set(RectF r, float radius) {
        set(r, radius, false);
    }

    void set(RectF r, float radius, boolean app) {
        rect.set(r);
        this.radius = radius;
        this.app = app;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (rect.isEmpty()) return;
        stroke.setStrokeWidth((app ? 5f : 2.5f) * dp1);
        // Stroke centered exactly on the edge: no gap band inside.
        c.drawRoundRect(rect, radius, radius, stroke);
    }
}
