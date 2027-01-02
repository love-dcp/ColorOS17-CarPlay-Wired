package com.n.ocarhost.carui;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Self-contained Android MediaBrowser + MediaController client used by the
 * CarPlay-style music browser (CPTabBarTemplate + CPListTemplate + Now Playing).
 * All callbacks are marshaled onto the main thread Handler.
 */
public final class CarPlayMediaBrowser {
    private static final String TAG = "CarPlayMedia";
    private static final String SERVICE_ACTION = "android.media.browse.MediaBrowserService";
    private static final String QUEUE_TAB_ID = "__carplay_queue__";
    private static final String LOCAL_MUSIC_TAB_ID = "__carplay_local__";
    private static final String CURRENT_ITEM_ID = "__carplay_current__";
    private static final String LAUNCH_APP_PREFIX = "__carplay_launch_app__:";
    private static final String LOCAL_ID_PREFIX = "local:";
    private static final String LOCAL_APP_NAME = "本机音乐";
    private static final int ICON_MAX_PX = 96;

    /** OCar+ certified / popular media packages recognized for icons and slots. */
    private static final String[] MEDIA_PACKAGES = {
            "com.tencent.qqmusic",
            "com.tencent.qqmusiccar",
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
            "com.luna.music",
            "btm.m.auraplayer",
            "btm.m.auraplayer.share",
            "com.heytap.music",
            "com.miui.player",
            "com.apple.android.music",
            "com.salt.music",
            "com.maxmpz.audioplayer",
            "cn.wenyu.bodian",
            "com.spotify.music",
            "com.google.android.apps.youtube.music",
            "com.google.android.music",
            "com.amazon.mp3",
            "com.tencent.qqmusicpad",
            "com.ximalaya.ting.lite",
            "com.miui.fm",
            "com.tingtingfm.app",
            "io.dushu.fandengreader",
            "com.xs.fm.lite",
            "com.sinyee.babybus.story",
            "com.baidu.netdisk",
            "com.kugou.tv.android",
            "com.kugou.android.elder",
            "com.netease.cloudmusic.lite"
    };

    public static boolean isMediaPackage(String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        for (int i = 0; i < MEDIA_PACKAGES.length; i++) {
            if (MEDIA_PACKAGES[i].equals(pkg)) return true;
        }
        return false;
    }

    /** One row / tab entry in the browsable media tree. */
    public static final class BrowseItem {
        public String mediaId;
        public long queueId = -1L;
        public String title;
        public String subtitle;
        public boolean browsable;
        public boolean playable;
        public Bitmap icon;
    }

    /** One timestamped synced lyric line (optionally with translation). */
    public static final class LyricLine {
        public final long timeMs;
        public final String text;
        public final String translation;

        public LyricLine(long timeMs, String text, String translation) {
            this.timeMs = timeMs;
            this.text = text == null ? "" : text;
            this.translation = translation == null ? "" : translation;
        }
    }

    /** Live now-playing snapshot from the connected MediaController. */
    public static final class MediaInfo {
        public String pkg = "";
        public String appName = "";
        public String title = "";
        public String artist = "";
        public boolean playing;
        public long posMs;
        public long durMs;
        public long posUptimeMs;
        public Bitmap albumArt;
        public Bitmap blurredBg;
        private final ArrayList<LyricLine> lyricStore = new ArrayList<>();
        public final List<LyricLine> lyrics =
                Collections.unmodifiableList(lyricStore);
    }

    public interface Listener {
        void onBrowseUpdated();
        void onMediaUpdated(MediaInfo info);
        void onConnectionStateChanged(String statusText);
    }

    private static final class NavEntry {
        final String parentId;
        final String title;

        NavEntry(String parentId, String title) {
            this.parentId = parentId;
            this.title = title;
        }
    }

    private final Context appContext;
    private final CarPlaySystemState sysState;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final PackageManager pm;
    private final ExecutorService iconExecutor;
    private final ArrayList<BrowseItem> rootTabs = new ArrayList<>();
    private final ArrayList<BrowseItem> items = new ArrayList<>();
    private final ArrayList<NavEntry> navStack = new ArrayList<>();
    private final MediaInfo mediaInfo = new MediaInfo();
    private final ArrayList<BrowseItem> localTracks = new ArrayList<>();

    private Listener listener;
    private MediaBrowser browser;
    private MediaController controller;
    private MediaSessionManager msm;
    private MediaPlayer localPlayer;
    private boolean localPlayingMode;
    private int localIndex = -1;
    private int localQueryGen;
    private boolean sessionFallbackMode;
    private boolean lastExternalPlaying;
    private String connectedPkg = "";
    private String connectedAppName = "";
    private String rootId;
    private String currentParentId;
    private String currentTitle = "";
    private String statusText = "";
    private int activeTabIndex = -1;
    private int connectionGen;
    private boolean connected;
    private boolean rootLoaded;
    private boolean queueTabAdded;
    private boolean queueMode;
    private Bitmap lastArtwork;
    private int artworkGen;
    private String lyricCacheKey = "";
    private List<LyricLine> lyricCache = Collections.emptyList();

