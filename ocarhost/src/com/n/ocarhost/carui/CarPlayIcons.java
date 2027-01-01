package com.n.ocarhost.carui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;

import java.io.InputStream;
import java.util.HashMap;

/** Pre-rendered Apple-style squircle icons with cached vector glyphs. */
public final class CarPlayIcons {
    private final HashMap<String, Bitmap> cache = new HashMap<String, Bitmap>();
    private int cacheSizePx = -1;
    private Context context;
    private boolean darkMode = true;
    private int iconStyle = CarPlayTheme.ICON_STYLE_DEFAULT;
    private ColorMatrixColorFilter clearColorFilter;
    private String calendarWeekday = "周一";
    private String calendarDay = "1";
    private Bitmap siriOrbCache;
    private int siriOrbSize = -1;

    public CarPlayIcons() {
    }

    public CarPlayIcons(Context ctx) {
        setContext(ctx);
    }

    public synchronized void setContext(Context ctx) {
        if (ctx == null) {
            context = null;
            return;
        }
        Context app = null;
        try {
            app = ctx.getApplicationContext();
        } catch (Throwable ignored) {
            app = null;
        }
        context = app != null ? app : ctx;
    }

    public synchronized void setDarkMode(boolean dark) {
        if (darkMode == dark) return;
        darkMode = dark;
        cache.clear();
        cacheSizePx = -1;
    }

    public synchronized boolean isDarkMode() {
        return darkMode;
    }

    public synchronized void setIconStyle(int style) {
        if (style < CarPlayTheme.ICON_STYLE_DEFAULT
                || style > CarPlayTheme.ICON_STYLE_CLEAR) {
            style = CarPlayTheme.ICON_STYLE_DEFAULT;
        }
        if (iconStyle == style) return;
        iconStyle = style;
        cache.clear();
        cacheSizePx = -1;
    }

    public synchronized int getIconStyle() {
        return iconStyle;
    }

    private static String assetNameFor(String id) {
        if ("settings".equals(id)) return "settings";
        if ("nowplaying".equals(id)) return "nowplaying";
        if ("wallpaper".equals(id)) return "carplay";
        if ("music".equals(id)) return "music";
        if ("podcasts".equals(id)) return "podcasts";
        if ("audiobooks".equals(id)) return "audiobooks";
        return null;
    }

    public synchronized void setCalendarDate(String weekday, String day) {
        boolean changed = false;
        if (weekday != null && !weekday.equals(calendarWeekday)) {
            calendarWeekday = weekday;
            changed = true;
        }
        if (day != null && !day.equals(calendarDay)) {
            calendarDay = day;
            changed = true;
        }
        if (changed && cacheSizePx > 0) {
            // Do not recycle here: the view may still hold the old reference
            // until its next layout/state refresh replaces it.
            cache.remove("calendar_" + cacheSizePx);
        }
    }

    public synchronized Bitmap getIcon(String id, int sizePx) {
        if (id == null) id = "generic";
        if (sizePx <= 0) sizePx = 64;
        if (sizePx != cacheSizePx) {
            cache.clear();
            cacheSizePx = sizePx;
        }
        String key = id + "_" + sizePx;
        Bitmap bmp = cache.get(key);
        if (bmp == null || bmp.isRecycled()) {
            bmp = null;
            if (context != null && assetNameFor(id) != null) {
                bmp = renderAssetIcon(id, sizePx);
            }
            if (bmp == null) bmp = renderIcon(id, sizePx);
            if (bmp != null) cache.put(key, bmp);
        }
        return bmp;
    }

    /** Official iOS 27 Liquid Glass PNG icon with squircle clip, gloss and bevel rim. */
    private Bitmap renderAssetIcon(String id, int sizePx) {
        String assetName = assetNameFor(id);
        if (assetName == null || context == null) return null;
        boolean useDarkAsset = (iconStyle == CarPlayTheme.ICON_STYLE_DARK)
                || (iconStyle == CarPlayTheme.ICON_STYLE_DEFAULT && darkMode);
        String path = "icons/" + assetName + "_" + (useDarkAsset ? "dark" : "light") + ".png";
        Bitmap src = decodeAsset(context, path);
        if (src == null) return null;
        int pad = Math.max(3, Math.round(sizePx * 0.10f));
        int total = sizePx + pad * 2;
        Bitmap bmp = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float left = pad;
        float top = pad;
        float s = sizePx;
        float radius = s * 0.225f;
        RectF r = new RectF(left, top, left + s, top + s);

        // Soft drop shadow underneath (CARIconDropShadowProvider style).
        Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        shadow.setColor(0x55000000);
        shadow.setMaskFilter(new BlurMaskFilter(
                Math.max(2f, pad * 0.58f), BlurMaskFilter.Blur.NORMAL));
        RectF sr = new RectF(left + s * 0.015f, top + s * 0.055f,
                left + s - s * 0.015f, top + s + s * 0.055f);
        c.drawRoundRect(sr, radius, radius, shadow);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);
        int save = c.save();
        try {
            c.clipPath(clip);
            c.drawBitmap(src, null, r, p);
        } catch (Throwable ignored) {
        } finally {
            c.restoreToCount(save);
        }
        if (src != bmp && !src.isRecycled()) src.recycle();

