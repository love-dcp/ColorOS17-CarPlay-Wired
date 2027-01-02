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
    private static final String KEY_HIDDEN_BUILTINS = "hidden_builtins";
    private static final String KEY_APP_ORDER = "app_order";
    public static final String PREFIX_BUILTIN = "builtin:";
    public static final String PREFIX_PKG = "pkg:";
    private static final String SELF_PKG = "com.n.ocarhost";

    private static final String[] BUILTIN_PKGS = {
            "com.autonavi.minimap",
            "btm.m.auraplayer",
            "btm.m.auraplayer.share",
            "com.heytap.music",
            "com.miui.player",
            "com.tencent.qqmusic",
            "com.tencent.qqmusiccar",
            "com.luna.music",
            "com.baidu.BaiduMap",
            "com.baidu.naviauto",
            "com.baidu.mapauto",
            "com.tencent.map",
            "com.netease.cloudmusic",
            "com.netease.cloudmusic.iot",
            "com.kugou.android",
            "com.kugou.android.lite",
            "com.kugou.android.auto",
            "cn.kuwo.player",
            "cn.kuwo.kwmusiccar",
            "cn.kuwo.kwmusichd",
            "cmccwm.mobilemusic",
            "com.ximalaya.ting.android",
            "com.coloros.weather2",
            "com.miui.weather2",
            "com.heytap.weather",
            "com.samsung.android.weather",
            "com.google.android.apps.weather",
            "com.shinyv.cnr",
            "com.xs.fm",
            "com.xs.fm.lite",
            "io.dushu.fandengreader",
            "com.miui.fm",
            "fm.qingting.qtradio",
            "com.ifeng.fhdt",
            "com.tencent.wemeet.app",
            "com.ss.android.lark",
            "com.alibaba.android.rimet",
            "us.zoom.videomeetings",
            "com.xiaomi.smarthome"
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
            "com.eg.android.AlipayGphone",
            "com.ss.android.lark",
            "com.tencent.wemeet.app",
            "us.zoom.videomeetings",
            "com.baidu.carlife.oppo",
            "com.qiyi.video",
            "com.youku.phone",
            "com.smile.gifmaker",
            "com.hunantv.imgo.activity",
            "fm.qingting.qtradio",
            "com.ifeng.fhdt",
            "com.maxmpz.audioplayer",
            "com.sina.weibo",
            // Video / Live
            "tv.danmaku.bilibilihd",
            "com.qiyi.video.lite",
            "com.ss.android.ugc.aweme.lite",
            "com.ss.android.ugc.live",
            "com.ss.android.yumme.video",
            "com.kuaishou.nebula",
            "com.cmcc.cmvideo",
            "com.ss.android.article.video",
            "com.cctv.yangshipin.app.androidp",
            "com.baidu.haokan",
            "com.sohu.sohuvideo",
            "com.duowan.kiwi",
            "air.tv.douyu.android",
            // News / Audio / Reading
            "com.ss.android.article.news",
            "com.tencent.news",
            "com.zhihu.android",
            "com.sohu.newsclient",
            "com.leting",
            "com.tingtingfm.app",
            "com.sinyee.babybus.story",
            "com.sinyee.babybus.recommendapp",
            "com.baidu.netdisk",
            "cn.xuexi.android",
            // Life / Travel / Kids
            "com.xingin.xhs",
            "com.dianping.v1",
            "com.sankuai.meituan",
            "com.meituan.phoenix",
            "com.taobao.trip",
            "com.tongcheng.android",
            "com.xtc.watch"
    };

    public interface ChangeListener {
        void onCustomAppsChanged();
    }

    private static volatile ChangeListener listener;

    public static void setChangeListener(ChangeListener l) {
        listener = l;
    }

    public static final class BuiltinDef {
        public final String id;
        public final String label;
        public final String pkg;
        public final boolean canHide;
        public final boolean requireInstalled;
        public final String[] altPkgs;

        public BuiltinDef(String id, String label, String pkg, boolean canHide) {
            this(id, label, pkg, canHide, false, null);
        }

        public BuiltinDef(String id, String label, String pkg, boolean canHide,
                          boolean requireInstalled, String[] altPkgs) {
            this.id = id == null ? "" : id;
            this.label = label == null ? "" : label;
            this.pkg = pkg == null ? "" : pkg;
            this.canHide = canHide;
            this.requireInstalled = requireInstalled;
            this.altPkgs = altPkgs == null ? new String[0] : altPkgs;
        }
    }

    public static final BuiltinDef[] BUILTINS = {
            new BuiltinDef("amap", "高德地图", "com.autonavi.minimap", true,
                    false, new String[]{"com.autonavi.minimap", "com.autonavi.amapauto"}),
            new BuiltinDef("baidumap", "百度地图", "com.baidu.BaiduMap", true,
                    true, new String[]{"com.baidu.BaiduMap", "com.baidu.naviauto", "com.baidu.mapauto"}),
            new BuiltinDef("tencentmap", "腾讯地图", "com.tencent.map", true,
                    true, new String[]{"com.tencent.map", "com.tencent.wecarnavi"}),
            new BuiltinDef("auraplay", "AuraPlay", "btm.m.auraplayer", true,
                    false, new String[]{"btm.m.auraplayer", "btm.m.auraplayer.share"}),
            new BuiltinDef("music", "音乐", "com.heytap.music", true,
                    false, new String[]{"com.heytap.music", "com.miui.player"}),
            new BuiltinDef("qqmusic", "QQ音乐", "com.tencent.qqmusic", true,
                    true, new String[]{"com.tencent.qqmusic", "com.tencent.qqmusiccar", "com.tencent.qqmusicpad"}),
            new BuiltinDef("qishui", "汽水音乐", "com.luna.music", true,
                    true, new String[]{"com.luna.music"}),
            new BuiltinDef("netease", "网易云音乐", "com.netease.cloudmusic", true,
                    true, new String[]{"com.netease.cloudmusic", "com.netease.cloudmusic.iot"}),
            new BuiltinDef("kugou", "酷狗音乐", "com.kugou.android", true,
                    true, new String[]{"com.kugou.android", "com.kugou.android.lite", "com.kugou.android.auto"}),
            new BuiltinDef("kuwo", "酷我音乐", "cn.kuwo.player", true,
                    true, new String[]{"cn.kuwo.player", "cn.kuwo.kwmusiccar", "cn.kuwo.kwmusichd"}),
            new BuiltinDef("migu", "咪咕音乐", "cmccwm.mobilemusic", true,
                    true, new String[]{"cmccwm.mobilemusic"}),
            new BuiltinDef("ximalaya", "喜马拉雅", "com.ximalaya.ting.android", true,
                    true, new String[]{"com.ximalaya.ting.android", "com.ximalaya.ting.lite"}),
            new BuiltinDef("yunting", "云听", "com.shinyv.cnr", true,
                    true, new String[]{"com.shinyv.cnr"}),
            new BuiltinDef("fanqiefm", "番茄畅听", "com.xs.fm", true,
                    true, new String[]{"com.xs.fm", "com.xs.fm.lite"}),
            new BuiltinDef("fanshu", "帆书", "io.dushu.fandengreader", true,
                    true, new String[]{"io.dushu.fandengreader"}),
            new BuiltinDef("qingting", "蜻蜓FM", "com.miui.fm", true,
                    true, new String[]{"com.miui.fm", "fm.qingting.qtradio"}),
            new BuiltinDef("ifengfm", "凤凰FM", "com.ifeng.fhdt", true,
                    true, new String[]{"com.ifeng.fhdt"}),
            new BuiltinDef("wemeet", "腾讯会议", "com.tencent.wemeet.app", true,
                    true, new String[]{"com.tencent.wemeet.app"}),
            new BuiltinDef("feishu", "飞书", "com.ss.android.lark", true,
                    true, new String[]{"com.ss.android.lark"}),
            new BuiltinDef("dingtalk", "钉钉", "com.alibaba.android.rimet", true,
                    true, new String[]{"com.alibaba.android.rimet"}),
            new BuiltinDef("zoom", "Zoom", "us.zoom.videomeetings", true,
                    true, new String[]{"us.zoom.videomeetings"}),
            new BuiltinDef("smarthome", "米家", "com.xiaomi.smarthome", true,
                    true, new String[]{"com.xiaomi.smarthome"}),
            new BuiltinDef("weather", "天气", "com.coloros.weather2", true,
                    false, new String[]{"com.coloros.weather2", "com.miui.weather2",
                    "com.heytap.weather", "com.samsung.android.weather",
                    "com.google.android.apps.weather"}),
            new BuiltinDef("phone", "电话", "", true),
            new BuiltinDef("messages", "信息", "", true),
            new BuiltinDef("calendar", "日历", "", true),
            new BuiltinDef("settings", "设置", "", false),
            new BuiltinDef("oem", "返回原车", "", true),
            new BuiltinDef("podcasts", "播客", "", true),
            new BuiltinDef("audiobooks", "有声书", "", true),
            new BuiltinDef("wallpaper", "壁纸切换", "", true)
    };

    public static boolean isBuiltinInstalled(Context ctx, BuiltinDef def) {
        if (ctx == null || def == null) return false;
        PackageManager pm;
        try {
            pm = ctx.getPackageManager();
        } catch (Throwable ignored) {
            return false;
        }
        if (pm == null) return false;
        if (isPackageInstalled(pm, def.pkg)) return true;
        if (def.altPkgs != null) {
            for (int i = 0; i < def.altPkgs.length; i++) {
                if (isPackageInstalled(pm, def.altPkgs[i])) return true;
            }
        }
        return false;
    }

    private static boolean isPackageInstalled(PackageManager pm, String pkg) {
        if (pm == null || pkg == null || pkg.length() == 0) return false;
        try {
            return pm.getPackageInfo(pkg, 0) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static BuiltinDef findBuiltin(String id) {
        if (id == null) return null;
        for (int i = 0; i < BUILTINS.length; i++) {
            if (id.equals(BUILTINS[i].id)) return BUILTINS[i];
        }
        return null;
    }

    public static String builtinKey(String id) {
        return PREFIX_BUILTIN + (id == null ? "" : id);
    }

    public static String pkgKey(String pkg) {
        return PREFIX_PKG + (pkg == null ? "" : pkg);
    }

    public static final class AppEntry {
        public final String pkg;
        public final String label;
        public boolean enabled;
        public final boolean isBuiltin;
        public final String builtinId;
        public final boolean canHide;

        public AppEntry(String pkg, String label, boolean enabled) {
            this(pkg, label, enabled, false, "", true);
        }

        public AppEntry(String pkg, String label, boolean enabled,
                        boolean isBuiltin, String builtinId, boolean canHide) {
            this.pkg = pkg == null ? "" : pkg;
            this.label = label == null ? "" : label;
            this.enabled = enabled;
            this.isBuiltin = isBuiltin;
            this.builtinId = builtinId == null ? "" : builtinId;
            this.canHide = canHide;
        }

        public String unifiedKey() {
            return isBuiltin ? builtinKey(builtinId) : pkgKey(pkg);
        }
    }

    private CarPlayCustomApps() {
    }

    private static SharedPreferences prefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void notifyChanged() {
        ChangeListener l = listener;
        if (l != null) l.onCustomAppsChanged();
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
        notifyChanged();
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

    public static Set<String> getHiddenBuiltins(Context ctx) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (ctx == null) return out;
        try {
            String raw = prefs(ctx).getString(KEY_HIDDEN_BUILTINS, "");
            if (raw == null || raw.length() == 0) return out;
            String[] parts = raw.split(",");
            for (int i = 0; i < parts.length; i++) {
                String id = parts[i] == null ? "" : parts[i].trim();
                if (id.length() > 0 && !"settings".equals(id)) out.add(id);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static boolean isBuiltinHidden(Context ctx, String id) {
        if ("settings".equals(id)) return false;
        if (id == null || id.length() == 0) return false;
        return getHiddenBuiltins(ctx).contains(id);
    }

    public static boolean setBuiltinHidden(Context ctx, String id, boolean hidden) {
        if (ctx == null || id == null) return false;
        String clean = id.trim();
        if (clean.length() == 0 || "settings".equals(clean)) return false;
        if (findBuiltin(clean) == null) return false;
        LinkedHashSet<String> next = new LinkedHashSet<>(getHiddenBuiltins(ctx));
        if (hidden) next.add(clean);
        else next.remove(clean);
        StringBuilder sb = new StringBuilder();
        for (String s : next) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        try {
            prefs(ctx).edit().putString(KEY_HIDDEN_BUILTINS, sb.toString()).apply();
        } catch (Throwable ignored) {
        }
        notifyChanged();
        return true;
    }

    public static boolean toggleBuiltinVisible(Context ctx, String id) {
        if (ctx == null || id == null) return false;
        if ("settings".equals(id)) return true;
        boolean wasHidden = isBuiltinHidden(ctx, id);
        boolean newHidden = !wasHidden;
        setBuiltinHidden(ctx, id, newHidden);
        return !newHidden;
    }

    public static List<String> getAppOrder(Context ctx) {
        ArrayList<String> out = new ArrayList<>();
        if (ctx == null) return out;
        try {
            String raw = prefs(ctx).getString(KEY_APP_ORDER, "");
            if (raw == null || raw.length() == 0) return out;
            LinkedHashSet<String> dedupe = new LinkedHashSet<>();
            String[] parts = raw.split(",");
            for (int i = 0; i < parts.length; i++) {
                String key = parts[i] == null ? "" : parts[i].trim();
                if (key.length() > 0) dedupe.add(key);
            }
            out.addAll(dedupe);
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static void setAppOrder(Context ctx, List<String> order) {
        if (ctx == null) return;
        LinkedHashSet<String> dedupe = new LinkedHashSet<>();
        if (order != null) {
            for (int i = 0; i < order.size(); i++) {
                String key = order.get(i) == null ? "" : order.get(i).trim();
                if (key.length() > 0) dedupe.add(key);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String key : dedupe) {
            if (sb.length() > 0) sb.append(',');
            sb.append(key);
        }
        try {
            prefs(ctx).edit().putString(KEY_APP_ORDER, sb.toString()).apply();
        } catch (Throwable ignored) {
        }
        notifyChanged();
    }

    public static List<String> buildEffectiveVisibleKeys(Context ctx) {
        ArrayList<String> out = new ArrayList<>();
        if (ctx == null) return out;
        Set<String> enabled = new HashSet<>(getEnabledPackages(ctx));
        Set<String> hidden = getHiddenBuiltins(ctx);
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        List<String> saved = getAppOrder(ctx);
        for (int i = 0; i < saved.size(); i++) {
            String key = saved.get(i);
            if (key == null) continue;
            if (key.startsWith(PREFIX_BUILTIN)) {
                String id = key.substring(PREFIX_BUILTIN.length());
                BuiltinDef def = findBuiltin(id);
                boolean isHidden = !"settings".equals(id) && hidden.contains(id);
                boolean installedOk = def != null
                        && (!def.requireInstalled || isBuiltinInstalled(ctx, def));
                if (def != null && installedOk && !isHidden) ordered.add(builtinKey(id));
            } else if (key.startsWith(PREFIX_PKG)) {
                String pkg = key.substring(PREFIX_PKG.length());
                if (pkg.length() > 0 && enabled.contains(pkg)) {
                    ordered.add(pkgKey(pkg));
                }
            }
        }
        for (int i = 0; i < BUILTINS.length; i++) {
            BuiltinDef def = BUILTINS[i];
            boolean isHidden = !"settings".equals(def.id) && hidden.contains(def.id);
            if (def.requireInstalled && !isBuiltinInstalled(ctx, def)) continue;
            if (!isHidden) ordered.add(builtinKey(def.id));
        }
        List<String> pkgs = getEnabledPackages(ctx);
        for (int i = 0; i < pkgs.size(); i++) {
            String pkg = pkgs.get(i);
            if (pkg != null && pkg.length() > 0) ordered.add(pkgKey(pkg));
        }
        out.addAll(ordered);
        return out;
    }

    public static boolean moveVisibleKey(Context ctx, String key, int delta) {
        if (ctx == null || key == null) return false;
        List<String> visible = buildEffectiveVisibleKeys(ctx);
        int idx = visible.indexOf(key);
        int target = idx + delta;
        if (idx < 0 || target < 0 || target >= visible.size()) return false;
        visible.remove(idx);
        visible.add(target, key);
        setAppOrder(ctx, visible);
        return true;
    }

    public static void resetLayout(Context ctx) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit()
                    .remove(KEY_HIDDEN_BUILTINS)
                    .remove(KEY_APP_ORDER)
                    .apply();
        } catch (Throwable ignored) {
        }
        notifyChanged();
    }

    public static List<AppEntry> queryManagerApps(Context ctx) {
        ArrayList<AppEntry> result = new ArrayList<>();
        if (ctx == null) return result;
        List<AppEntry> launchable = queryLaunchableApps(ctx);
        HashMap<String, AppEntry> launchMap = new HashMap<>();
        for (int i = 0; i < launchable.size(); i++) {
            AppEntry e = launchable.get(i);
            if (!launchMap.containsKey(e.pkg)) launchMap.put(e.pkg, e);
        }
        List<String> visible = buildEffectiveVisibleKeys(ctx);
        Set<String> addedPkgs = new HashSet<>();
        for (int i = 0; i < visible.size(); i++) {
            String key = visible.get(i);
            if (key == null) continue;
            if (key.startsWith(PREFIX_BUILTIN)) {
                String id = key.substring(PREFIX_BUILTIN.length());
                BuiltinDef def = findBuiltin(id);
                if (def == null) continue;
                if (def.requireInstalled && !isBuiltinInstalled(ctx, def)) continue;
                addBuiltinPkgs(addedPkgs, def);
                result.add(new AppEntry(def.pkg, def.label, true, true, def.id, def.canHide));
            } else if (key.startsWith(PREFIX_PKG)) {
                String pkg = key.substring(PREFIX_PKG.length());
                if (pkg.length() == 0 || !addedPkgs.add(pkg)) continue;
                AppEntry found = launchMap.get(pkg);
                String label = found != null ? found.label : loadPackageLabel(ctx, pkg);
                result.add(new AppEntry(pkg, label, true, false, "", true));
            }
        }
        Set<String> hidden = getHiddenBuiltins(ctx);
        for (int i = 0; i < BUILTINS.length; i++) {
            BuiltinDef def = BUILTINS[i];
            if ("settings".equals(def.id)) continue;
            if (def.requireInstalled && !isBuiltinInstalled(ctx, def)) continue;
            if (hidden.contains(def.id)) {
                addBuiltinPkgs(addedPkgs, def);
                result.add(new AppEntry(def.pkg, def.label, false, true, def.id, def.canHide));
            }
        }
        for (int i = 0; i < launchable.size(); i++) {
            AppEntry e = launchable.get(i);
            if (e.enabled) continue;
            if (!addedPkgs.add(e.pkg)) continue;
            result.add(new AppEntry(e.pkg, e.label, false, false, "", true));
        }
        return result;
    }

    private static void addBuiltinPkgs(Set<String> addedPkgs, BuiltinDef def) {
        if (addedPkgs == null || def == null) return;
        if (def.pkg != null && def.pkg.length() > 0) addedPkgs.add(def.pkg);
        if (def.altPkgs != null) {
            for (int i = 0; i < def.altPkgs.length; i++) {
                if (def.altPkgs[i] != null && def.altPkgs[i].length() > 0) {
                    addedPkgs.add(def.altPkgs[i]);
                }
            }
        }
    }

    private static String loadPackageLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            if (cs != null) {
                String label = cs.toString().trim();
                if (label.length() > 0) return label;
            }
        } catch (Throwable ignored) {
        }
        return pkg == null ? "" : pkg;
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
