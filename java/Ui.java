package com.stevi2k.atvhome;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.SparseArray;
import android.util.TypedValue;
import android.widget.TextView;

/** Small helpers: dp, the Outfit variable font at a given weight, and shared drawables. */
final class Ui {
    private static final SparseArray<Typeface> FONTS = new SparseArray<>();

    private Ui() {}

    /**
     * Scale for one unit, in pixels. TVs report wildly different densities
     * for the same physical screen, so size everything relative to the
     * screen width instead of the reported density: 1 unit = 2 px at the
     * 1920-wide reference, which is exactly the old density-2.0 behaviour
     * on the bedroom TV, and proportionally smaller/larger elsewhere.
     */
    static float scale(Context c) {
        int w = c.getResources().getDisplayMetrics().widthPixels;
        return w > 0 ? w / 960f : c.getResources().getDisplayMetrics().density;
    }

    static int dp(Context c, float v) {
        return Math.round(v * scale(c));
    }

    static Typeface font(Context c, int weight) {
        Typeface t = FONTS.get(weight);
        if (t == null) {
            try {
                t = new Typeface.Builder(c.getAssets(), "fonts/Outfit.ttf")
                        .setFontVariationSettings("'wght' " + weight)
                        .build();
            } catch (Exception e) {
                t = Typeface.create("sans-serif-light", Typeface.NORMAL);
            }
            FONTS.put(weight, t);
        }
        return t;
    }

    static TextView text(Context c, int weight, float sp, int color) {
        TextView t = new TextView(c);
        t.setTypeface(font(c, weight));
        // TV text is sized in the same width-relative units as dp, not
        // in sp: a TV's font-scale setting must not shrink the 10-foot UI.
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp * scale(c));
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        return t;
    }

    // ---- Liquid Glass design tokens (26.3.0) ----
    // Spacing follows Steve's design spec scale (0,4,8,12,16,20,24,32,40,48,64,80)
    // in TV units; radius: 16 controls, 24 cards, 32 sheets/panels, pills full.
    static final int R_CONTROL = 16;
    static final int R_CARD = 24;
    static final int R_PANEL = 32;
    static final int TINT_GLASS = 0x59262B33;      // cool dark glass over photos
    static final int TINT_PANEL = 0xE61C1F26;      // near-opaque sheet glass
    static final int TINT_ROW = 0x2EFFFFFF;        // unfocused settings row wash

    /** Liquid Glass pill/control: tint gradient + specular band + rim light
     *  + chromatic fringe (LiquidGlass). Selected = white glass, dark text,
     *  readable from the couch over any wallpaper. */
    static android.graphics.drawable.Drawable glass(Context c, boolean selected) {
        return new LiquidGlass(dp(c, 26), TINT_GLASS, selected, false);
    }

    /** Circular Liquid Glass tile, tvOS Control Center style. */
    static android.graphics.drawable.Drawable glassCircle(Context c, boolean selected) {
        return new LiquidGlass(0, 0xE62A2E36, selected, true);
    }

    /** Near-opaque Liquid Glass sheet, so home does not bleed through. */
    static android.graphics.drawable.Drawable opaquePanel(Context c) {
        return new LiquidGlass(dp(c, R_PANEL), TINT_PANEL, false, false);
    }

    /** Large Liquid Glass panel (settings glyph column, folder, picker). */
    static android.graphics.drawable.Drawable glassPanel(Context c) {
        return new LiquidGlass(dp(c, R_PANEL), 0x66262B33, false, false);
    }

    /** Liquid Glass with a caller tint (theme dock band, countdown, menus). */
    static LiquidGlass liquid(Context c, int tint, float radiusDp) {
        return new LiquidGlass(dp(c, radiusDp), tint, false, false);
    }

    /** Ambient screen background for settings/wizard/text entry: deep
     *  blue-black vertical wash with a faint top light, never flat black. */
    static GradientDrawable screenBg() {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF141922, 0xFF0B0E14, 0xFF05070B});
    }

    /** Legacy call sites: same shape, now Liquid Glass material.
     *  A white fill means the selected state; anything else is a tint. */
    static android.graphics.drawable.Drawable rounded(int fill, float radiusPx, int strokePx, int strokeColor) {
        boolean selected = fill == 0xFFFFFFFF;
        return new LiquidGlass(radiusPx, fill, selected, false);
    }
}