        applyGlassGloss(c, r, radius);
        applyGlassRim(c, r, radius, s);
        if (iconStyle == CarPlayTheme.ICON_STYLE_CLEAR) {
            Bitmap treated = applyClearGlassTreatment(bmp, pad, s);
            if (treated != null && treated != bmp) {
                if (!bmp.isRecycled()) bmp.recycle();
                return treated;
            }
        }
        return bmp;
    }

    private static Bitmap decodeAsset(Context ctx, String path) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(path);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inScaled = false;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeStream(in, null, opts);
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Subtle top gloss shared by every iOS 27 Liquid Glass icon. */
    private static void applyGlassGloss(Canvas c, RectF r, float radius) {
        if (c == null || r == null || r.width() <= 0f || r.height() <= 0f) return;
        float glossBottom = r.top + r.height() * 0.46f;
        Paint gp = new Paint(Paint.ANTI_ALIAS_FLAG);
        gp.setStyle(Paint.Style.FILL);
        gp.setShader(new LinearGradient(0f, r.top, 0f, glossBottom,
                0x42FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);
        int save = c.save();
        try {
            c.clipPath(clip);
            c.drawRect(r.left, r.top, r.right, glossBottom, gp);
        } catch (Throwable ignored) {
        } finally {
            c.restoreToCount(save);
        }
    }

    /** Signature iOS 27 Liquid Glass specular bevel rim. */
    private static void applyGlassRim(Canvas c, RectF r, float radius, float size) {
        if (c == null || r == null || r.width() <= 0f || r.height() <= 0f) return;
        float sw = Math.max(1.5f, size * 0.018f);
        Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG);
        rp.setStyle(Paint.Style.STROKE);
        rp.setStrokeWidth(sw);
        rp.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom,
                new int[]{0x6AFFFFFF, 0x12FFFFFF, 0x30FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        float inset = sw * 0.5f;
        RectF rr = new RectF(r.left + inset, r.top + inset,
                r.right - inset, r.bottom - inset);
        c.drawRoundRect(rr, Math.max(0f, radius - inset),
                Math.max(0f, radius - inset), rp);
    }

    private ColorMatrixColorFilter getClearColorFilter() {
        if (clearColorFilter == null) {
            float sat = 0.18f;
            float inv = 1f - sat;
            float lr = 0.213f;
            float lg = 0.715f;
            float lb = 0.072f;
            float lift = 16f;
            ColorMatrix cm = new ColorMatrix(new float[]{
                    lr * inv + sat, lg * inv, lb * inv, 0f, lift,
                    lr * inv, lg * inv + sat, lb * inv, 0f, lift,
                    lr * inv, lg * inv, lb * inv + sat, 0f, lift,
                    0f, 0f, 0f, 1f, 0f
            });
            clearColorFilter = new ColorMatrixColorFilter(cm);
        }
        return clearColorFilter;
    }

    /**
     * iOS 27 Clear Liquid Glass treatment: frosted translucent glass base,
     * desaturated monochrome artwork at alpha=195, bright specular sheen
     * and crisp bright glass rim.
     */
    private Bitmap applyClearGlassTreatment(Bitmap src, int pad, float s) {
        if (src == null) return null;
        int total = src.getWidth();
        Bitmap out = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        float left = pad;
        float top = pad;
        float radius = s * 0.225f;
        RectF r = new RectF(left, top, left + s, top + s);

        // Soft drop shadow underneath.
        Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        shadow.setColor(0x55000000);
        shadow.setMaskFilter(new BlurMaskFilter(
                Math.max(2f, Math.max(3, pad) * 0.58f), BlurMaskFilter.Blur.NORMAL));
        RectF sr = new RectF(left + s * 0.015f, top + s * 0.055f,
                left + s - s * 0.015f, top + s + s * 0.055f);
        c.drawRoundRect(sr, radius, radius, shadow);

        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);
        int save = c.save();
        try {
            c.clipPath(clip);
            Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
            base.setStyle(Paint.Style.FILL);
            base.setColor(darkMode ? 0x5820222A : 0x72FFFFFF);
            c.drawRect(r, base);
            Paint art = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            art.setColorFilter(getClearColorFilter());
            art.setAlpha(195);
            c.drawBitmap(src, 0f, 0f, art);
        } catch (Throwable ignored) {
        } finally {
            c.restoreToCount(save);
        }
        applyClearGlassSheen(c, r, radius);
        applyClearGlassRim(c, r, radius, s);
        return out;
    }

    private static void applyClearGlassSheen(Canvas c, RectF r, float radius) {
        if (c == null || r == null || r.width() <= 0f || r.height() <= 0f) return;
        float glossBottom = r.top + r.height() * 0.46f;
        Paint gp = new Paint(Paint.ANTI_ALIAS_FLAG);
        gp.setStyle(Paint.Style.FILL);
        gp.setShader(new LinearGradient(0f, r.top, 0f, glossBottom,
                0x99FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);
        int save = c.save();
        try {
            c.clipPath(clip);
            c.drawRect(r.left, r.top, r.right, glossBottom, gp);
        } catch (Throwable ignored) {
        } finally {
            c.restoreToCount(save);
        }
    }

    private static void applyClearGlassRim(Canvas c, RectF r, float radius, float size) {
        if (c == null || r == null || r.width() <= 0f || r.height() <= 0f) return;
        float sw = Math.max(1.8f, size * 0.024f);
        Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG);
        rp.setStyle(Paint.Style.STROKE);
        rp.setStrokeWidth(sw);
        rp.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom,
                new int[]{0xAAFFFFFF, 0x30FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        float inset = sw * 0.5f;
        RectF rr = new RectF(r.left + inset, r.top + inset,
                r.right - inset, r.bottom - inset);
        c.drawRoundRect(rr, Math.max(0f, radius - inset),
                Math.max(0f, radius - inset), rp);
    }

    /** Official iOS 27 Siri glass orb asset, decoded once per size. */
    public synchronized Bitmap getSiriOrb(Context ctx, int sizePx) {
        if (sizePx <= 0) sizePx = 64;
        if (siriOrbCache != null && !siriOrbCache.isRecycled()
                && siriOrbSize == sizePx) {
            return siriOrbCache;
        }
        Context use = ctx != null ? ctx : context;
        if (use == null) return siriOrbCache;
        Bitmap src = decodeAsset(use, "icons/siri_orb.png");
        if (src == null) return siriOrbCache;
        Bitmap out = null;
        try {
            out = Bitmap.createScaledBitmap(src, sizePx, sizePx, true);
        } catch (Throwable ignored) {
            out = null;
        } finally {
            if (src != out && !src.isRecycled()) src.recycle();
        }
        if (out != null) {
            if (siriOrbCache != null && siriOrbCache != out
                    && !siriOrbCache.isRecycled()) {
                siriOrbCache.recycle();
            }
            siriOrbCache = out;
            siriOrbSize = sizePx;
        }
        return siriOrbCache;
    }

    /** Returns a cached, real-application squircle icon (zero allocation on draw). */
    public synchronized Bitmap getPackageIcon(Context ctx, String pkg, int sizePx) {
        if (pkg == null) pkg = "";
        if (sizePx <= 0) sizePx = 64;
        if (cacheSizePx < 0) cacheSizePx = sizePx;
        String key = "pkg:" + pkg + "@" + sizePx;
        Bitmap bmp = cache.get(key);
        if (bmp == null || bmp.isRecycled()) {
            bmp = renderPackageIcon(ctx, pkg, sizePx);
            if (bmp != null) cache.put(key, bmp);
        }
        return bmp;
    }

    private Bitmap renderPackageIcon(Context ctx, String pkg, int sizePx) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float radius = sizePx * 0.225f;
        RectF r = new RectF(0f, 0f, sizePx, sizePx);
        Path clip = new Path();
        clip.addRoundRect(r, radius, radius, Path.Direction.CW);

        Drawable d = null;
        if (ctx != null && pkg.length() > 0) {
            try {
                d = ctx.getPackageManager().getApplicationIcon(pkg);
            } catch (Throwable ignored) {
                d = null;
            }
        }
        boolean drewApp = false;
        if (d != null) {
            int save = c.save();
            try {
                c.clipPath(clip);
                if (android.os.Build.VERSION.SDK_INT >= 26
                        && d instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                    // Draw background + foreground directly (bypassing OEM mask)
                    // with full-bleed expansion so corners are 100% edge-to-edge.
                    android.graphics.drawable.AdaptiveIconDrawable ad =
                            (android.graphics.drawable.AdaptiveIconDrawable) d;
                    int bleed = Math.round(sizePx * 0.18f);
                    Drawable bgLayer = ad.getBackground();
                    Drawable fgLayer = ad.getForeground();
                    if (bgLayer != null) {
                        bgLayer.setBounds(-bleed, -bleed, sizePx + bleed, sizePx + bleed);
                        bgLayer.draw(c);
                    }
                    if (fgLayer != null) {
                        fgLayer.setBounds(-bleed, -bleed, sizePx + bleed, sizePx + bleed);
                        fgLayer.draw(c);
                    }
                    drewApp = (bgLayer != null || fgLayer != null);
                }
                if (!drewApp) {
                    // Pre-masked / legacy icon: zoom slightly (1.18x) with no white
                    // backdrop so OEM corner transparency never leaves white wedges.
                    int bleed = Math.round(sizePx * 0.09f);
                    d.setBounds(-bleed, -bleed, sizePx + bleed, sizePx + bleed);
                    d.draw(c);
                    drewApp = true;
                }
            } catch (Throwable ignored) {
                drewApp = false;
            } finally {
                c.restoreToCount(save);
            }
        }
        if (!drewApp) {
            drawFallbackPackageIcon(c, pkg, sizePx, radius, r);
        }

        applyGlassGloss(c, r, radius);
        applyGlassRim(c, r, radius, sizePx);
        if (iconStyle == CarPlayTheme.ICON_STYLE_CLEAR) {
            Bitmap treated = applyClearGlassTreatment(bmp, 0, sizePx);
            if (treated != null && treated != bmp) {
                if (!bmp.isRecycled()) bmp.recycle();
                return treated;
            }
        }
        return bmp;
    }

    private void drawFallbackPackageIcon(Canvas c, String pkg, int sizePx,
                                         float radius, RectF r) {
        int[] palette = {
                0xFF0A84FF, 0xFF34C759, 0xFFFF9500, 0xFFFF375F,
                0xFFAF52DE, 0xFF5AC8FA, 0xFF5856D6, 0xFF00C7BE
        };
        int idx = Math.abs(pkg == null ? 0 : pkg.hashCode()) % palette.length;
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setStyle(Paint.Style.FILL);
        bg.setColor(palette[idx]);
        c.drawRoundRect(r, radius, radius, bg);

        String ch = "";
        if (pkg != null && pkg.length() > 0) {
            String[] segs = pkg.split("\\.");
            String seg = segs.length > 0 ? segs[segs.length - 1] : pkg;
            if (seg.length() > 0) ch = seg.substring(0, 1).toUpperCase();
        }
        if (ch.length() == 0) ch = "A";
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(Color.WHITE);
        tp.setTypeface(Typeface.DEFAULT_BOLD);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setTextSize(sizePx * 0.44f);
        Paint.FontMetrics fm = tp.getFontMetrics();
        float baseline = sizePx * 0.5f - (fm.ascent + fm.descent) * 0.5f;
        c.drawText(ch, sizePx * 0.5f, baseline, tp);
    }

    public synchronized void clear() {
        cache.clear();
        cacheSizePx = -1;
    }

    private Bitmap renderIcon(String id, int sizePx) {
        int pad = Math.max(3, Math.round(sizePx * 0.10f));
        int total = sizePx + pad * 2;
        Bitmap bmp = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        float left = pad;
        float top = pad;
        float s = sizePx;
        float cx = left + s * 0.5f;
        float cy = top + s * 0.5f;

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        Path path = new Path();
        RectF r = new RectF();

        if ("home_grid".equals(id)) {
            fill.setColor(Color.WHITE);
            drawHomeGrid(c, cx, cy, s * 0.68f, fill);
            return bmp;
        }
        if ("home_dash".equals(id)) {
            fill.setColor(Color.WHITE);
            stroke.setColor(Color.WHITE);
            drawHomeDashboard(c, cx, cy, s * 0.68f, fill, stroke, r);
            return bmp;
        }

        int topColor;
        int bottomColor;
        if ("maps".equals(id) || "amap".equals(id)) {
            topColor = 0xFF24B8A8;
            bottomColor = 0xFF1976E8;
        } else if ("music".equals(id)) {
            topColor = 0xFFFA233B;
            bottomColor = 0xFFFB5C74;
        } else if ("qqmusic".equals(id)) {
            topColor = 0xFF18C964;
            bottomColor = 0xFF0EA653;
        } else if ("qishui".equals(id)) {
            topColor = 0xFF00D2A0;
            bottomColor = 0xFF0099FF;
        } else if ("auraplay".equals(id)) {
            topColor = 0xFF2563EB;
            bottomColor = 0xFF7C3AED;
        } else if ("phone".equals(id)) {
            topColor = 0xFF34C759;
            bottomColor = 0xFF24A948;
        } else if ("nowplaying".equals(id)) {
            topColor = 0xFFFF3B30;
            bottomColor = 0xFFFF6B2B;
        } else if ("calendar".equals(id)) {
            topColor = 0xFFFFFFFF;
            bottomColor = 0xFFF2F2F7;
        } else if ("messages".equals(id)) {
            topColor = 0xFF34C759;
            bottomColor = 0xFF28B44C;
        } else if ("podcasts".equals(id)) {
            topColor = 0xFFA855F7;
            bottomColor = 0xFF7E22CE;
        } else if ("settings".equals(id)) {
            topColor = 0xFF8E8E93;
            bottomColor = 0xFF636366;
        } else if ("wallpaper".equals(id)) {
            topColor = 0xFF5E5CE6;
            bottomColor = 0xFF0A84FF;
        } else if ("exit".equals(id)) {
            topColor = 0xFF9A9AA0;
            bottomColor = 0xFF55555C;
        } else {
            topColor = 0xFF5E5CE6;
            bottomColor = 0xFF0A84FF;
        }

        float radius = s * 0.225f;

        // Subtle soft drop shadow underneath (CARIconDropShadowProvider style).
        Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
        shadow.setColor(0x55000000);
        shadow.setMaskFilter(new BlurMaskFilter(
                Math.max(2f, pad * 0.58f), BlurMaskFilter.Blur.NORMAL));
        r.set(left + s * 0.015f, top + s * 0.055f,
                left + s - s * 0.015f, top + s + s * 0.055f);
        c.drawRoundRect(r, radius, radius, shadow);

        // Squircle body with rich 2-stop vertical gradient.
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setShader(new LinearGradient(left, top, left, top + s,
                topColor, bottomColor, Shader.TileMode.CLAMP));
        r.set(left, top, left + s, top + s);
        c.drawRoundRect(r, radius, radius, bg);

        // Crisp subtle inner hairline for a polished Apple edge.
        Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Math.max(1f, s * 0.012f));
        edge.setColor(0x33FFFFFF);
        r.set(left + edge.getStrokeWidth() * 0.5f,
                top + edge.getStrokeWidth() * 0.5f,
                left + s - edge.getStrokeWidth() * 0.5f,
                top + s - edge.getStrokeWidth() * 0.5f);
        c.drawRoundRect(r, radius - edge.getStrokeWidth() * 0.5f,
                radius - edge.getStrokeWidth() * 0.5f, edge);

        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        if ("maps".equals(id) || "amap".equals(id)) {
            drawMaps(c, cx, cy, s, fill, stroke, path, r);
        } else if ("music".equals(id)) {
            drawMusicNote(c, cx, cy, s, fill, stroke, true);
        } else if ("qqmusic".equals(id)) {
            drawMusicNote(c, cx, cy, s, fill, stroke, false);
        } else if ("qishui".equals(id)) {
            drawQishui(c, cx, cy, s, fill, stroke, path);
        } else if ("auraplay".equals(id)) {
            drawAuraPlay(c, cx, cy, s, fill, stroke, path);
        } else if ("phone".equals(id)) {
            drawPhone(c, cx, cy, s, fill);
        } else if ("nowplaying".equals(id)) {
            drawNowPlaying(c, cx, cy, s, fill, path, r);
        } else if ("calendar".equals(id)) {
            drawCalendar(c, left, top, s, radius, fill, r, path);
        } else if ("messages".equals(id)) {
            drawMessages(c, cx, cy, s, fill, r, path);
        } else if ("podcasts".equals(id)) {
            drawPodcasts(c, cx, cy, s, fill, stroke, r);
        } else if ("settings".equals(id)) {
            drawSettings(c, cx, cy, s, fill, stroke, r);
        } else if ("wallpaper".equals(id)) {
            drawWallpaper(c, cx, cy, s, fill, stroke, path, r);
        } else if ("exit".equals(id)) {
            drawExit(c, cx, cy, s, fill, r, path);
        } else {
            c.drawCircle(cx, cy, s * 0.18f, fill);
        }
        r.set(left, top, left + s, top + s);
        applyGlassGloss(c, r, radius);
        applyGlassRim(c, r, radius, s);
        if (iconStyle == CarPlayTheme.ICON_STYLE_CLEAR) {
            Bitmap treated = applyClearGlassTreatment(bmp, pad, s);
            if (treated != null && treated != bmp) {
                if (!bmp.isRecycled()) bmp.recycle();
                return treated;
            }
        }
        return bmp;
    }

    private void drawMaps(Canvas c, float cx, float cy, float s,
                          Paint fill, Paint stroke, Path path, RectF r) {
        // Subtle white roads on the map tile.
        stroke.setStrokeWidth(s * 0.035f);
        stroke.setColor(0x44FFFFFF);
        c.drawLine(cx - s * 0.42f, cy + s * 0.16f,
                cx + s * 0.34f, cy - s * 0.20f, stroke);
        c.drawLine(cx - s * 0.30f, cy - s * 0.34f,
                cx + s * 0.24f, cy + s * 0.34f, stroke);
        // White navigation chevron.
        fill.setColor(Color.WHITE);
        path.reset();
        path.moveTo(cx - s * 0.04f, cy - s * 0.30f);
        path.lineTo(cx + s * 0.25f, cy + s * 0.25f);
        path.lineTo(cx + s * 0.01f, cy + s * 0.13f);
        path.lineTo(cx - s * 0.22f, cy + s * 0.25f);
        path.close();
        c.drawPath(path, fill);
    }

    private void drawMusicNote(Canvas c, float cx, float cy, float s,
                               Paint fill, Paint stroke, boolean beamed) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        float headR = s * 0.085f;
        float lx = cx - s * 0.11f;
        float ly = cy + s * 0.16f;
        float rx = cx + s * 0.14f;
        float ry = cy + s * 0.09f;
        c.drawCircle(lx, ly, headR, fill);
        stroke.setStrokeWidth(s * 0.058f);
        c.drawLine(lx + headR * 0.72f, ly - headR * 0.25f,
                lx + headR * 0.72f, cy - s * 0.23f, stroke);
        if (beamed) {
            c.drawCircle(rx, ry, headR, fill);
            c.drawLine(rx + headR * 0.72f, ry - headR * 0.25f,
                    rx + headR * 0.72f, cy - s * 0.29f, stroke);
            c.drawLine(lx + headR * 0.72f, cy - s * 0.23f,
                    rx + headR * 0.72f, cy - s * 0.29f, stroke);
            c.drawLine(lx + headR * 0.72f, cy - s * 0.14f,
                    rx + headR * 0.72f, cy - s * 0.20f, stroke);
        } else {
            // Single quaver with a curved flag.
            stroke.setStrokeWidth(s * 0.065f);
            c.drawLine(lx + headR * 0.85f, ly - headR * 0.2f,
                    lx + headR * 0.85f, cy - s * 0.25f, stroke);
            Path flag = new Path();
            flag.moveTo(lx + headR * 0.85f, cy - s * 0.25f);
            flag.quadTo(cx + s * 0.12f, cy - s * 0.17f,
                    cx + s * 0.06f, cy - s * 0.02f);
            c.drawPath(flag, stroke);
        }
    }

    private void drawQishui(Canvas c, float cx, float cy, float s,
                            Paint fill, Paint stroke, Path path) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        // Wave ribbon.
        stroke.setStrokeWidth(s * 0.075f);
        path.reset();
        path.moveTo(cx - s * 0.25f, cy + s * 0.06f);
        path.quadTo(cx - s * 0.12f, cy - s * 0.13f, cx, cy + s * 0.05f);
        path.quadTo(cx + s * 0.12f, cy + s * 0.22f, cx + s * 0.25f, cy + s * 0.02f);
        c.drawPath(path, stroke);
        // Small rising note.
        stroke.setStrokeWidth(s * 0.06f);
        c.drawCircle(cx + s * 0.04f, cy - s * 0.12f, s * 0.065f, fill);
        c.drawLine(cx + s * 0.095f, cy - s * 0.14f,
                cx + s * 0.095f, cy - s * 0.30f, stroke);
    }

    private void drawAuraPlay(Canvas c, float cx, float cy, float s,
                              Paint fill, Paint stroke, Path path) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        // Soft luminous halo behind the stylized "A".
        stroke.setStrokeWidth(s * 0.15f);
        stroke.setColor(0x38FFFFFF);
        path.reset();
        path.moveTo(cx - 0.26f * s, cy + 0.22f * s);
        path.lineTo(cx - 0.10f * s, cy - 0.23f * s);
        path.lineTo(cx + 0.06f * s, cy + 0.22f * s);
        c.drawPath(path, stroke);

        // Crisp white "A".
        stroke.setStrokeWidth(s * 0.07f);
        stroke.setColor(Color.WHITE);
        c.drawPath(path, stroke);
        c.drawLine(cx - 0.19f * s, cy + 0.06f * s,
                cx - 0.01f * s, cy + 0.06f * s, stroke);

        // Soundwave bars beside the "A".
        stroke.setStrokeWidth(s * 0.055f);
        c.drawLine(cx + 0.16f * s, cy - 0.08f * s,
                cx + 0.16f * s, cy + 0.08f * s, stroke);
        c.drawLine(cx + 0.23f * s, cy - 0.17f * s,
                cx + 0.23f * s, cy + 0.17f * s, stroke);
        c.drawLine(cx + 0.30f * s, cy - 0.06f * s,
                cx + 0.30f * s, cy + 0.06f * s, stroke);
    }

    private void drawPhone(Canvas c, float cx, float cy, float s, Paint fill) {
        fill.setColor(Color.WHITE);
        c.save();
        c.rotate(-42f, cx, cy);
        RectF r = new RectF(cx - s * 0.065f, cy - s * 0.28f,
                cx + s * 0.065f, cy + s * 0.28f);
        c.drawRoundRect(r, s * 0.065f, s * 0.065f, fill);
        r.set(cx - s * 0.15f, cy - s * 0.33f,
                cx + s * 0.15f, cy - s * 0.17f);
        c.drawRoundRect(r, s * 0.07f, s * 0.07f, fill);
        r.set(cx - s * 0.15f, cy + s * 0.17f,
                cx + s * 0.15f, cy + s * 0.33f);
        c.drawRoundRect(r, s * 0.07f, s * 0.07f, fill);
        c.restore();
    }

    private void drawNowPlaying(Canvas c, float cx, float cy, float s,
                                Paint fill, Path path, RectF r) {
        fill.setColor(Color.WHITE);
        path.reset();
        path.moveTo(cx - s * 0.25f, cy - s * 0.17f);
        path.lineTo(cx + s * 0.03f, cy);
        path.lineTo(cx - s * 0.25f, cy + s * 0.17f);
        path.close();
        c.drawPath(path, fill);
        for (int i = 0; i < 3; i++) {
            float bw = s * 0.055f;
            float h = s * (0.14f + i * 0.09f);
            float bx = cx + s * (0.08f + i * 0.095f);
            r.set(bx, cy - h * 0.5f, bx + bw, cy + h * 0.5f);
            c.drawRoundRect(r, bw * 0.5f, bw * 0.5f, fill);
        }
    }

    private void drawCalendar(Canvas c, float left, float top, float s,
                              float radius, Paint fill, RectF r, Path path) {
        // Clip to the squircle so the red header stays neatly inside.
        path.reset();
        r.set(left, top, left + s, top + s);
        path.addRoundRect(r, radius, radius, Path.Direction.CW);
        c.save();
        c.clipPath(path);
        fill.setColor(0xFFFF3B30);
        r.set(left, top, left + s, top + s * 0.28f);
        c.drawRect(r, fill);
        c.restore();

        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        Typeface calendarTf = initTypeface(true);
        if (calendarTf != null) tp.setTypeface(calendarTf);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setColor(Color.WHITE);
        tp.setTextSize(s * 0.135f);
        c.drawText(calendarWeekday, left + s * 0.5f,
                top + s * 0.205f, tp);
        tp.setColor(0xFF111111);
        tp.setTextSize(s * 0.45f);
        c.drawText(calendarDay, left + s * 0.5f,
                top + s * 0.77f, tp);
    }

    private static Typeface initTypeface(boolean bold) {
        try {
            return Typeface.create(Typeface.SANS_SERIF,
                    bold ? Typeface.BOLD : Typeface.NORMAL);
        } catch (Throwable ignored) {
            return bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        }
    }

    private void drawMessages(Canvas c, float cx, float cy, float s,
                              Paint fill, RectF r, Path path) {
        fill.setColor(Color.WHITE);
        r.set(cx - s * 0.27f, cy - s * 0.24f,
                cx + s * 0.27f, cy + s * 0.16f);
        c.drawRoundRect(r, s * 0.17f, s * 0.17f, fill);
        path.reset();
        path.moveTo(cx - s * 0.16f, cy + s * 0.12f);
        path.lineTo(cx - s * 0.20f, cy + s * 0.29f);
        path.lineTo(cx - s * 0.02f, cy + s * 0.15f);
        path.close();
        c.drawPath(path, fill);
    }

    private void drawPodcasts(Canvas c, float cx, float cy, float s,
                              Paint fill, Paint stroke, RectF r) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        c.drawCircle(cx, cy + s * 0.04f, s * 0.055f, fill);
        stroke.setStrokeWidth(s * 0.055f);
        c.drawCircle(cx, cy + s * 0.04f, s * 0.15f, stroke);
        c.drawCircle(cx, cy + s * 0.04f, s * 0.26f, stroke);
    }

    private void drawSettings(Canvas c, float cx, float cy, float s,
                              Paint fill, Paint stroke, RectF r) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(s * 0.085f);
        c.save();
        for (int i = 0; i < 8; i++) {
            c.drawLine(cx, cy - s * 0.24f, cx, cy - s * 0.35f, stroke);
            c.rotate(45f, cx, cy);
        }
        c.restore();
        c.drawCircle(cx, cy, s * 0.215f, stroke);
        stroke.setStrokeWidth(s * 0.05f);
        c.drawCircle(cx, cy, s * 0.085f, stroke);
    }

    private void drawWallpaper(Canvas c, float cx, float cy, float s,
                               Paint fill, Paint stroke, Path path, RectF r) {
        fill.setColor(Color.WHITE);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(s * 0.055f);
        r.set(cx - s * 0.27f, cy - s * 0.24f,
                cx + s * 0.27f, cy + s * 0.24f);
        c.drawRoundRect(r, s * 0.08f, s * 0.08f, stroke);
        c.drawCircle(cx + s * 0.11f, cy - s * 0.10f, s * 0.055f, fill);
        path.reset();
        path.moveTo(cx - s * 0.22f, cy + s * 0.18f);
        path.lineTo(cx - s * 0.04f, cy - s * 0.03f);
        path.lineTo(cx + s * 0.06f, cy + s * 0.06f);
        path.lineTo(cx + s * 0.15f, cy - s * 0.04f);
        path.lineTo(cx + s * 0.24f, cy + s * 0.18f);
        path.close();
        c.drawPath(path, fill);
    }

    private void drawExit(Canvas c, float cx, float cy, float s,
                          Paint fill, RectF r, Path path) {
        fill.setColor(Color.WHITE);
        // Compact car silhouette.
        r.set(cx - s * 0.25f, cy - s * 0.08f,
                cx + s * 0.25f, cy + s * 0.14f);
        c.drawRoundRect(r, s * 0.07f, s * 0.07f, fill);
        r.set(cx - s * 0.16f, cy - s * 0.22f,
                cx + s * 0.16f, cy - s * 0.04f);
        c.drawRoundRect(r, s * 0.07f, s * 0.07f, fill);
        c.drawCircle(cx - s * 0.16f, cy + s * 0.16f, s * 0.055f, fill);
        c.drawCircle(cx + s * 0.16f, cy + s * 0.16f, s * 0.055f, fill);
    }

    /** Reusable no-allocation vector helper for the 3x3 Dock Home grid glyph. */
    public static void drawHomeGrid(Canvas c, float cx, float cy, float size, Paint fill) {
        float step = size * 0.29f;
        float dot = size * 0.075f;
        for (int ix = -1; ix <= 1; ix++) {
            for (int iy = -1; iy <= 1; iy++) {
                c.drawCircle(cx + ix * step, cy + iy * step, dot, fill);
            }
        }
    }

    /** Reusable no-allocation vector helper for the split-screen dashboard glyph. */
    public static void drawHomeDashboard(Canvas c, float cx, float cy, float size,
                                         Paint fill, Paint stroke, RectF r) {
        float half = size * 0.5f;
        float gap = size * 0.10f;
        float radius = size * 0.12f;
        // Left tall panel, right two stacked panels.
        r.set(cx - half, cy - half,
                cx - gap * 0.5f, cy + half);
        c.drawRoundRect(r, radius, radius, fill);
        r.set(cx + gap * 0.5f, cy - half,
                cx + half, cy - gap * 0.5f);
        c.drawRoundRect(r, radius, radius, fill);
        r.set(cx + gap * 0.5f, cy + gap * 0.5f,
                cx + half, cy + half);
        c.drawRoundRect(r, radius, radius, fill);
    }
}