    private final MediaController.Callback controllerCallback =
            new MediaController.Callback() {
                @Override
                public void onMetadataChanged(MediaMetadata metadata) {
                    updateMediaFromController();
                }

                @Override
                public void onPlaybackStateChanged(PlaybackState state) {
                    updateMediaFromController();
                }

                @Override
                public void onQueueChanged(List<MediaSession.QueueItem> queue) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            ensureQueueTab();
                            if (queueMode) {
                                refreshQueueItems();
                            }
                        }
                    });
                }

                @Override
                public void onSessionDestroyed() {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            statusText = "媒体会话已断开";
                            notifyConnectionChanged();
                        }
                    });
                }
            };

    public CarPlayMediaBrowser(Context context, CarPlaySystemState sysState) {
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        this.sysState = sysState;
        this.pm = this.appContext.getPackageManager();
        this.msm = (MediaSessionManager) this.appContext
                .getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.iconExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "carplay-media-icon");
                t.setDaemon(true);
                return t;
            }
        });
    }

    public void setHeartFavorite(boolean liked) {
        MediaController c = controller;
        if (c == null) return;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc != null) {
                tc.setRating(android.media.Rating.newHeartRating(liked));
            }
        } catch (Throwable ignored) {
        }
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public MediaInfo getMediaInfo() {
        return mediaInfo;
    }

    public ArrayList<BrowseItem> getItems() {
        return items;
    }

    public ArrayList<BrowseItem> getRootTabs() {
        return rootTabs;
    }

    public int getActiveTab() {
        return activeTabIndex;
    }

    public String getAppName() {
        return connectedAppName;
    }

    public String getStatusText() {
        return statusText;
    }

    public String getCurrentTitle() {
        return currentTitle;
    }

    public boolean isConnected() {
        return connected;
    }

    public boolean isQueueMode() {
        return queueMode;
    }

    public boolean isAtRoot() {
        return navStack.isEmpty();
    }

    public boolean hasRootTabs() {
        return rootTabs.size() > 0;
    }

    // ---------------------------------------------------------------------
    // Connection lifecycle
    // ---------------------------------------------------------------------

    public void connectPackage(String pkg, String appName) {
        disconnectInternal(false);
        sessionFallbackMode = false;
        if (pkg == null || pkg.length() == 0) {
            statusText = "未找到音乐应用";
            notifyConnectionChanged();
            return;
        }
        connectedPkg = pkg;
        connectedAppName = appName == null ? pkg : appName;
        mediaInfo.pkg = pkg;
        mediaInfo.appName = connectedAppName;
        mediaInfo.title = "";
        mediaInfo.artist = "";
        mediaInfo.playing = false;
        mediaInfo.posMs = 0L;
        mediaInfo.durMs = 0L;
        mediaInfo.posUptimeMs = 0L;
        mediaInfo.albumArt = null;
        mediaInfo.blurredBg = null;
        mediaInfo.lyricStore.clear();
        lastArtwork = null;
        statusText = "正在连接" + connectedAppName + "媒体库…";

        ComponentName component = resolveServiceComponent(pkg);
        final int gen = ++connectionGen;
        notifyConnectionChanged();
        notifyBrowseUpdated();
        notifyMediaUpdated();
        if (component == null) {
            attachActiveMediaSession(connectedPkg, false);
            return;
        }
        try {
            MediaBrowser b = new MediaBrowser(appContext, component,
                    new MediaBrowser.ConnectionCallback() {
                        @Override
                        public void onConnected() {
                            if (gen != connectionGen) return;
                            handleConnected();
                        }

                        @Override
                        public void onConnectionSuspended() {
                            if (gen != connectionGen) return;
                            statusText = "媒体服务连接已暂停";
                            notifyConnectionChanged();
                        }

                        @Override
                        public void onConnectionFailed() {
                            if (gen != connectionGen) return;
                            connected = false;
                            attachActiveMediaSession(connectedPkg, false);
                        }
                    }, null);
            browser = b;
            b.connect();
        } catch (Throwable t) {
            Log.w(TAG, "connect failed pkg=" + pkg + " -> " + t);
            statusText = "无法连接" + connectedAppName + "媒体服务";
            notifyConnectionChanged();
        }
    }

    private ComponentName resolveServiceComponent(String pkg) {
        try {
            if ("auto".equals(pkg) || "music".equals(pkg)) {
                Intent all = new Intent(SERVICE_ACTION);
                List<ResolveInfo> candidates = pm.queryIntentServices(all, 0);
                if (candidates != null) {
                    for (int i = 0; i < candidates.size(); i++) {
                        ResolveInfo ri = candidates.get(i);
                        ServiceInfo si = ri == null ? null : ri.serviceInfo;
                        if (si != null && si.packageName != null && si.name != null
                                && si.packageName.toLowerCase(java.util.Locale.ROOT)
                                        .contains("aura")) {
                            return new ComponentName(si.packageName, si.name);
                        }
                    }
                }
            }
            Intent intent = new Intent(SERVICE_ACTION);
            intent.setPackage(pkg);
            List<ResolveInfo> list = pm.queryIntentServices(intent, 0);
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    ResolveInfo ri = list.get(i);
                    ServiceInfo si = ri == null ? null : ri.serviceInfo;
                    if (si != null && si.name != null) {
                        return new ComponentName(si.packageName, si.name);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "query services failed pkg=" + pkg + " -> " + t);
        }
        if ("com.luna.music".equals(pkg)) {
            return new ComponentName("com.luna.music",
                    "com.luna.biz.playing.player.PlayerService");
        }
        if ("com.netease.cloudmusic".equals(pkg)) {
            return new ComponentName("com.netease.cloudmusic",
                    "com.netease.cloudmusic.module.ucar.UCarService");
        }
        if ("com.tencent.qqmusic".equals(pkg)
                || "com.tencent.qqmusiccar".equals(pkg)) {
            return new ComponentName(pkg,
                    "com.tencent.qqmusic.third.api.QQMusicApiService");
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // Standard MediaSessionManager auto-fallback
    // ---------------------------------------------------------------------

    /** Called once on startup so Now Playing can sync any active music app. */
    public void connectActiveSessionFallback() {
        attachActiveMediaSession(connectedPkg, true);
    }

    private void detachBrowserAndController() {
        connectionGen++;
        final MediaBrowser b = browser;
        browser = null;
        final MediaController c = controller;
        controller = null;
        if (c != null) {
            try {
                c.unregisterCallback(controllerCallback);
            } catch (Throwable ignored) {
            }
        }
        if (b != null) {
            try {
                b.disconnect();
            } catch (Throwable ignored) {
            }
        }
        rootId = null;
    }

    private void prepareSessionTabs() {
        sessionFallbackMode = true;
        rootLoaded = true;
        queueTabAdded = true;
        rootTabs.clear();
        BrowseItem q = new BrowseItem();
        q.mediaId = QUEUE_TAB_ID;
        q.title = "当前队列";
        q.browsable = true;
        rootTabs.add(q);
        ensureLocalTab();
        navStack.clear();
        items.clear();
        activeTabIndex = 0;
        currentParentId = QUEUE_TAB_ID;
        currentTitle = "当前队列";
        queueMode = true;
    }

    private void attachActiveMediaSession(String preferPkg, boolean allowAnyFallback) {
        detachBrowserAndController();
        localQueryGen++;
        lastArtwork = null;
        mediaInfo.albumArt = null;
        mediaInfo.blurredBg = null;
        mediaInfo.lyricStore.clear();
        mediaInfo.title = "";
        mediaInfo.artist = "";
        mediaInfo.durMs = 0L;
        mediaInfo.posMs = 0L;
        mediaInfo.posUptimeMs = 0L;
        mediaInfo.playing = false;
        prepareSessionTabs();
        connected = false;
        statusText = "";
        if (msm == null) {
            msm = (MediaSessionManager) appContext
                    .getSystemService(Context.MEDIA_SESSION_SERVICE);
        }
        List<MediaController> sessions;
        try {
            if (msm == null) throw new SecurityException("no media_session service");
            sessions = msm.getActiveSessions(
                    new ComponentName(appContext, CarPlayNotificationListener.class));
        } catch (SecurityException se) {
            if (!allowAnyFallback) {
                showExplicitLaunchRow();
                return;
            }
            prepareSessionTabs();
            statusText = "请授予通知使用权以同步歌单与封面，或切换「本机音乐」";
            notifyConnectionChanged();
            notifyBrowseUpdated();
            return;
        } catch (Throwable t) {
            Log.w(TAG, "getActiveSessions failed -> " + t);
            if (!allowAnyFallback) {
                showExplicitLaunchRow();
                return;
            }
            prepareSessionTabs();
            statusText = "无法读取活动媒体会话，可切换「本机音乐」";
            notifyConnectionChanged();
            notifyBrowseUpdated();
            return;
        }
        MediaController best = null;
        if (sessions != null) {
            if (allowAnyFallback) {
                // Dashboard / generic Now Playing: mirror whatever is actually playing.
                MediaController firstAny = null;
                MediaController firstPlaying = null;
                for (int i = 0; i < sessions.size(); i++) {
                    MediaController mc = sessions.get(i);
                    if (mc == null) continue;
                    if (firstAny == null) firstAny = mc;
                    if (firstPlaying == null && isControllerPlaying(mc)) {
                        firstPlaying = mc;
                    }
                }
                best = firstPlaying != null ? firstPlaying : firstAny;
            } else {
                // Explicit app tap: only attach a controller from that exact package.
                MediaController matched = null;
                for (int i = 0; i < sessions.size(); i++) {
                    MediaController mc = sessions.get(i);
                    if (mc == null) continue;
                    String p = safeControllerPackage(mc);
                    if (preferPkg != null && preferPkg.length() > 0 && preferPkg.equals(p)) {
                        if (matched == null) matched = mc;
                        if (isControllerPlaying(mc)) {
                            matched = mc;
                            break;
                        }
                    }
                }
                best = matched;
            }
        }
        if (best == null) {
            if (!allowAnyFallback) {
                showExplicitLaunchRow();
                return;
            }
            prepareSessionTabs();
            statusText = "未找到正在播放的音乐应用，可切换「本机音乐」";
            notifyConnectionChanged();
            notifyBrowseUpdated();
            return;
        }
        switchToController(best, preferPkg);
    }

    private static String safeControllerPackage(MediaController mc) {
        if (mc == null) return "";
        try {
            String p = mc.getPackageName();
            return p == null ? "" : p;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void showExplicitLaunchRow() {
        mediaInfo.pkg = connectedPkg == null ? "" : connectedPkg;
        mediaInfo.appName = connectedAppName == null ? "" : connectedAppName;
        mediaInfo.title = "";
        mediaInfo.artist = "";
        mediaInfo.playing = false;
        mediaInfo.posMs = 0L;
        mediaInfo.durMs = 0L;
        mediaInfo.posUptimeMs = 0L;
        mediaInfo.albumArt = null;
        mediaInfo.blurredBg = null;
        mediaInfo.lyricStore.clear();
        lastArtwork = null;
        connected = false;
        sessionFallbackMode = false;
        prepareSessionTabs();
        sessionFallbackMode = false;
        queueMode = true;
        activeTabIndex = 0;
        refreshQueueItems();
        notifyConnectionChanged();
        notifyMediaUpdated();
        notifyBrowseUpdated();
    }

    private BrowseItem buildLaunchAppItem() {
        String appName = connectedAppName;
        if (appName == null || appName.length() == 0) {
            appName = connectedPkg == null ? "" : connectedPkg;
        }
        BrowseItem it = new BrowseItem();
        it.title = "打开 " + appName;
        it.subtitle = appName + " 尚未在后台播放，点击启动";
        it.mediaId = LAUNCH_APP_PREFIX + (connectedPkg == null ? "" : connectedPkg);
        it.playable = true;
        it.browsable = false;
        return it;
    }

    private void switchToController(MediaController c, String preferPkg) {
        controller = c;
        connected = true;
        lastExternalPlaying = false;
        String pkg = "";
        try {
            pkg = c.getPackageName();
        } catch (Throwable ignored) {
        }
        if (pkg == null) pkg = "";
        mediaInfo.pkg = pkg;
        if (preferPkg != null && preferPkg.length() > 0 && preferPkg.equals(pkg)
                && connectedAppName != null && connectedAppName.length() > 0) {
            // Keep caller-provided display label.
        } else {
            connectedAppName = resolveAppLabel(pkg);
        }
        mediaInfo.appName = connectedAppName;
        try {
            c.registerCallback(controllerCallback, uiHandler);
        } catch (Throwable t) {
            Log.w(TAG, "registerCallback failed -> " + t);
        }
        prepareSessionTabs();
        updateMediaFromController();
        notifyConnectionChanged();
        notifyBrowseUpdated();
    }

    private String resolveAppLabel(String pkg) {
        if (pkg == null || pkg.length() == 0) return "";
        try {
            PackageManager p = appContext.getPackageManager();
            CharSequence cs = p.getApplicationLabel(p.getApplicationInfo(pkg, 0));
            if (cs != null && cs.length() > 0) return cs.toString();
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    private static boolean isControllerPlaying(MediaController c) {
        if (c == null) return false;
        try {
            PlaybackState ps = c.getPlaybackState();
            if (ps == null) return false;
            int st = ps.getState();
            return st == PlaybackState.STATE_PLAYING
                    || st == PlaybackState.STATE_BUFFERING;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void pauseExternalQuietly() {
        MediaController c = controller;
        if (c == null) return;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc != null && isControllerPlaying(c)) tc.pause();
        } catch (Throwable ignored) {
        }
    }

    private BrowseItem buildCurrentItem() {
        BrowseItem it = new BrowseItem();
        it.mediaId = CURRENT_ITEM_ID;
        it.title = mediaInfo.title == null ? "" : mediaInfo.title;
        it.subtitle = mediaInfo.artist == null ? "" : mediaInfo.artist;
        it.playable = true;
        it.browsable = false;
        return it;
    }

    private void refreshQueueItems() {
        ensureLocalTab();
        if (!queueMode) return;
        items.clear();
        ArrayList<BrowseItem> q = buildQueueItems();
        if (q.isEmpty() && sessionFallbackMode
                && mediaInfo.title != null && mediaInfo.title.length() > 0) {
            q.add(buildCurrentItem());
        }
        items.addAll(q);
        if (sessionFallbackMode) {
            if (items.isEmpty()) {
                statusText = "已连接 " + (connectedAppName == null ? "" : connectedAppName)
                        + "（点击右上角「正在播放」控制）";
            } else if (statusText != null && statusText.startsWith("已连接 ")) {
                statusText = "";
            }
        }
        notifyBrowseUpdated();
    }

    private void ensureLocalTab() {
        for (int i = 0; i < rootTabs.size(); i++) {
            BrowseItem t = rootTabs.get(i);
            if (t != null && LOCAL_MUSIC_TAB_ID.equals(t.mediaId)) return;
        }
        BrowseItem tab = new BrowseItem();
        tab.mediaId = LOCAL_MUSIC_TAB_ID;
        tab.title = LOCAL_APP_NAME;
        tab.browsable = true;
        rootTabs.add(tab);
    }

    private void handleConnected() {
        MediaBrowser b = browser;
        if (b == null) return;
        try {
            sessionFallbackMode = false;
            connected = true;
            statusText = "";
            rootId = b.getRoot();
            MediaSession.Token token = b.getSessionToken();
            if (token != null) {
                controller = new MediaController(appContext, token);
                controller.registerCallback(controllerCallback, uiHandler);
                updateMediaFromController();
            }
            notifyConnectionChanged();
            if (rootId == null || rootId.length() == 0) {
                statusText = "媒体库为空";
                notifyConnectionChanged();
                notifyBrowseUpdated();
                return;
            }
            currentParentId = rootId;
            currentTitle = connectedAppName;
            subscribe(rootId);
        } catch (Throwable t) {
            Log.w(TAG, "onConnected failed -> " + t);
            connected = false;
            statusText = "无法读取" + connectedAppName + "媒体库";
            notifyConnectionChanged();
        }
    }

    private void subscribe(final String mediaId) {
        final MediaBrowser b = browser;
        if (b == null || mediaId == null) return;
        final int gen = connectionGen;
        final MediaBrowser.SubscriptionCallback cb =
                new MediaBrowser.SubscriptionCallback() {
                    @Override
                    public void onChildrenLoaded(String parentId,
                                                 List<MediaBrowser.MediaItem> children) {
                        final ArrayList<BrowseItem> converted = convertMediaItems(children);
                        final String pid = parentId;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (gen != connectionGen || !connected) return;
                                handleChildrenLoaded(pid, converted);
                            }
                        });
                    }

                    @Override
                    public void onChildrenLoaded(String parentId,
                                                 List<MediaBrowser.MediaItem> children,
                                                 Bundle options) {
                        onChildrenLoaded(parentId, children);
                    }

                    @Override
                    public void onError(String parentId) {
                        final String pid = parentId;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (gen != connectionGen || !connected) return;
                                statusText = "无法加载" + connectedAppName + "媒体库";
                                notifyConnectionChanged();
                            }
                        });
                    }

                    @Override
                    public void onError(String parentId, Bundle options) {
                        onError(parentId);
                    }
                };
        try {
            b.subscribe(mediaId, cb);
        } catch (Throwable t) {
            Log.w(TAG, "subscribe failed id=" + mediaId + " -> " + t);
            statusText = "无法加载" + connectedAppName + "媒体库";
            notifyConnectionChanged();
        }
    }

    private void unsubscribeQuietly(String mediaId) {
        MediaBrowser b = browser;
        if (b == null || mediaId == null || mediaId.length() == 0) return;
        try {
            b.unsubscribe(mediaId);
        } catch (Throwable ignored) {
        }
    }

    private void handleChildrenLoaded(String parentId, ArrayList<BrowseItem> list) {
        if (rootId != null && rootId.equals(parentId)) {
            rootLoaded = true;
            rootTabs.clear();
            queueTabAdded = false;
            navStack.clear();
            queueMode = false;
            items.clear();
            boolean anyBrowsable = false;
            for (int i = 0; i < list.size(); i++) {
                BrowseItem it = list.get(i);
                if (it != null && it.browsable) {
                    anyBrowsable = true;
                    break;
                }
            }
            if (anyBrowsable) {
                for (int i = 0; i < list.size(); i++) {
                    BrowseItem it = list.get(i);
                    if (it != null && it.browsable) rootTabs.add(it);
                }
                ensureQueueTab();
                ensureLocalTab();
                activeTabIndex = 0;
                currentTitle = rootTabs.get(0).title;
                currentParentId = rootTabs.get(0).mediaId;
                notifyBrowseUpdated();
                if (currentParentId != null) subscribe(currentParentId);
            } else {
                ensureLocalTab();
                activeTabIndex = -1;
                currentParentId = rootId;
                currentTitle = connectedAppName;
                items.addAll(list);
                notifyBrowseUpdated();
            }
            return;
        }
        if (currentParentId != null && currentParentId.equals(parentId)) {
            items.clear();
            items.addAll(list);
            notifyBrowseUpdated();
        }
    }

    private void ensureQueueTab() {
        if (!rootLoaded || queueTabAdded) return;
        if (controller == null) return;
        List<MediaSession.QueueItem> q = null;
        try {
            q = controller.getQueue();
        } catch (Throwable ignored) {
        }
        if (q == null || q.isEmpty()) return;
        BrowseItem tab = new BrowseItem();
        tab.mediaId = QUEUE_TAB_ID;
        tab.title = sessionFallbackMode ? "当前队列" : "播放队列";
        tab.browsable = true;
        rootTabs.add(tab);
        queueTabAdded = true;
        if (rootTabs.size() == 1 && activeTabIndex < 0) {
            activeTabIndex = 0;
        }
        notifyBrowseUpdated();
    }

    private ArrayList<BrowseItem> convertMediaItems(List<MediaBrowser.MediaItem> children) {
        ArrayList<BrowseItem> out = new ArrayList<>();
        if (children == null) return out;
        for (int i = 0; i < children.size(); i++) {
            MediaBrowser.MediaItem mi = children.get(i);
            if (mi == null) continue;
            MediaDescription d = mi.getDescription();
            BrowseItem it = new BrowseItem();
            it.mediaId = mi.getMediaId();
            if (it.mediaId == null && d != null) it.mediaId = d.getMediaId();
            if (it.mediaId == null) it.mediaId = "";
            int flags = mi.getFlags();
            it.browsable = (flags & MediaBrowser.MediaItem.FLAG_BROWSABLE) != 0;
            it.playable = (flags & MediaBrowser.MediaItem.FLAG_PLAYABLE) != 0;
            if (d != null) {
                CharSequence t = d.getTitle();
                it.title = t == null ? "" : t.toString();
                CharSequence sub = d.getSubtitle();
                if (sub == null) sub = d.getDescription();
                it.subtitle = sub == null ? "" : sub.toString();
                Bitmap bmp = d.getIconBitmap();
                if (bmp != null) {
                    it.icon = scaleIcon(bmp);
                } else {
                    Uri iconUri = d.getIconUri();
                    if (iconUri != null) loadIconAsync(it, iconUri);
                }
            } else {
                it.title = "";
                it.subtitle = "";
            }
            if (!it.browsable && !it.playable) it.playable = true;
            out.add(it);
        }
        return out;
    }

    private ArrayList<BrowseItem> buildQueueItems() {
        ArrayList<BrowseItem> out = new ArrayList<>();
        if (controller == null) {
            if (!sessionFallbackMode && connectedPkg != null && connectedPkg.length() > 0) {
                out.add(buildLaunchAppItem());
            }
            return out;
        }
        List<MediaSession.QueueItem> q = null;
        try {
            q = controller.getQueue();
        } catch (Throwable ignored) {
        }
        if (q == null) return out;
        for (int i = 0; i < q.size(); i++) {
            MediaSession.QueueItem qi = q.get(i);
            if (qi == null) continue;
            MediaDescription d = qi.getDescription();
            BrowseItem it = new BrowseItem();
            it.queueId = qi.getQueueId();
            it.mediaId = d == null || d.getMediaId() == null ? "" : d.getMediaId();
            it.title = d == null || d.getTitle() == null ? "" : d.getTitle().toString();
            CharSequence sub = d == null ? null : d.getSubtitle();
            it.subtitle = sub == null ? "" : sub.toString();
            it.playable = true;
            it.browsable = false;
            if (d != null) {
                Bitmap bmp = d.getIconBitmap();
                if (bmp != null) {
                    it.icon = scaleIcon(bmp);
                } else if (d.getIconUri() != null) {
                    loadIconAsync(it, d.getIconUri());
                }
            }
            out.add(it);
        }
        return out;
    }

    private void loadIconAsync(final BrowseItem item, final Uri uri) {
        if (item == null || uri == null) return;
        final int gen = connectionGen;
        try {
            iconExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    final Bitmap bmp = decodeIcon(uri);
                    if (bmp == null) return;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != connectionGen) return;
                            item.icon = bmp;
                            notifyBrowseUpdated();
                        }
                    });
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private Bitmap decodeIcon(Uri uri) {
        InputStream in = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            in = appContext.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            BitmapFactory.decodeStream(in, null, bounds);
            in.close();
            in = null;
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while (w / (sample * 2) >= ICON_MAX_PX * 2
                    && h / (sample * 2) >= ICON_MAX_PX * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            in = appContext.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
            return scaleIcon(bmp);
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

    private static Bitmap scaleIcon(Bitmap src) {
        if (src == null) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        int max = Math.max(w, h);
        if (max <= ICON_MAX_PX) return src;
        float scale = (float) ICON_MAX_PX / (float) max;
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        try {
            Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
            if (out != src && !src.isRecycled()) src.recycle();
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    // ---------------------------------------------------------------------
    // Browsing / navigation
    // ---------------------------------------------------------------------

    public void selectRootTab(int tabIndex) {
        if (tabIndex < 0 || tabIndex >= rootTabs.size()) return;
        BrowseItem tab = rootTabs.get(tabIndex);
        if (tab == null) return;
        activeTabIndex = tabIndex;
        navStack.clear();
        items.clear();
        currentTitle = tab.title;
        currentParentId = tab.mediaId;
        if (QUEUE_TAB_ID.equals(tab.mediaId)) {
            localQueryGen++;
            queueMode = true;
            refreshQueueItems();
            return;
        }
        if (LOCAL_MUSIC_TAB_ID.equals(tab.mediaId)) {
            queueMode = false;
            loadLocalMusic();
            return;
        }
        localQueryGen++;
        queueMode = false;
        notifyBrowseUpdated();
        subscribe(tab.mediaId);
    }

    public void openFolder(BrowseItem folder) {
        if (folder == null || folder.mediaId == null || folder.mediaId.length() == 0) return;
        if (QUEUE_TAB_ID.equals(folder.mediaId)) return;
        if (LOCAL_MUSIC_TAB_ID.equals(folder.mediaId)) return;
        navStack.add(new NavEntry(currentParentId, currentTitle));
        localQueryGen++;
        queueMode = false;
        currentParentId = folder.mediaId;
        currentTitle = folder.title == null ? "" : folder.title;
        items.clear();
        notifyBrowseUpdated();
        subscribe(folder.mediaId);
    }

    public boolean navigateUp() {
        if (navStack.isEmpty()) return false;
        NavEntry entry = navStack.remove(navStack.size() - 1);
        localQueryGen++;
        queueMode = false;
        currentParentId = entry.parentId;
        currentTitle = entry.title == null ? "" : entry.title;
        items.clear();
        notifyBrowseUpdated();
        if (currentParentId != null) subscribe(currentParentId);
        return true;
    }

    public void playItem(BrowseItem item) {
        if (item == null) return;
        if (item.mediaId != null && item.mediaId.startsWith(LOCAL_ID_PREFIX)) {
            int idx = findLocalIndex(item.mediaId);
            if (idx >= 0) playLocalAt(idx);
            return;
        }
        if (CURRENT_ITEM_ID.equals(item.mediaId)) {
            return;
        }
        if (localPlayingMode) {
            stopLocalPlayback();
            notifyBrowseUpdated();
        }
        if (controller == null || !connected) return;
        try {
            MediaController.TransportControls tc = controller.getTransportControls();
            if (tc == null) return;
            if (queueMode && item.queueId >= 0L) {
                tc.skipToQueueItem(item.queueId);
            } else if (item.mediaId != null && item.mediaId.length() > 0) {
                tc.playFromMediaId(item.mediaId, null);
            } else if (item.queueId >= 0L) {
                tc.skipToQueueItem(item.queueId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "playItem failed -> " + t);
        }
    }

    // ---------------------------------------------------------------------
    // Built-in local music tab (MediaStore + internal MediaPlayer)
    // ---------------------------------------------------------------------

    private void loadLocalMusic() {
        final int gen = ++localQueryGen;
        statusText = "正在扫描本机音乐…";
        items.clear();
        notifyConnectionChanged();
        notifyBrowseUpdated();
        final String[] errOut = new String[1];
        try {
            iconExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    final ArrayList<BrowseItem> found = queryLocalTracks(errOut);
                    final String err = errOut[0];
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != localQueryGen) return;
                            localTracks.clear();
                            localTracks.addAll(found);
                            items.clear();
                            items.addAll(found);
                            if (err != null && err.length() > 0) {
                                statusText = err;
                            } else if (found.isEmpty()) {
                                statusText = "未找到本机音乐（请确认已授予音频读取权限）";
                            } else {
                                statusText = "";
                            }
                            notifyConnectionChanged();
                            notifyBrowseUpdated();
                        }
                    });
                }
            });
        } catch (Throwable t) {
            statusText = "无法扫描本机音乐";
            notifyConnectionChanged();
            notifyBrowseUpdated();
        }
    }

    private ArrayList<BrowseItem> queryLocalTracks(String[] errOut) {
        ArrayList<BrowseItem> out = new ArrayList<>();
        Cursor c = null;
        try {
            ContentResolver cr = appContext.getContentResolver();
            String[] projection = {
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION
            };
            String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0 AND "
                    + MediaStore.Audio.Media.DURATION + " > 15000";
            String sort = MediaStore.Audio.Media.DATE_MODIFIED + " DESC LIMIT 100";
            c = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, null, sort);
            if (c == null) return out;
            int idCol = c.getColumnIndex(MediaStore.Audio.Media._ID);
            int titleCol = c.getColumnIndex(MediaStore.Audio.Media.TITLE);
            int artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST);
            while (c.moveToNext() && out.size() < 100) {
                long id = idCol >= 0 ? c.getLong(idCol) : -1L;
                if (id < 0L) continue;
                BrowseItem it = new BrowseItem();
                it.mediaId = LOCAL_ID_PREFIX + id;
                String title = titleCol >= 0 && !c.isNull(titleCol)
                        ? c.getString(titleCol) : "";
                String artist = artistCol >= 0 && !c.isNull(artistCol)
                        ? c.getString(artistCol) : "";
                if (title == null) title = "";
                if (artist == null || artist.length() == 0
                        || "<unknown>".equalsIgnoreCase(artist)) {
                    artist = "未知艺术家";
                }
                it.title = title;
                it.subtitle = artist;
                it.playable = true;
                it.browsable = false;
                out.add(it);
            }
        } catch (SecurityException se) {
            if (errOut != null) {
                errOut[0] = "请授予音频读取权限以使用本机音乐";
            }
        } catch (Throwable t) {
            Log.w(TAG, "query local music failed -> " + t);
            if (errOut != null) errOut[0] = "无法读取本机音乐";
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private int findLocalIndex(String mediaId) {
        for (int i = 0; i < localTracks.size(); i++) {
            BrowseItem t = localTracks.get(i);
            if (t != null && mediaId.equals(t.mediaId)) return i;
        }
        for (int i = 0; i < items.size(); i++) {
            BrowseItem t = items.get(i);
            if (t != null && mediaId.equals(t.mediaId)) {
                localTracks.add(t);
                return localTracks.size() - 1;
            }
        }
        return -1;
    }

    private static long parseLocalId(String mediaId) {
        if (mediaId == null || !mediaId.startsWith(LOCAL_ID_PREFIX)) return -1L;
        try {
            return Long.parseLong(mediaId.substring(LOCAL_ID_PREFIX.length()));
        } catch (Throwable t) {
            return -1L;
        }
    }

    private void ensureLocalPlayer() {
        if (localPlayer != null) return;
        localPlayer = new MediaPlayer();
        try {
            localPlayer.setAudioAttributes(new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build());
        } catch (Throwable ignored) {
        }
        localPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                if (!localPlayingMode) return;
                if (localTracks.size() > 1) {
                    int next = (localIndex + 1) % localTracks.size();
                    playLocalAt(next);
                } else {
                    mediaInfo.playing = false;
                    mediaInfo.posMs = 0L;
                    mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
                    try {
                        mp.seekTo(0);
                    } catch (Throwable ignored) {
                    }
                    notifyMediaUpdated();
                    notifyBrowseUpdated();
                }
            }
        });
    }

    private void playLocalAt(int idx) {
        if (idx < 0 || idx >= localTracks.size()) return;
        BrowseItem track = localTracks.get(idx);
        if (track == null) return;
        long id = parseLocalId(track.mediaId);
        if (id < 0L) return;
        try {
            ensureLocalPlayer();
            lastExternalPlaying = isControllerPlaying(controller);
            pauseExternalQuietly();
            try {
                localPlayer.stop();
            } catch (Throwable ignored) {
            }
            localPlayer.reset();
            localPlayer.setDataSource(appContext,
                    ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id));
            localPlayer.prepare();
            localPlayer.start();
        } catch (Throwable t) {
            Log.w(TAG, "local play failed -> " + t);
            statusText = "无法播放本机音乐";
            notifyConnectionChanged();
            return;
        }
        localIndex = idx;
        localPlayingMode = true;
        connected = true;
        mediaInfo.pkg = appContext.getPackageName();
        mediaInfo.appName = LOCAL_APP_NAME;
        mediaInfo.title = track.title == null ? "" : track.title;
        mediaInfo.artist = track.subtitle == null ? "" : track.subtitle;
        long dur = 0L;
        try {
            dur = localPlayer.getDuration();
        } catch (Throwable ignored) {
        }
        mediaInfo.durMs = Math.max(0L, dur);
        mediaInfo.posMs = 0L;
        mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
        mediaInfo.playing = true;
        mediaInfo.albumArt = null;
        mediaInfo.blurredBg = null;
        mediaInfo.lyricStore.clear();
        lastArtwork = null;
        statusText = "";
        notifyMediaUpdated();
        notifyBrowseUpdated();
    }

    private void stopLocalPlayback() {
        MediaPlayer p = localPlayer;
        if (p != null) {
            try {
                if (p.isPlaying()) p.stop();
            } catch (Throwable ignored) {
            }
            try {
                p.reset();
            } catch (Throwable ignored) {
            }
        }
        localPlayingMode = false;
    }

    private void releaseLocalPlayer() {
        MediaPlayer p = localPlayer;
        localPlayer = null;
        if (p != null) {
            try {
                p.reset();
            } catch (Throwable ignored) {
            }
            try {
                p.release();
            } catch (Throwable ignored) {
            }
        }
        localPlayingMode = false;
        localIndex = -1;
    }

    // ---------------------------------------------------------------------
    // Transport controls (fallback to system media keys)
    // ---------------------------------------------------------------------

    public void playPause() {
        if (localPlayingMode && localPlayer != null) {
            try {
                if (localPlayer.isPlaying()) {
                    int pos = 0;
                    try {
                        pos = localPlayer.getCurrentPosition();
                    } catch (Throwable ignored) {
                    }
                    localPlayer.pause();
                    mediaInfo.playing = false;
                    mediaInfo.posMs = Math.max(0, pos);
                } else {
                    if (mediaInfo.durMs > 0L && mediaInfo.posMs >= mediaInfo.durMs) {
                        localPlayer.seekTo(0);
                        mediaInfo.posMs = 0L;
                    }
                    localPlayer.start();
                    mediaInfo.playing = true;
                }
                mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
                notifyMediaUpdated();
                notifyBrowseUpdated();
                return;
            } catch (Throwable ignored) {
            }
        }
        MediaController c = controller;
        if (c != null && connected) {
            try {
                PlaybackState ps = c.getPlaybackState();
                boolean playing = ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                        || ps.getState() == PlaybackState.STATE_BUFFERING);
                MediaController.TransportControls tc = c.getTransportControls();
                if (tc != null) {
                    if (playing) tc.pause();
                    else tc.play();
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (sysState != null) sysState.sendMediaPlayPause();
    }

    public void skipNext() {
        if (localPlayingMode && !localTracks.isEmpty()) {
            int n = localTracks.size();
            int next = n == 1 ? 0 : (localIndex + 1) % n;
            playLocalAt(next);
            return;
        }
        MediaController c = controller;
        if (c != null && connected) {
            try {
                MediaController.TransportControls tc = c.getTransportControls();
                if (tc != null) {
                    tc.skipToNext();
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (sysState != null) sysState.sendMediaNext();
    }

    public void skipPrev() {
        if (localPlayingMode && !localTracks.isEmpty()) {
            int n = localTracks.size();
            int prev = localIndex > 0 ? localIndex - 1 : (n > 1 ? n - 1 : 0);
            playLocalAt(prev);
            return;
        }
        MediaController c = controller;
        if (c != null && connected) {
            try {
                MediaController.TransportControls tc = c.getTransportControls();
                if (tc != null) {
                    tc.skipToPrevious();
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (sysState != null) sysState.sendMediaPrev();
    }

    public void seekTo(long posMs) {
        if (localPlayingMode && localPlayer != null) {
            try {
                long target = Math.max(0L, posMs);
                if (mediaInfo.durMs > 0L && target > mediaInfo.durMs) target = mediaInfo.durMs;
                localPlayer.seekTo((int) target);
                mediaInfo.posMs = target;
                mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
                notifyMediaUpdated();
            } catch (Throwable ignored) {
            }
            return;
        }
        MediaController c = controller;
        if (c == null || !connected) return;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc != null) {
                long target = Math.max(0L, posMs);
                tc.seekTo(target);
                mediaInfo.posMs = target;
                mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Media info + blurred ambient artwork
    // ---------------------------------------------------------------------

    private void updateMediaFromController() {
        MediaController c = controller;
        if (c == null) return;
        try {
            PlaybackState ps = c.getPlaybackState();
            boolean extPlaying = ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                    || ps.getState() == PlaybackState.STATE_BUFFERING);
            if (localPlayingMode) {
                if (extPlaying && !lastExternalPlaying) {
                    // External app started playing: release local playback cleanly.
                    stopLocalPlayback();
                    lastExternalPlaying = true;
                } else {
                    lastExternalPlaying = extPlaying;
                    return;
                }
            } else {
                lastExternalPlaying = extPlaying;
            }
            MediaMetadata md = c.getMetadata();
            if (md != null) {
                CharSequence t = md.getText(MediaMetadata.METADATA_KEY_TITLE);
                mediaInfo.title = t == null ? "" : t.toString();
                CharSequence a = md.getText(MediaMetadata.METADATA_KEY_ARTIST);
                if (a == null) a = md.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                mediaInfo.artist = a == null ? "" : a.toString();
                long dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                mediaInfo.durMs = Math.max(0L, dur);
                updateLyricsFromMetadata(md);
                Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                if (art != lastArtwork) {
                    lastArtwork = art;
                    mediaInfo.albumArt = art;
                    startBlurAsync(art);
                }
            }
            if (ps != null) {
                int st = ps.getState();
                mediaInfo.playing = st == PlaybackState.STATE_PLAYING
                        || st == PlaybackState.STATE_BUFFERING;
                long pos = ps.getPosition();
                mediaInfo.posMs = pos > 0L ? pos : 0L;
                mediaInfo.posUptimeMs = SystemClock.uptimeMillis();
            }
        } catch (Throwable ignored) {
        }
        if (localPlayingMode) return;
        notifyMediaUpdated();
        if (sessionFallbackMode) {
            if (queueMode) refreshQueueItems();
            else ensureLocalTab();
        } else {
            ensureQueueTab();
            ensureLocalTab();
        }
    }

    private void updateLyricsFromMetadata(MediaMetadata md) {
        String lyricInfo = "";
        String lyricWhole = "";
        try {
            lyricInfo = safeText(md.getString("lyricInfo"));
            lyricWhole = safeText(md.getString("ucar.media.metadata.LYRICS_WHOLE"));
            MediaDescription desc = md.getDescription();
            Bundle descExtras = desc != null ? desc.getExtras() : null;
            if (descExtras != null) {
                if (lyricInfo.length() == 0) {
                    lyricInfo = bundleText(descExtras, "lyricInfo");
                }
                if (lyricWhole.length() == 0) {
                    lyricWhole = bundleText(descExtras,
                            "ucar.media.metadata.LYRICS_WHOLE");
                }
            }
        } catch (Throwable ignored) {
        }
        String title = mediaInfo.title == null ? "" : mediaInfo.title;
        String artist = mediaInfo.artist == null ? "" : mediaInfo.artist;
        String rawCombined = lyricInfo + "\u0001" + lyricWhole;
        int rawHash = rawCombined.hashCode();
        String cacheKey = title + "|" + artist + "|" + rawHash;
        if (!cacheKey.equals(lyricCacheKey)) {
            lyricCacheKey = cacheKey;
            lyricCache = parseLyrics(lyricInfo, lyricWhole);
        }
        mediaInfo.lyricStore.clear();
        mediaInfo.lyricStore.addAll(lyricCache);
    }

    private static String safeText(String s) {
        return s == null ? "" : s;
    }

    private static String bundleText(Bundle b, String key) {
        if (b == null) return "";
        try {
            Object v = b.get(key);
            if (v == null) return "";
            if (v instanceof CharSequence) return v.toString();
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static List<LyricLine> parseLyrics(String lyricInfo, String whole) {
        String lrc = "";
        String transLrc = "";
        String info = lyricInfo == null ? "" : lyricInfo.trim();
        if (info.length() > 0) {
            if (info.charAt(0) == '{') {
                try {
                    JSONObject obj = new JSONObject(info);
                    String l = obj.optString("lyric", "");
                    String t = obj.optString("translationLyric", "");
                    lrc = l == null ? "" : l;
                    transLrc = t == null ? "" : t;
                } catch (Throwable ignored) {
                    lrc = "";
                }
            } else {
                lrc = info;
            }
        }
        String wholeTrim = whole == null ? "" : whole.trim();
        if (lrc.trim().length() == 0 && wholeTrim.length() > 0) {
            lrc = wholeTrim;
        }
        if (lrc.trim().length() == 0) return Collections.emptyList();
        ArrayList<LyricLine> main = parseLrcLines(lrc);
        if (main.isEmpty()) return Collections.emptyList();
        sortLyrics(main);
        if (transLrc.trim().length() > 0) {
            ArrayList<LyricLine> trans = parseLrcLines(transLrc);
            if (!trans.isEmpty()) {
                sortLyrics(trans);
                mergeTranslations(main, trans);
            }
        }
        return Collections.unmodifiableList(main);
    }

    private static void sortLyrics(ArrayList<LyricLine> list) {
        Collections.sort(list, new Comparator<LyricLine>() {
            @Override
            public int compare(LyricLine a, LyricLine b) {
                if (a == null || b == null) return 0;
                return a.timeMs < b.timeMs ? -1 : (a.timeMs > b.timeMs ? 1 : 0);
            }
        });
    }

    private static void mergeTranslations(ArrayList<LyricLine> main,
                                           ArrayList<LyricLine> trans) {
        int tj = 0;
        int tn = trans.size();
        for (int i = 0; i < main.size(); i++) {
            LyricLine m = main.get(i);
            while (tj < tn && trans.get(tj).timeMs < m.timeMs - 300L) tj++;
            long bestDiff = 301L;
            String bestText = "";
            for (int k = tj; k < tn; k++) {
                LyricLine tr = trans.get(k);
                if (tr.timeMs > m.timeMs + 300L) break;
                long diff = Math.abs(tr.timeMs - m.timeMs);
                if (diff <= 300L && diff < bestDiff && tr.text.length() > 0) {
                    bestDiff = diff;
                    bestText = tr.text;
                }
            }
            if (bestText.length() > 0) {
                main.set(i, new LyricLine(m.timeMs, m.text, bestText));
            }
        }
    }

    private static ArrayList<LyricLine> parseLrcLines(String lrc) {
        ArrayList<LyricLine> out = new ArrayList<>();
        if (lrc == null || lrc.length() == 0) return out;
        String[] lines = lrc.split("\\r?\\n");
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            if (line == null) continue;
            line = line.trim();
            if (line.length() == 0) continue;
            long[] times = new long[16];
            int timeCount = 0;
            int pos = 0;
            int len = line.length();
            while (pos < len && line.charAt(pos) == '[') {
                int close = line.indexOf(']', pos + 1);
                if (close < 0) break;
                long t = parseLrcTime(line.substring(pos + 1, close));
                if (t < 0L) break;
                if (timeCount < times.length) times[timeCount++] = t;
                pos = close + 1;
            }
            if (timeCount == 0) continue;
            String text = pos < len ? line.substring(pos).trim() : "";
            for (int k = 0; k < timeCount; k++) {
                out.add(new LyricLine(times[k], text, ""));
            }
        }
        return out;
    }

    private static long parseLrcTime(String tag) {
        if (tag == null) return -1L;
        String s = tag.trim();
        int c1 = s.indexOf(':');
        if (c1 <= 0) return -1L;
        String minPart = s.substring(0, c1).trim();
        if (!digitsOnly(minPart)) return -1L;
        int minutes = parseIntSafe(minPart);
        if (minutes < 0) return -1L;
        String rest = s.substring(c1 + 1).trim();
        if (rest.length() == 0) return -1L;
        int sep = -1;
        for (int i = 0; i < rest.length(); i++) {
            char ch = rest.charAt(i);
            if (ch == '.' || ch == ':') {
                sep = i;
                break;
            }
        }
        String secPart;
        String fracPart = "";
        if (sep >= 0) {
            secPart = rest.substring(0, sep);
            fracPart = rest.substring(sep + 1);
        } else {
            secPart = rest;
        }
        if (!digitsOnly(secPart)) return -1L;
        int seconds = parseIntSafe(secPart);
        if (seconds < 0) return -1L;
        long millis = 0L;
        if (fracPart.length() > 0) {
            if (!digitsOnly(fracPart)) return -1L;
            if (fracPart.length() == 1) {
                millis = (fracPart.charAt(0) - '0') * 100L;
            } else if (fracPart.length() == 2) {
                millis = parseIntSafe(fracPart) * 10L;
            } else {
                millis = parseIntSafe(fracPart.substring(0, 3));
            }
        }
        return (minutes * 60L + seconds) * 1000L + millis;
    }

    private static boolean digitsOnly(String s) {
        if (s == null || s.length() == 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void startBlurAsync(final Bitmap art) {
        final int gen = ++artworkGen;
        if (art == null) {
            mediaInfo.blurredBg = null;
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final Bitmap blurred = buildBlurred(art);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != artworkGen) return;
                        mediaInfo.blurredBg = blurred;
                        notifyMediaUpdated();
                    }
                });
            }
        }, "carplay-media-blur");
        t.setDaemon(true);
        t.start();
    }

    private static Bitmap buildBlurred(Bitmap art) {
        try {
            final int size = 48;
            Bitmap small = Bitmap.createScaledBitmap(art, size, size, true);
            int[] px = new int[size * size];
            int[] tmp = new int[size * size];
            small.getPixels(px, 0, size, 0, 0, size, size);
            if (small != art && !small.isRecycled()) small.recycle();
            final int radius = 3;
            for (int pass = 0; pass < 2; pass++) {
                blurHorizontal(px, tmp, size, radius);
                blurVertical(tmp, px, size, radius);
            }
            // Darken + subtle cool tint so white overlay text stays readable.
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                int a = (c >>> 24) & 0xFF;
                int r = (int) (((c >> 16) & 0xFF) * 0.34f);
                int g = (int) (((c >> 8) & 0xFF) * 0.35f);
                int b = (int) (((c) & 0xFF) * 0.42f) + 6;
                if (b > 255) b = 255;
                px[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            out.setPixels(px, 0, size, 0, 0, size, size);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "blur failed -> " + t);
            return null;
        }
    }

    private static void blurHorizontal(int[] src, int[] dst, int size, int radius) {
        int win = radius * 2 + 1;
        for (int y = 0; y < size; y++) {
            int row = y * size;
            for (int x = 0; x < size; x++) {
                int a = 0;
                int r = 0;
                int g = 0;
                int b = 0;
                for (int k = -radius; k <= radius; k++) {
                    int xx = x + k;
                    if (xx < 0) xx = 0;
                    else if (xx >= size) xx = size - 1;
                    int c = src[row + xx];
                    a += (c >>> 24) & 0xFF;
                    r += (c >> 16) & 0xFF;
                    g += (c >> 8) & 0xFF;
                    b += c & 0xFF;
                }
                dst[row + x] = ((a / win) << 24) | ((r / win) << 16)
                        | ((g / win) << 8) | (b / win);
            }
        }
    }

    private static void blurVertical(int[] src, int[] dst, int size, int radius) {
        int win = radius * 2 + 1;
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                int a = 0;
                int r = 0;
                int g = 0;
                int b = 0;
                for (int k = -radius; k <= radius; k++) {
                    int yy = y + k;
                    if (yy < 0) yy = 0;
                    else if (yy >= size) yy = size - 1;
                    int c = src[yy * size + x];
                    a += (c >>> 24) & 0xFF;
                    r += (c >> 16) & 0xFF;
                    g += (c >> 8) & 0xFF;
                    b += c & 0xFF;
                }
                dst[y * size + x] = ((a / win) << 24) | ((r / win) << 16)
                        | ((g / win) << 8) | (b / win);
            }
        }
    }

    // ---------------------------------------------------------------------
    // Disconnect
    // ---------------------------------------------------------------------

    public void disconnect() {
        disconnectInternal(true);
    }

    public void release() {
        disconnectInternal(true);
        releaseLocalPlayer();
    }

    private void disconnectInternal(boolean notify) {
        connectionGen++;
        localQueryGen++;
        sessionFallbackMode = false;
        releaseLocalPlayer();
        localTracks.clear();
        final MediaBrowser b = browser;
        browser = null;
        final MediaController c = controller;
        controller = null;
        if (c != null) {
            try {
                c.unregisterCallback(controllerCallback);
            } catch (Throwable ignored) {
            }
        }
        if (b != null) {
            unsubscribeQuietly(rootId);
            unsubscribeQuietly(currentParentId);
            try {
                b.disconnect();
            } catch (Throwable ignored) {
            }
        }
        connected = false;
        rootLoaded = false;
        queueTabAdded = false;
        queueMode = false;
        rootId = null;
        currentParentId = null;
        currentTitle = "";
        activeTabIndex = -1;
        rootTabs.clear();
        items.clear();
        navStack.clear();
        statusText = "";
        lastArtwork = null;
        mediaInfo.albumArt = null;
        mediaInfo.blurredBg = null;
        mediaInfo.lyricStore.clear();
        mediaInfo.playing = false;
        mediaInfo.title = "";
        mediaInfo.artist = "";
        if (notify) {
            notifyConnectionChanged();
            notifyBrowseUpdated();
        }
    }

    private void notifyBrowseUpdated() {
        Listener l = listener;
        if (l != null) l.onBrowseUpdated();
    }

    private void notifyMediaUpdated() {
        Listener l = listener;
        if (l != null) l.onMediaUpdated(mediaInfo);
    }

    private void notifyConnectionChanged() {
        Listener l = listener;
        if (l != null) l.onConnectionStateChanged(statusText);
    }
}
