package com.ghost.ghostos.runtime;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.TextView;

/**
 * Shared dark slate/mono theme palette, dock squircle icons, and view helpers for GhostOS.
 */
final class GhostTheme {
    static final int BG_PRIMARY   = Color.parseColor("#0B0F14");
    static final int BG_SURFACE   = Color.parseColor("#131A22");
    static final int BG_ELEVATED  = Color.parseColor("#18202F");
    static final int BG_TERMINAL  = Color.parseColor("#070A0E");
    static final int BORDER       = Color.parseColor("#1F2A37");
    static final int TEXT_PRIMARY = Color.parseColor("#E6EDF3");
    static final int TEXT_MUTED   = Color.parseColor("#8B949E");

    static final int ACCENT_BLUE  = Color.parseColor("#58A6FF");
    static final int ACCENT_CYAN  = Color.parseColor("#38BDF8");
    static final int ACCENT_GREEN = Color.parseColor("#3FB950");
    static final int ACCENT_AMBER = Color.parseColor("#D29922");
    static final int ACCENT_RED   = Color.parseColor("#F85149");

    private GhostTheme() { }

    static int dp(Context c, int dp) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, c.getResources().getDisplayMetrics()));
    }

    static GradientDrawable boxDrawable(Context c, int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setStroke(Math.max(1, dp(c, 1)), strokeColor);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static GradientDrawable pillDrawable(Context c, int strokeColor, int fillColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setStroke(Math.max(1, dp(c, 1)), strokeColor);
        d.setCornerRadius(dp(c, 999));
        return d;
    }

    static Button actionButton(Context c, String label, int accentColor) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(TEXT_PRIMARY);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(c, 48));
        b.setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8));
        b.setBackground(boxDrawable(c, BG_SURFACE, accentColor, 8));
        return b;
    }

    static void styleButtonEnabled(Context c, Button b, boolean enabled, int accentColor) {
        b.setEnabled(enabled);
        if (enabled) {
            b.setTextColor(TEXT_PRIMARY);
            b.setBackground(boxDrawable(c, BG_SURFACE, accentColor, 8));
        } else {
            b.setTextColor(TEXT_MUTED);
            b.setBackground(boxDrawable(c, BG_PRIMARY, BORDER, 8));
        }
    }

    static TextView monoLabel(Context c, String text, int sizeSp, int color) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        tv.setTextColor(color);
        return tv;
    }

    static TextView sectionHeader(Context c, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(TEXT_MUTED);
        tv.setPadding(0, dp(c, 12), 0, dp(c, 6));
        return tv;
    }

    static int colorForState(RuntimeState.State state) {
        if (state == null) return TEXT_MUTED;
        switch (state) {
            case RUNNING:
                return ACCENT_GREEN;
            case STARTING:
            case RECOVERING:
            case STOPPING:
                return ACCENT_AMBER;
            case FAILED:
                return ACCENT_RED;
            case STOPPED:
            default:
                return TEXT_MUTED;
        }
    }

    static void applyStatusBadge(Context c, TextView badge, RuntimeState.State state) {
        int col = colorForState(state);
        badge.setText(state != null ? state.name() : "UNKNOWN");
        badge.setTextColor(col);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4));
        badge.setBackground(pillDrawable(c, col, BG_SURFACE));
    }

    /** Dedicated tactical dark wallpaper for GhostOS Home launcher. */
    static Drawable ghostWallpaperDrawable(final Context c) {
        return new Drawable() {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private Shader bgShader;
            private Shader glowShader;
            private int lastW = -1;
            private int lastH = -1;

            @Override
            public void draw(Canvas canvas) {
                Rect r = getBounds();
                int w = r.width();
                int h = r.height();
                if (w <= 0 || h <= 0) return;

                if (w != lastW || h != lastH || bgShader == null) {
                    lastW = w;
                    lastH = h;
                    bgShader = new LinearGradient(
                        0f, 0f, w * 0.25f, h,
                        new int[]{
                            Color.rgb(7, 10, 15),
                            Color.rgb(11, 16, 24),
                            Color.rgb(6, 9, 13)
                        },
                        new float[]{0f, 0.52f, 1f},
                        Shader.TileMode.CLAMP
                    );
                    glowShader = new RadialGradient(
                        w * 0.5f, h * 0.28f, Math.max(w, h) * 0.62f,
                        new int[]{
                            Color.argb(46, 56, 139, 253),
                            Color.argb(16, 46, 160, 67),
                            Color.TRANSPARENT
                        },
                        new float[]{0f, 0.45f, 1f},
                        Shader.TileMode.CLAMP
                    );
                }

                // Base deep obsidian-slate vertical gradient
                paint.setShader(bgShader);
                canvas.drawRect(r, paint);

                // Subtle cool atmospheric glow behind clock & status chip
                paint.setShader(glowShader);
                canvas.drawRect(r, paint);
                paint.setShader(null);

                // Precision micro-grid lines
                gridPaint.setStyle(Paint.Style.STROKE);
                gridPaint.setStrokeWidth(Math.max(1f, dp(c, 1) * 0.6f));
                gridPaint.setColor(Color.argb(14, 139, 148, 158));
                float step = dp(c, 36);
                for (float x = step; x < w; x += step) {
                    canvas.drawLine(x, 0, x, h, gridPaint);
                }
                for (float y = step; y < h; y += step) {
                    canvas.drawLine(0, y, w, y, gridPaint);
                }

                // Subtle orbital contour rings in lower half
                ringPaint.setStyle(Paint.Style.STROKE);
                ringPaint.setStrokeWidth(Math.max(1f, dp(c, 1)));
                float cx = w * 0.5f;
                float cy = h * 0.78f;
                ringPaint.setColor(Color.argb(24, 88, 166, 255));
                canvas.drawCircle(cx, cy, w * 0.34f, ringPaint);
                ringPaint.setColor(Color.argb(16, 139, 148, 158));
                canvas.drawCircle(cx, cy, w * 0.54f, ringPaint);
                ringPaint.setColor(Color.argb(10, 139, 148, 158));
                canvas.drawCircle(cx, cy, w * 0.76f, ringPaint);
            }

            @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); }
            @Override public int getOpacity() { return PixelFormat.OPAQUE; }
        };
    }

    /** Dock squircle icon for Terminal (>_) on dark slate squircle. */
    static Drawable terminalIconDrawable(final Context c) {
        return new Drawable() {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF box = new RectF();
            private final Path chevron = new Path();

            @Override
            public void draw(Canvas canvas) {
                Rect r = getBounds();
                if (r.isEmpty()) return;
                float s = Math.min(r.width(), r.height());
                float left = r.exactCenterX() - s / 2f;
                float top = r.exactCenterY() - s / 2f;
                box.set(left, top, left + s, top + s);

                bgPaint.setStyle(Paint.Style.FILL);
                bgPaint.setColor(BG_PRIMARY);
                canvas.drawRoundRect(box, s * 0.25f, s * 0.25f, bgPaint);

                glyphPaint.setStyle(Paint.Style.STROKE);
                glyphPaint.setStrokeWidth(Math.max(dp(c, 2), s * 0.07f));
                glyphPaint.setStrokeCap(Paint.Cap.SQUARE);
                glyphPaint.setStrokeJoin(Paint.Join.MITER);
                glyphPaint.setColor(TEXT_PRIMARY);

                float cx = box.centerX();
                float cy = box.centerY();
                float span = s * 0.22f;

                chevron.reset();
                chevron.moveTo(cx - span * 1.15f, cy - span * 0.72f);
                chevron.lineTo(cx - span * 0.25f, cy);
                chevron.lineTo(cx - span * 1.15f, cy + span * 0.72f);
                canvas.drawPath(chevron, glyphPaint);

                canvas.drawLine(cx + span * 0.05f, cy + span * 0.72f,
                                cx + span * 1.15f, cy + span * 0.72f, glyphPaint);
            }

            @Override public void setAlpha(int alpha) {
                bgPaint.setAlpha(alpha);
                glyphPaint.setAlpha(alpha);
            }

            @Override public void setColorFilter(ColorFilter cf) {
                bgPaint.setColorFilter(cf);
                glyphPaint.setColorFilter(cf);
            }

            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    /** Dock squircle icon for Settings (precision gear cog) on dark slate. */
    static Drawable settingsIconDrawable(final Context c) {
        return new Drawable() {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint cogPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF box = new RectF();
            private final Path gearPath = new Path();

            @Override
            public void draw(Canvas canvas) {
                Rect r = getBounds();
                if (r.isEmpty()) return;
                float s = Math.min(r.width(), r.height());
                float left = r.exactCenterX() - s / 2f;
                float top = r.exactCenterY() - s / 2f;
                box.set(left, top, left + s, top + s);

                bgPaint.setStyle(Paint.Style.FILL);
                bgPaint.setColor(BG_PRIMARY);
                canvas.drawRoundRect(box, s * 0.25f, s * 0.25f, bgPaint);

                float cx = box.centerX();
                float cy = box.centerY();
                int teeth = 7;
                float outerR = s * 0.30f;
                float innerR = s * 0.21f;
                float holeR = s * 0.095f;

                gearPath.reset();
                double step = Math.PI / teeth;
                for (int i = 0; i < teeth * 2; i++) {
                    double a = i * step;
                    float radCur = (i % 2 == 0) ? outerR : innerR;
                    float px = cx + (float) (Math.cos(a) * radCur);
                    float py = cy + (float) (Math.sin(a) * radCur);
                    if (i == 0) gearPath.moveTo(px, py);
                    else gearPath.lineTo(px, py);
                }
                gearPath.close();

                cogPaint.setStyle(Paint.Style.STROKE);
                cogPaint.setStrokeWidth(Math.max(dp(c, 2), s * 0.055f));
                cogPaint.setStrokeJoin(Paint.Join.ROUND);
                cogPaint.setColor(TEXT_PRIMARY);
                canvas.drawPath(gearPath, cogPaint);
                canvas.drawCircle(cx, cy, holeR, cogPaint);
            }

            @Override public void setAlpha(int alpha) {
                bgPaint.setAlpha(alpha);
                cogPaint.setAlpha(alpha);
            }

            @Override public void setColorFilter(ColorFilter cf) {
                bgPaint.setColorFilter(cf);
                cogPaint.setColorFilter(cf);
            }

            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }

    /** Dock squircle icon for the Debian filesystem: tactical blue folder glyph. */
    static Drawable filesIconDrawable(final Context c) {
        return new Drawable() {
            private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint folderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint markPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF box = new RectF();
            private final RectF folder = new RectF();
            private final Path tab = new Path();

            @Override public void draw(Canvas canvas) {
                Rect r = getBounds();
                if (r.isEmpty()) return;
                float s = Math.min(r.width(), r.height());
                box.set(r.exactCenterX() - s / 2f, r.exactCenterY() - s / 2f,
                    r.exactCenterX() + s / 2f, r.exactCenterY() + s / 2f);
                bgPaint.setStyle(Paint.Style.FILL); bgPaint.setColor(BG_PRIMARY);
                canvas.drawRoundRect(box, s * .25f, s * .25f, bgPaint);

                float l = box.left + s * .22f, t = box.top + s * .32f;
                folder.set(l, t + s * .08f, box.right - s * .20f, box.bottom - s * .24f);
                folderPaint.setStyle(Paint.Style.FILL); folderPaint.setColor(Color.rgb(62, 112, 148));
                tab.reset(); tab.moveTo(l, t + s * .08f); tab.lineTo(l + s * .22f, t + s * .08f);
                tab.lineTo(l + s * .31f, t + s * .18f); tab.lineTo(folder.right, t + s * .18f);
                tab.lineTo(folder.right, folder.bottom); tab.lineTo(l, folder.bottom); tab.close();
                canvas.drawPath(tab, folderPaint);
                canvas.drawRoundRect(folder, s * .045f, s * .045f, folderPaint);

                markPaint.setStyle(Paint.Style.STROKE); markPaint.setStrokeWidth(Math.max(dp(c, 2), s * .045f));
                markPaint.setStrokeCap(Paint.Cap.ROUND); markPaint.setColor(Color.argb(220, 230, 237, 243));
                float cx = box.centerX(), cy = box.centerY() + s * .02f;
                canvas.drawLine(cx - s * .18f, cy - s * .08f, cx + s * .18f, cy - s * .08f, markPaint);
                canvas.drawLine(cx - s * .18f, cy + s * .07f, cx + s * .10f, cy + s * .07f, markPaint);
            }
            @Override public void setAlpha(int alpha) { bgPaint.setAlpha(alpha); folderPaint.setAlpha(alpha); markPaint.setAlpha(alpha); }
            @Override public void setColorFilter(ColorFilter cf) { bgPaint.setColorFilter(cf); folderPaint.setColorFilter(cf); markPaint.setColorFilter(cf); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
    }
}
