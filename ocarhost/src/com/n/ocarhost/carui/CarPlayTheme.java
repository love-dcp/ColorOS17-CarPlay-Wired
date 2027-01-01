package com.n.ocarhost.carui;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;

/** Persistent theme, wallpaper and dock-side preferences for selfui. */
public final class CarPlayTheme {
    public static final int WALLPAPER_COUNT = 6;
    public static final String[] WALLPAPER_NAMES = {
            "hero", "blue", "lilac", "red", "brown", "black"
    };
    public static final String CONF_FILE =
            "/data/local/tmp/carplay/selfui_prefs.conf";

    public static final int APPEARANCE_AUTO = 0;
    public static final int APPEARANCE_DARK = 1;
    public static final int APPEARANCE_LIGHT = 2;

    public static final int ICON_STYLE_DEFAULT = 0;
    public static final int ICON_STYLE_DARK = 1;
    public static final int ICON_STYLE_CLEAR = 2;

    private static final float[] TEXT_SCALES = {1.0f, 1.10f, 1.20f, 1.35f};

    private static final String PREFS = "carplay_selfui_prefs";
    private static final String KEY_DARK = "dark_mode";
    private static final String KEY_APPEARANCE = "appearance_mode";
    private static final String KEY_WALLPAPER = "wallpaper_index";
    private static final String KEY_DOCK_RIGHT = "dock_on_right";
    private static final String KEY_ICON_STYLE = "icon_style";
    private static final String KEY_SHOW_ALBUM_ART = "show_album_art";
    private static final String KEY_SHOW_LYRICS = "show_lyrics";
    private static final String KEY_MESSAGE_BANNERS = "message_banners";
    private static final String KEY_AUTO_ANNOUNCE = "auto_announce_messages";
    private static final String KEY_DRIVING_FOCUS = "driving_focus";
    private static final String KEY_TEXT_SCALE_IDX = "text_scale_idx";
    private static final String KEY_BOLD_TEXT = "bold_text";
    private static final String KEY_SHOW_WIDGETS_PAGE = "show_widgets_page";

    private final SharedPreferences prefs;
    private final Context appContext;
    private int appearanceMode = APPEARANCE_AUTO;
    private int wallpaperIndex;
    private boolean dockOnRight;
    private int iconStyle = ICON_STYLE_DEFAULT;
    private boolean showAlbumArt = true;
    private boolean showLyrics = true;
    private boolean messageBanners = true;
    private boolean autoAnnounceMessages = false;
    private boolean drivingFocus = false;
    private int textScaleIdx = 0;
    private boolean boldText = false;
    private boolean showWidgetsPage = true;

    private Bitmap cachedWallpaper;
    private int cachedW;
    private int cachedH;
    private boolean cachedDark;
    private int cachedIndex;

    private Bitmap blurredWallpaper;
    private int blurredW;
    private int blurredH;
    private boolean blurredDark;
    private int blurredIndex = -1;

    public CarPlayTheme(Context context) {
        SharedPreferences p = null;
        Context app = null;
        try {
            app = context.getApplicationContext();
            if (app == null) app = context;
            p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            p = null;
        }
        appContext = app != null ? app : context;
        prefs = p;
        if (prefs != null) {
            appearanceMode = clampAppearance(
                    prefs.getInt(KEY_APPEARANCE, APPEARANCE_AUTO));
            wallpaperIndex = clampIndex(prefs.getInt(KEY_WALLPAPER, 0));
            dockOnRight = prefs.getBoolean(KEY_DOCK_RIGHT, false);
            iconStyle = clampIconStyle(
                    prefs.getInt(KEY_ICON_STYLE, ICON_STYLE_DEFAULT));
            showAlbumArt = prefs.getBoolean(KEY_SHOW_ALBUM_ART, true);
            showLyrics = prefs.getBoolean(KEY_SHOW_LYRICS, true);
            messageBanners = prefs.getBoolean(KEY_MESSAGE_BANNERS, true);
            autoAnnounceMessages = prefs.getBoolean(KEY_AUTO_ANNOUNCE, false);
            drivingFocus = prefs.getBoolean(KEY_DRIVING_FOCUS, false);
            textScaleIdx = clampTextScaleIdx(
                    prefs.getInt(KEY_TEXT_SCALE_IDX, 0));
            boldText = prefs.getBoolean(KEY_BOLD_TEXT, false);
            showWidgetsPage = prefs.getBoolean(KEY_SHOW_WIDGETS_PAGE, true);
        } else {
            appearanceMode = APPEARANCE_AUTO;
            wallpaperIndex = 0;
            dockOnRight = false;
            iconStyle = ICON_STYLE_DEFAULT;
            showAlbumArt = true;
            showLyrics = true;
            messageBanners = true;
            autoAnnounceMessages = false;
            drivingFocus = false;
            textScaleIdx = 0;
            boldText = false;
            showWidgetsPage = true;
        }
        reloadFromConf();
        writeConf();
    }

