package com.n.ocarhost;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/** Config helper for the three cast engines: OPPO Car+, Xiaomi CarWith and the self-drawn UI. */
public final class CastSourceConfig {
    public static final String SOURCE_OCAR = "ocar";
    public static final String SOURCE_CARWITH = "carwith";
    public static final String SOURCE_SELFUI = "selfui";
    public static final String CONF_PATH = "/data/local/tmp/carplay/cast_source.conf";

    private static final String PREFS = "carplay_prefs";
    private static final String KEY = "cast_source";
    private static final String PKG_OCAR = "com.oplus.ocar";
    private static final String PKG_CARWITH = "com.miui.carlink";

    private CastSourceConfig() {
    }

    public static boolean isInstalled(Context ctx, String source) {
        if (SOURCE_SELFUI.equals(source)) return true;
        if (ctx == null || source == null) return false;
        try {
            if (SOURCE_OCAR.equals(source)) {
                ctx.getPackageManager().getPackageInfo(PKG_OCAR, 0);
                return true;
            }
            if (SOURCE_CARWITH.equals(source)) {
                ctx.getPackageManager().getPackageInfo(PKG_CARWITH, 0);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isValid(String source) {
        return SOURCE_OCAR.equals(source)
                || SOURCE_CARWITH.equals(source)
                || SOURCE_SELFUI.equals(source);
    }

    public static String load(Context ctx) {
        String source = null;
        if (ctx != null) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                source = sp.getString(KEY, "");
            } catch (Throwable ignored) {
            }
        }
        if (!isValid(source)) source = readConf();
        if (!isValid(source)) {
            if (isInstalled(ctx, SOURCE_OCAR)) return SOURCE_OCAR;
            if (isInstalled(ctx, SOURCE_CARWITH)) return SOURCE_CARWITH;
            return SOURCE_SELFUI;
        }
        return source;
    }

    private static String readConf() {
        BufferedReader br = null;
        try {
            File f = new File(CONF_PATH);
            if (!f.exists() || !f.isFile()) return "";
            br = new BufferedReader(new FileReader(f));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq > 0 && "source".equals(line.substring(0, eq).trim())) {
                    return line.substring(eq + 1).trim();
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
        return "";
    }

    public static void save(Context ctx, final String source) {
        if (!isValid(source)) return;
        if (ctx != null) {
            try {
                SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                sp.edit().putString(KEY, source).apply();
            } catch (Throwable ignored) {
            }
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.root("mkdir -p /data/local/tmp/carplay && printf 'source=%s\\n' '"
                        + source + "' > " + CONF_PATH + " && chmod 644 " + CONF_PATH, 4000);
            }
        }, "cast-source-save");
        t.setDaemon(true);
        t.start();
    }

    public static String displayName(String source) {
        if (SOURCE_OCAR.equals(source)) return "OPPO Car+";
        if (SOURCE_CARWITH.equals(source)) return "小米 CarWith";
        return "自研界面";
    }

    public static String shortName(String source) {
        if (SOURCE_OCAR.equals(source)) return "Car+";
        if (SOURCE_CARWITH.equals(source)) return "CarWith";
        return "自研 UI";
    }

    public static String packageName(String source) {
        if (SOURCE_OCAR.equals(source)) return PKG_OCAR;
        if (SOURCE_CARWITH.equals(source)) return PKG_CARWITH;
        return "内置引擎";
    }

    public static int accentStart(String source) {
        if (SOURCE_OCAR.equals(source)) return 0xFF1FE0B6;
        if (SOURCE_CARWITH.equals(source)) return 0xFFFF9A3D;
        return 0xFFA77BFF;
    }

    public static int accentEnd(String source) {
        if (SOURCE_OCAR.equals(source)) return 0xFF1E6BFF;
        if (SOURCE_CARWITH.equals(source)) return 0xFFFF5252;
        return 0xFF4D7CFF;
    }
}
