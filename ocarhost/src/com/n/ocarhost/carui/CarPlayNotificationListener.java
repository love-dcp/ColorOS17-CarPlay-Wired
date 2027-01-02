package com.n.ocarhost.carui;

import android.app.Notification;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** Standard listener enabling MediaSessionManager.getActiveSessions() for CarPlay Now Playing & Queue. */
public class CarPlayNotificationListener extends NotificationListenerService {
    public interface MessageListener {
        void onMessageNotification(String pkg, String appLabel, String sender, String text);
    }

    public interface LiveActivityListener {
        void onLiveActivityChanged(LiveActivityState state);
    }

    /** Immutable snapshot of the currently active iOS-style Live Activity. */
    public static final class LiveActivityState {
        public final String pkg;
        public final String appLabel;
        public final String category; // "nav", "timer", "delivery", "ride"
        public final String title;
        public final String subtitle;
        public final int accentColor;
        public final long updatedAtMs;

        public LiveActivityState(String pkg, String appLabel, String category,
                                 String title, String subtitle, int accentColor,
                                 long updatedAtMs) {
            this.pkg = pkg;
            this.appLabel = appLabel;
            this.category = category;
            this.title = title;
            this.subtitle = subtitle;
            this.accentColor = accentColor;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static volatile MessageListener messageListener;
    private static volatile LiveActivityListener liveActivityListener;
    private static volatile LiveActivityState activeLiveActivity;
    private static volatile String liveTickerLyric = "";
    private static volatile String liveTickerPkg = "";
    private static String lastKey = "";
    private static long lastPostMs = 0L;

    private static final int COLOR_NAV = 0xFF0A84FF;
    private static final int COLOR_TIMER = 0xFFFF9500;
    private static final int COLOR_DELIVERY = 0xFF34C759;
    private static final int COLOR_RIDE = 0xFF5AC8FA;

    private static final String[] DELIVERY_KEYWORDS = {
            "配送", "送达", "骑手", "司机", "距您", "到达", "取餐"
    };

    private static final String[] LYRIC_TICKER_PKGS = {
            "com.tencent.qqmusic",
            "com.netease.cloudmusic",
            "com.luna.music",
            "btm.m.auraplayer",
            "com.kugou.android",
            "cn.kuwo.player",
            "cmccwm.mobilemusic",
            "com.kugou.android.lite",
            "com.kugou.android.auto",
            "com.tencent.qqmusiccar",
            "cn.kuwo.kwmusiccar",
            "cn.kuwo.kwmusichd",
            "com.netease.cloudmusic.iot",
            "com.apple.android.music",
            "com.salt.music",
            "com.maxmpz.audioplayer",
            "cn.wenyu.bodian",
            "com.tencent.qqmusicpad",
            "com.shinyv.cnr",
            "com.xs.fm",
            "com.miui.fm",
            "com.ifeng.fhdt",
            "com.netease.cloudmusic.lite"
    };

    private static final String[] MESSAGE_PKGS = {
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.tencent.tim",
            "com.tencent.qqlite",
            "com.tencent.mobileqqi",
            "com.android.mms",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.tencent.wework",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
            "com.tencent.wemeet.app",
            "us.zoom.videomeetings",
            "com.teamtalk.im",
            "com.xtc.watch",
            "com.xiaomi.smarthome"
    };

    private static final String[] TIMER_PKGS = {
            "com.coloros.alarmclock",
            "com.oplus.alarmclock",
            "com.oneplus.deskclock",
            "com.android.deskclock",
            "com.google.android.deskclock",
            "com.android.clock"
    };

    private static final String[] TIMER_KEYWORDS = {
            "计时", "倒计时", "秒表", "Timer", "Stopwatch", ":"
    };

    private static final String[] DELIVERY_PKGS = {
            "com.sankuai.meituan",
            "com.meituan.phoenix",
            "me.ele",
            "com.sdu.didi.psnger",
            "com.jingdong.app.mall"
    };

    public static String getLiveTickerLyric(String pkg) {
        String lyric = liveTickerLyric;
        if (lyric == null || lyric.length() == 0) return "";
        String owner = liveTickerPkg;
        if (pkg == null || pkg.length() == 0 || pkg.equals(owner)) return lyric;
        return "";
    }

    private static boolean isLyricTickerPackage(String pkg) {
        if (pkg == null) return false;
        for (int i = 0; i < LYRIC_TICKER_PKGS.length; i++) {
            if (LYRIC_TICKER_PKGS[i].equals(pkg)) return true;
        }
        return false;
    }

    public static boolean isMessagePackage(String pkg) {
        if (pkg == null) return false;
        for (int i = 0; i < MESSAGE_PKGS.length; i++) {
            if (MESSAGE_PKGS[i].equals(pkg)) return true;
        }
        return false;
    }

    public static String appLabelForPackage(String pkg) {
        if (pkg == null) return null;
        if ("com.tencent.mm".equals(pkg)) return "微信";
        if ("com.tencent.mobileqq".equals(pkg)) return "QQ";
        if ("com.tencent.tim".equals(pkg)) return "TIM";
        if ("com.tencent.qqlite".equals(pkg)) return "QQ轻聊版";
        if ("com.tencent.mobileqqi".equals(pkg)) return "QQ";
        if ("com.xtc.watch".equals(pkg)) return "小天才";
        if ("com.xiaomi.smarthome".equals(pkg)) return "米家";
        if ("com.android.mms".equals(pkg)
                || "com.google.android.apps.messaging".equals(pkg)
                || "com.samsung.android.messaging".equals(pkg)) return "信息";
        if ("com.tencent.wework".equals(pkg)) return "企业微信";
        if ("com.alibaba.android.rimet".equals(pkg)) return "钉钉";
        if ("com.ss.android.lark".equals(pkg)) return "飞书";
        if ("com.tencent.wemeet.app".equals(pkg)) return "腾讯会议";
        if ("us.zoom.videomeetings".equals(pkg)) return "Zoom";
        if ("com.teamtalk.im".equals(pkg)) return "TeamTalk";
        return null;
    }

    public static void setMessageListener(MessageListener l) {
        messageListener = l;
    }

    public static void setLiveActivityListener(LiveActivityListener l) {
        liveActivityListener = l;
    }

    public static LiveActivityState getActiveLiveActivity() {
        return activeLiveActivity;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return;
            for (int i = 0; i < active.length; i++) {
                final StatusBarNotification sbn = active[i];
                if (sbn == null) continue;
                try {
                    Notification notification = sbn.getNotification();
                    if (notification == null) continue;
                    if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                    handleLiveActivity(sbn, notification, sbn.getPackageName());
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        Notification notification = sbn.getNotification();
        if (notification == null) return;

        String pkg = sbn.getPackageName();
        if (isLyricTickerPackage(pkg)) {
            CharSequence ticker = notification.tickerText;
            if (ticker != null && ticker.length() > 0) {
                liveTickerLyric = ticker.toString();
                liveTickerPkg = pkg;
            }
        }
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        handleLiveActivity(sbn, notification, pkg);

        if (sbn.isOngoing()) return;

        String appLabel = appLabelForPackage(pkg);
        if (appLabel == null) return;

        Bundle extras = notification.extras;
        if (extras == null) return;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        String title = titleCs == null ? "" : titleCs.toString();
        String text = textCs == null ? "" : textCs.toString();
        if (title.trim().length() == 0 && text.trim().length() == 0) return;

        String key = pkg + "|" + title + "|" + text;
        long now = SystemClock.uptimeMillis();
        if (key.equals(lastKey) && now - lastPostMs < 3000L) return;
        lastKey = key;
        lastPostMs = now;

        MessageListener l = messageListener;
        if (l != null) {
            l.onMessageNotification(pkg, appLabel, title, text);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        LiveActivityState current = activeLiveActivity;
        if (current == null || sbn == null) return;
        if (current.pkg != null && current.pkg.equals(sbn.getPackageName())) {
            activeLiveActivity = null;
            LiveActivityListener l = liveActivityListener;
            if (l != null) {
                l.onLiveActivityChanged(null);
            }
        }
    }

    private static void handleLiveActivity(StatusBarNotification sbn,
                                           Notification notification,
                                           String pkg) {
        if (pkg == null || pkg.length() == 0) return;
        Notification n = notification;
        Bundle extras = n != null ? n.extras : null;
        String title = "";
        String text = "";
        String bigText = "";
        String subText = "";
        if (extras != null) {
            CharSequence t = extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence x = extras.getCharSequence(Notification.EXTRA_TEXT);
            CharSequence b = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            CharSequence s = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
            if (t != null) title = t.toString();
            if (x != null) text = x.toString();
            if (b != null) bigText = b.toString();
            if (s != null) subText = s.toString();
        }
        boolean showChronometer = extras != null
                && extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false);
        boolean liveFlag = sbn.isOngoing()
                || (n != null && (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0)
                || (n != null && (n.flags & Notification.FLAG_NO_CLEAR) != 0)
                || showChronometer;
        String trimmedTitle = title.trim();
        String trimmedText = text.trim();
        if (trimmedText.length() == 0 && bigText.trim().length() > 0) {
            trimmedText = bigText.trim();
        }
        if (trimmedText.length() == 0 && subText.trim().length() > 0) {
            trimmedText = subText.trim();
        }

        String appLabel = null;
        String category = null;
        int accentColor = 0;
        String stateTitle = trimmedTitle;
        String stateSubtitle = trimmedText;

        if ("com.autonavi.minimap".equals(pkg)
                || "com.autonavi.amapauto".equals(pkg)) {
            appLabel = "高德导航";
            category = "nav";
            accentColor = COLOR_NAV;
        } else if ("com.baidu.BaiduMap".equals(pkg)) {
            appLabel = "百度导航";
            category = "nav";
            accentColor = COLOR_NAV;
        } else if ("com.tencent.map".equals(pkg)
                || "com.tencent.wecarnavi".equals(pkg)) {
            appLabel = "腾讯地图";
            category = "nav";
            accentColor = COLOR_NAV;
        } else if (isTimerPackage(pkg)) {
            boolean silentService = !showChronometer
                    && ("闹钟服务".equals(trimmedTitle)
                    || (trimmedTitle.length() == 0 && trimmedText.length() == 0));
            if (silentService) return;
            String combined = (trimmedTitle + " " + trimmedText).trim();
            boolean hasTimerKeyword = containsTimerKeyword(combined);
            if (!liveFlag || !(showChronometer || hasTimerKeyword)) return;
            appLabel = "计时器";
            category = "timer";
            accentColor = COLOR_TIMER;
            boolean countDown = extras != null
                    && extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false);
            long when = n != null ? n.when : 0L;
            long now = System.currentTimeMillis();
            if (showChronometer && countDown && when > now) {
                long remainSec = (when - now + 999L) / 1000L;
                String remainText = formatRemaining(remainSec);
                if (trimmedTitle.length() == 0 || isGenericTimerTitle(trimmedTitle)) {
                    stateTitle = remainText;
                    if (stateSubtitle.length() == 0) {
                        stateSubtitle = trimmedTitle.length() > 0
                                ? trimmedTitle : "倒计时";
                    }
                } else if (stateSubtitle.length() == 0) {
                    stateSubtitle = remainText;
                }
            }
            if (stateTitle.length() == 0) {
                stateTitle = "计时器运行中";
            }
        } else {
            String deliveryLabel = deliveryLabelFor(pkg);
            if (deliveryLabel != null) {
                String combined = (trimmedTitle + " " + trimmedText).trim();
                boolean hasKeyword = containsDeliveryKeyword(combined);
                boolean hasProgress = extras != null
                        && extras.containsKey(Notification.EXTRA_PROGRESS);
                if (!liveFlag && !hasProgress && !hasKeyword) return;
                appLabel = deliveryLabel;
                if ("com.sdu.didi.psnger".equals(pkg)) {
                    category = "ride";
                    accentColor = COLOR_RIDE;
                } else {
                    category = "delivery";
                    accentColor = COLOR_DELIVERY;
                }
            }
        }
        if (category == null) return;

        if (!"timer".equals(category)) {
            if (trimmedTitle.length() == 0 && trimmedText.length() == 0) return;
            if ("nav".equals(category) && !liveFlag) return;
        }

        String finalTitle = stateTitle.length() > 0 ? stateTitle : appLabel;
        LiveActivityState state = new LiveActivityState(
                pkg, appLabel, category, finalTitle, stateSubtitle,
                accentColor, System.currentTimeMillis());
        activeLiveActivity = state;
        LiveActivityListener l = liveActivityListener;
        if (l != null) {
            l.onLiveActivityChanged(state);
        }
    }

    private static boolean isTimerPackage(String pkg) {
        if (pkg == null) return false;
        for (int i = 0; i < TIMER_PKGS.length; i++) {
            if (TIMER_PKGS[i].equals(pkg)) return true;
        }
        return pkg.contains("alarmclock") || pkg.contains("deskclock");
    }

    private static boolean containsTimerKeyword(String combined) {
        if (combined == null || combined.length() == 0) return false;
        String lower = combined.toLowerCase(java.util.Locale.US);
        for (int i = 0; i < TIMER_KEYWORDS.length; i++) {
            String kw = TIMER_KEYWORDS[i];
            if (combined.contains(kw)) return true;
            if (lower.contains(kw.toLowerCase(java.util.Locale.US))) return true;
        }
        return false;
    }

    private static boolean isGenericTimerTitle(String title) {
        if (title == null) return true;
        String t = title.trim();
        return t.length() == 0
                || "计时器".equals(t)
                || "计时".equals(t)
                || "倒计时".equals(t)
                || "秒表".equals(t)
                || "时钟".equals(t)
                || "闹钟".equals(t)
                || "闹钟服务".equals(t)
                || "时钟服务".equals(t);
    }

    private static String formatRemaining(long seconds) {
        if (seconds < 0L) seconds = 0L;
        long h = seconds / 3600L;
        long m = (seconds / 60L) % 60L;
        long s = seconds % 60L;
        StringBuilder sb = new StringBuilder("剩余 ");
        if (h > 0L) {
            if (h < 10L) sb.append('0');
            sb.append(h).append(':');
        }
        if (m < 10L) sb.append('0');
        sb.append(m).append(':');
        if (s < 10L) sb.append('0');
        sb.append(s);
        return sb.toString();
    }

    private static String deliveryLabelFor(String pkg) {
        if ("com.sankuai.meituan".equals(pkg)) return "美团";
        if ("com.meituan.phoenix".equals(pkg)) return "美团";
        if ("me.ele".equals(pkg)) return "饿了么";
        if ("com.sdu.didi.psnger".equals(pkg)) return "滴滴出行";
        if ("com.jingdong.app.mall".equals(pkg)) return "京东";
        return null;
    }

    private static boolean containsDeliveryKeyword(String combined) {
        if (combined == null || combined.length() == 0) return false;
        for (int i = 0; i < DELIVERY_KEYWORDS.length; i++) {
            if (combined.contains(DELIVERY_KEYWORDS[i])) return true;
        }
        return false;
    }
}