    private static int clampAppearance(int mode) {
        if (mode < APPEARANCE_AUTO || mode > APPEARANCE_LIGHT) {
            return APPEARANCE_AUTO;
        }
        return mode;
    }

    private static int clampIconStyle(int style) {
        if (style < ICON_STYLE_DEFAULT || style > ICON_STYLE_CLEAR) {
            return ICON_STYLE_DEFAULT;
        }
        return style;
    }

    private static int clampTextScaleIdx(int idx) {
        if (idx < 0 || idx >= TEXT_SCALES.length) return 0;
        return idx;
    }

    /** Re-reads the persisted selfui preferences directly from SharedPreferences. */
    public void reloadFromPrefs() {
        if (prefs == null) return;
        try {
            appearanceMode = clampAppearance(
                    prefs.getInt(KEY_APPEARANCE, appearanceMode));
            wallpaperIndex = clampIndex(prefs.getInt(KEY_WALLPAPER, wallpaperIndex));
            dockOnRight = prefs.getBoolean(KEY_DOCK_RIGHT, dockOnRight);
            iconStyle = clampIconStyle(prefs.getInt(KEY_ICON_STYLE, iconStyle));
            showAlbumArt = prefs.getBoolean(KEY_SHOW_ALBUM_ART, showAlbumArt);
            showLyrics = prefs.getBoolean(KEY_SHOW_LYRICS, showLyrics);
            messageBanners = prefs.getBoolean(KEY_MESSAGE_BANNERS, messageBanners);
            autoAnnounceMessages = prefs.getBoolean(KEY_AUTO_ANNOUNCE,
                    autoAnnounceMessages);
            drivingFocus = prefs.getBoolean(KEY_DRIVING_FOCUS, drivingFocus);
            textScaleIdx = clampTextScaleIdx(
                    prefs.getInt(KEY_TEXT_SCALE_IDX, textScaleIdx));
            boldText = prefs.getBoolean(KEY_BOLD_TEXT, boldText);
            showWidgetsPage = prefs.getBoolean(KEY_SHOW_WIDGETS_PAGE,
                    showWidgetsPage);
        } catch (Throwable ignored) {
        }
    }

