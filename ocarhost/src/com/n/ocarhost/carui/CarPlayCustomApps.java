package com.n.ocarhost.carui;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Shared store for user-selected custom CarPlay screen apps. */
public final class CarPlayCustomApps {
    private static final String PREFS = "carplay_selfui_apps";
    private static final String KEY_CUSTOM_PKGS = "custom_pkgs";
    private static final String SELF_PKG = "com.n.ocarhost";

    private static final String[] BUILTIN_PKGS = {
            "com.autonavi.minimap",
            "btm.m.auraplayer",
            "btm.m.auraplayer.share",
            "com.tencent.qqmusic",
            "com.luna.music"
    };

    private static final String[] POPULAR_PKGS = {
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.netease.cloudmusic",
            "com.kugou.android",
            "com.ximalaya.ting.android",
            "com.baidu.BaiduMap",
            "com.ss.android.ugc.aweme",
            "tv.danmaku.bili",
            "com.tencent.qqlive",
            "com.dragon.read",
            "com.alibaba.android.rimet",
            "com.tencent.wework",
            "com.eg.android.AlipayGphone"
    };

    public interface ChangeListener {
        void onCustomAppsChanged();
    }

    private static volatile ChangeListener listener;

    public static void setChangeListener(ChangeListener l) {
        listener = l;
    }

    public static final class AppEntry {
        public final String pkg;
        public final String label;
        public boolean enabled;

        public AppEntry(String pkg, String label, boolean enabled) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = label == null ? "" : label;
            this.enabled = enabled;
        }
    }

    private CarPlayCustomApps() {
    }

    private static SharedPreferences prefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static List<String> getEnabledPackages(Context ctx) {
        ArrayList<String> out = new ArrayList<>();
        if (ctx == null) return out;
        try {
            String raw = prefs(ctx).getString(KEY_CUSTOM_PKGS, "");
            if (raw == null || raw.length() == 0) return out;
            LinkedHashSet<String> dedupe = new LinkedHashSet<>();
            String[] parts = raw.split(",");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i] == null ? "" : parts[i].trim();
                if (p.length() > 0) dedupe.add(p);
            }
            out.addAll(dedupe);
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static void setEnabledPackages(Context ctx, List<String> pkgs) {
        if (ctx == null) return;
        LinkedHashSet<String> dedupe = new LinkedHashSet<>();
        if (pkgs != null) {
            for (int i = 0; i < pkgs.size(); i++) {
                String p = pkgs.get(i) == null ? "" : pkgs.get(i).trim();
                if (p.length() > 0) dedupe.add(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : dedupe) {
            if (sb.length() > 0) sb.append(',');
            sb.append(p);
        }
        try {
            prefs(ctx).edit().putString(KEY_CUSTOM_PKGS, sb.toString()).apply();
        } catch (Throwable ignored) {
        }
        ChangeListener l = listener;
        if (l != null) l.onCustomAppsChanged();
    }

    public static boolean togglePackage(Context ctx, String pkg) {
        if (ctx == null || pkg == null) return false;
        String p = pkg.trim();
        if (p.length() == 0) return false;
        List<String> current = getEnabledPackages(ctx);
        boolean nowEnabled;
        if (current.contains(p)) {
            current.remove(p);
            nowEnabled = false;
        } else {
            current.add(p);
            nowEnabled = true;
        }
        setEnabledPackages(ctx, current);
        return nowEnabled;
    }

    public static List<AppEntry> queryLaunchableApps(Context ctx) {
        ArrayList<AppEntry> result = new ArrayList<>();
        if (ctx == null) return result;
        List<String> enabled = getEnabledPackages(ctx);
        try {
            PackageManager pm = ctx.getPackageManager();
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> infos = pm.queryIntentActivities(intent, 0);
            Set<String> skip = new HashSet<>();
            skip.add(SELF_PKG);
            for (int i = 0; i < BUILTIN_PKGS.length; i++) skip.add(BUILTIN_PKGS[i]);
            Set<String> enabledSet = new HashSet<>(enabled);
            Set<String> seen = new HashSet<>();
            if (infos != null) {
                for (int i = 0; i < infos.size(); i++) {
                    ResolveInfo ri = infos.get(i);
                    if (ri == null || ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg == null || pkg.length() == 0) continue;
                    if (skip.contains(pkg) || !seen.add(pkg)) continue;
                    String label = null;
                    try {
                        CharSequence cs = ri.loadLabel(pm);
                        if (cs != null) label = cs.toString().trim();
                    } catch (Throwable ignored) {
                    }
                    if (label == null || label.length() == 0) label = pkg;
                    result.add(new AppEntry(pkg, label, enabledSet.contains(pkg)));
                }
            }
        } catch (Throwable ignored) {
            return result;
        }

        final HashMap<String, Integer> enabledOrder = new HashMap<>();
        for (int i = 0; i < enabled.size(); i++) {
            enabledOrder.put(enabled.get(i), i);
        }
        final HashMap<String, Integer> popularOrder = new HashMap<>();
        for (int i = 0; i < POPULAR_PKGS.length; i++) {
            popularOrder.put(POPULAR_PKGS[i], i);
        }
        Collections.sort(result, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                Integer ai = enabledOrder.get(a.pkg);
                Integer bi = enabledOrder.get(b.pkg);
                int av = ai == null ? Integer.MAX_VALUE : ai;
                int bv = bi == null ? Integer.MAX_VALUE : bi;
                if (av != bv) return av < bv ? -1 : 1;
                Integer apObj = popularOrder.get(a.pkg);
                Integer bpObj = popularOrder.get(b.pkg);
                int ap = apObj == null ? Integer.MAX_VALUE : apObj;
                int bp = bpObj == null ? Integer.MAX_VALUE : bpObj;
                if (ap != bp) return ap < bp ? -1 : 1;
                int cmp = a.label.compareToIgnoreCase(b.label);
                if (cmp != 0) return cmp;
                return a.pkg.compareTo(b.pkg);
            }
        });
        return result;
    }
}