    /** Reloads shared theme/dock flags written by CarUiActivity (cross-uid). */
    public void reloadFromConf() {
        BufferedReader br = null;
        try {
            File f = new File(CONF_FILE);
            if (!f.exists()) return;
            br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                boolean b = "1".equals(v) || "true".equalsIgnoreCase(v);
                if ("appearance_mode".equals(k)) {
                    try {
                        appearanceMode = clampAppearance(Integer.parseInt(v));
                    } catch (Throwable ignored) {
                    }
                } else if ("dock_right".equals(k)) {
                    dockOnRight = b;
                } else if ("icon_style".equals(k)) {
                    try {
                        iconStyle = clampIconStyle(Integer.parseInt(v));
                    } catch (Throwable ignored) {
                    }
                } else if ("show_album_art".equals(k)) {
                    showAlbumArt = b;
                } else if ("show_lyrics".equals(k)) {
                    showLyrics = b;
                } else if ("message_banners".equals(k)) {
                    messageBanners = b;
                } else if ("auto_announce_messages".equals(k)) {
                    autoAnnounceMessages = b;
                } else if ("driving_focus".equals(k)) {
                    drivingFocus = b;
                } else if ("text_scale_idx".equals(k)) {
                    try {
                        textScaleIdx = clampTextScaleIdx(Integer.parseInt(v));
                    } catch (Throwable ignored) {
                    }
                } else if ("bold_text".equals(k)) {
                    boldText = b;
                } else if ("show_widgets_page".equals(k)) {
                    showWidgetsPage = b;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Publishes the tiny cross-uid config file, world-readable. */
    public void writeConf() {
        FileOutputStream fos = null;
        try {
            File f = new File(CONF_FILE);
            File dir = f.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
                try {
                    dir.setExecutable(true, false);
                    dir.setReadable(true, false);
                } catch (Throwable ignored) {
                }
            }
            fos = new FileOutputStream(f);
            String s = "appearance_mode=" + appearanceMode + "\n"
                    + "dark=" + (isDarkMode() ? 1 : 0) + "\n"
                    + "dock_right=" + (dockOnRight ? 1 : 0) + "\n"
                    + "icon_style=" + iconStyle + "\n"
                    + "show_album_art=" + (showAlbumArt ? 1 : 0) + "\n"
                    + "show_lyrics=" + (showLyrics ? 1 : 0) + "\n"
                    + "message_banners=" + (messageBanners ? 1 : 0) + "\n"
                    + "auto_announce_messages=" + (autoAnnounceMessages ? 1 : 0) + "\n"
                    + "driving_focus=" + (drivingFocus ? 1 : 0) + "\n"
                    + "text_scale_idx=" + textScaleIdx + "\n"
                    + "bold_text=" + (boldText ? 1 : 0) + "\n"
                    + "show_widgets_page=" + (showWidgetsPage ? 1 : 0) + "\n";
            fos.write(s.getBytes("UTF-8"));
            fos.flush();
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            new File(CONF_FILE).setReadable(true, false);
        } catch (Throwable ignored) {
        }
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"chmod", "644", CONF_FILE});
            p.waitFor();
        } catch (Throwable ignored) {
        }
    }

    public int getAppearanceMode() {
        return appearanceMode;
    }

    public void setAppearanceMode(int mode) {
        int next = clampAppearance(mode);
        if (appearanceMode == next) return;
        appearanceMode = next;
        if (prefs != null) {
            prefs.edit().putInt(KEY_APPEARANCE, next)
                    .putBoolean(KEY_DARK, isDarkMode()).apply();
        }
        writeConf();
    }

    public boolean isDarkMode() {
        if (appearanceMode == APPEARANCE_DARK) return true;
        if (appearanceMode == APPEARANCE_LIGHT) return false;
        try {
            int uiMode = appContext.getResources().getConfiguration().uiMode;
            return (uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    public void setDarkMode(boolean dark) {
        setAppearanceMode(dark ? APPEARANCE_DARK : APPEARANCE_LIGHT);
    }

    public void toggleDarkMode() {
        setDarkMode(!isDarkMode());
    }

    public int getWallpaperIndex() {
        return wallpaperIndex;
    }

    public void setWallpaperIndex(int index) {
        int next = clampIndex(index);
        if (wallpaperIndex == next) return;
        wallpaperIndex = next;
        if (prefs != null) prefs.edit().putInt(KEY_WALLPAPER, next).apply();
    }

    public void cycleWallpaper() {
        setWallpaperIndex((wallpaperIndex + 1) % WALLPAPER_COUNT);
    }

    public boolean isDockOnRight() {
        return dockOnRight;
    }

    public void setDockOnRight(boolean right) {
        if (dockOnRight == right) return;
        dockOnRight = right;
        if (prefs != null) prefs.edit().putBoolean(KEY_DOCK_RIGHT, right).apply();
        writeConf();
    }

    public void toggleDockSide() {
        setDockOnRight(!dockOnRight);
    }

    public int getIconStyle() {
        return iconStyle;
    }

    public void setIconStyle(int style) {
        int next = clampIconStyle(style);
        if (iconStyle == next) return;
        iconStyle = next;
        if (prefs != null) prefs.edit().putInt(KEY_ICON_STYLE, next).apply();
        writeConf();
    }

    public boolean isShowAlbumArt() {
        return showAlbumArt;
    }

    public void setShowAlbumArt(boolean show) {
        if (showAlbumArt == show) return;
        showAlbumArt = show;
        if (prefs != null) prefs.edit().putBoolean(KEY_SHOW_ALBUM_ART, show).apply();
        writeConf();
    }

    public boolean isShowLyrics() {
        return showLyrics;
    }

    public void setShowLyrics(boolean show) {
        if (showLyrics == show) return;
        showLyrics = show;
        if (prefs != null) prefs.edit().putBoolean(KEY_SHOW_LYRICS, show).apply();
        writeConf();
    }

    public boolean isMessageBannersEnabled() {
        return messageBanners;
    }

    public void setMessageBannersEnabled(boolean enabled) {
        if (messageBanners == enabled) return;
        messageBanners = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_MESSAGE_BANNERS, enabled).apply();
        }
        writeConf();
    }

    public boolean isAutoAnnounceMessages() {
        return autoAnnounceMessages;
    }

    public void setAutoAnnounceMessages(boolean enabled) {
        if (autoAnnounceMessages == enabled) return;
        autoAnnounceMessages = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_ANNOUNCE, enabled).apply();
        }
        writeConf();
    }

    public boolean isDrivingFocus() {
        return drivingFocus;
    }

    public void setDrivingFocus(boolean enabled) {
        if (drivingFocus == enabled) return;
        drivingFocus = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DRIVING_FOCUS, enabled).apply();
        }
        writeConf();
    }

    public int getTextScaleIndex() {
        return textScaleIdx;
    }

    public void setTextScaleIndex(int idx) {
        int next = clampTextScaleIdx(idx);
        if (textScaleIdx == next) return;
        textScaleIdx = next;
        if (prefs != null) prefs.edit().putInt(KEY_TEXT_SCALE_IDX, next).apply();
        writeConf();
    }

    public float getTextScale() {
        return TEXT_SCALES[textScaleIdx];
    }

    public boolean isBoldText() {
        return boldText;
    }

    public void setBoldText(boolean bold) {
        if (boldText == bold) return;
        boldText = bold;
        if (prefs != null) prefs.edit().putBoolean(KEY_BOLD_TEXT, bold).apply();
        writeConf();
    }

    public boolean isShowWidgetsPage() {
        return showWidgetsPage;
    }

    public void setShowWidgetsPage(boolean show) {
        if (showWidgetsPage == show) return;
        showWidgetsPage = show;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SHOW_WIDGETS_PAGE, show).apply();
        }
        writeConf();
    }

    private static int clampIndex(int index) {
        if (index < 0) return 0;
        if (index >= WALLPAPER_COUNT) return WALLPAPER_COUNT - 1;
        return index;
    }

    public int dockBg() {
        return isDarkMode() ? 0xD814161A : 0xE0F2F2F7;
    }

    public int platterBg() {
        return isDarkMode() ? 0xDC1C1E22 : 0xE6FFFFFF;
    }

    public int platterSecondary() {
        return isDarkMode() ? 0xC8282B30 : 0xD8F2F2F7;
    }

    public int platterStroke() {
        return isDarkMode() ? 0x28FFFFFF : 0x18000000;
    }

    public int primaryText() {
        return isDarkMode() ? 0xFFFFFFFF : 0xFF111116;
    }

    public int secondaryText() {
        return isDarkMode() ? 0xB3EBEBF5 : 0xFF4A4A52;
    }

    public int accentBlue() {
        return isDarkMode() ? 0xFF0A84FF : 0xFF007AFF;
    }

    public int labelPillBg() {
        return 0x99000000;
    }

    public int labelPillText() {
        return 0xFFFFFFFF;
    }

    // ------------------------------------------------------------------
    // iOS 27 Liquid Glass tokens (carPlayPlatters.materialrecipe)
    // ------------------------------------------------------------------
    public int glassTintBg(boolean elevated) {
        if (isDarkMode()) return elevated ? 0xBD18181C : 0x9E1A1A1E;
        return elevated ? 0xC4F4F4F6 : 0xA6F2F2F4;
    }

    public int glassDockBg() {
        return isDarkMode() ? 0x3818181E : 0x4CF6F6FA;
    }

    public int glassRimTop() {
        return isDarkMode() ? 0x88FFFFFF : 0xE6FFFFFF;
    }

    public int glassRimMid() {
        return isDarkMode() ? 0x1AFFFFFF : 0x44FFFFFF;
    }

    public int glassRimBottom() {
        return isDarkMode() ? 0x4CFFFFFF : 0x99FFFFFF;
    }

    public int glassSheenTop() {
        return isDarkMode() ? 0x22FFFFFF : 0x4AFFFFFF;
    }

    public int glassPillBg() {
        return isDarkMode() ? 0x48FFFFFF : 0x66FFFFFF;
    }

    /** Returns the cached center-cropped wallpaper for the current viewport. */
    public synchronized Bitmap getWallpaper(int w, int h) {
        return ensureWallpaper(appContext, w, h);
    }

    /**
     * Pre-blurred frosted glass backdrop matching Apple's materialrecipe
     * blurRadius = 15 (3-pass box blur radius 5 on a 1/6 downscale).
     * Cached and invalidated whenever wallpaper or viewport changes.
     */
    public synchronized Bitmap getBlurredWallpaper(int w, int h) {
        if (w <= 0 || h <= 0) return null;
        Bitmap src = ensureWallpaper(appContext, w, h);
        if (src == null || src.isRecycled()) return null;
        if (blurredWallpaper != null && !blurredWallpaper.isRecycled()
                && blurredW == w && blurredH == h
                && blurredDark == isDarkMode() && blurredIndex == wallpaperIndex) {
            return blurredWallpaper;
        }
        Bitmap next = buildBlurredWallpaper(src, w, h);
        Bitmap old = blurredWallpaper;
        blurredWallpaper = next;
        blurredW = w;
        blurredH = h;
        blurredDark = isDarkMode();
        blurredIndex = wallpaperIndex;
        if (old != null && old != next && !old.isRecycled()) {
            old.recycle();
        }
        return blurredWallpaper;
    }

    private static Bitmap buildBlurredWallpaper(Bitmap src, int w, int h) {
        try {
            int sw = Math.max(32, w / 6);
            int sh = Math.max(32, h / 6);
            Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
            if (small == null) return null;
            int[] px = new int[sw * sh];
            int[] tmp = new int[sw * sh];
            small.getPixels(px, 0, sw, 0, 0, sw, sh);
            int radius = 5;
            for (int pass = 0; pass < 3; pass++) {
                boxBlurH(px, tmp, sw, sh, radius);
                boxBlurV(tmp, px, sw, sh, radius);
            }
            small.setPixels(px, 0, sw, 0, 0, sw, sh);
            Bitmap out = Bitmap.createScaledBitmap(small, w, h, true);
            if (small != out && !small.isRecycled()) small.recycle();
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void boxBlurH(int[] src, int[] dst, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int y = 0; y < h; y++) {
            int base = y * w;
            int a = 0;
            int rr = 0;
            int gg = 0;
            int bb = 0;
            for (int k = -r; k <= r; k++) {
                int x = k < 0 ? 0 : (k >= w ? w - 1 : k);
                int c = src[base + x];
                a += (c >>> 24) & 0xFF;
                rr += (c >>> 16) & 0xFF;
                gg += (c >>> 8) & 0xFF;
                bb += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                dst[base + x] = ((a / div) << 24) | ((rr / div) << 16)
                        | ((gg / div) << 8) | (bb / div);
                int xo = x - r;
                int xn = x + r + 1;
                if (xo < 0) xo = 0;
                if (xn >= w) xn = w - 1;
                int co = src[base + xo];
                int cn = src[base + xn];
                a += ((cn >>> 24) & 0xFF) - ((co >>> 24) & 0xFF);
                rr += ((cn >>> 16) & 0xFF) - ((co >>> 16) & 0xFF);
                gg += ((cn >>> 8) & 0xFF) - ((co >>> 8) & 0xFF);
                bb += (cn & 0xFF) - (co & 0xFF);
            }
        }
    }

    private static void boxBlurV(int[] src, int[] dst, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int x = 0; x < w; x++) {
            int a = 0;
            int rr = 0;
            int gg = 0;
            int bb = 0;
            for (int k = -r; k <= r; k++) {
                int y = k < 0 ? 0 : (k >= h ? h - 1 : k);
                int c = src[y * w + x];
                a += (c >>> 24) & 0xFF;
                rr += (c >>> 16) & 0xFF;
                gg += (c >>> 8) & 0xFF;
                bb += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = ((a / div) << 24) | ((rr / div) << 16)
                        | ((gg / div) << 8) | (bb / div);
                int yo = y - r;
                int yn = y + r + 1;
                if (yo < 0) yo = 0;
                if (yn >= h) yn = h - 1;
                int co = src[yo * w + x];
                int cn = src[yn * w + x];
                a += ((cn >>> 24) & 0xFF) - ((co >>> 24) & 0xFF);
                rr += ((cn >>> 16) & 0xFF) - ((co >>> 16) & 0xFF);
                gg += ((cn >>> 8) & 0xFF) - ((co >>> 8) & 0xFF);
                bb += (cn & 0xFF) - (co & 0xFF);
            }
        }
    }

    /** Returns the cached center-cropped wallpaper for the current viewport. */
    public synchronized Bitmap ensureWallpaper(Context context, int w, int h) {
        if (w <= 0 || h <= 0) return null;
        if (cachedWallpaper != null && !cachedWallpaper.isRecycled()
                && cachedW == w && cachedH == h
                && cachedDark == isDarkMode() && cachedIndex == wallpaperIndex) {
            return cachedWallpaper;
        }
        String path = "wallpapers/wp_" + WALLPAPER_NAMES[wallpaperIndex]
                + "_" + (isDarkMode() ? "dark" : "light") + ".jpg";
        Bitmap src = decodeAsset(context, path);
        Bitmap next = centerCrop(src, w, h);
        if (src != null && src != next && !src.isRecycled()) {
            src.recycle();
        }
        Bitmap old = cachedWallpaper;
        cachedWallpaper = next;
        cachedW = w;
        cachedH = h;
        cachedDark = isDarkMode();
        cachedIndex = wallpaperIndex;
        if (old != null && old != next && !old.isRecycled()) {
            old.recycle();
        }
        return cachedWallpaper;
    }

    /** Decodes one center-cropped square wallpaper thumbnail for settings. */
    public static Bitmap decodeWallpaperSwatch(Context context, int index, int sizePx,
                                               boolean dark) {
        if (sizePx <= 0) return null;
        int idx = clampIndex(index);
        String path = "wallpapers/wp_" + WALLPAPER_NAMES[idx]
                + "_" + (dark ? "dark" : "light") + ".jpg";
        Bitmap src = decodeAsset(context, path);
        if (src == null) return null;
        int sw = src.getWidth();
        int sh = src.getHeight();
        int side = Math.min(sw, sh);
        int x = (sw - side) / 2;
        int y = (sh - side) / 2;
        Bitmap out = null;
        try {
            Bitmap cropped = Bitmap.createBitmap(src, x, y, side, side);
            out = Bitmap.createScaledBitmap(cropped, sizePx, sizePx, true);
            if (cropped != src && cropped != out && !cropped.isRecycled()) {
                cropped.recycle();
            }
        } catch (Throwable t) {
            out = null;
        } finally {
            if (src != null && src != out && !src.isRecycled()) src.recycle();
        }
        return out;
    }

    public static Bitmap decodeAsset(Context context, String path) {
        InputStream in = null;
        try {
            in = context.getAssets().open(path);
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

    private static Bitmap centerCrop(Bitmap src, int w, int h) {
        if (src == null) return null;
        int sw = src.getWidth();
        int sh = src.getHeight();
        if (sw <= 0 || sh <= 0) return null;
        float targetAspect = (float) w / (float) h;
        float srcAspect = (float) sw / (float) sh;
        int cropW;
        int cropH;
        if (srcAspect > targetAspect) {
            cropH = sh;
            cropW = Math.round(sh * targetAspect);
        } else {
            cropW = sw;
            cropH = Math.round(sw / targetAspect);
        }
        cropW = Math.max(1, Math.min(sw, cropW));
        cropH = Math.max(1, Math.min(sh, cropH));
        int x = (sw - cropW) / 2;
        int y = (sh - cropH) / 2;
        Bitmap cropped = null;
        try {
            cropped = Bitmap.createBitmap(src, x, y, cropW, cropH);
            Bitmap scaled = Bitmap.createScaledBitmap(cropped, w, h, true);
            if (cropped != scaled && !cropped.isRecycled()) {
                cropped.recycle();
            }
            return scaled;
        } catch (Throwable t) {
            if (cropped != null && cropped != src && !cropped.isRecycled()) {
                cropped.recycle();
            }
            return null;
        }
    }

    public synchronized void recycle() {
        if (cachedWallpaper != null && !cachedWallpaper.isRecycled()) {
            cachedWallpaper.recycle();
        }
        cachedWallpaper = null;
        cachedW = 0;
        cachedH = 0;
        if (blurredWallpaper != null && !blurredWallpaper.isRecycled()) {
            blurredWallpaper.recycle();
        }
        blurredWallpaper = null;
        blurredW = 0;
        blurredH = 0;
        blurredIndex = -1;
    }
}
