package com.n.ocarhost.carui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Toast;

import com.n.ocarhost.SurfaceProvider;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Self-drawn 60fps Apple CarPlay UI. Zero allocations in onDraw(). */
public class CarPlayDesktopView extends View {
    private static final String TAG = "CARUI";

    public static final int OVERLAY_NONE = 0;
    public static final int OVERLAY_NOW_PLAYING = 1;
    public static final int OVERLAY_SETTINGS = 2;
    public static final int OVERLAY_PHONE = 3;
    public static final int OVERLAY_MUSIC_BROWSE = 4;
    public static final int OVERLAY_EMBEDDED_APP = 5;

    public interface EmbeddedAppHost {
        void setEmbeddedAppVisible(boolean visible, int leftPx, int topPx,
                                   int widthPx, int heightPx, float cornerRadiusPx);
        void setEmbeddedAppCard(boolean visible, int leftPx, int topPx,
                                int widthPx, int heightPx, float cornerRadiusPx);
        void onEmbeddedAppStateChanged(boolean active, int appLeft, int appRight);
    }

    private EmbeddedAppHost embeddedAppHost;

    public void setEmbeddedAppHost(EmbeddedAppHost host) {
        embeddedAppHost = host;
    }

    private String lastEmbeddedPkg = "";
    private long lastAmapRestoreMs;
    private boolean autoAmapLaunched;
    private boolean dashCardShowing;
    private int dashCardL;
    private int dashCardT;
    private int dashCardW;
    private int dashCardH;

    private static final class GridEntry {
        final String id;
        final String label;
        final String pkg;
        final boolean isCustom;
        String gridLabel;

        GridEntry(String id, String label, String pkg, boolean isCustom) {
            this.id = id;
            this.label = label;
            this.pkg = pkg;
            this.isCustom = isCustom;
            this.gridLabel = label;
        }
    }

    private int pageCount = 3;
    private final List<GridEntry> gridEntries = new ArrayList<>();
    private static final String[] WALLPAPER_LABELS = {
            "原厂玻璃", "琉璃蓝", "丁香紫", "绯红", "暖棕", "曜石黑"
    };
    private static final float[] BAR_OFFSETS = {0f, 0.5f, 0.32f, 0.5f, 0.1f};

    private static final String PKG_AMAP = "com.autonavi.minimap";
    private static final String PKG_QQMUSIC = "com.tencent.qqmusic";
    private static final String PKG_QISHUI = "com.luna.music";
    private static final String PKG_AURAPLAY = "btm.m.auraplayer";
    private static final String PKG_AURAPLAY_SHARE = "btm.m.auraplayer.share";
    private static final String PKG_HEYTAP = "com.heytap.music";
    private static final String PKG_MIUI = "com.miui.player";
    private static final String PKG_NETEASE = "com.netease.cloudmusic";
    private static final String PKG_KUGOU = "com.kugou.android";
    private static final String PKG_KUWO = "cn.kuwo.player";
    private static final String PKG_MIGU = "cmccwm.mobilemusic";
    private static final String PKG_XIMALAYA = "com.ximalaya.ting.android";
    private static final String PKG_BAIDUMAP = "com.baidu.BaiduMap";
    private static final String PKG_TENCENTMAP = "com.tencent.map";
    private static final String PKG_WEATHER = "com.coloros.weather2";
    private static final String[] SHORT_VIDEO_PKGS = {
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.ss.android.ugc.live",
            "com.ss.android.yumme.video",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "com.gifshow.kuaishou.bamboo"
    };
    private static final String[] PKG_MUSIC_PREFERENCE = {
            PKG_HEYTAP, PKG_MIUI, PKG_NETEASE
    };
    private static final String LAUNCH_APP_PREFIX = "__carplay_launch_app__:";
    private static final java.util.Set<String> LANDSCAPE_ADAPTED_PKGS =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static final int SLOT_APP = 0;
    private static final int SLOT_NOWPLAYING = 1;
    private static final int SLOT_SETTINGS = 2;

    // Hit categories.
    private static final int HIT_NONE = 0;
    private static final int HIT_GRID = 1;
    private static final int HIT_DOCK = 2;
    private static final int HIT_HOME = 3;
    private static final int HIT_MAP = 4;
    private static final int HIT_QUICK_HOME = 5;
    private static final int HIT_QUICK_WORK = 6;
    private static final int HIT_APPEARANCE = 7;
    private static final int HIT_MEDIA = 8;
    private static final int HIT_NOW_CARD = 9;
    private static final int HIT_DOT = 10;
    private static final int HIT_OVERLAY_BACK = 11;
    private static final int HIT_OVERLAY_MEDIA = 12;
    private static final int HIT_SET_DARK = 13;
    private static final int HIT_SET_LIGHT = 14;
    private static final int HIT_SWATCH = 15;
    private static final int HIT_DOCK_LEFT = 16;
    private static final int HIT_DOCK_RIGHT = 17;
    private static final int HIT_QUICK_SEARCH = 20;
    private static final int HIT_PHONE_TAB0 = 21;
    private static final int HIT_PHONE_TAB1 = 22;
    private static final int HIT_PHONE_KEY = 23;
    private static final int HIT_PHONE_CALL = 24;
    private static final int HIT_PHONE_BACKSPACE = 25;
    private static final int HIT_PHONE_QUICK = 26;
    private static final int HIT_BANNER = 27;
    private static final int HIT_BROWSE_TAB = 28;
    private static final int HIT_BROWSE_ROW = 29;
    private static final int HIT_BROWSE_NOW = 30;
    private static final int HIT_NOW_PROGRESS = 31;
    private static final int HIT_DOCK_BACK = 32;
    private static final int HIT_CALENDAR = 33;
    private static final int HIT_CALL_ANSWER = 34;
    private static final int HIT_CALL_HANGUP = 35;
    private static final int HIT_PHONE_TAB2 = 36;
    private static final int HIT_PHONE_ROW = 37;
    private static final int HIT_SETTINGS_APPS = 38;
    private static final int HIT_SETTINGS_APP_ROW = 39;
    private static final int HIT_SET_AUTO = 40;
    private static final int HIT_SET_ICON = 41;
    private static final int HIT_SET_TOGGLE = 42;
    private static final int HIT_SET_TEXTSCALE = 43;
    private static final int HIT_STACK_TOGGLE = 44;
    private static final int HIT_WIDGET_PLAY = 45;
    private static final int HIT_WIDGET_NEXT = 46;
    private static final int HIT_WIDGET_SCHEDULE = 47;
    private static final int HIT_WIDGET_MEDIA = 48;
    private static final int HIT_CALL_MUTE = 49;
    private static final int HIT_OVERLAY_QUEUE = 50;
    private static final int HIT_OVERLAY_FAV = 51;
    private static final int HIT_SETTINGS_APP_UP = 52;
    private static final int HIT_SETTINGS_APP_DOWN = 53;
    private static final int HIT_SETTINGS_APPS_RESET = 54;

    private static final String[] PHONE_TAB_LABELS = {
            "最近通话", "通讯录", "拨号盘"
    };
    private static final String[] CALL_TYPE_LABELS = {
            "", "来电", "呼出", "未接"
    };
    private static final int[] CONTACT_BADGE_COLORS = {
            0xFF34C759, 0xFF0A84FF, 0xFFFF9500, 0xFFAF52DE,
            0xFFFF375F, 0xFF5AC8FA, 0xFFFFCC00, 0xFF5856D6
    };

    private static final String[] PHONE_KEY_LABELS = {
            "1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"
    };
    private static final String[] QUICK_DIAL_LABELS = {
            "紧急呼叫", "急救中心", "交通事故", "中国移动"
    };
    private static final String[] QUICK_DIAL_NUMS = {
            "110", "120", "122", "10086"
    };
    private static final String SIRI_CAPTION = "请说出您的指令…";

    private final Context context;
    private final Activity hostActivity;
    private final int displayId;
    private final CarPlayTheme theme;
    private final CarPlaySystemState sysState;
    private final CarPlayTtsAnnouncer ttsAnnouncer;
    private CarPlaySystemState.Snapshot snap;

    private final Handler uiHandler;
    private final Choreographer choreographer;

    // Pre-allocated drawing objects (never allocated in onDraw).
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bold = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint medium = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tmpPath = new Path();
    private final Path mapRoutePath = new Path();
    private final RectF tmpRect = new RectF();

    // iOS 27 Liquid Glass pre-allocated render state (zero allocation in onDraw).
    private final Path glassClipPath = new Path();
    private final Rect glassSrcRect = new Rect();
    private final RectF glassTmpRect = new RectF();
    private final RectF glassShapeRect = new RectF();
    private final Paint glassBmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint glassRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassTintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassPressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix glassShaderMatrix = new Matrix();
    private LinearGradient glassSheenShader;
    private LinearGradient glassRimShader;
    private LinearGradient dockRimShader;
    private final Paint dockRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RadialGradient siriAuraShader;
    private final Matrix siriAuraMatrix = new Matrix();
    private final Paint siriAuraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Bitmap blurredWp;
    private Bitmap siriOrbBmp;
    private int siriOrbPx = -1;
    private boolean assetsDarkApplied = true;
    private float pageOffsetX;

    // Icon providers (separate instances so each cache holds one exact size).
    private final CarPlayIcons dockIcons;
    private final CarPlayIcons gridIcons;
    private final CarPlayIcons overlayIcons;
    private final CarPlayIcons bannerIcons;
    private final CarPlayIcons glassIcons;

    private Bitmap wallpaper;
    private final Bitmap[] dockBitmaps = new Bitmap[3];
    private Bitmap[] gridBitmaps = new Bitmap[0];
    private Bitmap overlayArtwork;
    private String overlayArtId = "";
    private int overlayArtLoadedPx = -1;
    private final Bitmap[] swatchBitmaps = new Bitmap[CarPlayTheme.WALLPAPER_COUNT];
    private int swatchLoadedPx = -1;
    private boolean swatchLoadedDark = true;

    // Layout.
    private int layoutW;
    private int layoutH;
    private boolean layoutDockRight;
    private float dockW;
    private float contentLeft;
    private float contentRight;
    private float contentW;
    private float contentH;
    private float pagePad;
    private float indicatorH;
    private float radiusCard;
    private final RectF contentRect = new RectF();
    private final RectF dockRect = new RectF();
    private float dockRadius;
    private float dockClockSize;
    private float clockBaselineY;
    private float statusRowY;
    private final RectF batteryRect = new RectF();
    private float dockIconSize;
    private int dockIconPx = 64;
    private final float[] slotCy = new float[3];
    private final RectF[] slotPillRect = new RectF[3];
    private final RectF[] slotHitRect = new RectF[3];
    private final RectF homeButtonRect = new RectF();
    private final RectF dockBackRect = new RectF();

    // Page-local rects (relative to content area, x 0..contentW, y 0..contentH).
    private final RectF mapRect = new RectF();
    private final RectF calendarCardRect = new RectF();
    private final RectF nowCardRect = new RectF();
    private final RectF appearancePillRect = new RectF();
    private final RectF quickHomeRect = new RectF();
    private final RectF quickWorkRect = new RectF();
    private final RectF quickSearchRect = new RectF();
    private final RectF widgetLeftRect = new RectF();
    private final RectF widgetCenterRect = new RectF();
    private final RectF widgetRightTopRect = new RectF();
    private final RectF widgetRightBottomRect = new RectF();
    private final RectF widgetPlayRect = new RectF();
    private final RectF widgetNextRect = new RectF();
    private final RectF widgetMediaArtRect = new RectF();
    private final SpringPhysics.Spring1D widgetPlayPress =
            new SpringPhysics.Spring1D(0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
    private final SpringPhysics.Spring1D widgetNextPress =
            new SpringPhysics.Spring1D(0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
    private static final String WIDGET_FOOTER_TEXT = "60fps · 液态玻璃";
    private float widgetScheduleBadgeSize;
    private float widgetScheduleTitleSize;
    private float widgetScheduleSubSize;
    private float widgetScheduleBadgeMaxW;
    private float widgetScheduleTitleMaxW;
    private float widgetScheduleSubMaxW;
    private float widgetMediaTitleSize;
    private float widgetMediaSubSize;
    private float widgetMediaTitleMaxW;
    private String widgetTempText = "0.0°C";
    private String widgetSignalText = "信号 2/4 · 蜂窝";
    private String widgetBatteryPctText = "80%";
    private String widgetScheduleBadge = "";
    private String widgetScheduleTitle = "";
    private String widgetScheduleSub = "";
    private String widgetMediaTitle = "";
    private String widgetMediaSub = "";
    private float lastWidgetTempC = Float.NaN;
    private int lastWidgetBatteryPct = -1;
    private int lastWidgetSignalLevel = -1;
    private boolean lastWidgetWifi = false;
    private final RectF mediaPrevRect = new RectF();
    private final RectF mediaPlayRect = new RectF();
    private final RectF mediaNextRect = new RectF();
    private float nowCardPad;
    private float nowTitleSize;
    private float nowArtistSize;
    private float nowTitleMaxW;
    private float calPadC;
    private float calTitleSize;
    private float calTimeSize;
    private float calContentX;
    private float calTitleMaxW;
    private float calTimeMaxW;
    private float calAccentGap;
    private final RectF calBadgeRect = new RectF();
    private final RectF stackToggleRect = new RectF();
    private float liveBadgeSize;
    private float liveTitleSize;
    private float liveSubSize;
    private float liveBadgeMaxW;
    private float liveTitleMaxW;
    private float liveSubMaxW;
    private String calCardTitle = "";
    private String calCardTime = "";
    private String calCard2Title = "";
    private String calCard2Time = "";
    private float nowBarsW;
    private float nowBarsH;
    private int gridIconPx = 96;
    private float gridLabelSize;
    private RectF[] gridCellRect = new RectF[0];
    private float[] gridIconCx = new float[0];
    private float[] gridIconCy = new float[0];
    private float dotCx;
    private float dotCy;
    private float dotSpacing;
    private float dotBaseR;
    private RectF[] dotRect = new RectF[0];

    // Overlay layout (content-local).
    private final RectF overlayBackRect = new RectF();
    private float overlayBackTextSize;
    private int overlayArtPx = 200;
    private float overlayArtCx;
    private float overlayArtCy;
    private float overlayTitleSize;
    private float overlayArtistSize;
    private float overlayTitleY;
    private float overlayArtistY;
    private float overlayLyric1Size;
    private float overlayLyric2Size;
    private float overlayLyric1Y;
    private float overlayLyric2Y;
    private float overlayLyricMaxW;
    private int lastLyricIndex = -1;
    private String lastLyricRaw1;
    private String lastLyricRaw2;
    private String cachedLyricLine1 = "";
    private String cachedLyricLine2 = "";
    private final RectF overlayProgressRect = new RectF();
    private float overlayBarsBottom;
    private float overlayBarW;
    private float overlayBarsMaxH;
    private final RectF overlayPrevRect = new RectF();
    private final RectF overlayPlayRect = new RectF();
    private final RectF overlayNextRect = new RectF();
    private final RectF overlayQueueBtnRect = new RectF();
    private final RectF overlayFavBtnRect = new RectF();
    private boolean currentTrackFav = false;
    private String lastFavTrackTitle = null;
    private float overlayButtonCy;
    private final RectF overlayBadgeRect = new RectF();
    private float overlayBadgeTextSize;
    private float overlayTimeSize;
    private float overlayTimeY;
    private final char[] timeBuf = new char[16];

    // Phone template layout (content-local, precomputed in layoutOverlays).
    private int phoneTab = 0;
    private final char[] dialDigits = new char[24];
    private final char[] dialDisplay = new char[32];
    private int dialLen = 0;
    private int dialDisplayLen = 0;
    private final RectF phoneTab0Rect = new RectF();
    private final RectF phoneTab1Rect = new RectF();
    private final RectF phoneTab2Rect = new RectF();
    private final RectF phoneTabsBgRect = new RectF();
    private float phoneTitleSize;
    private float phoneTitleX;
    private float phoneTitleBaselineY;
    private float phoneTabTextSize;
    private final RectF phoneDialBoxRect = new RectF();
    private float phoneDialTextSize;
    private final RectF phoneCallRect = new RectF();
    private final RectF phoneBackspaceRect = new RectF();
    private float phoneCallTextSize;
    private final float[] phoneKeyCx = new float[12];
    private final float[] phoneKeyCy = new float[12];
    private float phoneKeyR;
    private float phoneKeyTextSize;
    private final RectF[] phoneQuickRect = new RectF[4];
    private float phoneQuickLabelSize;
    private float phoneQuickNumSize;
    private final SpringPhysics.Spring1D[] phoneKeyPress = new SpringPhysics.Spring1D[12];
    private final SpringPhysics.Spring1D[] phoneQuickPress = new SpringPhysics.Spring1D[4];
    private final SpringPhysics.Spring1D[] phoneActionPress = new SpringPhysics.Spring1D[3];

    // Phone recents / contacts overlay data (loaded off the UI thread).
    private final List<CarPlayPhoneManager.CallLogItem> phoneRecents = new ArrayList<>();
    private final List<CarPlayPhoneManager.ContactItem> phoneContacts = new ArrayList<>();
    private String[] phoneRecentTitle = new String[0];
    private String[] phoneRecentSub = new String[0];
    private String[] phoneRecentTime = new String[0];
    private int[] phoneRecentType = new int[0];
    private String[] phoneContactTitle = new String[0];
    private String[] phoneContactSub = new String[0];
    private String[] phoneContactBadge = new String[0];
    private int[] phoneContactColor = new int[0];
    private int phoneRecentCount;
    private int phoneContactCount;
    private boolean phoneRecentsLoaded = true;
    private boolean phoneContactsLoaded = true;
    private int phoneLoadGeneration;
    private float phoneListTop;
    private float phoneListBottom;
    private float phoneListLeft;
    private float phoneListRight;
    private float phoneListH;
    private float phoneRowH;
    private float phoneRowPad;
    private float phoneRowIconSize;
    private float phoneRowTextX;
    private float phoneRowTextMaxW;
    private float phoneRecentTitleMaxW;
    private float phoneRowTimeMaxW;
    private float phoneListTitleSize;
    private float phoneListSubSize;
    private float phoneListTimeSize;
    private float phoneMaxScroll;
    private boolean phoneDragging;
    private boolean phoneCanScroll;
    private float phoneDragStartScroll;

    // Live call card (incoming / active call).
    private int callState = CarPlayPhoneManager.CALL_STATE_IDLE;
    private String callCallerName = "";
    private String callCallerNumber = "";
    private String callTitle = "";
    private String callSub = "";
    private final RectF callBannerRect = new RectF();
    private final RectF callHangupRect = new RectF();
    private final RectF callAnswerRect = new RectF();
    private final RectF callMuteRect = new RectF();
    private long callConnectedAtMs = 0L;
    private long callDurationSeconds = -1L;
    private String callDurationText = "00:00";
    private boolean callMicMuted = false;
    private float callTitleSize = 22f;
    private float callSubSize = 14f;
    private float callButtonTextSize = 13f;
    private float callPadX = 24f;
    private float callTextX;
    private float callTitleMaxW;
    private boolean phoneReceiverRegistered;

    // Top spring banner (CPUIBannerTransitionAnimator style).
    private final SpringPhysics.Spring1D bannerSpring =
            new SpringPhysics.Spring1D(0f, 360f, 34f);
    private String bannerTitle = "";
    private String bannerSub = "";
    private String bannerRawTitle = "";
    private String bannerRawSub = "";
    private String bannerIconId = "";
    private Bitmap bannerIcon;
    private int bannerIconPx = 64;
    private long bannerHideAtMs = 0L;
    private boolean bannerIsMedia = false;
    private String bannerSpeakText = "";
    private boolean bannerIsMessage = false;
    private float bannerH = 0f;
    private float bannerRestTop = 0f;
    private float bannerTitleSize = 18f;
    private float bannerSubSize = 14f;
    private float bannerIconSize = 40f;
    private float bannerPadX = 16f;
    private float bannerMaxW = 520f;
    private float bannerMinW = 260f;
    private float bannerTitleMaxW = 0f;
    private final RectF bannerRect = new RectF();

    // Voice / Siri orb overlay.
    private final SpringPhysics.Spring1D siriSpring =
            new SpringPhysics.Spring1D(0f, 320f, 30f);
    private boolean siriActive = false;
    private boolean longPressPending = false;
    private boolean longPressTriggered = false;
    private boolean siriDismissOnUp = false;

    // Settings layout (content-local).
    private final RectF settingsPanelRect = new RectF();
    private final RectF[] settingsRowRects = new RectF[13];
    private final RectF[] settingsSwitchRect = new RectF[13];
    private final RectF[] settingsTextScaleRect = new RectF[4];
    private final RectF settingsIconDefaultRect = new RectF();
    private final RectF settingsIconDarkRect = new RectF();
    private final RectF settingsIconClearRect = new RectF();
    private final RectF settingsShiftA = new RectF();
    private final RectF settingsShiftB = new RectF();
    private final RectF settingsShiftC = new RectF();
    private final RectF settingsShiftD = new RectF();
    private final SpringPhysics.Spring1D settingsScrollSpring =
            new SpringPhysics.Spring1D(0f, 180f, 26f);
    private float settingsRowH;
    private float settingsWallRowH;
    private float settingsMaxScroll;
    private boolean settingsDragging;
    private boolean settingsCanScroll;
    private float settingsDragStartScroll;
    private float settingsPadX;
    private float settingsPadY;
    private float settingsLabelSize;
    private float settingsSmallSize;
    private float settingsFooterSize;
    private float settingsFooterY;
    private String settingsFooter = "";
    private String settingsAppsSummary = "已添加 0 个应用  >";
    private String versionTag = "V2.1.32";
    private int settingsSubPage = 0;
    private final RectF settingsAutoRect = new RectF();
    private final RectF settingsDarkRect = new RectF();
    private final RectF settingsLightRect = new RectF();
    private final RectF[] swatchSquareRect = new RectF[CarPlayTheme.WALLPAPER_COUNT];
    private float swatchPx;
    private float swatchLabelY;
    private final RectF settingsDockLeftRect = new RectF();
    private final RectF settingsDockRightRect = new RectF();
    private int savedRingerMode = -1;
    private Typeface normalMediumTypeface;

    // In-car custom apps manager list.
    private final List<CarPlayCustomApps.AppEntry> managerApps = new ArrayList<>();
    private Bitmap[] managerIcons = new Bitmap[0];
    private String[] managerTitle = new String[0];
    private String[] managerSub = new String[0];
    private boolean[] managerEnabled = new boolean[0];
    private boolean managerAppsLoaded = false;
    private int managerLoadGeneration = 0;
    private float managerListTop;
    private float managerListBottom;
    private float managerListLeft;
    private float managerListRight;
    private float managerListH;
    private float managerRowH;
    private float managerRowPad;
    private float managerIconSize;
    private int managerIconPx = 48;
    private float managerTextX;
    private float managerTextMaxW;
    private float managerTitleSize;
    private float managerSubSize;
    private float managerSwitchW;
    private float managerSwitchH;
    private float managerSwitchRight;
    private float managerOrderBtnSize;
    private float managerOrderGap;
    private float managerOrderUpRight;
    private float managerOrderDownRight;
    private final RectF managerResetRect = new RectF();
    private float managerMaxScroll;
    private boolean managerDragging;
    private boolean managerCanScroll;
    private float managerDragStartScroll;

    // Slot model.
    private final String[] slotIds = new String[3];
    private final String[] slotLabels = new String[3];
    private final String[] slotPackages = new String[3];
    private final int[] slotKinds = new int[3];
    private int activeSlot = -1;

    // Springs.
    private final SpringPhysics.Spring1D pageSpring =
            new SpringPhysics.Spring1D(0f, SpringPhysics.PAGE_STIFF, SpringPhysics.PAGE_DAMP);
    private final SpringPhysics.Spring1D zoomSpring =
            new SpringPhysics.Spring1D(0f, SpringPhysics.ZOOM_STIFF, SpringPhysics.ZOOM_DAMP);
    private final SpringPhysics.Spring1D barsEnergy =
            new SpringPhysics.Spring1D(0f, 240f, 26f);
    private final SpringPhysics.Spring1D homeMorph =
            new SpringPhysics.Spring1D(0f, 300f, 30f);
    private final SpringPhysics.Spring1D homePress =
            new SpringPhysics.Spring1D(0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
    private final SpringPhysics.Spring1D dockBackPress =
            new SpringPhysics.Spring1D(0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
    private SpringPhysics.Spring1D[] gridPress = new SpringPhysics.Spring1D[0];
    private final SpringPhysics.Spring1D[] dockPress = new SpringPhysics.Spring1D[3];
    private final SpringPhysics.Spring1D[] mediaPress = new SpringPhysics.Spring1D[3];
    private final SpringPhysics.Spring1D[] overlayPress = new SpringPhysics.Spring1D[3];

    // Overlay / transition state.
    private int activeOverlay = OVERLAY_NONE;
    private boolean zoomClosing;
    private float zoomOriginX;
    private float zoomOriginY;
    private float barPhase;

    // Synced media strings.
    private CarPlaySystemState.Snapshot lastSyncedSnapshot;
    private String lastAlarmText = "";
    private String lastCalWeekday;
    private String lastCalDay;
    private String lastMediaTitle;
    private String lastMediaArtist;
    private String lastMediaPkg;
    private String nowCardTitle = "";
    private String nowCardArtist = "";
    private String overlayTitle = "";
    private String overlayArtist = "";
    private String overlayBadge = "正在播放";

    // Music browser overlay (MediaBrowserService + CPTabBar/CPList style).
    private CarPlayMediaBrowser mediaBrowser;
    private final CarPlayMediaBrowser.Listener mediaListener =
            new CarPlayMediaBrowser.Listener() {
                @Override
                public void onBrowseUpdated() {
                    refreshBrowseStrings();
                    if (attached) {
                        invalidate();
                        ensureFrame();
                    }
                }

                @Override
                public void onMediaUpdated(CarPlayMediaBrowser.MediaInfo info) {
                    updateMediaStrings();
                    refreshBrowseStrings();
                    if (isMediaPlaying()) ensureFrame();
                    if (attached) invalidate();
                }

                @Override
                public void onConnectionStateChanged(String statusText) {
                    refreshBrowseStrings();
                    if (attached) invalidate();
                }
            };
    private final SpringPhysics.Spring1D listScrollSpring =
            new SpringPhysics.Spring1D(0f, 180f, 26f);
    private boolean returnToMusicBrowse;
    private boolean browseDragging;
    private boolean browseCanScroll;
    private float browseDragStartScroll;
    private float browseMaxScroll;
    private float browseOverscrollMax = 180f;
    private float browseListTop;
    private float browseListBottom;
    private float browseListLeft;
    private float browseListRight;
    private float browseListH;
    private float browseRowH;
    private float browseRowPad;
    private float browseIconSize;
    private int browseIconPx = 48;
    private float browseTitleSize;
    private float browseSubSize;
    private float browseTabTextSize;
    private float browseHeaderTitleSize;
    private float browseHeaderBaselineY;
    private float browseBarLeft;
    private float browseBarRight;
    private float browseTabTop;
    private float browseTabH;
    private float browseNowTextSize;
    private float browseNowTextW;
    private float browseNowTextLeft;
    private float browseNowBarsX;
    private float browseNowBarsBottom;
    private float browseBarW;
    private float browseBarH;
    private float browseRowIconLeft;
    private float browseRowTextX;
    private float browseRowTextMaxW;
    private float browseRowChevronX;
    private float browseRowChevronSize;
    private final RectF browseNowRect = new RectF();
    private final RectF[] browseTabRect = new RectF[4];
    private boolean browseShowTabs;
    private int browseTabCount;
    private int browseTabActive;
    private final String[] browseTabTitles = new String[4];
    private String browseHeaderText = "";
    private String browseEmptyText = "";
    private String[] browseRowTitle = new String[0];
    private String[] browseRowSub = new String[0];
    private Bitmap[] browseRowIcon = new Bitmap[0];
    private boolean[] browseRowBrowsable = new boolean[0];
    private boolean[] browseRowPlayable = new boolean[0];
    private boolean[] browseRowActive = new boolean[0];
    private int browseRowCount;
    private final CarPlayIcons browseIcons;
    private String mediaAppIconId = "music";

    // Now Playing seek drag + Dashboard album art.
    private boolean seekDragging;
    private float seekFrac;
    private final RectF overlayProgressHitRect = new RectF();
    private final RectF nowCardArtRect = new RectF();
    private float nowCardArtSize;
    private float nowCardTextX;

    // Hardware key / rotary focus.
    private boolean focusModeActive;
    private int focusTarget = HIT_NONE;
    private final RectF focusDrawRect = new RectF();

    // Touch / drag.
    private VelocityTracker velocityTracker;
    private float downX;
    private float downY;
    private boolean pointerDown;
    private boolean dragging;
    private float dragStartPage;
    private int pressedCategory = HIT_NONE;
    private int pressedIndex = -1;
    private float touchSlop;

    // Choreographer / on-demand frame loop.
    private boolean attached;
    private boolean frameScheduled;
    private boolean clockScheduled;
    private long lastFrameTimeNanos;

    private final CarPlaySystemState.Listener stateListener =
            new CarPlaySystemState.Listener() {
                @Override
                public void onStateChanged(CarPlaySystemState.Snapshot s) {
                    uiHandler.post(stateChangedRunnable);
                }
            };

    private final CarPlayCustomApps.ChangeListener customAppsListener =
            new CarPlayCustomApps.ChangeListener() {
                @Override
                public void onCustomAppsChanged() {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            reloadCustomApps();
                        }
                    });
                }
            };

    // Dashboard Smart Stack (Live Activity + Calendar).
    private CarPlayNotificationListener.LiveActivityState liveActivity;
    private CarPlayNotificationListener.LiveActivityState synthLiveActivity;
    private String synthLiveKey = "";
    private boolean preferCalendarOverLive = false;
    private String liveTitleText = "";
    private String liveSubText = "";
    private String liveBadgeText = "";

    private final CarPlayNotificationListener.MessageListener messageListener =
            new CarPlayNotificationListener.MessageListener() {
                @Override
                public void onMessageNotification(final String pkg,
                                                  final String appLabel,
                                                  final String sender,
                                                  final String text) {
                    final String label = appLabel == null ? "" : appLabel;
                    final String from = sender == null ? "" : sender;
                    final String body = text == null ? "" : text;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!attached) return;
                            if (theme.isDrivingFocus()) return;
                            String speakText = label + "，"
                                    + (from.length() == 0 ? "" : from + "说：")
                                    + body;
                            bannerSpeakText = speakText;
                            bannerIsMessage = true;
                            if (theme.isMessageBannersEnabled()) {
                                String title = from.length() == 0
                                        ? label : label + " · " + from;
                                showBanner("messages", title,
                                        body + "  (点按播报)", 5500L);
                            }
                            if (theme.isAutoAnnounceMessages()) {
                                ttsAnnouncer.speak(speakText);
                            }
                        }
                    });
                }
            };

    private final CarPlayNotificationListener.LiveActivityListener liveActivityListener =
            new CarPlayNotificationListener.LiveActivityListener() {
                @Override
                public void onLiveActivityChanged(
                        final CarPlayNotificationListener.LiveActivityState state) {
                    Runnable r = new Runnable() {
                        @Override
                        public void run() {
                            applyLiveActivity(state);
                            if (attached) invalidate();
                        }
                    };
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        r.run();
                    } else {
                        uiHandler.post(r);
                    }
                }
            };

    private final BroadcastReceiver phoneStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            CarPlayPhoneManager.updateFromIntent(context, intent);
            refreshCallStatus();
        }
    };

    private final Runnable phonePollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!attached) return;
            refreshCallStatus();
            uiHandler.postDelayed(this, 500L);
        }
    };

    private final Runnable siriAutoDismissRunnable = new Runnable() {
        @Override
        public void run() {
            dismissSiri();
        }
    };

    private final Runnable stateChangedRunnable = new Runnable() {
        @Override
        public void run() {
            syncFromSnapshot(true);
            boolean active = isMediaPlaying()
                    || hasActiveSprings() || siriActive;
            if (active) {
                ensureFrame();
                invalidate();
            } else if (attached && !clockScheduled && !frameScheduled) {
                if (isWidgetsPageVisible()) ensureFrame();
                else scheduleClockTick();
            }
        }
    };

    private final Runnable bannerHideRunnable = new Runnable() {
        @Override
        public void run() {
            if (bannerSpring.target > 0.5f) {
                bannerSpring.target = 0f;
                ensureFrame();
                invalidate();
            }
        }
    };

    private final Runnable homeLongPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (!pointerDown || !longPressPending) return;
            longPressPending = false;
            longPressTriggered = true;
            releasePresses();
            activateSiri();
        }
    };

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            if (!attached) return;
            clockScheduled = false;
            syncFromSnapshot(false);
            if (isMediaPlaying() || siriActive
                    || !bannerSpring.isSettled() || !siriSpring.isSettled()
                    || isWidgetsPageVisible()) {
                ensureFrame();
            } else {
                invalidate();
                scheduleClockTick();
            }
        }
    };

    private final Choreographer.FrameCallback frameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    frameScheduled = false;
                    if (!attached) return;
                    long dtNs = lastFrameTimeNanos == 0L
                            ? 16666667L : frameTimeNanos - lastFrameTimeNanos;
                    lastFrameTimeNanos = frameTimeNanos;
                    float dt = dtNs / 1000000000f;
                    if (dt < 0.001f) dt = 0.001f;
                    if (dt > 0.033f) dt = 0.033f;
                    syncFromSnapshot(false);
                    boolean active = stepAnimations(dt);
                    invalidate();
                    if (active) {
                        scheduleFrame();
                    } else {
                        lastFrameTimeNanos = 0L;
                        syncDashboardLiveMap();
                        scheduleClockTick();
                    }
                }
            };

    public CarPlayDesktopView(Context context, int displayId) {
        this(context, displayId, context instanceof Activity ? (Activity) context : null);
    }

    public CarPlayDesktopView(Context context, int displayId, Activity hostActivity) {
        super(context);
        this.context = context;
        this.displayId = displayId;
        this.hostActivity = hostActivity;
        this.theme = new CarPlayTheme(context);
        this.sysState = new CarPlaySystemState(context);
        this.ttsAnnouncer = new CarPlayTtsAnnouncer(context);
        this.dockIcons = new CarPlayIcons(context);
        this.gridIcons = new CarPlayIcons(context);
        this.overlayIcons = new CarPlayIcons(context);
        this.bannerIcons = new CarPlayIcons(context);
        this.glassIcons = new CarPlayIcons(context);
        this.browseIcons = new CarPlayIcons(context);
        this.assetsDarkApplied = theme.isDarkMode();
        this.uiHandler = new Handler(Looper.getMainLooper());
        this.choreographer = Choreographer.getInstance();
        try {
            String vn = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
            if (vn != null && vn.length() > 0) versionTag = "V" + vn;
        } catch (Throwable ignored) {
        }

        bold.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        normalMediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        medium.setTypeface(normalMediumTypeface);
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        bitmapPaint.setFilterBitmap(true);

        setLayerType(LAYER_TYPE_NONE, null);
        setFocusable(true);
        setFocusableInTouchMode(true);
        touchSlop = Math.max(6f, ViewConfiguration.get(context).getScaledTouchSlop() * 0.65f);

        for (int i = 0; i < 3; i++) {
            dockPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
            mediaPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
            overlayPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
            slotPillRect[i] = new RectF();
            slotHitRect[i] = new RectF();
        }
        for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
            swatchSquareRect[i] = new RectF();
        }
        for (int i = 0; i < settingsRowRects.length; i++) {
            settingsRowRects[i] = new RectF();
            settingsSwitchRect[i] = new RectF();
        }
        for (int i = 0; i < settingsTextScaleRect.length; i++) {
            settingsTextScaleRect[i] = new RectF();
        }
        for (int i = 0; i < 12; i++) {
            phoneKeyPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
        }
        for (int i = 0; i < 4; i++) {
            phoneQuickRect[i] = new RectF();
            phoneQuickPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
        }
        for (int i = 0; i < 3; i++) {
            phoneActionPress[i] = new SpringPhysics.Spring1D(
                    0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
        }
        for (int i = 0; i < 4; i++) {
            browseTabRect[i] = new RectF();
        }
        mediaBrowser = new CarPlayMediaBrowser(context, sysState);
        mediaBrowser.setListener(mediaListener);

        slotIds[0] = "amap";
        slotLabels[0] = "高德地图";
        slotPackages[0] = PKG_AMAP;
        slotKinds[0] = SLOT_APP;
        slotIds[1] = "auraplay";
        slotLabels[1] = "AuraPlay";
        slotPackages[1] = PKG_AURAPLAY;
        slotKinds[1] = SLOT_APP;
        slotIds[2] = "nowplaying";
        slotLabels[2] = "正在播放";
        slotPackages[2] = "";
        slotKinds[2] = SLOT_NOWPLAYING;

        snap = sysState.getCurrent();
        sysState.setListener(stateListener);
        reloadCustomApps();
        pageSpring.snap(dashPageIndex());
        CarPlayCustomApps.setChangeListener(customAppsListener);
        syncFromSnapshot(true);
        sysState.start();
        try {
            mediaBrowser.connectActiveSessionFallback();
        } catch (Throwable t) {
            Log.w(TAG, "media fallback init failed -> " + t);
        }
        CarPlayNotificationListener.setMessageListener(messageListener);
        CarPlayNotificationListener.setLiveActivityListener(liveActivityListener);
        applyLiveActivity(CarPlayNotificationListener.getActiveLiveActivity());
    }

    public CarPlayTheme getTheme() {
        return theme;
    }

    public CarPlaySystemState getSystemState() {
        return sysState;
    }

    public void handleExternalAction(String action) {
        if (action == null) return;
        if ("home".equals(action)) {
            if (activeOverlay != OVERLAY_NONE) {
                closeOverlay();
            }
            animateToPage(dashPageIndex());
        } else if ("nowplaying".equals(action)) {
            openOverlay(OVERLAY_NOW_PLAYING,
                    contentLeft + contentW * 0.5f, contentH * 0.5f);
        } else if ("settings".equals(action)) {
            openOverlay(OVERLAY_SETTINGS,
                    contentLeft + contentW * 0.5f, contentH * 0.5f);
        }
    }

    public void onAppDisplayReady(int appDid) {
        if (appDid <= 0 || autoAmapLaunched || !isPackageInstalled(PKG_AMAP)) return;
        autoAmapLaunched = true;
        try {
            PackageManager pm = context.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(PKG_AMAP);
            if (launch != null) {
                lastEmbeddedPkg = PKG_AMAP;
                ComponentName cn = launch.getComponent();
                String cmd;
                if (cn != null) {
                    cmd = "am start --user 0 --display " + appDid
                            + " -n " + cn.flattenToString();
                } else {
                    cmd = "am start --user 0 --display " + appDid
                            + " -a " + launch.getAction();
                }
                Log.i(TAG, "auto launch Amap on display " + appDid + " cmd=" + cmd);
                runRootCommand(cmd);
                syncDashboardLiveMap();
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        syncDashboardLiveMap();
                    }
                }, 600L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "auto launch Amap failed: " + t);
        }
    }

    private void restoreAmapForDashboardIfNeeded() {
        if (activeOverlay != OVERLAY_NONE) return;
        if (dragging) return;
        if (Math.abs(pageSpring.value - dashPageIndex()) >= 0.02f) return;
        int appDid = SurfaceProvider.getAppDisplayId();
        if (appDid <= 0) return;
        if (PKG_AMAP.equals(lastEmbeddedPkg)) return;
        if (!isPackageInstalled(PKG_AMAP)) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastAmapRestoreMs <= 800L) return;
        lastAmapRestoreMs = now;
        try {
            Intent launch = context.getPackageManager()
                    .getLaunchIntentForPackage(PKG_AMAP);
            if (launch != null) {
                lastEmbeddedPkg = PKG_AMAP;
                ComponentName cn = launch.getComponent();
                String cmd;
                if (cn != null) {
                    cmd = "am start --user 0 --display " + appDid
                            + " -n " + cn.flattenToString();
                } else {
                    cmd = "am start --user 0 --display " + appDid
                            + " -a " + launch.getAction();
                }
                Log.i(TAG, "restore Amap on display " + appDid + " cmd=" + cmd);
                runRootCommand(cmd);
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        syncDashboardLiveMap();
                    }
                }, 250L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "restore Amap failed: " + t);
        }
    }

    private void syncDashboardLiveMap() {
        if (embeddedAppHost == null || activeOverlay == OVERLAY_EMBEDDED_APP) return;
        boolean wasShowing = dashCardShowing;
        if (activeOverlay == OVERLAY_NONE) {
            restoreAmapForDashboardIfNeeded();
        }
        boolean want = activeOverlay == OVERLAY_NONE
                && PKG_AMAP.equals(lastEmbeddedPkg)
                && SurfaceProvider.getAppDisplayId() > 0
                && !dragging
                && Math.abs(pageSpring.value - dashPageIndex()) < 0.02f
                && mapRect.width() > 20f
                && mapRect.height() > 20f;
        if (want) {
            int l = Math.round(contentLeft + mapRect.left);
            int t = Math.round(mapRect.top);
            int w = Math.round(mapRect.width());
            int h = Math.round(mapRect.height());
            if (!dashCardShowing || l != dashCardL || t != dashCardT
                    || w != dashCardW || h != dashCardH) {
                dashCardL = l;
                dashCardT = t;
                dashCardW = w;
                dashCardH = h;
                dashCardShowing = true;
                embeddedAppHost.setEmbeddedAppCard(true, l, t, w, h, radiusCard);
            }
        } else if (dashCardShowing) {
            dashCardShowing = false;
            embeddedAppHost.setEmbeddedAppCard(false, Math.round(contentLeft), 0,
                    Math.round(contentW), layoutH, 0f);
        }
        if (dashCardShowing != wasShowing) {
            layoutCallCard();
            layoutBanner();
        }
    }

    public void release() {
        attached = false;
        detachLiveListeners();
        CarPlayCustomApps.setChangeListener(null);
        managerLoadGeneration++;
        uiHandler.removeCallbacks(clockTick);
        uiHandler.removeCallbacks(stateChangedRunnable);
        uiHandler.removeCallbacks(bannerHideRunnable);
        uiHandler.removeCallbacks(homeLongPressRunnable);
        uiHandler.removeCallbacks(phonePollRunnable);
        uiHandler.removeCallbacks(siriAutoDismissRunnable);
        phoneLoadGeneration++;
        choreographer.removeFrameCallback(frameCallback);
        frameScheduled = false;
        clockScheduled = false;
        longPressPending = false;
        sysState.setListener(null);
        sysState.stop();
        if (mediaBrowser != null) mediaBrowser.disconnect();
        if (ttsAnnouncer != null) ttsAnnouncer.release();
        CarPlayNotificationListener.setLiveActivityListener(null);
        theme.recycle();
    }

    private void applyLiveActivity(CarPlayNotificationListener.LiveActivityState state) {
        if (state == null) {
            if (liveActivity == null) return;
            liveActivity = null;
            preferCalendarOverLive = false;
            refreshLiveActivityTexts();
            return;
        }
        boolean brandNew = liveActivity == null
                || !eqStr(liveActivity.pkg, state.pkg)
                || !eqStr(liveActivity.category, state.category)
                || !eqStr(liveActivity.title, state.title);
        liveActivity = state;
        if (brandNew) preferCalendarOverLive = false;
        refreshLiveActivityTexts();
    }

    private static boolean eqStr(String a, String b) {
        if (a == null) return b == null;
        return a.equals(b);
    }

    private CarPlayNotificationListener.LiveActivityState activeLiveActivity() {
        if (liveActivity != null) return liveActivity;
        String alarm = snap != null && snap.nextAlarmText != null
                ? snap.nextAlarmText : "";
        if (alarm.length() == 0) {
            synthLiveKey = "";
            synthLiveActivity = null;
            return null;
        }
        if (synthLiveActivity == null || !alarm.equals(synthLiveKey)) {
            synthLiveKey = alarm;
            boolean isTimer = alarm.startsWith("倒计时");
            String label = isTimer ? "计时器" : "时钟 · 提醒";
            String sub = isTimer ? "点击查看计时器" : "点击查看闹钟";
            synthLiveActivity = new CarPlayNotificationListener.LiveActivityState(
                    "com.coloros.alarmclock", label, "timer",
                    alarm, sub, 0xFFFF9500,
                    SystemClock.uptimeMillis());
        }
        return synthLiveActivity;
    }

    private void refreshLiveActivityTexts() {
        CarPlayNotificationListener.LiveActivityState la = activeLiveActivity();
        if (la == null) {
            liveTitleText = "";
            liveSubText = "";
            liveBadgeText = "";
            updateWidgetTexts();
            return;
        }
        String title = la.title == null ? "" : la.title;
        String sub = la.subtitle == null ? "" : la.subtitle;
        String label = la.appLabel == null ? "" : la.appLabel;
        String badge = label + " · 实时活动";
        if (liveTitleSize > 0f && liveTitleMaxW > 0f) {
            bold.setTextSize(liveTitleSize);
            title = ellipsize(title, bold, liveTitleMaxW);
        }
        if (liveSubSize > 0f && liveSubMaxW > 0f) {
            medium.setTextSize(liveSubSize);
            sub = ellipsize(sub, medium, liveSubMaxW);
        }
        if (liveBadgeSize > 0f && liveBadgeMaxW > 0f) {
            medium.setTextSize(liveBadgeSize);
            badge = ellipsize(badge, medium, liveBadgeMaxW);
        }
        liveTitleText = title;
        liveSubText = sub;
        liveBadgeText = badge;
        updateWidgetTexts();
    }

    private void attachLiveListeners() {
        CarPlayNotificationListener.setMessageListener(messageListener);
        CarPlayNotificationListener.setLiveActivityListener(liveActivityListener);
        applyLiveActivity(CarPlayNotificationListener.getActiveLiveActivity());
        if (!phoneReceiverRegistered) {
            try {
                IntentFilter filter = new IntentFilter("android.intent.action.PHONE_STATE");
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(phoneStateReceiver, filter,
                            Context.RECEIVER_EXPORTED);
                } else {
                    context.registerReceiver(phoneStateReceiver, filter);
                }
                phoneReceiverRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "phone receiver register failed -> " + t);
            }
        }
        uiHandler.removeCallbacks(phonePollRunnable);
        uiHandler.post(phonePollRunnable);
    }

    private void detachLiveListeners() {
        CarPlayNotificationListener.setMessageListener(null);
        CarPlayNotificationListener.setLiveActivityListener(null);
        if (phoneReceiverRegistered) {
            try {
                context.unregisterReceiver(phoneStateReceiver);
            } catch (Throwable ignored) {
            }
            phoneReceiverRegistered = false;
        }
        uiHandler.removeCallbacks(phonePollRunnable);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        attachLiveListeners();
        CarPlayCustomApps.setChangeListener(customAppsListener);
        sysState.setListener(stateListener);
        sysState.start();
        lastFrameTimeNanos = 0L;
        if (isMediaPlaying() || isWidgetsPageVisible()) {
            ensureFrame();
        } else {
            scheduleClockTick();
        }
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        detachLiveListeners();
        CarPlayCustomApps.setChangeListener(null);
        managerLoadGeneration++;
        uiHandler.removeCallbacks(clockTick);
        uiHandler.removeCallbacks(stateChangedRunnable);
        uiHandler.removeCallbacks(bannerHideRunnable);
        uiHandler.removeCallbacks(homeLongPressRunnable);
        uiHandler.removeCallbacks(phonePollRunnable);
        uiHandler.removeCallbacks(siriAutoDismissRunnable);
        choreographer.removeFrameCallback(frameCallback);
        frameScheduled = false;
        clockScheduled = false;
        longPressPending = false;
        lastFrameTimeNanos = 0L;
        sysState.stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            updateLayout(w, h);
        }
    }

    private void scheduleFrame() {
        if (!attached || frameScheduled) return;
        frameScheduled = true;
        if (clockScheduled) {
            clockScheduled = false;
            uiHandler.removeCallbacks(clockTick);
        }
        choreographer.postFrameCallback(frameCallback);
    }

    private void ensureFrame() {
        if (attached && !frameScheduled) {
            scheduleFrame();
        }
    }

    private void scheduleClockTick() {
        if (!attached || frameScheduled) return;
        uiHandler.removeCallbacks(clockTick);
        clockScheduled = true;
        uiHandler.postDelayed(clockTick, 1000L);
    }

    private boolean hasActiveSprings() {
        if (!pageSpring.isSettled()) return true;
        if (!zoomSpring.isSettled()) return true;
        if (!barsEnergy.isSettled()) return true;
        if (!homeMorph.isSettled()) return true;
        if (!widgetPlayPress.isSettled()) return true;
        if (!widgetNextPress.isSettled()) return true;
        if (!homePress.isSettled()) return true;
        if (!dockBackPress.isSettled()) return true;
        if (!bannerSpring.isSettled()) return true;
        if (!siriSpring.isSettled()) return true;
        if (!listScrollSpring.isSettled()) return true;
        if (!settingsScrollSpring.isSettled()) return true;
        for (int i = 0; i < gridPress.length; i++) {
            if (!gridPress[i].isSettled()) return true;
        }
        for (int i = 0; i < dockPress.length; i++) {
            if (!dockPress[i].isSettled()) return true;
            if (!mediaPress[i].isSettled()) return true;
            if (!overlayPress[i].isSettled()) return true;
            if (!phoneActionPress[i].isSettled()) return true;
        }
        for (int i = 0; i < phoneKeyPress.length; i++) {
            if (!phoneKeyPress[i].isSettled()) return true;
        }
        for (int i = 0; i < phoneQuickPress.length; i++) {
            if (!phoneQuickPress[i].isSettled()) return true;
        }
        return false;
    }

    private boolean stepAnimations(float dt) {
        boolean active = false;
        if (!dragging) active |= pageSpring.step(dt);
        active |= zoomSpring.step(dt);
        if (!browseDragging && !phoneDragging && !managerDragging) {
            active |= listScrollSpring.step(dt);
            float maxScroll = activeOverlay == OVERLAY_PHONE ? phoneMaxScroll
                    : (activeOverlay == OVERLAY_SETTINGS && settingsSubPage == 1
                            ? managerMaxScroll : browseMaxScroll);
            if (listScrollSpring.value < -browseOverscrollMax) {
                listScrollSpring.value = -browseOverscrollMax;
                if (listScrollSpring.velocity < 0f) listScrollSpring.velocity = 0f;
            } else if (listScrollSpring.value > maxScroll + browseOverscrollMax) {
                listScrollSpring.value = maxScroll + browseOverscrollMax;
                if (listScrollSpring.velocity > 0f) listScrollSpring.velocity = 0f;
            }
        } else {
            active = true;
        }

        if (!settingsDragging) {
            active |= settingsScrollSpring.step(dt);
            if (settingsScrollSpring.value < -browseOverscrollMax) {
                settingsScrollSpring.value = -browseOverscrollMax;
                if (settingsScrollSpring.velocity < 0f) settingsScrollSpring.velocity = 0f;
            } else if (settingsScrollSpring.value
                    > settingsMaxScroll + browseOverscrollMax) {
                settingsScrollSpring.value = settingsMaxScroll + browseOverscrollMax;
                if (settingsScrollSpring.velocity > 0f) settingsScrollSpring.velocity = 0f;
            }
        } else {
            active = true;
        }

        boolean onDash = Math.abs(pageSpring.value - dashPageIndex()) < 0.5f;
        homeMorph.target = (activeOverlay != OVERLAY_NONE || !onDash) ? 1f : 0f;
        active |= homeMorph.step(dt);

        if (zoomClosing && zoomSpring.value <= 0.02f) {
            zoomSpring.value = 0f;
            zoomSpring.velocity = 0f;
            zoomClosing = false;
            activeOverlay = OVERLAY_NONE;
        }

        if (isMediaPlaying()) {
            barsEnergy.target = 1f;
            barPhase = (SystemClock.uptimeMillis() % 500L) / 500f;
            active = true;
        } else {
            barsEnergy.target = 0f;
        }
        active |= barsEnergy.step(dt);

        active |= homePress.step(dt);
        active |= dockBackPress.step(dt);
        active |= widgetPlayPress.step(dt);
        active |= widgetNextPress.step(dt);
        if (isWidgetsPageVisible()) active = true;
        for (int i = 0; i < gridPress.length; i++) active |= gridPress[i].step(dt);
        for (int i = 0; i < 3; i++) {
            active |= dockPress[i].step(dt);
            active |= mediaPress[i].step(dt);
            active |= overlayPress[i].step(dt);
            active |= phoneActionPress[i].step(dt);
        }
        for (int i = 0; i < phoneKeyPress.length; i++) active |= phoneKeyPress[i].step(dt);
        for (int i = 0; i < phoneQuickPress.length; i++) active |= phoneQuickPress[i].step(dt);
        if (bannerSpring.target > 0.5f
                && SystemClock.uptimeMillis() >= bannerHideAtMs) {
            bannerSpring.target = 0f;
        }
        active |= bannerSpring.step(dt);
        if (siriActive) active = true;
        active |= siriSpring.step(dt);
        if (dragging) active = true;
        syncDashboardLiveMap();
        return active;
    }

    // ---------------------------------------------------------------------
    // Layout
    // ---------------------------------------------------------------------

    private void updateLayout(int w, int h) {
        layoutW = w;
        layoutH = h;
        layoutDockRight = theme.isDockOnRight();
        dockW = clamp(w * 0.088f, 76f, 136f);

        float dockInset = clamp(dockW * 0.08f, 6f, 11f);
        if (!layoutDockRight) {
            dockRect.set(dockInset, dockInset * 1.4f,
                    dockW - dockInset, h - dockInset * 1.4f);
            contentLeft = dockW;
            contentRight = w;
        } else {
            dockRect.set(w - dockW + dockInset, dockInset * 1.4f,
                    w - dockInset, h - dockInset * 1.4f);
            contentLeft = 0f;
            contentRight = w - dockW;
        }
        contentRect.set(contentLeft, 0f, contentRight, h);
        contentW = Math.max(1f, contentRight - contentLeft);
        contentH = h;
        pagePad = clamp(Math.min(w, h) * 0.020f, 10f, 26f);
        indicatorH = clamp(h * 0.050f, 24f, 46f);
        dockRadius = dockRect.width() * 0.50f;
        radiusCard = clamp(Math.min(contentW, contentH) * 0.026f, 16f, 34f);

        layoutDock();
        layoutDashboard();
        layoutWidgets();
        layoutGrid();
        layoutIndicator();
        layoutOverlays();
        layoutSettings();

        siriOrbPx = Math.max(64, Math.round(Math.min(w, h) * 0.30f));
        syncIconModes();
        updateMediaStrings();
        refreshCalendarCardText();
        refreshLiveActivityTexts();
        refreshBrowseStrings();
        updateWidgetTexts();
        settingsFooter = "CarPlay 液态玻璃引擎 " + versionTag + " · " + w + "×" + h + " @ 60fps";
        reloadThemeAssets();
        if (activeOverlay == OVERLAY_EMBEDDED_APP && embeddedAppHost != null) {
            int pad = Math.round(clamp(dockW * 0.08f, 6f, 11f));
            int appL = Math.round(contentLeft)
                    + (layoutDockRight ? pad : Math.round(pad * 0.5f));
            int appT = pad;
            int appW = Math.max(1,
                    Math.round(contentW) - pad - Math.round(pad * 0.5f));
            int appH = Math.max(1, layoutH - pad * 2);
            embeddedAppHost.setEmbeddedAppVisible(true, appL, appT,
                    appW, appH, radiusCard);
            embeddedAppHost.onEmbeddedAppStateChanged(true, appL, appL + appW);
        }
        syncDashboardLiveMap();
    }

    private void layoutDock() {
        float cx = (dockRect.left + dockRect.right) * 0.5f;
        dockClockSize = clamp(dockW * 0.245f, 17f, 32f);
        clockBaselineY = dockRect.top + dockRadius * 0.78f
                + dockClockSize * 0.35f;
        statusRowY = clockBaselineY + dockW * 0.24f;

        float bw = dockW * 0.56f;
        float bh = clamp(dockW * 0.145f, 10f, 19f);
        float bcx = cx - dockW * 0.015f;
        float bcy = statusRowY + dockW * 0.30f;
        batteryRect.set(bcx - bw * 0.5f, bcy - bh * 0.5f,
                bcx + bw * 0.5f, bcy + bh * 0.5f);

        float homeSize = dockW * 0.48f;
        float homeCy = dockRect.bottom - dockRadius * 0.68f;
        homeButtonRect.set(cx - homeSize * 0.5f, homeCy - homeSize * 0.5f,
                cx + homeSize * 0.5f, homeCy + homeSize * 0.5f);
        float backSize = dockW * 0.42f;
        float backCy = homeButtonRect.top - dockW * 0.10f - backSize * 0.5f;
        dockBackRect.set(cx - backSize * 0.5f, backCy - backSize * 0.5f,
                cx + backSize * 0.5f, backCy + backSize * 0.5f);

        dockIconSize = clamp(dockW * 0.52f, 34f, 78f);
        dockIconPx = Math.max(32, Math.round(dockIconSize));
        float slotTop = batteryRect.bottom + dockW * 0.18f;
        float slotBottom = Math.min(dockBackRect.top - dockW * 0.12f,
                homeButtonRect.top - dockW * 0.14f);
        if (slotBottom <= slotTop + 10f) slotBottom = slotTop + 10f;
        float pitch = Math.min(dockIconSize * 1.40f, (slotBottom - slotTop) / 3f);
        float midY = (slotTop + slotBottom) * 0.5f;
        float pillSize = dockIconSize * 1.26f;
        for (int i = 0; i < 3; i++) {
            slotCy[i] = midY + (i - 1) * pitch;
            slotPillRect[i].set(cx - pillSize * 0.5f, slotCy[i] - pillSize * 0.5f,
                    cx + pillSize * 0.5f, slotCy[i] + pillSize * 0.5f);
            float halfHit = Math.max(pillSize * 0.60f, pitch * 0.48f);
            float halfW = Math.max(pillSize * 0.60f, dockW * 0.44f);
            slotHitRect[i].set(cx - halfW, slotCy[i] - halfHit,
                    cx + halfW, slotCy[i] + halfHit);
        }
    }

    private void layoutDashboard() {
        float left = pagePad;
        float right = contentW - pagePad;
        float top = pagePad;
        float bottom = contentH - indicatorH - pagePad;
        float gap = pagePad * 0.72f;

        float leftW = (right - left - gap) * 0.53f;
        float rightLeft = left + leftW + gap;
        float rightW = right - rightLeft;
        mapRect.set(left, top, left + leftW, bottom);

        float topCardH = (bottom - top - gap) * 0.42f;
        calendarCardRect.set(rightLeft, top, right, top + topCardH);
        nowCardRect.set(rightLeft, top + topCardH + gap, right, bottom);

        // Quick action pills on map card.
        float qpW = clamp(mapRect.width() * 0.20f, 86f, 172f);
        float qpH = clamp(mapRect.height() * 0.105f, 34f, 56f);
        float qpLeft = mapRect.left + mapRect.width() * 0.055f;
        float qpBottom = mapRect.bottom - mapRect.width() * 0.045f;
        float qpGap = mapRect.width() * 0.028f;
        quickHomeRect.set(qpLeft, qpBottom - qpH, qpLeft + qpW, qpBottom);
        quickWorkRect.set(qpLeft + qpW + qpGap, qpBottom - qpH,
                qpLeft + qpW * 2f + qpGap, qpBottom);
        quickSearchRect.set(qpLeft + (qpW + qpGap) * 2f, qpBottom - qpH,
                qpLeft + qpW * 3f + qpGap * 2f, qpBottom);

        // Appearance toggle pill at the top-right corner of the calendar card.
        float apW = clamp(calendarCardRect.width() * 0.24f, 88f, 140f);
        float apH = clamp(calendarCardRect.height() * 0.24f, 28f, 44f);
        float apPad = clamp(calendarCardRect.width() * 0.035f, 8f, 18f);
        appearancePillRect.set(
                calendarCardRect.right - apPad - apW,
                calendarCardRect.top + apPad,
                calendarCardRect.right - apPad,
                calendarCardRect.top + apPad + apH);

        // iOS-style calendar date badge on the left of the calendar card.
        calPadC = clamp(calendarCardRect.width() * 0.05f, 10f, 22f);
        float badgeSize = clamp(calendarCardRect.height() * 0.62f, 64f, 136f);
        float badgeLeft = calendarCardRect.left + calPadC;
        float badgeTop = calendarCardRect.centerY() - badgeSize * 0.5f;
        calBadgeRect.set(badgeLeft, badgeTop,
                badgeLeft + badgeSize, badgeTop + badgeSize);

        // Calendar event area to the right of the date badge.
        float evLeft = calBadgeRect.right + calPadC * 0.85f;
        calTitleSize = clamp(calendarCardRect.height() * 0.115f, 16f, 30f);
        calTimeSize = clamp(calendarCardRect.height() * 0.090f, 12f, 22f);
        float calAccentW = 4f;
        calAccentGap = clamp(calPadC * 0.34f, 4f, 10f);
        calContentX = evLeft + calAccentW + calAccentGap;
        calTitleMaxW = Math.max(20f,
                calendarCardRect.right - calPadC - calContentX);
        calTimeMaxW = calTitleMaxW;

        // iOS 27 Smart Stack Live Activity card metrics.
        float lvPad = calPadC;
        liveBadgeSize = clamp(calendarCardRect.height() * 0.085f, 11f, 20f);
        liveTitleSize = clamp(calendarCardRect.height() * 0.165f, 20f, 42f)
                * theme.getTextScale();
        liveSubSize = clamp(calendarCardRect.height() * 0.105f, 14f, 27f)
                * theme.getTextScale();
        float stW = clamp(calendarCardRect.width() * 0.17f, 72f, 118f);
        float stH = clamp(calendarCardRect.height() * 0.155f, 24f, 36f);
        float stPad = clamp(calendarCardRect.width() * 0.03f, 8f, 16f);
        stackToggleRect.set(
                calendarCardRect.right - stPad - stW,
                calendarCardRect.bottom - stPad - stH,
                calendarCardRect.right - stPad,
                calendarCardRect.bottom - stPad);
        float lvLeft = calendarCardRect.left + lvPad;
        float lvRight = calendarCardRect.right - lvPad;
        liveTitleMaxW = Math.max(40f, lvRight - lvLeft);
        liveSubMaxW = Math.max(40f, stackToggleRect.left - 8f - lvLeft);
        float dotBlock = clamp(liveBadgeSize * 2.0f, 16f, 36f);
        liveBadgeMaxW = Math.max(40f, appearancePillRect.left
                - lvPad * 0.5f - lvLeft - dotBlock);

        // Now playing card metrics.
        float ts = theme.getTextScale();
        nowCardPad = clamp(nowCardRect.width() * 0.055f, 10f, 22f);
        nowTitleSize = clamp(nowCardRect.height() * 0.105f, 18f, 36f) * ts;
        nowArtistSize = clamp(nowCardRect.height() * 0.072f, 13f, 25f) * ts;
        nowBarsW = nowCardRect.width() * 0.16f;
        nowBarsH = clamp(nowCardRect.height() * 0.17f, 24f, 54f);
        nowTitleMaxW = Math.max(40f, nowCardRect.width() - nowCardPad * 2f
                - nowBarsW - nowCardPad * 0.5f);
        nowCardArtSize = clamp(nowCardRect.height() * 0.34f, 40f, 112f);
        float artTop = nowCardRect.top + nowCardPad * 0.60f;
        float artLeft = nowCardRect.left + nowCardPad;
        nowCardArtRect.set(artLeft, artTop, artLeft + nowCardArtSize, artTop + nowCardArtSize);
        nowCardTextX = nowCardArtRect.right + nowCardPad * 0.70f;
        nowTitleMaxW = Math.max(40f, nowTitleMaxW - (nowCardTextX - (nowCardRect.left + nowCardPad)));

        float btnD = clamp(nowCardRect.height() * 0.225f, 40f, 72f);
        float btnGap = btnD * 0.55f;
        float totalW = btnD * 3f + btnGap * 2f;
        float startX = nowCardRect.left + (nowCardRect.width() - totalW) * 0.5f;
        float btnCy = nowCardRect.bottom - nowCardPad * 1.15f - btnD * 0.5f;
        mediaPrevRect.set(startX, btnCy - btnD * 0.5f,
                startX + btnD, btnCy + btnD * 0.5f);
        float playX = startX + btnD + btnGap;
        mediaPlayRect.set(playX, btnCy - btnD * 0.5f,
                playX + btnD, btnCy + btnD * 0.5f);
        float nextX = playX + btnD + btnGap;
        mediaNextRect.set(nextX, btnCy - btnD * 0.5f,
                nextX + btnD, btnCy + btnD * 0.5f);

        // Prebuild route polyline inside the map card.
        float mw = mapRect.width();
        float mh = mapRect.height();
        mapRoutePath.reset();
        mapRoutePath.moveTo(mapRect.left + mw * 0.20f, mapRect.bottom - mh * 0.18f);
        mapRoutePath.cubicTo(
                mapRect.left + mw * 0.26f, mapRect.top + mh * 0.62f,
                mapRect.left + mw * 0.40f, mapRect.top + mh * 0.64f,
                mapRect.left + mw * 0.46f, mapRect.top + mh * 0.50f);
        mapRoutePath.cubicTo(
                mapRect.left + mw * 0.52f, mapRect.top + mh * 0.36f,
                mapRect.left + mw * 0.58f, mapRect.top + mh * 0.38f,
                mapRect.left + mw * 0.64f, mapRect.top + mh * 0.42f);
    }

    private void layoutWidgets() {
        float left = pagePad;
        float right = contentW - pagePad;
        float top = pagePad;
        float bottom = contentH - indicatorH - pagePad;
        float gap = pagePad * 0.72f;
        float colW = Math.max(1f, (right - left - gap * 2f) / 3f);
        float col0L = left;
        float col1L = col0L + colW + gap;
        float col2L = col1L + colW + gap;
        widgetLeftRect.set(col0L, top, col0L + colW, bottom);
        widgetCenterRect.set(col1L, top, col1L + colW, bottom);
        float rightTopH = Math.max(20f, (bottom - top - gap) * 0.48f);
        widgetRightTopRect.set(col2L, top, right, top + rightTopH);
        widgetRightBottomRect.set(col2L, top + rightTopH + gap, right, bottom);

        // Schedule / Live Activity card metrics.
        float rw = widgetRightTopRect.width();
        float rh = widgetRightTopRect.height();
        float sPad = clamp(rw * 0.075f, 10f, 20f);
        float ts = theme.getTextScale();
        widgetScheduleBadgeSize = clamp(rh * 0.12f, 10f, 18f) * ts;
        widgetScheduleTitleSize = clamp(rh * 0.235f, 15f, 34f) * ts;
        widgetScheduleSubSize = clamp(rh * 0.155f, 12f, 24f) * ts;
        float sMaxW = Math.max(20f, rw - sPad * 2f);
        widgetScheduleBadgeMaxW = sMaxW;
        widgetScheduleTitleMaxW = sMaxW;
        widgetScheduleSubMaxW = sMaxW;

        // Quick media mini-widget metrics.
        float bw = widgetRightBottomRect.width();
        float bh = widgetRightBottomRect.height();
        float mPad = clamp(bw * 0.07f, 8f, 16f);
        float artSize = clamp(bh * 0.34f, 30f, 76f);
        float artLeft = widgetRightBottomRect.left + mPad;
        float artTop = widgetRightBottomRect.top + mPad * 0.9f;
        widgetMediaArtRect.set(artLeft, artTop,
                artLeft + artSize, artTop + artSize);
        widgetMediaTitleSize = clamp(bh * 0.19f, 13f, 26f) * ts;
        widgetMediaSubSize = clamp(bh * 0.135f, 11f, 19f) * ts;
        float mediaTextX = widgetMediaArtRect.right + mPad * 0.7f;
        widgetMediaTitleMaxW = Math.max(20f,
                widgetRightBottomRect.right - mPad - mediaTextX);

        float btnD = clamp(bh * 0.26f, 26f, 48f);
        float btnGap = btnD * 0.35f;
        float btnCy = widgetRightBottomRect.bottom - mPad - btnD * 0.5f;
        float nextRight = widgetRightBottomRect.right - mPad;
        widgetNextRect.set(nextRight - btnD, btnCy - btnD * 0.5f,
                nextRight, btnCy + btnD * 0.5f);
        widgetPlayRect.set(widgetNextRect.left - btnGap - btnD,
                btnCy - btnD * 0.5f, widgetNextRect.left - btnGap,
                btnCy + btnD * 0.5f);
    }

    private void reloadCustomApps() {
        gridEntries.clear();
        HashMap<String, GridEntry> builtinMap = new HashMap<>();
        for (int i = 0; i < CarPlayCustomApps.BUILTINS.length; i++) {
            CarPlayCustomApps.BuiltinDef def = CarPlayCustomApps.BUILTINS[i];
            builtinMap.put(def.id, new GridEntry(def.id, def.label, def.pkg, false));
        }

        HashMap<String, GridEntry> customMap = new HashMap<>();
        List<String> pkgs = CarPlayCustomApps.getEnabledPackages(context);
        PackageManager pm = context.getPackageManager();
        int enabledCount = 0;
        for (int i = 0; i < pkgs.size(); i++) {
            String pkg = pkgs.get(i);
            if (pkg == null || pkg.length() == 0) continue;
            try {
                if (pm.getPackageInfo(pkg, 0) == null) continue;
                CharSequence cs = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                String label = cs == null ? "" : cs.toString().trim();
                if (label.length() == 0) label = pkg;
                customMap.put(pkg, new GridEntry("pkg:" + pkg, label, pkg, true));
                enabledCount++;
            } catch (Throwable ignored) {
            }
        }

        List<String> effective = CarPlayCustomApps.buildEffectiveVisibleKeys(context);
        for (int i = 0; i < effective.size(); i++) {
            String key = effective.get(i);
            if (key == null) continue;
            if (key.startsWith(CarPlayCustomApps.PREFIX_BUILTIN)) {
                String id = key.substring(CarPlayCustomApps.PREFIX_BUILTIN.length());
                GridEntry ge = builtinMap.get(id);
                if (ge != null) gridEntries.add(ge);
            } else if (key.startsWith(CarPlayCustomApps.PREFIX_PKG)) {
                String pkg = key.substring(CarPlayCustomApps.PREFIX_PKG.length());
                GridEntry ge = customMap.get(pkg);
                if (ge != null) gridEntries.add(ge);
            }
        }
        boolean hasSettings = false;
        for (int i = 0; i < gridEntries.size(); i++) {
            if ("settings".equals(gridEntries.get(i).id)) {
                hasSettings = true;
                break;
            }
        }
        if (!hasSettings) {
            GridEntry settingsEntry = builtinMap.get("settings");
            if (settingsEntry != null) gridEntries.add(settingsEntry);
        }

        ensureGridArrays();
        pageCount = firstGridPageIndex() + Math.max(1, (gridEntries.size() + 7) / 8);
        int maxPage = Math.max(0, pageCount - 1);
        if (pageSpring.value > maxPage) {
            pageSpring.value = maxPage;
            pageSpring.velocity = 0f;
        }
        if (pageSpring.target > maxPage) pageSpring.target = maxPage;
        settingsAppsSummary = "已添加 " + enabledCount + " 个应用  >";
        if (layoutW > 0 && layoutH > 0) {
            layoutGrid();
            layoutIndicator();
            refreshGridIcons();
        }
        invalidate();
    }

    private void ensureGridArrays() {
        int n = gridEntries.size();
        if (gridCellRect.length == n && gridBitmaps.length == n
                && gridPress.length == n) {
            return;
        }
        RectF[] cells = new RectF[n];
        float[] cxs = new float[n];
        float[] cys = new float[n];
        Bitmap[] bmps = new Bitmap[n];
        SpringPhysics.Spring1D[] presses = new SpringPhysics.Spring1D[n];
        for (int i = 0; i < n; i++) {
            cells[i] = i < gridCellRect.length && gridCellRect[i] != null
                    ? gridCellRect[i] : new RectF();
            cxs[i] = i < gridIconCx.length ? gridIconCx[i] : 0f;
            cys[i] = i < gridIconCy.length ? gridIconCy[i] : 0f;
            bmps[i] = i < gridBitmaps.length ? gridBitmaps[i] : null;
            if (i < gridPress.length && gridPress[i] != null) {
                presses[i] = gridPress[i];
            } else {
                presses[i] = new SpringPhysics.Spring1D(
                        0f, SpringPhysics.PRESS_STIFF, SpringPhysics.PRESS_DAMP);
            }
        }
        gridCellRect = cells;
        gridIconCx = cxs;
        gridIconCy = cys;
        gridBitmaps = bmps;
        gridPress = presses;
    }

    private void layoutGrid() {
        ensureGridArrays();
        float left = pagePad;
        float right = contentW - pagePad;
        float top = pagePad;
        float bottom = contentH - indicatorH - pagePad;
        float gapX = pagePad * 0.65f;
        float gapY = pagePad * 0.50f;
        float cellW = Math.max(20f, (right - left - gapX * 3f) / 4f);
        float cellH = Math.max(20f, (bottom - top - gapY) / 2f);
        float minIconPx = contentH <= 640f ? 56f : 64f;
        gridIconPx = Math.max(48, Math.round(
                clamp(Math.min(cellW * 0.46f, cellH * 0.42f), minIconPx, 172f)));
        gridLabelSize = clamp(gridIconPx * 0.195f, contentH <= 640f ? 13f : 15f, 30f)
                * theme.getTextScale();
        int n = gridEntries.size();
        medium.setTextSize(gridLabelSize);
        float maxLabelW = Math.max(20f, cellW - gridLabelSize * 1.05f);
        for (int i = 0; i < n; i++) {
            int local = i % 8;
            int col = local % 4;
            int row = local / 4;
            float cellX = left + col * (cellW + gapX);
            float cellY = top + row * (cellH + gapY);
            gridCellRect[i].set(cellX, cellY, cellX + cellW, cellY + cellH);
            gridIconCx[i] = cellX + cellW * 0.5f;
            gridIconCy[i] = cellY + cellH * 0.42f;
            GridEntry e = gridEntries.get(i);
            e.gridLabel = ellipsize(e.label, medium, maxLabelW);
        }
    }

    private void layoutIndicator() {
        dotCx = contentW * 0.5f;
        dotCy = contentH - indicatorH * 0.48f;
        dotBaseR = clamp(contentH * 0.007f, 2.8f, 5.5f);
        dotSpacing = dotBaseR * 4.4f;
        int n = Math.max(1, pageCount);
        if (dotRect.length != n) {
            dotRect = new RectF[n];
            for (int i = 0; i < n; i++) dotRect[i] = new RectF();
        }
        if (n > 1 && dotSpacing * (n - 1) > contentW * 0.55f) {
            dotSpacing = (contentW * 0.55f) / (n - 1);
        }
        float startCx = dotCx - (n - 1) * dotSpacing * 0.5f;
        for (int i = 0; i < n; i++) {
            float cx = startCx + i * dotSpacing;
            float hr = Math.max(dotBaseR * 2.6f, dotSpacing * 0.45f);
            dotRect[i].set(cx - hr, dotCy - hr, cx + hr, dotCy + hr);
        }
    }

    private void layoutOverlays() {
        float backD = clamp(contentH * 0.072f, 42f, 60f);
        overlayBackRect.set(pagePad, pagePad, pagePad + backD, pagePad + backD);
        overlayBackTextSize = clamp(backD * 0.42f, 14f, 23f);

        overlayArtPx = Math.max(80, Math.round(
                clamp(Math.min(contentW, contentH) * 0.30f, 116f, 330f)));
        overlayArtCx = contentW * 0.5f;
        overlayArtCy = contentH * 0.32f;
        float ts = theme.getTextScale();
        overlayTitleSize = clamp(contentH * 0.048f, 22f, 46f) * ts;
        overlayArtistSize = clamp(contentH * 0.028f, 15f, 28f) * ts;
        overlayBadgeTextSize = clamp(overlayArtistSize * 0.78f, 12f, 22f);
        float badgeH = clamp(overlayArtistSize * 1.45f, 24f, 42f);
        float badgeTop = overlayArtCy + overlayArtPx * 0.5f
                + clamp(contentH * 0.012f, 4f, 12f);
        overlayBadgeRect.set(contentW * 0.5f - 80f, badgeTop,
                contentW * 0.5f + 80f, badgeTop + badgeH);
        overlayTitleY = overlayBadgeRect.bottom + overlayTitleSize * 1.10f;
        overlayArtistY = overlayTitleY + overlayArtistSize * 1.45f;

        overlayLyric1Size = clamp(contentH * 0.032f, 18f, 30f) * ts;
        overlayLyric2Size = clamp(contentH * 0.023f, 13f, 22f) * ts;
        overlayLyricMaxW = Math.max(80f, contentW * 0.74f);
        overlayLyric1Y = overlayArtistY + overlayLyric1Size * 1.55f;
        overlayLyric2Y = overlayLyric1Y + overlayLyric2Size * 1.50f;
        lastLyricRaw1 = null;
        lastLyricRaw2 = null;

        float pw = Math.min(contentW * 0.46f, 720f);
        float ph = clamp(contentH * 0.010f, 5f, 11f);
        float py = overlayLyric2Y + overlayLyric2Size * 0.55f
                + clamp(contentH * 0.012f, 7f, 14f);
        overlayProgressRect.set(contentW * 0.5f - pw * 0.5f, py,
                contentW * 0.5f + pw * 0.5f, py + ph);
        overlayTimeSize = clamp(overlayArtistSize * 0.82f, 12f, 22f);
        overlayTimeY = overlayProgressRect.bottom + overlayTimeSize * 1.30f;

        overlayBarW = clamp(contentH * 0.008f, 4f, 8f);
        overlayBarsMaxH = clamp(contentH * 0.052f, 24f, 58f);

        float btnD = clamp(contentH * 0.115f, 58f, 108f);
        float playD = btnD * 1.12f;
        float spacing = btnD * 1.55f;
        overlayButtonCy = contentH - pagePad - playD * 0.5f - 8f;
        float buttonTop = overlayButtonCy - playD * 0.5f;
        float timeBottom = overlayTimeY + overlayTimeSize * 0.35f;
        float freeBars = buttonTop - timeBottom;
        if (freeBars >= overlayBarsMaxH) {
            overlayBarsBottom = (timeBottom + buttonTop + overlayBarsMaxH) * 0.5f;
        } else {
            float avail = Math.max(8f, freeBars);
            overlayBarsMaxH = Math.max(8f, avail * 0.8f);
            overlayBarsBottom = buttonTop - (avail - overlayBarsMaxH) * 0.5f;
        }
        float cx = contentW * 0.5f;
        overlayPrevRect.set(cx - spacing - btnD * 0.5f,
                overlayButtonCy - btnD * 0.5f,
                cx - spacing + btnD * 0.5f, overlayButtonCy + btnD * 0.5f);
        overlayPlayRect.set(cx - playD * 0.5f, overlayButtonCy - playD * 0.5f,
                cx + playD * 0.5f, overlayButtonCy + playD * 0.5f);
        overlayNextRect.set(cx + spacing - btnD * 0.5f,
                overlayButtonCy - btnD * 0.5f,
                cx + spacing + btnD * 0.5f, overlayButtonCy + btnD * 0.5f);
        float flankD = btnD * 0.92f;
        float flankR = flankD * 0.5f;
        float flankGap = btnD * 0.42f;
        float flankOffset = spacing + btnD * 0.5f + flankGap + flankR;
        overlayQueueBtnRect.set(cx - flankOffset - flankR,
                overlayButtonCy - flankR,
                cx - flankOffset + flankR, overlayButtonCy + flankR);
        overlayFavBtnRect.set(cx + flankOffset - flankR,
                overlayButtonCy - flankR,
                cx + flankOffset + flankR, overlayButtonCy + flankR);
        layoutPhone();
        layoutBrowse();
        layoutBanner();
        layoutCallCard();
    }

    private void layoutPhone() {
        phoneTitleSize = clamp(overlayBackTextSize * 1.2f, 18f, 32f);
        phoneTitleX = overlayBackRect.right + pagePad * 0.9f;
        phoneTitleBaselineY = overlayBackRect.centerY() + phoneTitleSize * 0.36f;

        float tabW = clamp(contentW * 0.115f, 120f, 190f);
        float tabH = clamp(overlayBackRect.height() * 0.92f, 34f, 54f);
        float tabTop = overlayBackRect.centerY() - tabH * 0.5f;
        float tabCx = contentW * 0.5f;
        float tabLeft = tabCx - tabW * 1.5f;
        phoneTab0Rect.set(tabLeft, tabTop, tabLeft + tabW, tabTop + tabH);
        phoneTab1Rect.set(tabLeft + tabW, tabTop, tabLeft + tabW * 2f, tabTop + tabH);
        phoneTab2Rect.set(tabLeft + tabW * 2f, tabTop, tabLeft + tabW * 3f, tabTop + tabH);
        phoneTabsBgRect.set(tabLeft, tabTop, tabLeft + tabW * 3f, tabTop + tabH);
        phoneTabTextSize = clamp(tabH * 0.40f, 12f, 22f);

        float top = overlayBackRect.bottom + pagePad * 0.9f;
        float bottom = contentH - pagePad;
        float side = pagePad * 1.2f;
        float panelLeft = side;
        float panelRight = panelLeft + contentW * 0.40f;
        float dialTop = top + contentH * 0.05f;
        float dialBoxH = clamp(contentH * 0.17f, 70f, 160f);
        phoneDialBoxRect.set(panelLeft, dialTop, panelRight, dialTop + dialBoxH);
        phoneDialTextSize = clamp(dialBoxH * 0.36f, 24f, 58f);

        float callD = clamp(contentH * 0.17f, 96f, 190f);
        float btnCy = bottom - callD * 0.5f - contentH * 0.04f;
        float panelCx = (panelLeft + panelRight) * 0.5f;
        float callCx = panelCx - callD * 0.52f;
        phoneCallRect.set(callCx - callD * 0.5f, btnCy - callD * 0.5f,
                callCx + callD * 0.5f, btnCy + callD * 0.5f);
        float backD = callD * 0.62f;
        float backCx = panelCx + callD * 0.68f;
        phoneBackspaceRect.set(backCx - backD * 0.5f, btnCy - backD * 0.5f,
                backCx + backD * 0.5f, btnCy + backD * 0.5f);
        phoneCallTextSize = clamp(callD * 0.24f, 18f, 34f);

        float keyLeft = contentW * 0.46f;
        float keyRight = contentW - side;
        float keyTop = top + contentH * 0.015f;
        float keyBottom = bottom - contentH * 0.015f;
        float areaW = Math.max(60f, keyRight - keyLeft);
        float areaH = Math.max(60f, keyBottom - keyTop);
        float cellW = areaW / 3f;
        float cellH = areaH / 4f;
        phoneKeyR = Math.min(cellW, cellH) * 0.37f;
        phoneKeyTextSize = phoneKeyR * 0.86f;
        for (int i = 0; i < 12; i++) {
            int col = i % 3;
            int row = i / 3;
            phoneKeyCx[i] = keyLeft + cellW * (col + 0.5f);
            phoneKeyCy[i] = keyTop + cellH * (row + 0.5f);
        }

        float qLeft = side + contentW * 0.05f;
        float qRight = contentW - side - contentW * 0.05f;
        float qTop = top + contentH * 0.02f;
        float qBottom = bottom - contentH * 0.02f;
        float qGap = clamp(contentH * 0.025f, 10f, 24f);
        float qH = Math.max(36f, (qBottom - qTop - qGap * 3f) / 4f);
        for (int i = 0; i < 4; i++) {
            float ry = qTop + i * (qH + qGap);
            phoneQuickRect[i].set(qLeft, ry, qRight, ry + qH);
        }
        phoneQuickLabelSize = clamp(qH * 0.28f, 20f, 40f);
        phoneQuickNumSize = clamp(qH * 0.24f, 18f, 34f);

        phoneListTop = overlayBackRect.bottom + pagePad * 0.72f;
        phoneListBottom = contentH - pagePad;
        phoneListLeft = pagePad * 0.7f;
        phoneListRight = contentW - pagePad * 0.7f;
        phoneListH = Math.max(1f, phoneListBottom - phoneListTop);
        phoneRowH = clamp(contentH * 0.135f, 68f, 96f);
        phoneRowPad = clamp(contentW * 0.022f, 14f, 28f);
        phoneRowIconSize = phoneRowH * 0.58f;
        phoneRowTextX = phoneListLeft + phoneRowPad + phoneRowIconSize
                + phoneRowPad * 0.85f;
        phoneListTitleSize = clamp(phoneRowH * 0.26f, 16f, 28f) * theme.getTextScale();
        phoneListSubSize = clamp(phoneRowH * 0.185f, 12f, 20f);
        phoneListTimeSize = clamp(phoneRowH * 0.185f, 12f, 20f);
        phoneRowTextMaxW = Math.max(60f, phoneListRight - phoneRowPad - phoneRowTextX);
        phoneRowTimeMaxW = clamp((phoneListRight - phoneListLeft) * 0.22f, 80f, 200f);
        phoneRecentTitleMaxW = Math.max(60f, phoneRowTextMaxW - phoneRowTimeMaxW
                - phoneRowPad * 0.5f);
        rebuildPhoneDisplayLists();
    }

    private void rebuildPhoneDisplayLists() {
        phoneRecentCount = phoneRecents.size();
        if (phoneRecentTitle.length < phoneRecentCount) {
            int cap = phoneRecentCount + 4;
            phoneRecentTitle = new String[cap];
            phoneRecentSub = new String[cap];
            phoneRecentTime = new String[cap];
            phoneRecentType = new int[cap];
        }
        bold.setTextSize(phoneListTitleSize > 0f ? phoneListTitleSize : 20f);
        medium.setTextSize(phoneListSubSize > 0f ? phoneListSubSize : 14f);
        float titleMaxW = phoneRecentTitleMaxW > 0f ? phoneRecentTitleMaxW : 240f;
        float textMaxW = phoneRowTextMaxW > 0f ? phoneRowTextMaxW : 320f;
        for (int i = 0; i < phoneRecentCount; i++) {
            CarPlayPhoneManager.CallLogItem item = phoneRecents.get(i);
            String number = item.number == null ? "" : item.number.trim();
            String title = item.name == null ? "" : item.name.trim();
            if (title.length() == 0) {
                title = number.length() == 0 ? "未知号码" : number;
            }
            String sub;
            if (number.length() > 0 && !number.equals(title)) {
                sub = number;
            } else {
                sub = item.type >= 1 && item.type <= 3
                        ? CALL_TYPE_LABELS[item.type] : "";
            }
            phoneRecentTitle[i] = ellipsize(title, bold, titleMaxW);
            phoneRecentSub[i] = ellipsize(sub, medium, textMaxW);
            medium.setTextSize(phoneListTimeSize > 0f ? phoneListTimeSize : 14f);
            phoneRecentTime[i] = ellipsize(item.timeText == null ? "" : item.timeText,
                    medium, phoneRowTimeMaxW);
            medium.setTextSize(phoneListSubSize > 0f ? phoneListSubSize : 14f);
            phoneRecentType[i] = item.type;
        }

        phoneContactCount = phoneContacts.size();
        if (phoneContactTitle.length < phoneContactCount) {
            int cap = phoneContactCount + 4;
            phoneContactTitle = new String[cap];
            phoneContactSub = new String[cap];
            phoneContactBadge = new String[cap];
            phoneContactColor = new int[cap];
        }
        bold.setTextSize(phoneListTitleSize > 0f ? phoneListTitleSize : 20f);
        medium.setTextSize(phoneListSubSize > 0f ? phoneListSubSize : 14f);
        for (int i = 0; i < phoneContactCount; i++) {
            CarPlayPhoneManager.ContactItem item = phoneContacts.get(i);
            String number = item.number == null ? "" : item.number.trim();
            String name = item.name == null ? "" : item.name.trim();
            if (name.length() == 0) name = number.length() == 0 ? "未知号码" : number;
            String initial = item.initial == null ? "" : item.initial.trim();
            if (initial.length() == 0) {
                initial = name.length() > 0 ? name.substring(0, 1) : "#";
            }
            phoneContactTitle[i] = ellipsize(name, bold, textMaxW);
            phoneContactSub[i] = ellipsize(number, medium, textMaxW);
            phoneContactBadge[i] = initial;
            int hash = name.hashCode() & 0x7fffffff;
            phoneContactColor[i] = CONTACT_BADGE_COLORS[
                    hash % CONTACT_BADGE_COLORS.length];
        }
        updatePhoneMaxScroll(false);
    }

    private void updatePhoneMaxScroll(boolean snap) {
        int count = phoneTab == 0 ? phoneRecentCount
                : (phoneTab == 1 ? phoneContactCount : 0);
        phoneMaxScroll = Math.max(0f, count * phoneRowH - phoneListH);
        if (snap) {
            listScrollSpring.snap(0f);
        } else {
            if (listScrollSpring.target > phoneMaxScroll) {
                listScrollSpring.target = phoneMaxScroll;
            }
            if (listScrollSpring.value > phoneMaxScroll) {
                listScrollSpring.value = phoneMaxScroll;
                listScrollSpring.velocity = 0f;
            }
        }
    }

    private void startPhoneLoad() {
        final int generation = ++phoneLoadGeneration;
        phoneRecentsLoaded = false;
        phoneContactsLoaded = false;
        final Context loadContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<CarPlayPhoneManager.CallLogItem> recents =
                        CarPlayPhoneManager.loadRecentCalls(loadContext);
                final List<CarPlayPhoneManager.ContactItem> contacts =
                        CarPlayPhoneManager.loadContacts(loadContext);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (generation != phoneLoadGeneration) return;
                        phoneRecents.clear();
                        phoneRecents.addAll(recents);
                        phoneContacts.clear();
                        phoneContacts.addAll(contacts);
                        phoneRecentsLoaded = true;
                        phoneContactsLoaded = true;
                        rebuildPhoneDisplayLists();
                        if (attached) invalidate();
                    }
                });
            }
        }, "carui-phone-load");
        t.setDaemon(true);
        t.start();
    }

    private void setPhoneTab(int tab) {
        if (tab < 0 || tab > 2) return;
        phoneTab = tab;
        phoneDragging = false;
        phoneCanScroll = false;
        updatePhoneMaxScroll(true);
        invalidate();
        ensureFrame();
    }

    private void dialPhoneRow(int index) {
        if (phoneTab == 0) {
            if (index < 0 || index >= phoneRecents.size()) return;
            CarPlayPhoneManager.CallLogItem item = phoneRecents.get(index);
            String label = item.name == null ? "" : item.name.trim();
            if (label.length() == 0) label = item.number;
            dialNumber(item.number, label);
        } else if (phoneTab == 1) {
            if (index < 0 || index >= phoneContacts.size()) return;
            CarPlayPhoneManager.ContactItem item = phoneContacts.get(index);
            String label = item.name == null ? "" : item.name.trim();
            if (label.length() == 0) label = item.number;
            dialNumber(item.number, label);
        }
    }

    private static String sanitizeDialNumber(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || c == '*' || c == '#'
                    || (c == '+' && sb.length() == 0)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String buildDialCommand(String cleanNumber) {
        return "am start --user 0 -a android.intent.action.CALL -d tel:" + cleanNumber
                + " || am start --user 0 -a android.intent.action.DIAL -d tel:"
                + cleanNumber;
    }

    private void dialNumber(String rawNumber, String displayLabel) {
        String clean = sanitizeDialNumber(rawNumber);
        if (clean.length() == 0) return;
        String label = displayLabel == null ? "" : displayLabel.trim();
        if (label.length() == 0) label = clean;
        showBanner("phone", "正在呼叫 " + label, clean);
        runRootCommand(buildDialCommand(clean));
    }

    private void layoutBrowse() {
        float backH = overlayBackRect.height();
        float nowW = clamp(contentW * 0.155f, 140f, 236f);
        browseNowRect.set(contentW - pagePad - nowW, overlayBackRect.top,
                contentW - pagePad, overlayBackRect.top + backH);
        browseBarLeft = overlayBackRect.right + pagePad * 0.7f;
        browseBarRight = browseNowRect.left - pagePad * 0.7f;
        browseTabTop = overlayBackRect.top;
        browseTabH = backH;
        browseTabTextSize = clamp(backH * 0.40f, 13f, 22f);
        browseNowTextSize = browseTabTextSize;
        medium.setTextSize(browseNowTextSize);
        browseNowTextW = medium.measureText("正在播放");
        float bGap = browseNowTextSize * 0.34f;
        browseBarW = clamp(browseNowTextSize * 0.11f, 2.5f, 4.5f);
        float bStep = browseBarW * 0.85f;
        float barsW = browseBarW * 5f + bStep * 4f;
        float totalW = browseNowTextW + bGap + barsW;
        float startX = browseNowRect.centerX() - totalW * 0.5f;
        browseNowTextLeft = startX;
        browseNowBarsX = startX + browseNowTextW + bGap;
        browseBarH = browseNowTextSize * 0.86f;
        browseNowBarsBottom = browseNowRect.centerY() + browseBarH * 0.46f;

        browseListTop = overlayBackRect.bottom + pagePad * 0.72f;
        browseListBottom = contentH - pagePad;
        browseListLeft = pagePad * 0.7f;
        browseListRight = contentW - pagePad * 0.7f;
        browseListH = Math.max(1f, browseListBottom - browseListTop);
        browseRowH = clamp(contentH * 0.135f, 68f, 96f);
        browseRowPad = clamp(contentW * 0.022f, 14f, 28f);
        browseIconSize = browseRowH * 0.58f;
        browseIconPx = Math.max(32, Math.round(browseIconSize));
        browseTitleSize = clamp(browseRowH * 0.26f, 16f, 28f);
        browseSubSize = clamp(browseRowH * 0.185f, 12f, 20f);
        browseHeaderTitleSize = clamp(overlayBackTextSize * 1.2f, 18f, 32f);
        browseHeaderBaselineY = overlayBackRect.centerY() + browseHeaderTitleSize * 0.36f;
        browseRowIconLeft = browseListLeft + browseRowPad;
        browseRowTextX = browseRowIconLeft + browseIconSize + browseRowPad * 0.85f;
        browseRowChevronSize = browseRowH * 0.16f;
        browseRowChevronX = browseListRight - browseRowPad - browseRowChevronSize;
        browseRowTextMaxW = Math.max(60f, browseRowChevronX - browseRowPad * 0.5f
                - browseRowTextX);
        browseOverscrollMax = Math.max(120f, contentH * 0.18f);

        float hitPadY = clamp(overlayTimeSize * 1.15f, 16f, 34f);
        float hitPadX = clamp(overlayProgressRect.height() * 2f, 12f, 28f);
        overlayProgressHitRect.set(overlayProgressRect.left - hitPadX,
                overlayProgressRect.top - hitPadY,
                overlayProgressRect.right + hitPadX,
                overlayProgressRect.bottom + hitPadY);
    }

    private void layoutBanner() {
        if (contentW <= 1f || contentH <= 1f) {
            bannerTitle = bannerRawTitle;
            bannerSub = bannerRawSub;
            return;
        }
        int currentPage = Math.round(pageSpring.value);
        boolean dashLayout = dashCardShowing
                || (activeOverlay == OVERLAY_NONE
                && isDashboardPage(currentPage)
                && calendarCardRect.width() > 100f);
        float bh = clamp(contentH * 0.115f, 64f, 96f);
        if (dashLayout) {
            bannerRect.set(calendarCardRect.left, pagePad,
                    calendarCardRect.right, pagePad + bh);
        } else {
            float bw = clamp(contentW * 0.46f, 360f, 680f);
            float left = (contentW - bw) * 0.5f;
            bannerRect.set(left, pagePad, left + bw, pagePad + bh);
        }
        bannerH = bh;
        bannerRestTop = pagePad;
        bannerTitleSize = clamp(bannerH * 0.32f, 16f, 27f);
        bannerSubSize = clamp(bannerH * 0.23f, 12f, 20f);
        bannerIconSize = bannerH * 0.60f;
        bannerIconPx = Math.max(24, Math.round(bannerIconSize * 0.86f));
        bannerPadX = clamp(bannerH * 0.32f, 14f, 28f);
        bannerMaxW = Math.max(80f, bannerRect.width());
        bannerMinW = Math.max(80f, bannerRect.width());
        bannerTitleMaxW = Math.max(80f, bannerRect.width() - bannerPadX * 2f
                - bannerIconSize - bannerPadX * 0.75f);
        if (bannerIconId != null && bannerIconId.length() > 0) {
            bannerIcon = bannerIcons.getIcon(bannerIconId, Math.max(24, bannerIconPx));
        }
        bold.setTextSize(bannerTitleSize);
        medium.setTextSize(bannerSubSize);
        bannerTitle = ellipsize(bannerRawTitle, bold, bannerTitleMaxW);
        bannerSub = ellipsize(bannerRawSub, medium, bannerTitleMaxW);
    }

    private static final int[] SETTINGS_TOGGLE_ROWS = {4, 5, 6, 7, 8, 10, 11};

    private void layoutSettings() {
        float margin = Math.max(pagePad * 1.2f,
                contentW * (contentW < 1100f ? 0.06f : 0.12f));
        float top = overlayBackRect.bottom + pagePad * 0.75f;
        float bottom = contentH - pagePad;
        settingsPanelRect.set(margin, top, contentW - margin, Math.max(top + 60f, bottom));
        float panelW = settingsPanelRect.width();
        float panelH = settingsPanelRect.height();
        settingsPadX = clamp(panelW * 0.045f, 16f, 42f);
        settingsPadY = clamp(panelH * 0.045f, 10f, 22f);
        float ts = theme.getTextScale();
        settingsLabelSize = clamp(panelW * 0.028f, 17f, 30f) * ts;
        settingsSmallSize = clamp(panelW * 0.022f, 13f, 22f) * ts;
        settingsFooterSize = settingsSmallSize;

        float rowH = clamp(contentH * 0.115f, 64f, 92f);
        float wallRowH = clamp(contentH * 0.21f, 112f, 172f);
        settingsRowH = rowH;
        settingsWallRowH = wallRowH;

        float y = settingsPanelRect.top + settingsPadY;
        float left = settingsPanelRect.left + settingsPadX;
        float right = settingsPanelRect.right - settingsPadX;
        for (int i = 0; i < settingsRowRects.length; i++) {
            float h = i == 1 ? wallRowH : rowH;
            settingsRowRects[i].set(left, y, right, y + h);
            y += h;
        }

        // Row 0: appearance 3-segment control.
        float segH = clamp(rowH * 0.58f, 34f, 54f);
        float segW = clamp(panelW * 0.46f, 270f, 500f);
        float segTop = settingsRowRects[0].centerY() - segH * 0.5f;
        float segThird = segW / 3f;
        settingsAutoRect.set(right - segW, segTop,
                right - segW * 2f / 3f, segTop + segH);
        settingsDarkRect.set(right - segW * 2f / 3f, segTop,
                right - segThird, segTop + segH);
        settingsLightRect.set(right - segThird, segTop,
                right, segTop + segH);

        // Row 1: iOS 27 wallpaper swatches.
        RectF wallRow = settingsRowRects[1];
        float swAvailH = wallRow.height() - settingsLabelSize * 1.55f
                - settingsSmallSize * 1.65f - settingsPadY * 0.5f;
        swatchPx = clamp(Math.min(panelW * 0.085f, swAvailH), 42f, 96f);
        float swGap = clamp(panelW * 0.035f, 14f, 40f);
        float totalSw = swatchPx * CarPlayTheme.WALLPAPER_COUNT
                + swGap * (CarPlayTheme.WALLPAPER_COUNT - 1);
        float startX = settingsPanelRect.centerX() - totalSw * 0.5f;
        float swTop = wallRow.top + settingsLabelSize * 1.55f;
        for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
            float sx = startX + i * (swatchPx + swGap);
            swatchSquareRect[i].set(sx, swTop, sx + swatchPx, swTop + swatchPx);
        }
        swatchLabelY = swTop + swatchPx + settingsSmallSize * 1.25f;

        // Row 2: icon style 3-segment control.
        float iconTop = settingsRowRects[2].centerY() - segH * 0.5f;
        settingsIconDefaultRect.set(right - segW, iconTop,
                right - segW * 2f / 3f, iconTop + segH);
        settingsIconDarkRect.set(right - segW * 2f / 3f, iconTop,
                right - segThird, iconTop + segH);
        settingsIconClearRect.set(right - segThird, iconTop,
                right, iconTop + segH);

        // Row 3: dock side 2-segment control.
        float segDockW = clamp(panelW * 0.40f, 220f, 420f);
        float dockHalf = segDockW * 0.5f;
        float dockTop = settingsRowRects[3].centerY() - segH * 0.5f;
        settingsDockLeftRect.set(right - segDockW, dockTop,
                right - dockHalf, dockTop + segH);
        settingsDockRightRect.set(right - dockHalf, dockTop,
                right, dockTop + segH);

        // Row toggles (green iOS switches).
        float swW = clamp(rowH * 0.72f, 44f, 70f);
        float swH = swW * 0.56f;
        for (int i = 0; i < settingsSwitchRect.length; i++) {
            settingsSwitchRect[i].setEmpty();
        }
        for (int k = 0; k < SETTINGS_TOGGLE_ROWS.length; k++) {
            int row = SETTINGS_TOGGLE_ROWS[k];
            RectF rr = settingsRowRects[row];
            settingsSwitchRect[row].set(right - swW,
                    rr.centerY() - swH * 0.5f, right, rr.centerY() + swH * 0.5f);
        }

        // Row 9: text size 4-segment control.
        float seg4W = clamp(panelW * 0.52f, 300f, 560f);
        float quarter = seg4W * 0.25f;
        float textTop = settingsRowRects[9].centerY() - segH * 0.5f;
        for (int i = 0; i < settingsTextScaleRect.length; i++) {
            float l = right - seg4W + i * quarter;
            settingsTextScaleRect[i].set(l, textTop, l + quarter, textTop + segH);
        }

        // Footer below row 10.
        float footerTop = y + settingsPadY;
        settingsFooterY = footerTop + settingsFooterSize * 1.25f;
        float contentBottom = settingsFooterY + settingsFooterSize * 1.5f + settingsPadY;
        float totalH = contentBottom - settingsPanelRect.top;
        settingsMaxScroll = Math.max(0f, totalH - panelH);
        if (settingsScrollSpring.target > settingsMaxScroll) {
            settingsScrollSpring.target = settingsMaxScroll;
        }
        if (settingsScrollSpring.value > settingsMaxScroll) {
            settingsScrollSpring.value = settingsMaxScroll;
            settingsScrollSpring.velocity = 0f;
        }

        layoutManagerList();
    }

    private void layoutManagerList() {
        managerListTop = settingsPanelRect.top + pagePad * 0.35f;
        managerListBottom = settingsPanelRect.bottom - pagePad * 0.35f;
        managerListLeft = settingsPanelRect.left + pagePad * 0.35f;
        managerListRight = settingsPanelRect.right - pagePad * 0.35f;
        managerListH = Math.max(1f, managerListBottom - managerListTop);
        managerRowH = clamp(contentH * 0.135f, 68f, 96f);
        managerRowPad = clamp(contentW * 0.022f, 14f, 28f);
        managerIconSize = managerRowH * 0.58f;
        managerIconPx = Math.max(32, Math.round(managerIconSize));
        managerTitleSize = clamp(managerRowH * 0.26f, 16f, 28f);
        managerSubSize = clamp(managerRowH * 0.185f, 12f, 20f);
        managerTextX = managerListLeft + managerRowPad + managerIconSize
                + managerRowPad * 0.85f;
        managerSwitchW = clamp(managerRowH * 0.72f, 44f, 70f);
        managerSwitchH = managerSwitchW * 0.56f;
        managerSwitchRight = managerListRight - managerRowPad;
        managerOrderBtnSize = clamp(managerRowH * 0.44f, 28f, 40f);
        managerOrderGap = clamp(managerOrderBtnSize * 0.18f, 4f, 7f);
        float downRight = managerSwitchRight - managerSwitchW - managerOrderGap;
        managerOrderDownRight = downRight;
        managerOrderUpRight = downRight - managerOrderBtnSize - managerOrderGap;
        float upLeft = managerOrderUpRight - managerOrderBtnSize;
        managerTextMaxW = Math.max(60f,
                upLeft - managerOrderGap - managerTextX);
        float resetH = clamp(overlayBackRect.height() * 0.78f, 30f, 44f);
        float resetW = clamp(resetH * 2.55f, 88f, 138f);
        managerResetRect.set(contentW - pagePad - resetW,
                overlayBackRect.centerY() - resetH * 0.5f,
                contentW - pagePad, overlayBackRect.centerY() + resetH * 0.5f);
        if (managerAppsLoaded) rebuildManagerRows();
    }

    private void rebuildManagerRows() {
        int n = managerApps.size();
        if (managerTitle.length < n) {
            int cap = n + 8;
            managerTitle = new String[cap];
            managerSub = new String[cap];
            managerEnabled = new boolean[cap];
        }
        bold.setTextSize(managerTitleSize > 0f ? managerTitleSize : 20f);
        medium.setTextSize(managerSubSize > 0f ? managerSubSize : 14f);
        float maxW = managerTextMaxW > 0f ? managerTextMaxW : 360f;
        for (int i = 0; i < n; i++) {
            CarPlayCustomApps.AppEntry e = managerApps.get(i);
            managerTitle[i] = ellipsize(e.label, bold, maxW);
            String subText = e.isBuiltin
                    ? (e.canHide ? "内置图标 · 可隐藏/排序" : "内置图标 · 常驻桌面")
                    : e.pkg;
            managerSub[i] = ellipsize(subText, medium, maxW);
            managerEnabled[i] = e.enabled;
        }
        managerMaxScroll = Math.max(0f, n * managerRowH - managerListH);
        if (listScrollSpring.target > managerMaxScroll) {
            listScrollSpring.target = managerMaxScroll;
        }
        if (listScrollSpring.value > managerMaxScroll) {
            listScrollSpring.value = managerMaxScroll;
            listScrollSpring.velocity = 0f;
        }
    }

    private void loadManagerApps() {
        final int generation = ++managerLoadGeneration;
        managerAppsLoaded = false;
        final int px = Math.max(32, managerIconPx);
        final int iconStyle = theme.getIconStyle();
        final boolean iconDark = theme.isDarkMode();
        final Context loadContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<CarPlayCustomApps.AppEntry> loaded =
                        CarPlayCustomApps.queryManagerApps(loadContext);
                final int count = loaded.size();
                final Bitmap[] icons = new Bitmap[count];
                if (count > 0) {
                    CarPlayIcons loader = new CarPlayIcons();
                    loader.setIconStyle(iconStyle);
                    loader.setDarkMode(iconDark);
                    for (int i = 0; i < count; i++) {
                        try {
                            CarPlayCustomApps.AppEntry e = loaded.get(i);
                            if (e.isBuiltin) {
                                icons[i] = loader.getIcon(e.builtinId, px);
                            } else {
                                icons[i] = loader.getPackageIcon(
                                        loadContext, e.pkg, px);
                            }
                        } catch (Throwable ignored) {
                            icons[i] = null;
                        }
                    }
                }
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (generation != managerLoadGeneration) return;
                        managerApps.clear();
                        managerApps.addAll(loaded);
                        managerIcons = icons;
                        managerAppsLoaded = true;
                        rebuildManagerRows();
                        if (attached) invalidate();
                    }
                });
            }
        }, "carui-apps-load");
        t.setDaemon(true);
        t.start();
    }

    private void onManagerRowClick(int index) {
        if (index < 0 || index >= managerApps.size()) return;
        CarPlayCustomApps.AppEntry e = managerApps.get(index);
        if (e.isBuiltin) {
            if (!e.canHide) return;
            CarPlayCustomApps.toggleBuiltinVisible(context, e.builtinId);
        } else {
            CarPlayCustomApps.togglePackage(context, e.pkg);
        }
        loadManagerApps();
    }

    private void onManagerMove(int index, int delta) {
        if (index < 0 || index >= managerApps.size()) return;
        CarPlayCustomApps.AppEntry e = managerApps.get(index);
        if (!e.enabled) return;
        if (CarPlayCustomApps.moveVisibleKey(context, e.unifiedKey(), delta)) {
            loadManagerApps();
        }
    }

    private void syncIconModes() {
        boolean dark = theme.isDarkMode();
        int style = theme.getIconStyle();
        dockIcons.setDarkMode(dark);
        gridIcons.setDarkMode(dark);
        overlayIcons.setDarkMode(dark);
        bannerIcons.setDarkMode(dark);
        browseIcons.setDarkMode(dark);
        glassIcons.setDarkMode(dark);
        dockIcons.setIconStyle(style);
        gridIcons.setIconStyle(style);
        overlayIcons.setIconStyle(style);
        bannerIcons.setIconStyle(style);
        browseIcons.setIconStyle(style);
        glassIcons.setIconStyle(style);
    }

    private void rebuildGlassShaders() {
        glassSheenShader = new LinearGradient(0f, 0f, 0f, 1f,
                new int[]{theme.glassSheenTop(), 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        glassRimShader = new LinearGradient(0f, 0f, 1f, 1f,
                new int[]{theme.glassRimTop(), theme.glassRimMid(),
                        theme.glassRimBottom()},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        glassSheenPaint.setShader(glassSheenShader);
        glassSheenPaint.setStyle(Paint.Style.FILL);
        glassRimPaint.setShader(glassRimShader);
        glassRimPaint.setStyle(Paint.Style.STROKE);
        glassRimPaint.setStrokeWidth(1.6f);
        dockRimShader = new LinearGradient(0f, 0f, 1f, 1f,
                new int[]{0x99FFFFFF, 0x28FFFFFF, 0x55FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        dockRimPaint.setShader(dockRimShader);
        dockRimPaint.setStyle(Paint.Style.STROKE);
        dockRimPaint.setStrokeWidth(1.8f);
        siriAuraShader = new RadialGradient(0f, 0f, 1f,
                new int[]{0x6622D3EE, 0x333B82F6, 0x00E879F9},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        siriAuraPaint.setShader(siriAuraShader);
        siriAuraPaint.setStyle(Paint.Style.FILL);
    }

    private void reloadThemeAssets() {
        if (layoutW <= 0 || layoutH <= 0) return;
        boolean dark = theme.isDarkMode();
        boolean boldText = theme.isBoldText();
        medium.setTypeface(boldText ? bold.getTypeface() : normalMediumTypeface);
        medium.setFakeBoldText(boldText);
        if (dark != assetsDarkApplied) {
            assetsDarkApplied = dark;
            overlayArtId = "";
            overlayArtwork = null;
            swatchLoadedPx = -1;
            swatchLoadedDark = !dark;
        }
        syncIconModes();
        wallpaper = theme.ensureWallpaper(context, layoutW, layoutH);
        blurredWp = theme.getBlurredWallpaper(layoutW, layoutH);
        rebuildGlassShaders();
        if (siriOrbPx > 0) {
            siriOrbBmp = glassIcons.getSiriOrb(context, siriOrbPx);
        }
        refreshDockIcons();
        refreshGridIcons();
        refreshOverlayArtwork();
        refreshSwatches();
        if (bannerIconId != null && bannerIconId.length() > 0 && bannerH > 0f) {
            bannerIcon = bannerIcons.getIcon(bannerIconId, Math.max(24, bannerIconPx));
        }
    }

    private void refreshDockIcons() {
        if (dockIconPx <= 0) return;
        for (int i = 0; i < 3; i++) {
            String sid = slotIds[i];
            if (sid != null && sid.startsWith("pkg:")) {
                String pkg = slotPackages[i];
                if (pkg == null || pkg.length() == 0) pkg = sid.substring(4);
                dockBitmaps[i] = dockIcons.getPackageIcon(context, pkg, dockIconPx);
            } else {
                dockBitmaps[i] = dockIcons.getIcon(sid, dockIconPx);
            }
        }
    }

    private void refreshGridIcons() {
        if (gridIconPx <= 0) return;
        if (snap != null) {
            gridIcons.setCalendarDate(snap.weekdayText, snap.dayText);
        }
        ensureGridArrays();
        int n = gridEntries.size();
        for (int i = 0; i < n; i++) {
            GridEntry e = gridEntries.get(i);
            if (e.isCustom) {
                gridBitmaps[i] = gridIcons.getPackageIcon(context, e.pkg, gridIconPx);
            } else {
                gridBitmaps[i] = gridIcons.getIcon(e.id, gridIconPx);
            }
        }
    }

    private void refreshOverlayArtwork() {
        if (overlayArtPx <= 0) return;
        String id = "music";
        String pkg = snap != null && snap.mediaPkg != null ? snap.mediaPkg : "";
        if (pkg.contains("qqmusic")) id = "qqmusic";
        else if (pkg.contains("luna") || pkg.contains("qishui")) id = "qishui";
        else if (pkg.contains("btm.m.auraplayer")) id = "auraplay";
        if (!id.equals(overlayArtId) || overlayArtLoadedPx != overlayArtPx
                || overlayArtwork == null || overlayArtwork.isRecycled()) {
            overlayArtId = id;
            overlayArtLoadedPx = overlayArtPx;
            overlayArtwork = overlayIcons.getIcon(id, overlayArtPx);
        }
    }

    private void refreshSwatches() {
        if (swatchPx <= 0) return;
        if (swatchBitmaps[0] != null && !swatchBitmaps[0].isRecycled()
                && swatchLoadedPx == Math.round(swatchPx)
                && swatchLoadedDark == theme.isDarkMode()) {
            return;
        }
        swatchLoadedPx = Math.round(swatchPx);
        swatchLoadedDark = theme.isDarkMode();
        for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
            swatchBitmaps[i] = CarPlayTheme.decodeWallpaperSwatch(
                    context, i, swatchLoadedPx, swatchLoadedDark);
        }
    }

    private void updateMediaStrings() {
        if (snap == null) return;
        boolean live = useLiveInfo();
        CarPlayMediaBrowser.MediaInfo mi = live ? mediaBrowser.getMediaInfo() : null;
        String title = live ? mi.title : snap.mediaTitle;
        String artist = live ? mi.artist : snap.mediaArtist;
        if (title == null || title.length() == 0) {
            title = live ? "正在播放" : (snap.mediaTitle == null ? "" : snap.mediaTitle);
        }
        if (lastFavTrackTitle == null || !lastFavTrackTitle.equals(title)) {
            lastFavTrackTitle = title;
            currentTrackFav = false;
        }
        if (artist == null) artist = "";
        if (live && artist.length() == 0) {
            String an = mediaBrowser.getAppName();
            artist = an == null ? "" : an;
        }
        if (!live && artist.length() == 0) {
            artist = snap.mediaArtist == null ? "" : snap.mediaArtist;
        }
        if (nowTitleSize > 0) {
            bold.setTextSize(nowTitleSize);
            medium.setTextSize(nowArtistSize);
            nowCardTitle = ellipsize(title, bold, Math.max(40f, nowTitleMaxW));
            nowCardArtist = ellipsize(artist, medium, Math.max(40f, nowTitleMaxW));
        } else {
            nowCardTitle = title;
            nowCardArtist = artist;
        }
        if (overlayTitleSize > 0) {
            bold.setTextSize(overlayTitleSize);
            medium.setTextSize(overlayArtistSize);
            overlayTitle = ellipsize(title, bold, contentW * 0.74f);
            overlayArtist = ellipsize(artist, medium, contentW * 0.74f);
        } else {
            overlayTitle = title;
            overlayArtist = artist;
        }
        String badge;
        if (live) {
            badge = mediaBrowser.getAppName();
            if (badge == null || badge.length() == 0) {
                badge = CarPlaySystemState.pkgToDisplayName(mi.pkg);
            }
        } else {
            badge = CarPlaySystemState.pkgToDisplayName(snap.mediaPkg);
        }
        if (badge == null || badge.length() == 0) badge = "正在播放";
        overlayBadge = badge;
        if (overlayBadgeTextSize > 0) {
            medium.setTextSize(overlayBadgeTextSize);
            float bw = medium.measureText(overlayBadge) + overlayBadgeTextSize * 1.7f;
            float minW = overlayBadgeRect.height() * 1.6f;
            if (bw < minW) bw = minW;
            float cx = contentW * 0.5f;
            float top = overlayBadgeRect.top;
            float bottom = overlayBadgeRect.bottom;
            overlayBadgeRect.set(cx - bw * 0.5f, top, cx + bw * 0.5f, bottom);
        }
        refreshCalendarCardText();
        updateWidgetTexts();
    }

    private void refreshCalendarCardText() {
        if (snap == null) {
            calCardTitle = "";
            calCardTime = "";
            calCard2Title = "";
            calCard2Time = "";
            return;
        }
        String title = snap.calEventTitle == null ? "" : snap.calEventTitle;
        String time = snap.calEventTime == null ? "" : snap.calEventTime;
        if (title.length() > 0) {
            if (calTitleMaxW > 0f && calTitleSize > 0f) {
                bold.setTextSize(calTitleSize);
                calCardTitle = ellipsize(title, bold, calTitleMaxW);
            } else {
                calCardTitle = title;
            }
            if (calTimeMaxW > 0f && calTimeSize > 0f) {
                medium.setTextSize(calTimeSize);
                calCardTime = ellipsize(time, medium, calTimeMaxW);
            } else {
                calCardTime = time;
            }
        } else {
            calCardTitle = "";
            calCardTime = "";
        }
        String title2 = snap.calEvent2Title == null ? "" : snap.calEvent2Title;
        String time2 = snap.calEvent2Time == null ? "" : snap.calEvent2Time;
        if (title2.length() > 0) {
            if (calTitleMaxW > 0f && calTitleSize > 0f) {
                bold.setTextSize(calTitleSize);
                calCard2Title = ellipsize(title2, bold, calTitleMaxW);
            } else {
                calCard2Title = title2;
            }
            if (calTimeMaxW > 0f && calTimeSize > 0f) {
                medium.setTextSize(calTimeSize);
                calCard2Time = ellipsize(time2, medium, calTimeMaxW);
            } else {
                calCard2Time = time2;
            }
        } else {
            calCard2Title = "";
            calCard2Time = "";
        }
    }

    private void updateWidgetTexts() {
        if (snap == null) return;
        if (Float.compare(lastWidgetTempC, snap.batteryTempC) != 0) {
            lastWidgetTempC = snap.batteryTempC;
            widgetTempText = String.format(java.util.Locale.US,
                    "%.1f°C", snap.batteryTempC);
        }
        if (lastWidgetBatteryPct != snap.batteryPct) {
            lastWidgetBatteryPct = snap.batteryPct;
            widgetBatteryPctText = snap.batteryPct + "%";
        }
        if (lastWidgetSignalLevel != snap.signalLevel
                || lastWidgetWifi != snap.wifiConnected) {
            lastWidgetSignalLevel = snap.signalLevel;
            lastWidgetWifi = snap.wifiConnected;
            widgetSignalText = "信号 " + snap.signalLevel + "/4 · "
                    + (snap.wifiConnected ? "Wi-Fi" : "蜂窝");
        }

        // Right-top schedule / live activity strings.
        String badge;
        String title;
        String sub;
        CarPlayNotificationListener.LiveActivityState la = activeLiveActivity();
        if (la != null) {
            badge = liveBadgeText == null || liveBadgeText.length() == 0
                    ? "实时活动" : liveBadgeText;
            title = liveTitleText == null ? "" : liveTitleText;
            sub = liveSubText == null ? "" : liveSubText;
        } else {
            badge = "今日日程";
            if (calCardTitle != null && calCardTitle.length() > 0) {
                title = calCardTitle;
                sub = calCardTime == null ? "" : calCardTime;
            } else {
                title = "今日无日程";
                sub = "点击查看或添加日历日程";
            }
        }
        float sdBadgeSize = widgetScheduleBadgeSize > 0f
                ? widgetScheduleBadgeSize : 12f;
        float sdTitleSize = widgetScheduleTitleSize > 0f
                ? widgetScheduleTitleSize : 18f;
        float sdSubSize = widgetScheduleSubSize > 0f
                ? widgetScheduleSubSize : 13f;
        float maxW = widgetScheduleTitleMaxW > 0f
                ? widgetScheduleTitleMaxW : 160f;
        medium.setTextSize(sdBadgeSize);
        widgetScheduleBadge = ellipsize(badge, medium, maxW);
        bold.setTextSize(sdTitleSize);
        widgetScheduleTitle = ellipsize(title, bold, maxW);
        medium.setTextSize(sdSubSize);
        widgetScheduleSub = ellipsize(sub, medium, maxW);

        // Right-bottom compact now playing strings.
        boolean live = useLiveInfo();
        CarPlayMediaBrowser.MediaInfo mi = live ? mediaBrowser.getMediaInfo() : null;
        String mTitle = live ? mi.title : snap.mediaTitle;
        String mArtist = live ? mi.artist : snap.mediaArtist;
        if (mTitle == null || mTitle.length() == 0) {
            mTitle = live ? "正在播放"
                    : (snap.mediaTitle == null ? "" : snap.mediaTitle);
        }
        if (mArtist == null) mArtist = "";
        if (live && mArtist.length() == 0) {
            String an = mediaBrowser.getAppName();
            mArtist = an == null ? "" : an;
        }
        if (!live && mArtist.length() == 0) {
            mArtist = snap.mediaArtist == null ? "" : snap.mediaArtist;
        }
        if (mTitle.length() == 0) mTitle = "未在播放";
        float mtSize = widgetMediaTitleSize > 0f ? widgetMediaTitleSize : 16f;
        float msSize = widgetMediaSubSize > 0f ? widgetMediaSubSize : 12f;
        float mMaxW = widgetMediaTitleMaxW > 0f ? widgetMediaTitleMaxW : 120f;
        bold.setTextSize(mtSize);
        widgetMediaTitle = ellipsize(mTitle, bold, mMaxW);
        medium.setTextSize(msSize);
        widgetMediaSub = ellipsize(mArtist, medium, mMaxW);
    }

    private boolean useLiveInfo() {
        CarPlayMediaBrowser mb = mediaBrowser;
        if (mb == null || !mb.isConnected()) return false;
        CarPlayMediaBrowser.MediaInfo mi = mb.getMediaInfo();
        if (mi == null) return false;
        return (mi.title != null && mi.title.length() > 0) || mi.playing
                || mi.albumArt != null || mi.durMs > 0L;
    }

    private boolean isMediaPlaying() {
        if (useLiveInfo()) {
            return mediaBrowser.getMediaInfo().playing;
        }
        return snap != null && snap.mediaPlaying;
    }

    private String currentMediaTitle() {
        if (useLiveInfo()) {
            String t = mediaBrowser.getMediaInfo().title;
            return t == null ? "" : t;
        }
        return snap != null && snap.mediaTitle != null ? snap.mediaTitle : "";
    }

    private long currentMediaDurMs() {
        if (useLiveInfo()) {
            long d = mediaBrowser.getMediaInfo().durMs;
            return d > 0L ? d : 0L;
        }
        if (snap == null) return 0L;
        return snap.mediaDurMs > 0L ? snap.mediaDurMs : 0L;
    }

    private String currentMediaPkg() {
        if (useLiveInfo()) {
            String p = mediaBrowser.getMediaInfo().pkg;
            return p == null ? "" : p;
        }
        return snap != null && snap.mediaPkg != null ? snap.mediaPkg : "";
    }

    private void updateNowPlayingLyric(long posMs) {
        String raw1 = "";
        String raw2 = "";
        int activeIdx = -1;
        CarPlayMediaBrowser.MediaInfo mi = mediaBrowser != null
                ? mediaBrowser.getMediaInfo() : null;
        List<CarPlayMediaBrowser.LyricLine> lines = mi != null ? mi.lyrics : null;
        boolean hasLyrics = lines != null && !lines.isEmpty();
        if (hasLyrics) {
            int lo = 0;
            int hi = lines.size() - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                CarPlayMediaBrowser.LyricLine ln = lines.get(mid);
                if (ln.timeMs <= posMs) {
                    activeIdx = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (activeIdx >= 0 && activeIdx < lines.size()) {
                CarPlayMediaBrowser.LyricLine cur = lines.get(activeIdx);
                raw1 = cur.text == null ? "" : cur.text;
                String tr = cur.translation;
                if (tr != null && tr.length() > 0) {
                    raw2 = tr;
                } else if (activeIdx + 1 < lines.size()) {
                    CarPlayMediaBrowser.LyricLine nx = lines.get(activeIdx + 1);
                    raw2 = nx.text == null ? "" : nx.text;
                }
            }
        }
        if (!hasLyrics) {
            String ticker = CarPlayNotificationListener
                    .getLiveTickerLyric(currentMediaPkg());
            if (ticker != null && ticker.length() > 0) {
                raw1 = ticker;
                raw2 = "";
                activeIdx = -1;
            }
        }
        lastLyricIndex = activeIdx;
        updateLyricCache(raw1, raw2);
    }

    private void updateLyricCache(String raw1, String raw2) {
        if (raw1 == null) raw1 = "";
        if (raw2 == null) raw2 = "";
        if (lastLyricRaw1 != null && lastLyricRaw2 != null
                && raw1.equals(lastLyricRaw1) && raw2.equals(lastLyricRaw2)) {
            return;
        }
        lastLyricRaw1 = raw1;
        lastLyricRaw2 = raw2;
        if (raw1.length() == 0) {
            cachedLyricLine1 = "";
            cachedLyricLine2 = "";
            return;
        }
        bold.setTextSize(overlayLyric1Size);
        cachedLyricLine1 = ellipsize(raw1, bold, overlayLyricMaxW);
        if (raw2.length() > 0) {
            medium.setTextSize(overlayLyric2Size);
            cachedLyricLine2 = ellipsize(raw2, medium, overlayLyricMaxW);
        } else {
            cachedLyricLine2 = "";
        }
    }

    private long currentMediaPosMs() {
        if (useLiveInfo()) {
            CarPlayMediaBrowser.MediaInfo mi = mediaBrowser.getMediaInfo();
            long pos = mi.posMs;
            if (mi.playing && mi.posUptimeMs > 0L) {
                long elapsed = SystemClock.uptimeMillis() - mi.posUptimeMs;
                if (elapsed > 0L) pos += elapsed;
            }
            if (pos < 0L) pos = 0L;
            long dur = mi.durMs;
            if (dur > 0L && pos > dur) pos = dur;
            return pos;
        }
        if (snap == null) return 0L;
        long dur = snap.mediaDurMs;
        long pos = snap.mediaPosMs;
        if (snap.mediaPlaying) {
            long anchor = snap.snapshotUptimeMs > 0L
                    ? snap.snapshotUptimeMs : snap.mediaPosAtMs;
            long elapsed = SystemClock.uptimeMillis() - anchor;
            if (elapsed > 0L) pos += elapsed;
        }
        if (pos < 0L) pos = 0L;
        if (dur > 0L && pos > dur) pos = dur;
        return pos;
    }

    private void refreshBrowseStrings() {
        if (mediaBrowser == null) return;
        String appName = mediaBrowser.getAppName();
        if (appName == null) appName = "";
        boolean connected = mediaBrowser.isConnected();

        ArrayList<CarPlayMediaBrowser.BrowseItem> tabs = mediaBrowser.getRootTabs();
        int tabN = Math.min(4, tabs.size());
        browseTabCount = tabN;
        for (int i = 0; i < 4; i++) {
            if (i < tabN) {
                String t = tabs.get(i).title;
                browseTabTitles[i] = t == null ? "" : t;
            } else {
                browseTabTitles[i] = "";
            }
        }
        browseTabActive = mediaBrowser.getActiveTab();
        browseShowTabs = tabN > 0 && mediaBrowser.isAtRoot();
        if (tabN > 0) {
            float gap = 8f;
            float areaW = Math.max(10f, browseBarRight - browseBarLeft);
            float tw = Math.max(20f, (areaW - gap * (tabN - 1)) / tabN);
            for (int i = 0; i < 4; i++) {
                if (i < tabN) {
                    float l = browseBarLeft + i * (tw + gap);
                    browseTabRect[i].set(l, browseTabTop, l + tw, browseTabTop + browseTabH);
                } else {
                    browseTabRect[i].set(0f, 0f, 0f, 0f);
                }
            }
        }

        if (browseShowTabs) {
            browseHeaderText = "";
        } else {
            String ct = mediaBrowser.getCurrentTitle();
            if (ct == null || ct.length() == 0) ct = appName;
            if (browseHeaderTitleSize > 0f) {
                bold.setTextSize(browseHeaderTitleSize);
                float availW = Math.max(60f, browseNowRect.left - browseBarLeft);
                browseHeaderText = ellipsize(ct, bold, availW);
            } else {
                browseHeaderText = ct;
            }
        }

        CarPlayMediaBrowser.MediaInfo mi = mediaBrowser.getMediaInfo();
        boolean live = useLiveInfo();
        String activeTitle = live && mi != null && mi.title != null ? mi.title : "";
        boolean playing = isMediaPlaying();
        ArrayList<CarPlayMediaBrowser.BrowseItem> list = mediaBrowser.getItems();
        int n = list.size();
        if (browseRowTitle.length < n) {
            int cap = n + 8;
            browseRowTitle = new String[cap];
            browseRowSub = new String[cap];
            browseRowIcon = new Bitmap[cap];
            browseRowBrowsable = new boolean[cap];
            browseRowPlayable = new boolean[cap];
            browseRowActive = new boolean[cap];
        }
        browseRowCount = n;
        int fallbackPx = Math.max(32, browseIconPx);
        Bitmap fallback = n > 0 ? browseIcons.getIcon(mediaAppIconId, fallbackPx) : null;
        bold.setTextSize(browseTitleSize > 0f ? browseTitleSize : 20f);
        medium.setTextSize(browseSubSize > 0f ? browseSubSize : 14f);
        float titleMaxW = browseRowTextMaxW > 0f ? browseRowTextMaxW : 400f;
        for (int i = 0; i < n; i++) {
            CarPlayMediaBrowser.BrowseItem it = list.get(i);
            String t = it.title == null ? "" : it.title;
            String s = it.subtitle == null ? "" : it.subtitle;
            if (t.length() == 0) t = "未知曲目";
            browseRowTitle[i] = ellipsize(t, bold, titleMaxW);
            browseRowSub[i] = s.length() == 0 ? "" : ellipsize(s, medium, titleMaxW);
            Bitmap ic = it.icon;
            if (ic == null || ic.isRecycled()) ic = fallback;
            browseRowIcon[i] = ic;
            browseRowBrowsable[i] = it.browsable;
            browseRowPlayable[i] = it.playable;
            browseRowActive[i] = playing && live && activeTitle.length() > 0
                    && activeTitle.equals(it.title);
        }
        browseMaxScroll = Math.max(0f, browseRowCount * browseRowH - browseListH);
        if (listScrollSpring.target > browseMaxScroll) {
            listScrollSpring.target = browseMaxScroll;
        }
        if (browseRowCount == 0) {
            String st = mediaBrowser.getStatusText();
            if (st != null && st.length() > 0) {
                browseEmptyText = st;
            } else if (connected) {
                browseEmptyText = "暂无曲目，可点击右上角「正在播放」控制";
            } else {
                browseEmptyText = "正在连接" + appName + "媒体库…";
            }
            medium.setTextSize(clamp(browseTitleSize * 0.82f, 14f, 22f));
            float maxW = Math.max(100f, browseListRight - browseListLeft - pagePad);
            browseEmptyText = ellipsize(browseEmptyText, medium, maxW);
        } else {
            browseEmptyText = "";
        }
    }

    private static String ellipsize(String src, Paint p, float maxW) {
        if (src == null) return "";
        if (maxW <= 0f || p.measureText(src) <= maxW) return src;
        String ell = "…";
        float ellW = p.measureText(ell);
        int n = src.length();
        while (n > 1) {
            if (p.measureText(src, 0, n) + ellW <= maxW) break;
            n--;
        }
        return src.substring(0, n).trim() + ell;
    }

    private void syncFromSnapshot(boolean force) {
        CarPlaySystemState.Snapshot s = sysState.getCurrent();
        if (s == null) return;
        if (!force && s == lastSyncedSnapshot) return;
        lastSyncedSnapshot = s;
        snap = s;
        String alarmText = s.nextAlarmText == null ? "" : s.nextAlarmText;
        boolean alarmChanged = !alarmText.equals(lastAlarmText);
        lastAlarmText = alarmText;
        refreshCalendarCardText();
        if (alarmChanged) refreshLiveActivityTexts();
        updateWidgetTexts();

        boolean calChanged = lastCalWeekday == null || lastCalDay == null
                || !s.weekdayText.equals(lastCalWeekday)
                || !s.dayText.equals(lastCalDay);
        if (calChanged) {
            lastCalWeekday = s.weekdayText;
            lastCalDay = s.dayText;
            gridIcons.setCalendarDate(s.weekdayText, s.dayText);
            if (layoutW > 0 && gridBitmaps[0] != null) {
                refreshGridIcons();
            }
        }

        boolean mediaChanged = lastMediaTitle == null || lastMediaArtist == null
                || lastMediaPkg == null
                || !s.mediaTitle.equals(lastMediaTitle)
                || !s.mediaArtist.equals(lastMediaArtist)
                || !s.mediaPkg.equals(lastMediaPkg);
        if (mediaChanged) {
            String oldTitle = lastMediaTitle;
            boolean trackChanged = oldTitle != null
                    && !oldTitle.equals(s.mediaTitle)
                    && s.mediaPlaying
                    && activeOverlay != OVERLAY_NOW_PLAYING;
            lastMediaTitle = s.mediaTitle;
            lastMediaArtist = s.mediaArtist;
            lastMediaPkg = s.mediaPkg;
            updateMediaStrings();
            refreshOverlayArtwork();
            refreshBrowseStrings();
            autoSyncAudioSlot(s.mediaPkg);
            if (trackChanged) {
                showBanner(mediaIconId(s.mediaPkg), s.mediaTitle, s.mediaArtist);
            }
        }
        if (s.mediaPlaying || isMediaPlaying()) {
            ensureFrame();
        }
        if (isWidgetsPageVisible()) ensureFrame();
    }

    private void ensureWidgetsFrameIfVisible() {
        if (isWidgetsPageVisible()) ensureFrame();
    }

    private void autoSyncAudioSlot(String mediaPkg) {
        if (mediaPkg == null) return;
        String newId = null;
        String newLabel = null;
        String newPkg = null;
        if (mediaPkg.contains("qqmusic")) {
            newId = "qqmusic";
            newLabel = "QQ音乐";
            newPkg = PKG_QQMUSIC;
        } else if (mediaPkg.contains("luna") || mediaPkg.contains("qishui")) {
            newId = "qishui";
            newLabel = "汽水音乐";
            newPkg = PKG_QISHUI;
        } else if (mediaPkg.contains("btm.m.auraplayer")) {
            newId = "auraplay";
            newLabel = "AuraPlay";
            newPkg = PKG_AURAPLAY;
        } else if (mediaPkg.contains("netease")) {
            newId = "netease";
            newLabel = "网易云音乐";
            newPkg = PKG_NETEASE;
        } else if (mediaPkg.contains("kugou")) {
            newId = "kugou";
            newLabel = "酷狗音乐";
            newPkg = PKG_KUGOU;
        } else if (mediaPkg.contains("kuwo")) {
            newId = "kuwo";
            newLabel = "酷我音乐";
            newPkg = PKG_KUWO;
        } else if (mediaPkg.contains("cmccwm") || mediaPkg.contains("migu")) {
            newId = "migu";
            newLabel = "咪咕音乐";
            newPkg = PKG_MIGU;
        } else if (mediaPkg.contains("ximalaya")) {
            newId = "ximalaya";
            newLabel = "喜马拉雅";
            newPkg = PKG_XIMALAYA;
        } else if (mediaPkg.contains("shinyv") || mediaPkg.contains("cnr")) {
            newId = "yunting";
            newLabel = "云听";
            newPkg = "com.shinyv.cnr";
        } else if (mediaPkg.contains("com.xs.fm")) {
            newId = "fanqiefm";
            newLabel = "番茄畅听";
            newPkg = "com.xs.fm";
        } else if (mediaPkg.contains("fandengreader")) {
            newId = "fanshu";
            newLabel = "帆书";
            newPkg = "io.dushu.fandengreader";
        } else if (mediaPkg.contains("com.miui.fm") || mediaPkg.contains("qtradio")) {
            newId = "qingting";
            newLabel = "蜻蜓FM";
            newPkg = "com.miui.fm";
        } else if (mediaPkg.contains("com.ifeng.fhdt")) {
            newId = "ifengfm";
            newLabel = "凤凰FM";
            newPkg = "com.ifeng.fhdt";
        } else if (isAudiobookPackage(mediaPkg)) {
            newId = "audiobooks";
            newLabel = "有声书";
            newPkg = PKG_XIMALAYA;
        } else if (CarPlayMediaBrowser.isMediaPackage(mediaPkg)
                || isRadioPackage(mediaPkg)) {
            newId = "music";
            newLabel = "音乐";
            newPkg = PKG_HEYTAP;
        }
        if (newId == null) return;
        if (!"music".equals(newId) && !"audiobooks".equals(newId)) {
            newPkg = firstInstalledPackage(packageCandidatesFor(newId), newPkg);
        }
        if (newId.equals(slotIds[1]) && SLOT_APP == slotKinds[1]) {
            if (mediaPkg.equals(slotPackages[1])) return;
        }
        slotIds[1] = newId;
        slotLabels[1] = newLabel;
        slotPackages[1] = newPkg;
        slotKinds[1] = SLOT_APP;
        refreshDockIcons();
        invalidate();
    }

    private static boolean isAudiobookPackage(String mediaPkg) {
        if (mediaPkg == null) return false;
        String lower = mediaPkg.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("audiobook") || lower.contains("books")
                || lower.contains("ting.mp3");
    }

    private static boolean isRadioPackage(String mediaPkg) {
        if (mediaPkg == null) return false;
        String lower = mediaPkg.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("radio") || lower.contains("fm")
                || lower.contains("qtradio");
    }

    private static String mediaIconId(String mediaPkg) {
        if (mediaPkg != null) {
            if (mediaPkg.contains("qqmusic")) return "qqmusic";
            if (mediaPkg.contains("luna") || mediaPkg.contains("qishui")) return "qishui";
            if (mediaPkg.contains("btm.m.auraplayer")) return "auraplay";
            if (mediaPkg.contains("netease")) return "netease";
            if (mediaPkg.contains("kugou")) return "kugou";
            if (mediaPkg.contains("kuwo")) return "kuwo";
            if (mediaPkg.contains("cmccwm") || mediaPkg.contains("migu")) return "migu";
            if (mediaPkg.contains("ximalaya")) return "ximalaya";
            if (mediaPkg.contains("shinyv") || mediaPkg.contains("cnr")) return "yunting";
            if (mediaPkg.contains("com.xs.fm")) return "fanqiefm";
            if (mediaPkg.contains("fandengreader")) return "fanshu";
            if (mediaPkg.contains("com.miui.fm") || mediaPkg.contains("qtradio")) return "qingting";
            if (mediaPkg.contains("com.ifeng.fhdt")) return "ifengfm";
            if (isAudiobookPackage(mediaPkg)) return "audiobooks";
            if (isRadioPackage(mediaPkg)) return "music";
        }
        return "music";
    }

    private static boolean isMusicId(String id) {
        return "music".equals(id) || "qqmusic".equals(id) || "qishui".equals(id)
                || "netease".equals(id) || "kugou".equals(id)
                || "kuwo".equals(id) || "migu".equals(id)
                || "ximalaya".equals(id)
                || "yunting".equals(id) || "fanqiefm".equals(id)
                || "fanshu".equals(id) || "qingting".equals(id)
                || "ifengfm".equals(id);
    }

    private String musicPkgForId(String id) {
        if ("qqmusic".equals(id)) {
            return firstInstalledPackage(packageCandidatesFor(id), PKG_QQMUSIC);
        }
        if ("qishui".equals(id)) return PKG_QISHUI;
        if ("netease".equals(id)
                || "kugou".equals(id)
                || "kuwo".equals(id)
                || "migu".equals(id)
                || "ximalaya".equals(id)
                || "yunting".equals(id)
                || "fanqiefm".equals(id)
                || "fanshu".equals(id)
                || "qingting".equals(id)
                || "ifengfm".equals(id)) {
            return firstInstalledPackage(packageCandidatesFor(id),
                    packageCandidatesFor(id)[0]);
        }
        return PKG_HEYTAP;
    }

    private String firstInstalledPackage(String[] candidates, String fallback) {
        if (candidates != null) {
            for (int i = 0; i < candidates.length; i++) {
                String cand = candidates[i];
                if (cand != null && cand.length() > 0
                        && isPackageInstalled(cand)) {
                    return cand;
                }
            }
        }
        return fallback;
    }

    private void showBanner(String iconId, String title, String sub) {
        showBanner(iconId, title, sub, 3200L);
    }

    private void showBanner(String iconId, String title, String sub, long durationMs) {
        String id = iconId == null ? "music" : iconId;
        String t = title == null ? "" : title;
        String s = sub == null ? "" : sub;
        bannerIconId = id;
        if (!"messages".equals(id)) {
            bannerIsMessage = false;
            bannerSpeakText = "";
        }
        bannerIsMedia = "music".equals(id) || "qqmusic".equals(id)
                || "qishui".equals(id) || "nowplaying".equals(id)
                || "netease".equals(id) || "kugou".equals(id)
                || "kuwo".equals(id) || "migu".equals(id)
                || "ximalaya".equals(id) || "auraplay".equals(id)
                || "yunting".equals(id) || "fanqiefm".equals(id)
                || "fanshu".equals(id) || "qingting".equals(id)
                || "ifengfm".equals(id);
        bannerRawTitle = t;
        bannerRawSub = s;
        layoutBanner();
        bannerSpring.stiffness = 360f;
        bannerSpring.damping = 34f;
        bannerSpring.target = 1f;
        long duration = Math.max(500L, durationMs);
        bannerHideAtMs = SystemClock.uptimeMillis() + duration;
        uiHandler.removeCallbacks(bannerHideRunnable);
        uiHandler.postDelayed(bannerHideRunnable, duration);
        ensureFrame();
        invalidate();
    }

    private void dismissBanner() {
        uiHandler.removeCallbacks(bannerHideRunnable);
        bannerIsMessage = false;
        bannerSpeakText = "";
        bannerSpring.target = 0f;
        ensureFrame();
        invalidate();
    }

    private boolean updateCallDurationText(long nowMs) {
        if (callState != CarPlayPhoneManager.CALL_STATE_OFFHOOK
                || callConnectedAtMs <= 0L) return false;
        long sec = (nowMs - callConnectedAtMs) / 1000L;
        if (sec < 0L) sec = 0L;
        if (sec == callDurationSeconds) return false;
        callDurationSeconds = sec;
        long min = sec / 60L;
        long rem = sec % 60L;
        String mm = min < 10L ? "0" + min : Long.toString(min);
        String ss = rem < 10L ? "0" + rem : Long.toString(rem);
        callDurationText = mm + ":" + ss;
        return true;
    }

    private void refreshCallStatus() {
        CarPlayPhoneManager.CallStatus status = CarPlayPhoneManager.readCallStatus(context);
        int nextState = status == null ? CarPlayPhoneManager.CALL_STATE_IDLE : status.state;
        String nextName = status == null ? "" : status.callerName;
        String nextNumber = status == null ? "" : status.callerNumber;
        if (nextState == callState
                && nextName.equals(callCallerName)
                && nextNumber.equals(callCallerNumber)) {
            if (callState == CarPlayPhoneManager.CALL_STATE_OFFHOOK
                    && updateCallDurationText(SystemClock.uptimeMillis())) {
                buildCallCardText();
                if (attached) invalidate();
            }
            return;
        }
        int prevState = callState;
        callState = nextState;
        callCallerName = nextName == null ? "" : nextName;
        callCallerNumber = nextNumber == null ? "" : nextNumber;
        if (nextState == CarPlayPhoneManager.CALL_STATE_OFFHOOK) {
            if (prevState != CarPlayPhoneManager.CALL_STATE_OFFHOOK
                    || callConnectedAtMs <= 0L) {
                callConnectedAtMs = SystemClock.uptimeMillis();
                callDurationSeconds = -1L;
                callDurationText = "00:00";
                updateCallDurationText(callConnectedAtMs);
            }
        } else {
            callConnectedAtMs = 0L;
            callDurationSeconds = -1L;
            callDurationText = "00:00";
            if (nextState == CarPlayPhoneManager.CALL_STATE_IDLE) {
                callMicMuted = false;
            }
        }
        if (nextState == CarPlayPhoneManager.CALL_STATE_RINGING
                && activeOverlay == OVERLAY_EMBEDDED_APP) {
            exitEmbeddedApp();
        }
        if (layoutW > 0 && layoutH > 0) {
            layoutCallCard();
        } else {
            buildCallCardText();
        }
        if (attached) invalidate();
    }

    private void layoutCallCard() {
        if (contentW <= 1f || contentH <= 1f) return;
        int currentPage = Math.round(pageSpring.value);
        boolean dashLayout = dashCardShowing
                || (activeOverlay == OVERLAY_NONE
                && isDashboardPage(currentPage)
                && calendarCardRect.width() > 100f);
        if (dashLayout) {
            float callLeft = calendarCardRect.left;
            float callRight = calendarCardRect.right;
            float callH = clamp(contentH * 0.135f, 76f, 112f);
            float callBottom = contentH - indicatorH - pagePad;
            callBannerRect.set(callLeft, callBottom - callH, callRight, callBottom);
        } else {
            float w = clamp(contentW * 0.56f, 440f, 760f);
            float h = clamp(contentH * 0.125f, 72f, 108f);
            float left = (contentW - w) * 0.5f;
            float top = contentH - pagePad - h;
            callBannerRect.set(left, top, left + w, top + h);
        }
        float left = callBannerRect.left;
        float top = callBannerRect.top;
        float w = callBannerRect.width();
        float h = callBannerRect.height();
        callTitleSize = clamp(h * 0.30f, 18f, 30f);
        callSubSize = clamp(h * 0.21f, 12f, 20f);
        callButtonTextSize = clamp(h * 0.19f, 11f, 18f);
        float btnD = clamp(h * 0.58f, 42f, 64f);
        float btnR = btnD * 0.5f;
        float cy = top + h * 0.5f;
        float rightPad = h * 0.28f;
        float hangCx = left + w - rightPad - btnR;
        callHangupRect.set(hangCx - btnR, cy - btnR,
                hangCx + btnR, cy + btnR);
        float textRight;
        callAnswerRect.setEmpty();
        callMuteRect.setEmpty();
        if (callState == CarPlayPhoneManager.CALL_STATE_RINGING) {
            float gap = btnD * 0.34f;
            float ansCx = hangCx - btnD - gap;
            callAnswerRect.set(ansCx - btnR, cy - btnR,
                    ansCx + btnR, cy + btnR);
            textRight = callAnswerRect.left - h * 0.25f;
        } else if (callState == CarPlayPhoneManager.CALL_STATE_OFFHOOK) {
            float gap = btnD * 0.34f;
            float muteCx = hangCx - btnD - gap;
            callMuteRect.set(muteCx - btnR, cy - btnR,
                    muteCx + btnR, cy + btnR);
            textRight = callMuteRect.left - h * 0.25f;
        } else {
            textRight = callHangupRect.left - h * 0.25f;
        }
        callPadX = clamp(h * 0.42f, 18f, 36f);
        callTextX = left + callPadX;
        callTitleMaxW = Math.max(60f, textRight - callTextX);
        buildCallCardText();
    }

    private void buildCallCardText() {
        if (callState == CarPlayPhoneManager.CALL_STATE_IDLE) {
            callTitle = "";
            callSub = "";
            return;
        }
        String title;
        if (callCallerName.length() > 0) {
            title = callCallerName;
        } else if (callCallerNumber.length() > 0) {
            title = callCallerNumber;
        } else {
            title = "未知号码";
        }
        String sub;
        if (callState == CarPlayPhoneManager.CALL_STATE_OFFHOOK) {
            sub = "通话中 · " + callDurationText;
        } else {
            String status = "来电";
            sub = status;
            if (callCallerNumber.length() > 0 && !callCallerNumber.equals(title)) {
                sub = status + " · " + callCallerNumber;
            }
        }
        if (callTitleMaxW > 0f && callTitleSize > 0f) {
            bold.setTextSize(callTitleSize);
            medium.setTextSize(callSubSize);
            callTitle = ellipsize(title, bold, callTitleMaxW);
            callSub = ellipsize(sub, medium, callTitleMaxW);
        } else {
            callTitle = title;
            callSub = sub;
        }
    }

    private void performCallAction(final boolean answer) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                if (answer) {
                    CarPlayPhoneManager.answerCall(context);
                } else {
                    CarPlayPhoneManager.endCall(context);
                }
                uiHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshCallStatus();
                    }
                }, 300L);
            }
        }, answer ? "carui-call-answer" : "carui-call-hangup");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------------
    // On-demand animation + zero-allocation onDraw
    // ---------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || layoutW != w || layoutH != h) return;
        if (snap == null) return;

        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            // Paint the full wallpaper first so the rounded corners and thin
            // margin around the embedded app window reveal the CarPlay wallpaper.
            if (wallpaper != null && !wallpaper.isRecycled()) {
                c.drawBitmap(wallpaper, 0f, 0f, bitmapPaint);
            } else {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(theme.isDarkMode() ? 0xFF101318 : 0xFFF2F2F7);
                c.drawRect(0f, 0f, w, h, fill);
            }
            drawDock(c);
            drawBanner(c);
            drawCallCard(c);
            drawSiri(c, w, h);
            drawFocusRing(c);
            return;
        }

        c.drawColor(0xFF000000);
        if (wallpaper != null && !wallpaper.isRecycled()) {
            c.drawBitmap(wallpaper, 0f, 0f, bitmapPaint);
        } else {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.isDarkMode() ? 0xFF101318 : 0xFFF2F2F7);
            c.drawRect(0f, 0f, w, h, fill);
        }

        c.save();
        // Clip only vertically: pages may glide across under the translucent Dock.
        c.clipRect(0f, 0f, layoutW, layoutH);
        if (activeOverlay == OVERLAY_NONE || zoomSpring.value < 0.99f) {
            drawPager(c);
        }
        if (activeOverlay != OVERLAY_NONE) {
            c.save();
            c.clipRect(contentLeft, 0f, contentRight, contentH);
            drawOverlay(c);
            c.restore();
        }
        c.restore();

        if (activeOverlay == OVERLAY_NONE) {
            drawPageIndicator(c);
        }
        drawDock(c);
        drawBanner(c);
        drawCallCard(c);
        drawSiri(c, w, h);
        drawFocusRing(c);
    }

    // ---------------------------------------------------------------------
    // iOS 27 Liquid Glass rendering (zero-allocation onDraw)
    // ---------------------------------------------------------------------

    private void drawLiquidGlass(Canvas c, RectF rect, float radius,
                                 boolean elevated, float screenOffsetX) {
        drawGlassInternal(c, rect, radius, elevated, screenOffsetX, 255,
                theme.glassTintBg(elevated), false);
    }

    private void drawLiquidGlass(Canvas c, RectF rect, float radius,
                                 boolean elevated, float screenOffsetX, int alpha) {
        drawGlassInternal(c, rect, radius, elevated, screenOffsetX, alpha,
                theme.glassTintBg(elevated), false);
    }

    private void drawLiquidGlass(Canvas c, RectF rect, float radius,
                                 boolean elevated, float screenOffsetX,
                                 int alpha, int tintColor) {
        drawGlassInternal(c, rect, radius, elevated, screenOffsetX, alpha,
                tintColor, false);
    }

    private void drawGlassCircle(Canvas c, float cx, float cy, float r,
                                 int tintColor, boolean elevated,
                                 float screenOffsetX, int alpha) {
        if (r <= 0f) return;
        glassShapeRect.set(cx - r, cy - r, cx + r, cy + r);
        drawGlassInternal(c, glassShapeRect, r, elevated, screenOffsetX,
                alpha, tintColor, true);
    }

    private void drawGlassInternal(Canvas c, RectF rect, float radius,
                                   boolean elevated, float screenOffsetX,
                                   int alpha, int tintColor, boolean circle) {
        if (rect == null || rect.width() <= 0f || rect.height() <= 0f
                || alpha <= 0) return;
        int sl = Math.round(rect.left + screenOffsetX);
        int st = Math.round(rect.top);
        int sr = Math.round(rect.right + screenOffsetX);
        int sb = Math.round(rect.bottom);
        int cl = Math.max(0, sl);
        int ct = Math.max(0, st);
        int cr = Math.min(layoutW, sr);
        int cb = Math.min(layoutH, sb);
        boolean hasSrc = cr > cl && cb > ct && layoutW > 0 && layoutH > 0;
        if (hasSrc) {
            glassSrcRect.set(cl, ct, cr, cb);
            glassTmpRect.set(rect.left + (cl - sl), rect.top + (ct - st),
                    rect.left + (cr - sl), rect.top + (cb - st));
        }
        c.save();
        glassClipPath.reset();
        if (circle) {
            glassClipPath.addCircle(rect.centerX(), rect.centerY(),
                    rect.width() * 0.5f, Path.Direction.CW);
        } else {
            glassClipPath.addRoundRect(rect, radius, radius, Path.Direction.CW);
        }
        c.clipPath(glassClipPath);
        if (hasSrc && blurredWp != null && !blurredWp.isRecycled()) {
            glassBmpPaint.setAlpha(alpha);
            c.drawBitmap(blurredWp, glassSrcRect, glassTmpRect, glassBmpPaint);
            glassBmpPaint.setAlpha(255);
        }
        glassTintPaint.setStyle(Paint.Style.FILL);
        glassTintPaint.setShader(null);
        glassTintPaint.setColor(tintColor);
        glassTintPaint.setAlpha(((tintColor >>> 24) * alpha) / 255);
        if (circle) {
            c.drawCircle(rect.centerX(), rect.centerY(),
                    rect.width() * 0.5f, glassTintPaint);
        } else {
            c.drawRect(rect, glassTintPaint);
        }
        glassTintPaint.setAlpha(255);
        if (glassSheenShader != null) {
            float sheenH = rect.height() * 0.40f;
            glassShaderMatrix.setScale(1f, sheenH);
            glassShaderMatrix.postTranslate(rect.left, rect.top);
            glassSheenShader.setLocalMatrix(glassShaderMatrix);
            glassSheenPaint.setShader(glassSheenShader);
            glassSheenPaint.setStyle(Paint.Style.FILL);
            glassSheenPaint.setAlpha(alpha);
            c.drawRect(rect.left, rect.top, rect.right, rect.top + sheenH,
                    glassSheenPaint);
            glassSheenPaint.setAlpha(255);
        }
        c.restore();
        if (glassRimShader != null) {
            glassShaderMatrix.setScale(rect.width(), rect.height());
            glassShaderMatrix.postTranslate(rect.left, rect.top);
            glassRimShader.setLocalMatrix(glassShaderMatrix);
            glassRimPaint.setShader(glassRimShader);
            glassRimPaint.setStyle(Paint.Style.STROKE);
            float sw = 1.6f;
            glassRimPaint.setStrokeWidth(sw);
            glassRimPaint.setAlpha(alpha);
            float inset = sw * 0.5f;
            if (circle) {
                c.drawCircle(rect.centerX(), rect.centerY(),
                        Math.max(0f, rect.width() * 0.5f - inset),
                        glassRimPaint);
            } else {
                glassTmpRect.set(rect.left + inset, rect.top + inset,
                        rect.right - inset, rect.bottom - inset);
                c.drawRoundRect(glassTmpRect, Math.max(0f, radius - inset),
                        Math.max(0f, radius - inset), glassRimPaint);
            }
            glassRimPaint.setAlpha(255);
        }
    }

    private void drawLiquidGlassRim(Canvas c, RectF rect, float radius, int alpha) {
        if (rect == null || rect.width() <= 0f || rect.height() <= 0f
                || glassRimShader == null) return;
        glassShaderMatrix.setScale(rect.width(), rect.height());
        glassShaderMatrix.postTranslate(rect.left, rect.top);
        glassRimShader.setLocalMatrix(glassShaderMatrix);
        glassRimPaint.setShader(glassRimShader);
        glassRimPaint.setStyle(Paint.Style.STROKE);
        float sw = 1.6f;
        glassRimPaint.setStrokeWidth(sw);
        glassRimPaint.setAlpha(alpha);
        float inset = sw * 0.5f;
        glassTmpRect.set(rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset);
        c.drawRoundRect(glassTmpRect, Math.max(0f, radius - inset),
                Math.max(0f, radius - inset), glassRimPaint);
        glassRimPaint.setAlpha(255);
    }

    private void drawPressHighlight(Canvas c, RectF rect, float radius,
                                    float press, int alpha) {
        float p = clamp(press, 0f, 1f);
        if (p <= 0.01f || rect.width() <= 0f || rect.height() <= 0f || alpha <= 0) {
            return;
        }
        int a = Math.round(0x26 * p * (alpha / 255f));
        if (a <= 0) return;
        glassPressPaint.setStyle(Paint.Style.FILL);
        glassPressPaint.setShader(null);
        glassPressPaint.setColor(0xFFFFFFFF);
        glassPressPaint.setAlpha(a);
        c.drawRoundRect(rect, radius, radius, glassPressPaint);
    }

    private void drawPressCircleHighlight(Canvas c, float cx, float cy,
                                          float r, float press, int alpha) {
        float p = clamp(press, 0f, 1f);
        if (p <= 0.01f || r <= 0f || alpha <= 0) return;
        int a = Math.round(0x26 * p * (alpha / 255f));
        if (a <= 0) return;
        glassPressPaint.setStyle(Paint.Style.FILL);
        glassPressPaint.setShader(null);
        glassPressPaint.setColor(0xFFFFFFFF);
        glassPressPaint.setAlpha(a);
        c.drawCircle(cx, cy, r, glassPressPaint);
    }

    private boolean isHitPressed(int category, int index) {
        return pointerDown && pressedCategory == category && pressedIndex == index;
    }

    private void drawBanner(Canvas c) {
        float raw = bannerSpring.value;
        if (raw <= 0.001f || bannerH <= 0f) return;
        float v = clamp(raw, 0f, 1f);
        int alpha = Math.max(0, Math.min(255, Math.round(255f * v)));
        float top = -bannerH + (bannerRestTop + bannerH) * v;
        float rad = bannerH * 0.5f;
        c.save();
        c.translate(contentLeft, 0f);

        // Soft drop shadow underneath the frosted platter.
        tmpRect.set(bannerRect.left, top + bannerH * 0.08f,
                bannerRect.right, top + bannerH + bannerH * 0.08f);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0x33000000);
        scaleAlpha(fill, alpha);
        c.drawRoundRect(tmpRect, rad, rad, fill);

        tmpRect.set(bannerRect.left, top, bannerRect.right, top + bannerH);
        drawLiquidGlass(c, tmpRect, rad, true, contentLeft, alpha);

        Bitmap bmp = bannerIcon;
        if (bmp != null && !bmp.isRecycled()) {
            float iconTop = top + (bannerH - bannerIconSize) * 0.5f;
            float iconLeft = bannerRect.left + bannerPadX;
            tmpRect.set(iconLeft, iconTop,
                    iconLeft + bannerIconSize, iconTop + bannerIconSize);
            bitmapPaint.setAlpha(alpha);
            c.drawBitmap(bmp, null, tmpRect, bitmapPaint);
            bitmapPaint.setAlpha(255);
        }

        float textX = bannerRect.left + bannerPadX + bannerIconSize + bannerPadX * 0.75f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(bannerTitleSize);
        bold.setColor(theme.primaryText());
        scaleAlpha(bold, alpha);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(bannerSubSize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        if (bannerSub.length() > 0) {
            c.drawText(bannerTitle, textX, top + bannerH * 0.45f, bold);
            c.drawText(bannerSub, textX, top + bannerH * 0.76f, medium);
        } else {
            c.drawText(bannerTitle, textX, top + bannerH * 0.62f, bold);
        }
        c.restore();
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
    }

    private void drawCallCard(Canvas c) {
        if (callState == CarPlayPhoneManager.CALL_STATE_IDLE) return;
        if (callBannerRect.width() <= 0f || callBannerRect.height() <= 0f) return;
        float rad = callBannerRect.height() * 0.30f;
        c.save();
        c.translate(contentLeft, 0f);

        // Soft shadow under dark frosted call platter.
        tmpRect.set(callBannerRect.left, callBannerRect.top + 5f,
                callBannerRect.right, callBannerRect.bottom + 7f);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0x55000000);
        c.drawRoundRect(tmpRect, rad, rad, fill);

        drawLiquidGlass(c, callBannerRect, rad, true, contentLeft);

        float titleBase = callBannerRect.top + callBannerRect.height() * 0.44f;
        float subBase = callBannerRect.top + callBannerRect.height() * 0.77f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(callTitleSize);
        bold.setColor(theme.primaryText());
        c.drawText(callTitle, callTextX, titleBase, bold);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(callSubSize);
        medium.setColor(theme.secondaryText());
        c.drawText(callSub, callTextX, subBase, medium);

        drawCallButton(c, callHangupRect, 0xFFFF3B30, "挂断");
        if (callState == CarPlayPhoneManager.CALL_STATE_RINGING) {
            drawCallButton(c, callAnswerRect, 0xFF34C759, "接听");
        } else if (callState == CarPlayPhoneManager.CALL_STATE_OFFHOOK) {
            drawCallMuteButton(c, callMuteRect);
        }
        if (isHitPressed(HIT_CALL_HANGUP, 0)) {
            drawPressCircleHighlight(c, callHangupRect.centerX(),
                    callHangupRect.centerY(), callHangupRect.width() * 0.5f,
                    1f, 255);
        }
        if (isHitPressed(HIT_CALL_ANSWER, 0)) {
            drawPressCircleHighlight(c, callAnswerRect.centerX(),
                    callAnswerRect.centerY(), callAnswerRect.width() * 0.5f,
                    1f, 255);
        }
        if (isHitPressed(HIT_CALL_MUTE, 0)) {
            drawPressCircleHighlight(c, callMuteRect.centerX(),
                    callMuteRect.centerY(), callMuteRect.width() * 0.5f,
                    1f, 255);
        }
        c.restore();
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
    }

    private void drawCallMuteButton(Canvas c, RectF rect) {
        if (rect.width() <= 0f || rect.height() <= 0f) return;
        float cx = rect.centerX();
        float cy = rect.centerY();
        float r = Math.min(rect.width(), rect.height()) * 0.5f;
        if (callMicMuted) {
            drawGlassCircle(c, cx, cy, r, 0xE6E5484D, true, contentLeft, 255);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(1.6f, r * 0.085f));
            stroke.setColor(0xFFFFB340);
            c.drawCircle(cx, cy, r * 0.93f, stroke);
        } else {
            drawGlassCircle(c, cx, cy, r, theme.glassPillBg(), true,
                    contentLeft, 255);
        }
        float ts = Math.min(callButtonTextSize, Math.max(9f, r * 0.56f));
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(ts);
        bold.setColor(0xFFFFFFFF);
        c.drawText(callMicMuted ? "已静音" : "静音",
                cx, cy + ts * 0.35f, bold);
    }

    private void drawCallButton(Canvas c, RectF rect, int color, String label) {
        if (rect.width() <= 0f || rect.height() <= 0f) return;
        float cx = rect.centerX();
        float cy = rect.centerY();
        float r = Math.min(rect.width(), rect.height()) * 0.5f;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        c.drawCircle(cx, cy, r, fill);
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(callButtonTextSize);
        bold.setColor(0xFFFFFFFF);
        c.drawText(label, cx, cy + callButtonTextSize * 0.35f, bold);
    }

    private void drawSiri(Canvas c, int w, int h) {
        float raw = siriSpring.value;
        if (raw <= 0.001f) return;
        float v = clamp(raw, 0f, 1f);
        int alpha = Math.max(0, Math.min(255, Math.round(255f * v)));
        int scrimA = Math.round(150f * v);
        scrimPaint.setColor(0xFF000000);
        scrimPaint.setAlpha(scrimA);
        c.drawRect(0f, 0f, w, h, scrimPaint);
        scrimPaint.setAlpha(Math.round(70f * v));
        c.drawRect(0f, h * 0.68f, w, h, scrimPaint);
        scrimPaint.setAlpha(255);

        float cx = w * 0.5f;
        float cy = h * 0.43f;
        float minD = Math.min(w, h);
        float baseR = minD * 0.145f * v;
        long now = SystemClock.uptimeMillis();
        float t = (now % 100000L) / 1000f;

        // Soft radial aura (pre-allocated shader + matrix).
        if (siriAuraShader != null) {
            float auraR = baseR * 2.25f;
            siriAuraMatrix.setScale(auraR, auraR);
            siriAuraMatrix.postTranslate(cx, cy);
            siriAuraShader.setLocalMatrix(siriAuraMatrix);
            siriAuraPaint.setShader(siriAuraShader);
            siriAuraPaint.setStyle(Paint.Style.FILL);
            siriAuraPaint.setAlpha(alpha);
            c.drawCircle(cx, cy, auraR, siriAuraPaint);
            siriAuraPaint.setAlpha(255);
        }

        // Live breathing ring.
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(2f, baseR * 0.035f));
        stroke.setColor(0xFF7DD3FC);
        stroke.setAlpha(Math.round(160f * v));
        c.drawCircle(cx, cy, baseR * (1.04f + 0.05f * (float) Math.sin(t * 1.9f)), stroke);
        stroke.setAlpha(255);

        Bitmap orb = siriOrbBmp;
        if (orb != null && !orb.isRecycled()) {
            float orbR = baseR * 1.04f;
            float rot = (now % 8000L) * 360f / 8000f;
            c.save();
            c.rotate(rot, cx, cy);
            tmpRect.set(cx - orbR, cy - orbR, cx + orbR, cy + orbR);
            bitmapPaint.setAlpha(alpha);
            c.drawBitmap(orb, null, tmpRect, bitmapPaint);
            bitmapPaint.setAlpha(255);
            c.restore();
        } else {
            fill.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 3; i++) {
                float ang = t * 1.35f + i * 2.0944f;
                float pulse = 0.80f + 0.20f * (float) Math.sin(t * 2.2f + i * 1.7f);
                float ox = (float) Math.cos(ang) * baseR * 0.30f;
                float oy = (float) Math.sin(ang) * baseR * 0.30f;
                float rr = baseR * 0.64f * pulse;
                int color = i == 0 ? 0xFF22D3EE : (i == 1 ? 0xFF3B82F6 : 0xFFE879F9);
                fill.setColor(color);
                fill.setAlpha(Math.round(140f * v));
                c.drawCircle(cx + ox, cy + oy, rr, fill);
            }
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(Math.round(190f * v));
            float coreR = baseR * (0.24f + 0.04f * (float) Math.sin(t * 3.1f));
            c.drawCircle(cx, cy, coreR, fill);
            fill.setAlpha(255);
        }

        float capSize = clamp(h * 0.030f, 18f, 34f);
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(capSize);
        bold.setColor(0xFFFFFFFF);
        bold.setAlpha(Math.round(240f * v));
        c.drawText(SIRI_CAPTION, cx, cy + baseR * 1.5f + capSize, bold);

        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
    }

    private int dashPageIndex() {
        return theme.isShowWidgetsPage() ? 1 : 0;
    }

    private int firstGridPageIndex() {
        return dashPageIndex() + 1;
    }

    private boolean isWidgetsPage(int page) {
        return theme.isShowWidgetsPage() && page == 0;
    }

    private boolean isDashboardPage(int page) {
        return page == dashPageIndex();
    }

    private boolean isWidgetsPageVisible() {
        if (!theme.isShowWidgetsPage() || activeOverlay != OVERLAY_NONE) return false;
        float px = pageSpring.value;
        return px > -0.5f && px < 0.98f;
    }

    private void drawPager(Canvas c) {
        float px = pageSpring.value;
        c.save();
        c.translate(contentLeft, 0f);
        for (int page = 0; page < pageCount; page++) {
            float ox = (page - px) * contentW;
            if (ox <= -contentW || ox >= contentW) continue;
            if (isWidgetsPage(page)) drawWidgetsPage(c, ox);
            else if (isDashboardPage(page)) drawPage0(c, ox);
            else drawGridPageWithOffset(c, page - firstGridPageIndex(), ox);
        }
        c.restore();
    }

    private void drawPage0(Canvas c, float offsetX) {
        pageOffsetX = offsetX;
        c.save();
        c.translate(offsetX, 0f);
        drawMapCard(c);
        drawCalendarCard(c);
        drawNowPlayingCard(c);
        c.restore();
    }

    private void drawWidgetsPage(Canvas c, float offsetX) {
        c.save();
        c.translate(offsetX, 0f);
        drawWidgetClock(c, offsetX);
        drawWidgetStatus(c, offsetX);
        drawWidgetSchedule(c, offsetX);
        drawWidgetMedia(c, offsetX);
        c.restore();
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
        bitmapPaint.setAlpha(255);
    }

    private void drawWidgetClock(Canvas c, float offsetX) {
        RectF r = widgetLeftRect;
        drawLiquidGlass(c, r, radiusCard, false, contentLeft + offsetX);
        float w = r.width();
        float h = r.height();
        float pad = clamp(w * 0.08f, 10f, 24f);
        float upperH = h * 0.58f;
        float dialTop = r.top + pad;
        float dialBottom = r.top + upperH;
        float dialCx = r.centerX();
        float dialCy = (dialTop + dialBottom) * 0.5f;
        float dialR = Math.max(12f, Math.min(
                w * 0.34f, (dialBottom - dialTop) * 0.42f));

        // Subtle dial ring.
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeWidth(Math.max(1.2f, dialR * 0.025f));
        stroke.setColor(theme.secondaryText());
        stroke.setAlpha(70);
        c.drawCircle(dialCx, dialCy, dialR, stroke);

        // 12 subtle tick marks.
        stroke.setStrokeWidth(Math.max(1.5f, dialR * 0.035f));
        stroke.setColor(theme.primaryText());
        stroke.setAlpha(140);
        for (int i = 0; i < 12; i++) {
            c.save();
            c.rotate(i * 30f, dialCx, dialCy);
            c.drawLine(dialCx, dialCy - dialR * 0.88f,
                    dialCx, dialCy - dialR * 0.78f, stroke);
            c.restore();
        }
        stroke.setAlpha(255);

        // Zero-allocation wall clock computed from epoch + timezone offset.
        long nowMs = System.currentTimeMillis();
        long localMs = nowMs + java.util.TimeZone.getDefault().getOffset(nowMs);
        long secOfDay = Math.floorDiv(localMs, 1000L) % 86400L;
        if (secOfDay < 0L) secOfDay += 86400L;
        int hours = (int) (secOfDay / 3600L);
        int minutes = (int) ((secOfDay / 60L) % 60L);
        int seconds = (int) (secOfDay % 60L);
        float frac = (localMs % 1000L) / 1000f;
        if (frac < 0f) frac += 1f;
        float secAngle = (seconds + frac) * 6f;
        float minAngle = (minutes + (seconds + frac) / 60f) * 6f;
        float hourAngle = ((hours % 12) + minutes / 60f) * 30f;

        // Hour hand.
        c.save();
        c.rotate(hourAngle, dialCx, dialCy);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeWidth(Math.max(3f, dialR * 0.055f));
        stroke.setColor(theme.primaryText());
        stroke.setAlpha(255);
        c.drawLine(dialCx, dialCy + dialR * 0.08f,
                dialCx, dialCy - dialR * 0.48f, stroke);
        c.restore();

        // Minute hand.
        c.save();
        c.rotate(minAngle, dialCx, dialCy);
        stroke.setStrokeWidth(Math.max(2.2f, dialR * 0.038f));
        stroke.setColor(theme.primaryText());
        c.drawLine(dialCx, dialCy + dialR * 0.10f,
                dialCx, dialCy - dialR * 0.68f, stroke);
        c.restore();

        // Apple orange second hand.
        c.save();
        c.rotate(secAngle, dialCx, dialCy);
        stroke.setStrokeWidth(Math.max(1.5f, dialR * 0.020f));
        stroke.setColor(0xFFFF9500);
        c.drawLine(dialCx, dialCy + dialR * 0.16f,
                dialCx, dialCy - dialR * 0.80f, stroke);
        c.restore();

        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.primaryText());
        c.drawCircle(dialCx, dialCy, Math.max(2.5f, dialR * 0.055f), fill);
        fill.setColor(0xFFFF9500);
        c.drawCircle(dialCx, dialCy, Math.max(1.2f, dialR * 0.028f), fill);

        // Bold digital time + full date/weekday.
        float lowerTop = r.top + upperH;
        float lowerH = Math.max(1f, r.bottom - lowerTop);
        float timeSize = clamp(w * 0.22f, 22f, 64f);
        float dateSize = clamp(w * 0.082f, 10f, 20f);
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(timeSize);
        bold.setColor(theme.primaryText());
        bold.setAlpha(255);
        float timeBaseline = lowerTop + lowerH * 0.42f;
        if (snap.timeText != null) {
            c.drawText(snap.timeText, r.centerX(), timeBaseline, bold);
        }
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(dateSize);
        medium.setColor(theme.secondaryText());
        medium.setAlpha(255);
        if (snap.dateText != null) {
            c.drawText(snap.dateText, r.centerX(),
                    timeBaseline + Math.max(timeSize * 0.30f, dateSize * 1.7f),
                    medium);
        }
        stroke.setAlpha(255);
    }

    private void drawWidgetStatus(Canvas c, float offsetX) {
        RectF r = widgetCenterRect;
        drawLiquidGlass(c, r, radiusCard, false, contentLeft + offsetX);
        float w = r.width();
        float h = r.height();
        float pad = clamp(w * 0.08f, 10f, 24f);
        float upperH = h * 0.56f;
        float ringTop = r.top + pad;
        float ringBottom = r.top + upperH;
        float ringCx = r.centerX();
        float ringCy = (ringTop + ringBottom) * 0.5f;
        float ringR = Math.max(18f, Math.min(w * 0.27f,
                (ringBottom - ringTop) * 0.40f));
        float sw = clamp(ringR * 0.17f, 5f, 14f);

        // Track ring.
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeWidth(sw);
        stroke.setColor(theme.secondaryText());
        stroke.setAlpha(48);
        c.drawCircle(ringCx, ringCy, ringR, stroke);

        // Battery progress arc.
        int pct = clamp(snap.batteryPct, 0, 100);
        int ringColor = pct <= 20 ? 0xFFFF3B30 : 0xFF34C759;
        stroke.setAlpha(255);
        stroke.setColor(ringColor);
        tmpRect.set(ringCx - ringR, ringCy - ringR,
                ringCx + ringR, ringCy + ringR);
        c.drawArc(tmpRect, -90f, 360f * pct / 100f, false, stroke);

        // Centered battery percentage.
        float pctSize = clamp(ringR * 0.56f, 20f, 56f);
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(pctSize);
        bold.setColor(theme.primaryText());
        bold.setAlpha(255);
        c.drawText(widgetBatteryPctText, ringCx,
                ringCy + pctSize * 0.34f, bold);

        // Charging bolt.
        if (snap.charging) {
            float bx = ringCx;
            float by = ringCy + ringR * 0.44f;
            float bs = ringR * 0.20f;
            tmpPath.reset();
            tmpPath.moveTo(bx + bs * 0.15f, by - bs);
            tmpPath.lineTo(bx - bs * 0.55f, by + bs * 0.10f);
            tmpPath.lineTo(bx - bs * 0.05f, by + bs * 0.10f);
            tmpPath.lineTo(bx - bs * 0.20f, by + bs);
            tmpPath.lineTo(bx + bs * 0.55f, by - bs * 0.14f);
            tmpPath.lineTo(bx + bs * 0.05f, by - bs * 0.14f);
            tmpPath.close();
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(ringColor);
            c.drawPath(tmpPath, fill);
        }

        // Lower text stack: temp badge + signal/Wi-Fi + footer.
        float lowerTop = r.top + upperH;
        float lowerH = Math.max(1f, r.bottom - lowerTop);
        float tempSize = clamp(w * 0.085f, 13f, 24f);
        float sigSize = clamp(w * 0.062f, 11f, 19f);
        float footerSize = clamp(w * 0.058f, 10f, 18f);
        float tempBaseline = lowerTop + lowerH * 0.30f;

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(tempSize);
        medium.setColor(theme.secondaryText());
        float tempTextW = medium.measureText(widgetTempText);
        float pillW = tempTextW + tempSize * 1.4f;
        float pillH = tempSize * 1.75f;
        float pillTop = tempBaseline - tempSize * 1.08f;
        tmpRect.set(ringCx - pillW * 0.5f, pillTop,
                ringCx + pillW * 0.5f, pillTop + pillH);
        int pillTint = theme.isDarkMode() ? 0x2EFFFFFF : 0x16000000;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(pillTint);
        c.drawRoundRect(tmpRect, pillH * 0.5f, pillH * 0.5f, fill);
        if (snap.batteryTempC >= 44f) {
            medium.setColor(0xFFFF3B30);
        } else if (snap.batteryTempC >= 40f) {
            medium.setColor(0xFFFF9500);
        } else {
            medium.setColor(theme.secondaryText());
        }
        medium.setAlpha(255);
        c.drawText(widgetTempText, ringCx, tempBaseline, medium);

        medium.setTextSize(sigSize);
        medium.setColor(theme.secondaryText());
        c.drawText(widgetSignalText, ringCx,
                lowerTop + lowerH * 0.62f, medium);

        medium.setTextSize(footerSize);
        medium.setColor(theme.secondaryText());
        medium.setAlpha(170);
        c.drawText(WIDGET_FOOTER_TEXT, ringCx,
                lowerTop + lowerH * 0.86f, medium);
        medium.setAlpha(255);
        stroke.setAlpha(255);
    }

    private void drawWidgetSchedule(Canvas c, float offsetX) {
        RectF r = widgetRightTopRect;
        drawLiquidGlass(c, r, radiusCard, false, contentLeft + offsetX);
        float w = r.width();
        float pad = clamp(w * 0.075f, 10f, 20f);
        float dotR = clamp(widgetScheduleBadgeSize * 0.30f, 3f, 5.5f);
        float badgeBase = r.top + pad + widgetScheduleBadgeSize * 0.92f;
        int accent = activeLiveActivity() != null
                && activeLiveActivity().accentColor != 0
                ? activeLiveActivity().accentColor : 0xFFFF3B30;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(accent);
        fill.setAlpha(70);
        c.drawCircle(r.left + pad + dotR, badgeBase - widgetScheduleBadgeSize * 0.32f,
                dotR * 2.3f, fill);
        fill.setAlpha(255);
        c.drawCircle(r.left + pad + dotR, badgeBase - widgetScheduleBadgeSize * 0.32f,
                dotR, fill);

        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(widgetScheduleBadgeSize);
        medium.setColor(theme.secondaryText());
        medium.setAlpha(255);
        c.drawText(widgetScheduleBadge, r.left + pad + dotR * 2.6f,
                badgeBase, medium);

        float titleBase = badgeBase + widgetScheduleBadgeSize * 0.75f
                + widgetScheduleTitleSize * 0.98f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(widgetScheduleTitleSize);
        bold.setColor(theme.primaryText());
        bold.setAlpha(255);
        c.drawText(widgetScheduleTitle, r.left + pad, titleBase, bold);

        float subBase = titleBase + widgetScheduleSubSize * 1.55f;
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(widgetScheduleSubSize);
        medium.setColor(theme.secondaryText());
        medium.setAlpha(255);
        c.drawText(widgetScheduleSub, r.left + pad, subBase, medium);
        bold.setAlpha(255);
        medium.setAlpha(255);
        stroke.setAlpha(255);
    }

    private void drawWidgetMedia(Canvas c, float offsetX) {
        RectF r = widgetRightBottomRect;
        drawLiquidGlass(c, r, radiusCard, false, contentLeft + offsetX);
        Bitmap art = null;
        if (useLiveInfo()) {
            CarPlayMediaBrowser.MediaInfo mi = mediaBrowser.getMediaInfo();
            if (mi != null) art = mi.albumArt;
        }
        if (art == null || art.isRecycled()) art = overlayArtwork;
        if (art != null && !art.isRecycled() && widgetMediaArtRect.width() > 0f) {
            float ar = widgetMediaArtRect.width() * 0.24f;
            c.save();
            tmpPath.reset();
            tmpPath.addRoundRect(widgetMediaArtRect, ar, ar, Path.Direction.CW);
            c.clipPath(tmpPath);
            bitmapPaint.setAlpha(255);
            c.drawBitmap(art, null, widgetMediaArtRect, bitmapPaint);
            c.restore();
        } else if (widgetMediaArtRect.width() > 0f) {
            float ar = widgetMediaArtRect.width() * 0.24f;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.platterSecondary());
            c.drawRoundRect(widgetMediaArtRect, ar, ar, fill);
        }
        float pad = clamp(r.width() * 0.07f, 8f, 16f);
        float textX = widgetMediaArtRect.right + pad * 0.7f;
        float titleBase = widgetMediaArtRect.centerY()
                - widgetMediaSubSize * 0.10f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(widgetMediaTitleSize);
        bold.setColor(theme.primaryText());
        bold.setAlpha(255);
        c.drawText(widgetMediaTitle, textX, titleBase, bold);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(widgetMediaSubSize);
        medium.setColor(theme.secondaryText());
        medium.setAlpha(255);
        c.drawText(widgetMediaSub, textX,
                titleBase + widgetMediaSubSize * 1.45f, medium);

        drawGlassMediaButton(c, widgetPlayRect, 1, widgetPlayPress, true,
                contentLeft + offsetX, 255);
        drawGlassMediaButton(c, widgetNextRect, 2, widgetNextPress, false,
                contentLeft + offsetX, 255);
        bold.setAlpha(255);
        medium.setAlpha(255);
        stroke.setAlpha(255);
    }

    private void drawGridPageWithOffset(Canvas c, int pageIndex, float offsetX) {
        c.save();
        c.translate(offsetX, 0f);
        drawGridPage(c, pageIndex);
        c.restore();
    }

    private void drawMapCard(Canvas c) {
        float rad = radiusCard;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.platterBg());
        c.drawRoundRect(mapRect, rad, rad, fill);

        c.save();
        tmpPath.reset();
        tmpPath.addRoundRect(mapRect, rad, rad, Path.Direction.CW);
        c.clipPath(tmpPath);
        drawMapBackground(c);
        drawLocationPulse(c);
        c.restore();

        drawLiquidGlassRim(c, mapRect, rad, 255);

        drawMapTextAndActions(c);
    }

    private void drawMapBackground(Canvas c) {
        boolean dark = theme.isDarkMode();
        float left = mapRect.left;
        float top = mapRect.top;
        float w = mapRect.width();
        float h = mapRect.height();

        fill.setStyle(Paint.Style.FILL);
        fill.setColor(dark ? 0xFF17262B : 0xFFE8EEF2);
        c.drawRect(mapRect, fill);

        // Water / park tiles for a stylised vector map.
        fill.setColor(dark ? 0xFF1E3B42 : 0xFFCFE3E6);
        tmpRect.set(left - w * 0.10f, top + h * 0.04f,
                left + w * 0.38f, top + h * 0.28f);
        c.drawRoundRect(tmpRect, 26f, 26f, fill);
        tmpRect.set(left + w * 0.62f, top + h * 0.54f,
                left + w * 1.10f, top + h * 0.78f);
        c.drawRoundRect(tmpRect, 30f, 30f, fill);

        fill.setColor(dark ? 0xFF1D3A2D : 0xFFD8EBD6);
        tmpRect.set(left + w * 0.50f, top + h * 0.09f,
                left + w * 0.92f, top + h * 0.37f);
        c.drawRoundRect(tmpRect, 28f, 28f, fill);

        // Minor roads.
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setStrokeWidth(Math.max(2f, w * 0.007f));
        stroke.setColor(dark ? 0xFF2C4148 : 0xFFC6D4DC);
        c.drawLine(left - w * 0.1f, top + h * 0.22f,
                left + w * 1.1f, top + h * 0.30f, stroke);
        c.drawLine(left - w * 0.1f, top + h * 0.50f,
                left + w * 1.1f, top + h * 0.44f, stroke);
        c.drawLine(left - w * 0.1f, top + h * 0.82f,
                left + w * 1.1f, top + h * 0.72f, stroke);
        c.drawLine(left + w * 0.18f, top - h * 0.1f,
                left + w * 0.28f, top + h * 1.1f, stroke);
        c.drawLine(left + w * 0.44f, top - h * 0.1f,
                left + w * 0.39f, top + h * 1.1f, stroke);
        c.drawLine(left + w * 0.78f, top - h * 0.1f,
                left + w * 0.72f, top + h * 1.1f, stroke);

        // Major avenue.
        stroke.setStrokeWidth(Math.max(4f, w * 0.018f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(dark ? 0xFF3B535C : 0xFFB6C8D4);
        c.drawLine(left - w * 0.1f, top + h * 0.70f,
                left + w * 1.1f, top + h * 0.58f, stroke);

        // Route polyline.
        float routeW = Math.max(4f, w * 0.018f);
        stroke.setStrokeWidth(routeW + 4f);
        stroke.setColor(0x55FFFFFF);
        c.drawPath(mapRoutePath, stroke);
        stroke.setStrokeWidth(routeW);
        stroke.setColor(theme.accentBlue());
        c.drawPath(mapRoutePath, stroke);
    }

    private void drawLocationPulse(Canvas c) {
        float dotX = mapRect.left + mapRect.width() * 0.64f;
        float dotY = mapRect.top + mapRect.height() * 0.42f;
        float dotR = clamp(mapRect.width() * 0.018f, 5f, 11f);
        float pulse;
        if (frameScheduled) {
            pulse = (SystemClock.uptimeMillis() % 1400L) / 1400f;
        } else {
            pulse = 0.42f;
        }
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.accentBlue());
        int baseA = fill.getAlpha();
        fill.setAlpha((int) (86f * (1f - pulse)));
        c.drawCircle(dotX, dotY, dotR + dotR * 2.4f * pulse, fill);
        fill.setColor(0xFFFFFFFF);
        fill.setAlpha(255);
        c.drawCircle(dotX, dotY, dotR * 1.55f, fill);
        fill.setColor(theme.accentBlue());
        fill.setAlpha(baseA);
        c.drawCircle(dotX, dotY, dotR, fill);
        fill.setAlpha(255);
    }

    private void drawMapTextAndActions(Canvas c) {
        float padM = clamp(mapRect.width() * 0.045f, 12f, 28f);
        float titleSize = clamp(mapRect.width() * 0.054f, 21f, 42f);
        float subSize = clamp(mapRect.width() * 0.031f, 14f, 24f);
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(titleSize);
        bold.setColor(0xFFFFFFFF);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(subSize);
        medium.setColor(0xCCFFFFFF);

        float titleW = bold.measureText("高德地图");
        float subW = medium.measureText("点击进入导航");
        float blockW = Math.max(titleW, subW) + padM * 1.3f;
        float blockH = titleSize * 1.15f + subSize * 1.55f + padM * 0.9f;
        tmpRect.set(mapRect.left + padM, mapRect.top + padM,
                mapRect.left + padM + blockW, mapRect.top + padM + blockH);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.labelPillBg());
        c.drawRoundRect(tmpRect, blockH * 0.26f, blockH * 0.26f, fill);
        c.drawText("高德地图", tmpRect.left + padM * 0.65f,
                tmpRect.top + padM * 0.55f + titleSize * 0.92f, bold);
        c.drawText("点击进入导航", tmpRect.left + padM * 0.65f,
                tmpRect.top + padM * 0.55f + titleSize * 0.92f + subSize * 1.55f, medium);

        drawQuickPill(c, quickHomeRect, "回家");
        drawQuickPill(c, quickWorkRect, "去公司");
        drawQuickPill(c, quickSearchRect, "搜索");
    }

    private void drawQuickPill(Canvas c, RectF rect, String label) {
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.labelPillBg());
        float rad = rect.height() * 0.5f;
        c.drawRoundRect(rect, rad, rad, fill);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.2f);
        stroke.setColor(0x33FFFFFF);
        c.drawRoundRect(rect, rad, rad, stroke);
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(clamp(rect.height() * 0.42f, 13f, 22f));
        medium.setColor(0xFFFFFFFF);
        c.drawText(label, rect.centerX(),
                rect.centerY() + medium.getTextSize() * 0.35f, medium);
    }

    private void drawCalendarCard(Canvas c) {
        if (activeLiveActivity() != null && !preferCalendarOverLive) {
            drawLiveActivityCard(c);
            return;
        }
        drawLiquidGlass(c, calendarCardRect, radiusCard, false,
                contentLeft + pageOffsetX);

        float padC = calPadC > 0f
                ? calPadC : clamp(calendarCardRect.width() * 0.05f, 10f, 22f);
        boolean dark = theme.isDarkMode();

        // Left iOS Calendar date badge.
        if (calBadgeRect.width() > 0f) {
            float badgeSize = calBadgeRect.width();
            float badgeRad = badgeSize * 0.22f;
            float splitY = calBadgeRect.top + badgeSize * 0.32f;
            c.save();
            tmpPath.reset();
            tmpPath.addRoundRect(calBadgeRect, badgeRad, badgeRad,
                    Path.Direction.CW);
            c.clipPath(tmpPath);

            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0xFFFF3B30);
            c.drawRect(calBadgeRect.left, calBadgeRect.top,
                    calBadgeRect.right, splitY, fill);
            fill.setColor(dark ? 0xFF2C2C2E : 0xFFFFFFFF);
            c.drawRect(calBadgeRect.left, splitY,
                    calBadgeRect.right, calBadgeRect.bottom, fill);

            bold.setTextAlign(Paint.Align.CENTER);
            bold.setColor(0xFFFFFFFF);
            bold.setTextSize(clamp(badgeSize * 0.155f, 11f, 22f));
            float topStripCy = (calBadgeRect.top + splitY) * 0.5f;
            if (snap.weekdayText != null) {
                c.drawText(snap.weekdayText, calBadgeRect.centerX(),
                        topStripCy + bold.getTextSize() * 0.35f, bold);
            }
            bold.setColor(theme.primaryText());
            bold.setTextSize(clamp(badgeSize * 0.42f, 24f, 66f));
            float bodyCy = (splitY + calBadgeRect.bottom) * 0.5f;
            if (snap.dayText != null) {
                c.drawText(snap.dayText, calBadgeRect.centerX(),
                        bodyCy + bold.getTextSize() * 0.35f, bold);
            }
            c.restore();
        }

        // Right-side event area.
        float accentGap = calAccentGap > 0f
                ? calAccentGap : clamp(padC * 0.34f, 4f, 10f);
        float accentW = 4f;
        float evLeft = calContentX > 0f
                ? calContentX - accentW - accentGap
                : (calBadgeRect.width() > 0f
                        ? calBadgeRect.right + padC * 0.85f
                        : calendarCardRect.left + padC);
        float headerSize = clamp(calendarCardRect.height() * 0.115f, 14f, 28f);
        float headerBaseline = calendarCardRect.top + padC + headerSize * 0.86f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(headerSize);
        bold.setColor(theme.primaryText());
        float headerRight = appearancePillRect.left - padC * 0.5f;
        float headerMaxW = Math.max(20f, headerRight - evLeft);
        c.save();
        c.clipRect(evLeft, calendarCardRect.top, evLeft + headerMaxW,
                calendarCardRect.bottom);
        if (snap.dateText != null) {
            c.drawText(snap.dateText, evLeft, headerBaseline, bold);
        }
        c.restore();

        float titleSize = calTitleSize > 0f
                ? calTitleSize : clamp(calendarCardRect.height() * 0.115f, 16f, 30f);
        float timeSize = calTimeSize > 0f
                ? calTimeSize : clamp(calendarCardRect.height() * 0.090f, 12f, 22f);
        float textX = evLeft + accentW + accentGap;
        float evTop = headerBaseline + padC * 0.35f;
        float evBottom = calendarCardRect.bottom - padC * 0.55f;

        if (snap.calEventTitle != null && snap.calEventTitle.length() > 0) {
            float titleBaseline = evTop + titleSize * 0.92f;
            float timeBaseline = titleBaseline + timeSize * 1.48f;
            drawCalendarEvent(c, evLeft, accentW, textX,
                    titleBaseline, timeBaseline, titleSize, timeSize,
                    calCardTitle, calCardTime,
                    snap.calEventColor != 0 ? snap.calEventColor : 0xFFFF3B30);
            if (snap.calEvent2Title != null && snap.calEvent2Title.length() > 0) {
                float secondTitleBaseline = timeBaseline + timeSize * 0.30f
                        + padC * 0.50f + titleSize * 0.98f;
                float secondTimeBaseline = secondTitleBaseline + timeSize * 1.48f;
                if (secondTimeBaseline + timeSize * 0.15f <= evBottom) {
                    drawCalendarEvent(c, evLeft, accentW, textX,
                            secondTitleBaseline, secondTimeBaseline,
                            titleSize, timeSize,
                            calCard2Title, calCard2Time,
                            snap.calEvent2Color != 0
                                    ? snap.calEvent2Color : 0xFFFF3B30);
                }
            }
        } else {
            float emptyTitleSize = clamp(calendarCardRect.height() * 0.115f, 15f, 26f);
            float emptySubSize = clamp(calendarCardRect.height() * 0.088f, 12f, 20f);
            float emptyBlockH = emptyTitleSize * 1.15f + emptySubSize * 1.50f;
            float startY = Math.max(evTop,
                    (headerBaseline + evBottom) * 0.5f - emptyBlockH * 0.5f
                            + emptyTitleSize * 0.15f);
            float emptyTitleBaseline = startY + emptyTitleSize * 0.92f;
            medium.setTextAlign(Paint.Align.LEFT);
            medium.setAlpha(255);
            medium.setTextSize(emptyTitleSize);
            medium.setColor(theme.primaryText());
            medium.setAlpha(209);
            c.drawText("今日无日程", evLeft, emptyTitleBaseline, medium);
            medium.setAlpha(255);
            medium.setTextSize(emptySubSize);
            medium.setColor(theme.secondaryText());
            c.drawText("点击查看或添加日历日程", evLeft,
                    emptyTitleBaseline + emptySubSize * 1.55f, medium);
        }

        // Compact appearance toggle pill at top-right.
        drawAppearancePill(c);
        if (activeLiveActivity() != null) {
            drawStackToggle(c, "实时 ↕");
        }
        bold.setTextAlign(Paint.Align.LEFT);
        medium.setTextAlign(Paint.Align.LEFT);
    }

    private void drawAppearancePill(Canvas c) {
        float rad = appearancePillRect.height() * 0.5f;
        drawLiquidGlass(c, appearancePillRect, rad, true,
                contentLeft + pageOffsetX, 255, theme.glassPillBg());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.5f);
        stroke.setColor(theme.accentBlue());
        c.drawRoundRect(appearancePillRect, rad, rad, stroke);
        if (isHitPressed(HIT_APPEARANCE, 0)) {
            drawPressHighlight(c, appearancePillRect, rad, 1f, 255);
        }
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setAlpha(255);
        medium.setTextSize(clamp(appearancePillRect.height() * 0.42f, 12f, 22f));
        medium.setColor(theme.primaryText());
        c.drawText(appearanceModeLabel(),
                appearancePillRect.centerX(),
                appearancePillRect.centerY() + medium.getTextSize() * 0.35f, medium);
    }

    private void drawStackToggle(Canvas c, String label) {
        if (stackToggleRect.width() <= 0f || stackToggleRect.height() <= 0f) return;
        float rad = stackToggleRect.height() * 0.5f;
        drawLiquidGlass(c, stackToggleRect, rad, true,
                contentLeft + pageOffsetX, 255, theme.glassPillBg());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.3f);
        stroke.setColor(theme.accentBlue());
        c.drawRoundRect(stackToggleRect, rad, rad, stroke);
        if (isHitPressed(HIT_STACK_TOGGLE, 0)) {
            drawPressHighlight(c, stackToggleRect, rad, 1f, 255);
        }
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setAlpha(255);
        medium.setTextSize(clamp(stackToggleRect.height() * 0.45f, 10f, 17f));
        medium.setColor(theme.primaryText());
        c.drawText(label, stackToggleRect.centerX(),
                stackToggleRect.centerY() + medium.getTextSize() * 0.35f, medium);
    }

    private void drawLiveActivityCard(Canvas c) {
        drawLiquidGlass(c, calendarCardRect, radiusCard, false,
                contentLeft + pageOffsetX);
        float pad = calPadC > 0f
                ? calPadC : clamp(calendarCardRect.width() * 0.05f, 10f, 22f);
        float dotR = clamp(liveBadgeSize * 0.34f, 3.5f, 6f);
        float rowCy = calendarCardRect.top + pad + liveBadgeSize * 0.55f;
        float dotCx = calendarCardRect.left + pad + dotR;
        CarPlayNotificationListener.LiveActivityState la = activeLiveActivity();
        int accent = la != null ? la.accentColor : 0xFFFF9500;
        // Colored glowing live dot.
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(accent);
        fill.setAlpha(70);
        c.drawCircle(dotCx, rowCy, dotR * 2.4f, fill);
        fill.setAlpha(255);
        c.drawCircle(dotCx, rowCy, dotR, fill);
        // Category badge text.
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setAlpha(255);
        medium.setTextSize(liveBadgeSize);
        medium.setColor(theme.secondaryText());
        float badgeX = dotCx + dotR * 1.9f;
        c.drawText(liveBadgeText, badgeX, rowCy + liveBadgeSize * 0.35f, medium);
        // Main body: title and subtitle.
        float bodyTop = calendarCardRect.top + pad + liveBadgeSize * 1.85f;
        float titleBaseline = bodyTop + liveTitleSize * 0.95f;
        float subBaseline = titleBaseline + liveSubSize * 1.55f;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setAlpha(255);
        bold.setTextSize(liveTitleSize);
        bold.setColor(theme.primaryText());
        c.drawText(liveTitleText, calendarCardRect.left + pad,
                titleBaseline, bold);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setAlpha(255);
        medium.setTextSize(liveSubSize);
        medium.setColor(theme.secondaryText());
        c.drawText(liveSubText, calendarCardRect.left + pad,
                subBaseline, medium);
        // Top-right appearance pill and bottom-right stack toggle.
        drawAppearancePill(c);
        drawStackToggle(c, "日历 ↕");
        bold.setTextAlign(Paint.Align.LEFT);
        medium.setTextAlign(Paint.Align.LEFT);
    }

    private void drawCalendarEvent(Canvas c, float accentLeft, float accentW,
                                   float textX,
                                   float titleBaseline, float timeBaseline,
                                   float titleSize, float timeSize,
                                   String title, String time, int accentColor) {
        float accentTop = titleBaseline - titleSize * 0.82f;
        float accentBottom = timeBaseline + timeSize * 0.20f;
        tmpRect.set(accentLeft, accentTop, accentLeft + accentW, accentBottom);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(accentColor);
        c.drawRoundRect(tmpRect, accentW * 0.5f, accentW * 0.5f, fill);

        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(titleSize);
        bold.setColor(theme.primaryText());
        c.drawText(title, textX, titleBaseline, bold);
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setAlpha(255);
        medium.setTextSize(timeSize);
        medium.setColor(theme.secondaryText());
        c.drawText(time, textX, timeBaseline, medium);
    }

    private void drawNowPlayingCard(Canvas c) {
        drawLiquidGlass(c, nowCardRect, radiusCard, false,
                contentLeft + pageOffsetX);

        float cp = nowCardPad;
        Bitmap cardArt = null;
        if (useLiveInfo()) {
            CarPlayMediaBrowser.MediaInfo mi = mediaBrowser.getMediaInfo();
            if (mi != null) cardArt = mi.albumArt;
        }
        if (cardArt == null || cardArt.isRecycled()) cardArt = overlayArtwork;
        if (nowCardArtSize > 0f) {
            if (cardArt != null && !cardArt.isRecycled()) {
                float ar = nowCardArtSize * 0.24f;
                c.save();
                tmpPath.reset();
                tmpPath.addRoundRect(nowCardArtRect, ar, ar, Path.Direction.CW);
                c.clipPath(tmpPath);
                bitmapPaint.setAlpha(255);
                c.drawBitmap(cardArt, null, nowCardArtRect, bitmapPaint);
                c.restore();
            } else {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(theme.platterSecondary());
                float ar = nowCardArtSize * 0.24f;
                c.drawRoundRect(nowCardArtRect, ar, ar, fill);
            }
        }
        float titleBaseline = nowCardRect.top + cp + nowTitleSize * 0.95f;
        float textX = nowCardTextX > 0f ? nowCardTextX : nowCardRect.left + cp;
        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(nowTitleSize);
        bold.setColor(theme.primaryText());
        c.drawText(nowCardTitle, textX, titleBaseline, bold);

        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(nowArtistSize);
        medium.setColor(theme.secondaryText());
        float artistBaseline = titleBaseline + nowArtistSize * 1.52f;
        c.drawText(nowCardArtist, textX, artistBaseline, medium);

        // Exact BouncingBars.caml 5-bar visualizer.
        float barW = clamp(nowCardRect.height() * 0.024f, 4f, 9f);
        float gap = barW * 0.85f;
        float totalBars = barW * 5f + gap * 4f;
        float barsStart = nowCardRect.right - cp - totalBars;
        float barsBottom = artistBaseline;
        drawBouncingBars(c, barsStart, barsBottom, barW, nowBarsH,
                theme.accentBlue(), 255);

        drawMediaButton(c, mediaPrevRect, 0, mediaPress[0], false);
        drawMediaButton(c, mediaPlayRect, 1, mediaPress[1], true);
        drawMediaButton(c, mediaNextRect, 2, mediaPress[2], false);
    }

    private void drawBouncingBars(Canvas c, float startX, float bottomY,
                                  float barW, float maxH, int color, int alpha) {
        float gap = barW * 0.85f;
        float minH = Math.max(barW * 0.85f, maxH * 0.20f);
        float phase = barPhase;
        if (phase > 0.5f) phase = 1f - phase;
        float energy = clamp(barsEnergy.value, 0f, 1f);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        scaleAlpha(fill, alpha);
        float rad = barW * 0.5f;
        for (int i = 0; i < 5; i++) {
            float q = (phase + BAR_OFFSETS[i]) % 1f;
            if (q > 0.5f) q = 1f - q;
            float h = minH + (maxH - minH) * (q * 2f) * energy;
            float x = startX + i * (barW + gap);
            tmpRect.set(x, bottomY - h, x + barW, bottomY);
            c.drawRoundRect(tmpRect, rad, rad, fill);
        }
        fill.setAlpha(255);
    }

    private void drawMediaButton(Canvas c, RectF rect, int idx,
                                 SpringPhysics.Spring1D press, boolean primary) {
        drawGlassMediaButton(c, rect, idx, press, primary,
                contentLeft + pageOffsetX, 255);
    }

    private void drawGlassMediaButton(Canvas c, RectF rect, int idx,
                                      SpringPhysics.Spring1D press, boolean primary,
                                      float screenOffsetX, int alpha) {
        float cx = rect.centerX();
        float cy = rect.centerY();
        float radius = Math.min(rect.width(), rect.height()) * 0.5f;
        float scale = 1f - 0.08f * clamp(press.value, 0f, 1f);
        c.save();
        c.translate(cx, cy);
        c.scale(scale, scale);
        c.translate(-cx, -cy);
        int tint = primary
                ? ((theme.accentBlue() & 0x00FFFFFF) | 0xC8000000)
                : theme.glassPillBg();
        drawGlassCircle(c, cx, cy, radius, tint, true, screenOffsetX, alpha);
        drawPressCircleHighlight(c, cx, cy, radius, press.value, alpha);
        drawTransportGlyph(c, idx, cx, cy, radius * 0.58f,
                primary ? 0xFFFFFFFF : theme.primaryText(), alpha);
        c.restore();
    }

    private void drawTransportGlyph(Canvas c, int idx, float cx, float cy,
                                    float g, int color, int alpha) {
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        scaleAlpha(fill, alpha);
        if (idx == 0) {
            tmpRect.set(cx - g * 1.15f, cy - g * 0.85f,
                    cx - g * 0.82f, cy + g * 0.85f);
            c.drawRoundRect(tmpRect, g * 0.14f, g * 0.14f, fill);
            tmpPath.reset();
            tmpPath.moveTo(cx + g * 0.92f, cy - g * 0.85f);
            tmpPath.lineTo(cx - g * 0.60f, cy);
            tmpPath.lineTo(cx + g * 0.92f, cy + g * 0.85f);
            tmpPath.close();
            c.drawPath(tmpPath, fill);
        } else if (idx == 2) {
            tmpPath.reset();
            tmpPath.moveTo(cx - g * 0.92f, cy - g * 0.85f);
            tmpPath.lineTo(cx + g * 0.60f, cy);
            tmpPath.lineTo(cx - g * 0.92f, cy + g * 0.85f);
            tmpPath.close();
            c.drawPath(tmpPath, fill);
            tmpRect.set(cx + g * 0.82f, cy - g * 0.85f,
                    cx + g * 1.15f, cy + g * 0.85f);
            c.drawRoundRect(tmpRect, g * 0.14f, g * 0.14f, fill);
        } else {
            if (snap != null && snap.mediaPlaying) {
                float bw = g * 0.46f;
                tmpRect.set(cx - g * 0.66f, cy - g * 0.85f,
                        cx - g * 0.20f, cy + g * 0.85f);
                c.drawRoundRect(tmpRect, bw * 0.35f, bw * 0.35f, fill);
                tmpRect.set(cx + g * 0.20f, cy - g * 0.85f,
                        cx + g * 0.66f, cy + g * 0.85f);
                c.drawRoundRect(tmpRect, bw * 0.35f, bw * 0.35f, fill);
            } else {
                tmpPath.reset();
                tmpPath.moveTo(cx - g * 0.55f, cy - g * 0.85f);
                tmpPath.lineTo(cx + g * 0.82f, cy);
                tmpPath.lineTo(cx - g * 0.55f, cy + g * 0.85f);
                tmpPath.close();
                c.drawPath(tmpPath, fill);
            }
        }
    }

    private void drawGridPage(Canvas c, int pageIndex) {
        int start = pageIndex * 8;
        int end = Math.min(gridEntries.size(), start + 8);
        for (int i = start; i < end; i++) {
            Bitmap bmp = i < gridBitmaps.length ? gridBitmaps[i] : null;
            float cx = gridIconCx[i];
            float cy = gridIconCy[i];
            float scale = 1f - 0.06f * clamp(gridPress[i].value, 0f, 1f);
            if (bmp != null && !bmp.isRecycled()) {
                c.save();
                c.translate(cx, cy);
                c.scale(scale, scale);
                c.translate(-cx, -cy);
                c.drawBitmap(bmp, cx - bmp.getWidth() * 0.5f,
                        cy - bmp.getHeight() * 0.5f, bitmapPaint);
                c.restore();
            }
            if (gridPress[i].value > 0.01f) {
                glassShapeRect.set(cx - gridIconPx * 0.5f, cy - gridIconPx * 0.5f,
                        cx + gridIconPx * 0.5f, cy + gridIconPx * 0.5f);
                drawPressHighlight(c, glassShapeRect, gridIconPx * 0.225f,
                        gridPress[i].value, 255);
            }

            GridEntry entry = gridEntries.get(i);
            String label = entry.gridLabel == null ? entry.label : entry.gridLabel;
            medium.setTextSize(gridLabelSize);
            medium.setTextAlign(Paint.Align.CENTER);
            float tw = medium.measureText(label);
            float pillH = gridLabelSize * 1.58f;
            float pillW = tw + gridLabelSize * 1.05f;
            float pillTop = gridIconCy[i] + gridIconPx * 0.5f + gridLabelSize * 0.16f;
            tmpRect.set(cx - pillW * 0.5f, pillTop,
                    cx + pillW * 0.5f, pillTop + pillH);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.labelPillBg());
            float rad = pillH * 0.5f;
            c.drawRoundRect(tmpRect, rad, rad, fill);
            medium.setColor(theme.labelPillText());
            c.drawText(label, cx, pillTop + pillH * 0.5f
                    + gridLabelSize * 0.35f, medium);
        }
    }

    private void drawPageIndicator(Canvas c) {
        c.save();
        c.translate(contentLeft, 0f);
        float px = pageSpring.value;
        fill.setStyle(Paint.Style.FILL);
        float startCx = dotCx - (pageCount - 1) * dotSpacing * 0.5f;
        for (int i = 0; i < pageCount; i++) {
            float near = 1f - Math.abs(px - i);
            if (near < 0f) near = 0f;
            if (near > 1f) near = 1f;
            float r = dotBaseR * (1f + 0.45f * near);
            fill.setColor(near > 0.5f ? theme.accentBlue() : theme.secondaryText());
            c.drawCircle(startCx + i * dotSpacing, dotCy, r, fill);
        }
        c.restore();
    }

    // ---------------------------------------------------------------------
    // Persistent Dock
    // ---------------------------------------------------------------------

    private void drawDock(Canvas c) {
        drawDockGlass(c);

        float cx = (dockRect.left + dockRect.right) * 0.5f;
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(dockClockSize);
        bold.setColor(theme.primaryText());
        c.drawText(snap.timeText, cx, clockBaselineY, bold);

        drawSignalAndWifi(c, cx, statusRowY);
        drawBattery(c);

        for (int i = 0; i < 3; i++) {
            if (i == activeSlot) {
                float rad = slotPillRect[i].width() * 0.32f;
                drawLiquidGlass(c, slotPillRect[i], rad, true, 0f, 255,
                        theme.glassPillBg());
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(1.5f);
                stroke.setColor(theme.accentBlue());
                c.drawRoundRect(slotPillRect[i], rad, rad, stroke);
            }
            if (dockPress[i].value > 0.01f) {
                drawPressHighlight(c, slotPillRect[i],
                        slotPillRect[i].width() * 0.32f, dockPress[i].value, 255);
            }
            Bitmap bmp = dockBitmaps[i];
            if (bmp != null && !bmp.isRecycled()) {
                float scale = 1f - 0.06f * clamp(dockPress[i].value, 0f, 1f);
                c.save();
                c.translate(cx, slotCy[i]);
                c.scale(scale, scale);
                c.translate(-cx, -slotCy[i]);
                c.drawBitmap(bmp, cx - bmp.getWidth() * 0.5f,
                        slotCy[i] - bmp.getHeight() * 0.5f, bitmapPaint);
                c.restore();
            }
        }
        drawHomeButton(c, cx);
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            drawDockBackButton(c, cx);
        }
    }

    private void drawDockGlass(Canvas c) {
        c.save();
        glassClipPath.reset();
        glassClipPath.addRoundRect(dockRect, dockRadius, dockRadius, Path.Direction.CW);
        c.clipPath(glassClipPath);
        // Subtle frosted veil only (~28%) so icons gliding underneath show through.
        if (blurredWp != null && !blurredWp.isRecycled()) {
            tmpRect.set(0f, 0f, layoutW, layoutH);
            glassBmpPaint.setAlpha(72);
            c.drawBitmap(blurredWp, null, tmpRect, glassBmpPaint);
            glassBmpPaint.setAlpha(255);
        }
        int tint = theme.glassDockBg();
        glassTintPaint.setStyle(Paint.Style.FILL);
        glassTintPaint.setShader(null);
        glassTintPaint.setColor(tint);
        glassTintPaint.setAlpha(tint >>> 24);
        c.drawRoundRect(dockRect, dockRadius, dockRadius, glassTintPaint);
        glassTintPaint.setAlpha(255);
        if (glassSheenShader != null) {
            float sheenH = dockRect.height() * 0.40f;
            glassShaderMatrix.setScale(1f, sheenH);
            glassShaderMatrix.postTranslate(dockRect.left, dockRect.top);
            glassSheenShader.setLocalMatrix(glassShaderMatrix);
            glassSheenPaint.setShader(glassSheenShader);
            glassSheenPaint.setStyle(Paint.Style.FILL);
            glassSheenPaint.setAlpha(255);
            c.drawRect(dockRect.left, dockRect.top, dockRect.right,
                    dockRect.top + sheenH, glassSheenPaint);
        }
        c.restore();
        if (dockRimShader != null) {
            glassShaderMatrix.setScale(dockRect.width(), dockRect.height());
            glassShaderMatrix.postTranslate(dockRect.left, dockRect.top);
            dockRimShader.setLocalMatrix(glassShaderMatrix);
            dockRimPaint.setShader(dockRimShader);
            dockRimPaint.setStyle(Paint.Style.STROKE);
            dockRimPaint.setStrokeWidth(1.8f);
            float inset = 0.9f;
            glassTmpRect.set(dockRect.left + inset, dockRect.top + inset,
                    dockRect.right - inset, dockRect.bottom - inset);
            c.drawRoundRect(glassTmpRect, Math.max(0f, dockRadius - inset),
                    Math.max(0f, dockRadius - inset), dockRimPaint);
        }
    }

    private void drawDockBackButton(Canvas c, float cx) {
        float by = dockBackRect.centerY();
        float size = dockBackRect.width();
        float scale = 1f - 0.06f * clamp(dockBackPress.value, 0f, 1f);
        c.save();
        c.translate(cx, by);
        c.scale(scale, scale);
        c.translate(-cx, -by);

        drawGlassCircle(c, cx, by, size * 0.5f, theme.glassPillBg(), true,
                0f, 255);
        drawPressCircleHighlight(c, cx, by, size * 0.5f, dockBackPress.value, 255);

        float glyph = size * 0.24f;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(2f, size * 0.075f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(theme.primaryText());
        c.drawLine(cx + glyph * 0.35f, by - glyph * 0.75f,
                cx - glyph * 0.45f, by, stroke);
        c.drawLine(cx - glyph * 0.45f, by,
                cx + glyph * 0.35f, by + glyph * 0.75f, stroke);
        c.restore();
        fill.setAlpha(255);
        stroke.setAlpha(255);
    }

    private void drawSignalAndWifi(Canvas c, float cx, float rowY) {
        float barW = Math.max(2f, dockW * 0.030f);
        float gap = Math.max(1.5f, dockW * 0.015f);
        float barsW = barW * 4f + gap * 3f;
        float maxH = Math.max(7f, dockW * 0.090f);
        float wifiS = Math.max(9f, dockW * 0.115f);
        float total = barsW + gap * 2f + wifiS;
        float startX = cx - total * 0.5f;
        float baseY = rowY + maxH * 0.5f;

        fill.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 4; i++) {
            float frac = 0.35f + 0.65f * ((i + 1) / 4f);
            float bh = maxH * frac;
            float left = startX + i * (barW + gap);
            fill.setColor(theme.primaryText());
            fill.setAlpha(i < snap.signalLevel ? 255 : 64);
            tmpRect.set(left, baseY - bh, left + barW, baseY);
            c.drawRoundRect(tmpRect, barW * 0.5f, barW * 0.5f, fill);
        }
        fill.setAlpha(255);

        float wcx = startX + barsW + gap * 2f + wifiS * 0.5f;
        float wcy = rowY + maxH * 0.28f;
        float rBase = wifiS * 0.48f;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1.5f, dockW * 0.018f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(theme.primaryText());
        stroke.setAlpha(snap.wifiConnected ? 255 : 80);
        for (int k = 0; k < 3; k++) {
            float rr = rBase * (0.40f + k * 0.30f);
            tmpRect.set(wcx - rr, wcy - rr, wcx + rr, wcy + rr);
            c.drawArc(tmpRect, 225f, 90f, false, stroke);
        }
        stroke.setAlpha(255);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.primaryText());
        fill.setAlpha(snap.wifiConnected ? 255 : 80);
        c.drawCircle(wcx, wcy, rBase * 0.17f, fill);
        fill.setAlpha(255);
    }

    private void drawBattery(Canvas c) {
        float left = batteryRect.left;
        float top = batteryRect.top;
        float right = batteryRect.right;
        float bottom = batteryRect.bottom;
        float bh = bottom - top;
        float rad = bh * 0.34f;
        float nubW = bh * 0.20f;
        float nubH = bh * 0.42f;

        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1.2f, bh * 0.12f));
        stroke.setColor(theme.primaryText());
        stroke.setAlpha(150);
        c.drawRoundRect(batteryRect, rad, rad, stroke);

        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.primaryText());
        fill.setAlpha(150);
        tmpRect.set(right + 0.5f, (top + bottom) * 0.5f - nubH * 0.5f,
                right + nubW, (top + bottom) * 0.5f + nubH * 0.5f);
        c.drawRoundRect(tmpRect, nubH * 0.25f, nubH * 0.25f, fill);

        float inset = Math.max(1.5f, bh * 0.16f);
        float availW = (right - left) - inset * 2f;
        float pct = clamp(snap.batteryPct, 0, 100) / 100f;
        float fillW = Math.max(pct > 0f ? inset * 0.8f : 0f, availW * pct);
        if (snap.charging) {
            fill.setColor(0xFF34C759);
        } else {
            fill.setColor(theme.primaryText());
        }
        fill.setAlpha(255);
        if (fillW > 0f) {
            tmpRect.set(left + inset, top + inset,
                    left + inset + fillW, bottom - inset);
            c.drawRoundRect(tmpRect, (bh - inset * 2f) * 0.32f,
                    (bh - inset * 2f) * 0.32f, fill);
        }
        if (snap.charging) {
            float bcx = (left + right) * 0.5f;
            float bcy = (top + bottom) * 0.5f;
            float s = bh * 0.55f;
            fill.setColor(0xFFFFFFFF);
            tmpPath.reset();
            tmpPath.moveTo(bcx + s * 0.10f, bcy - s * 0.85f);
            tmpPath.lineTo(bcx - s * 0.38f, bcy + s * 0.08f);
            tmpPath.lineTo(bcx - s * 0.02f, bcy + s * 0.08f);
            tmpPath.lineTo(bcx - s * 0.12f, bcy + s * 0.85f);
            tmpPath.lineTo(bcx + s * 0.40f, bcy - s * 0.12f);
            tmpPath.lineTo(bcx + s * 0.03f, bcy - s * 0.12f);
            tmpPath.close();
            c.drawPath(tmpPath, fill);
        }
        stroke.setAlpha(255);
        fill.setAlpha(255);
    }

    private void drawHomeButton(Canvas c, float cx) {
        float by = homeButtonRect.centerY();
        float size = homeButtonRect.width();
        float scale = 1f - 0.06f * clamp(homePress.value, 0f, 1f);
        c.save();
        c.translate(cx, by);
        c.scale(scale, scale);
        c.translate(-cx, -by);

        drawGlassCircle(c, cx, by, size * 0.5f, theme.glassPillBg(), true,
                0f, 255);
        drawPressCircleHighlight(c, cx, by, size * 0.5f, homePress.value, 255);

        float morph = clamp(homeMorph.value, 0f, 1f);
        float glyph = size * 0.46f;
        if (morph < 0.999f) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.primaryText());
            scaleAlpha(fill, Math.round(255f * (1f - morph)));
            CarPlayIcons.drawHomeGrid(c, cx, by, glyph, fill);
        }
        if (morph > 0.001f) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.primaryText());
            scaleAlpha(fill, Math.round(255f * morph));
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(theme.primaryText());
            scaleAlpha(stroke, Math.round(255f * morph));
            CarPlayIcons.drawHomeDashboard(c, cx, by, glyph, fill, stroke, tmpRect);
        }
        fill.setAlpha(255);
        stroke.setAlpha(255);
        c.restore();
    }

    // ---------------------------------------------------------------------
    // Full-screen overlays
    // ---------------------------------------------------------------------

    private void drawOverlay(Canvas c) {
        float z = clamp(zoomSpring.value, 0f, 1f);
        if (z <= 0.001f && zoomClosing) return;
        int alpha = Math.max(0, Math.min(255, Math.round(255f * z)));
        boolean dark = theme.isDarkMode();

        c.save();
        c.translate(contentLeft, 0f);

        // 100% opaque full-screen app canvas (cross-fades in with alpha = 255*z).
        boolean musicOverlay = activeOverlay == OVERLAY_NOW_PLAYING
                || activeOverlay == OVERLAY_MUSIC_BROWSE;
        int baseColor = musicOverlay
                ? (dark ? 0xFF0E1016 : 0xFFF2F3F7)
                : (dark ? 0xFF000000 : 0xFFF2F2F7);
        int scrimColor = dark ? 0x8C0D0E14 : 0xBAF2F3F7;
        boolean drewBg = false;
        if (activeOverlay == OVERLAY_NOW_PLAYING && !theme.isShowAlbumArt()) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(baseColor);
            fill.setAlpha(alpha);
            c.drawRect(0f, 0f, contentW, contentH, fill);
            fill.setAlpha(255);
            if (blurredWp != null && !blurredWp.isRecycled()) {
                tmpRect.set(0f, 0f, contentW, contentH);
                bitmapPaint.setAlpha(alpha);
                c.drawBitmap(blurredWp, null, tmpRect, bitmapPaint);
                bitmapPaint.setAlpha(255);
            }
            drewBg = true;
        } else if (activeOverlay == OVERLAY_NOW_PLAYING) {
            CarPlayMediaBrowser.MediaInfo mi = mediaBrowser != null
                    ? mediaBrowser.getMediaInfo() : null;
            Bitmap bg = mi != null ? mi.blurredBg : null;
            if (bg != null && !bg.isRecycled()) {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(baseColor);
                fill.setAlpha(alpha);
                c.drawRect(0f, 0f, contentW, contentH, fill);
                fill.setAlpha(255);
                tmpRect.set(0f, 0f, contentW, contentH);
                bitmapPaint.setAlpha(alpha);
                c.drawBitmap(bg, null, tmpRect, bitmapPaint);
                bitmapPaint.setAlpha(255);
                drewBg = true;
            }
        }
        if (!drewBg) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(baseColor);
            fill.setAlpha(alpha);
            c.drawRect(0f, 0f, contentW, contentH, fill);
            fill.setAlpha(255);
        }
        if (musicOverlay) {
            // Theme-aware frosted scrim over the blurred album art: dark frosted
            // veil in dark mode, bright luminous light frost in light mode.
            scrimPaint.setStyle(Paint.Style.FILL);
            scrimPaint.setColor(scrimColor);
            scrimPaint.setAlpha(((scrimColor >>> 24) * alpha) / 255);
            c.drawRect(0f, 0f, contentW, contentH, scrimPaint);
            scrimPaint.setAlpha(255);
        }

        float originLX = clamp(zoomOriginX - contentLeft, 0f, contentW);
        float originLY = clamp(zoomOriginY, 0f, contentH);
        float scale = 0.82f + 0.18f * z;
        c.translate(originLX, originLY);
        c.scale(scale, scale);
        c.translate(-originLX, -originLY);

        if (activeOverlay == OVERLAY_NOW_PLAYING) {
            drawNowPlayingOverlay(c, alpha);
        } else if (activeOverlay == OVERLAY_SETTINGS) {
            drawSettingsOverlay(c, alpha);
        } else if (activeOverlay == OVERLAY_PHONE) {
            drawPhoneOverlay(c, alpha);
        } else if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
            drawMusicBrowseOverlay(c, alpha);
        }
        c.restore();

        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
        bitmapPaint.setAlpha(255);
    }

    private void drawBackPill(Canvas c, int alpha) {
        drawBackPill(c, alpha, null);
    }

    private void drawBackPill(Canvas c, int alpha, String label) {
        float cx = overlayBackRect.centerX();
        float cy = overlayBackRect.centerY();
        float size = overlayBackRect.width();
        drawGlassCircle(c, cx, cy, size * 0.5f, theme.glassPillBg(), true,
                contentLeft, alpha);
        if (isHitPressed(HIT_OVERLAY_BACK, 0)) {
            drawPressCircleHighlight(c, cx, cy, size * 0.5f, 1f, alpha);
        }
        float glyph = size * 0.24f;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(2f, size * 0.075f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(theme.primaryText());
        scaleAlpha(stroke, alpha);
        c.drawLine(cx + glyph * 0.35f, cy - glyph * 0.75f,
                cx - glyph * 0.45f, cy, stroke);
        c.drawLine(cx - glyph * 0.45f, cy,
                cx + glyph * 0.35f, cy + glyph * 0.75f, stroke);
        stroke.setAlpha(255);
    }

    private void drawNowPlayingOverlay(Canvas c, int alpha) {
        drawBackPill(c, alpha);

        Bitmap art = overlayArtwork;
        if (useLiveInfo()) {
            CarPlayMediaBrowser.MediaInfo mi = mediaBrowser.getMediaInfo();
            if (mi != null) {
                Bitmap liveArt = mi.albumArt;
                if (liveArt != null && !liveArt.isRecycled()) art = liveArt;
            }
        }
        if (art != null && !art.isRecycled()) {
            bitmapPaint.setAlpha(alpha);
            float aw = art.getWidth();
            float ah = art.getHeight();
            float maxSide = overlayArtPx;
            float scale = maxSide / Math.max(aw, ah);
            float dw = aw * scale;
            float dh = ah * scale;
            float rad = Math.min(dw, dh) * 0.045f;
            c.save();
            tmpPath.reset();
            tmpRect.set(overlayArtCx - dw * 0.5f, overlayArtCy - dh * 0.5f,
                    overlayArtCx + dw * 0.5f, overlayArtCy + dh * 0.5f);
            tmpPath.addRoundRect(tmpRect, rad, rad, Path.Direction.CW);
            c.clipPath(tmpPath);
            c.drawBitmap(art, null, tmpRect, bitmapPaint);
            c.restore();
            bitmapPaint.setAlpha(255);
        }

        // Source app badge pill above the title.
        float badgeRad = overlayBadgeRect.height() * 0.5f;
        drawLiquidGlass(c, overlayBadgeRect, badgeRad, true, contentLeft, alpha,
                theme.glassPillBg());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.2f);
        stroke.setColor(theme.accentBlue());
        scaleAlpha(stroke, alpha);
        c.drawRoundRect(overlayBadgeRect, badgeRad, badgeRad, stroke);
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(overlayBadgeTextSize);
        medium.setColor(theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(overlayBadge, overlayBadgeRect.centerX(),
                overlayBadgeRect.centerY() + overlayBadgeTextSize * 0.35f, medium);

        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(overlayTitleSize);
        bold.setColor(theme.primaryText());
        scaleAlpha(bold, alpha);
        c.drawText(overlayTitle, contentW * 0.5f, overlayTitleY, bold);

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(overlayArtistSize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        c.drawText(overlayArtist, contentW * 0.5f, overlayArtistY, medium);

        long dur = currentMediaDurMs();
        long pos = currentMediaPosMs();
        if (dur > 0L && pos > dur) pos = dur;
        float frac;
        if (seekDragging && dur > 0L) {
            frac = seekFrac;
            pos = (long) (dur * seekFrac);
        } else {
            frac = dur > 0L ? clamp(pos / (float) dur, 0f, 1f) : 0f;
        }

        updateNowPlayingLyric(pos);
        if (theme.isShowLyrics() && cachedLyricLine1.length() > 0) {
            bold.setTextAlign(Paint.Align.CENTER);
            bold.setTextSize(overlayLyric1Size);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(cachedLyricLine1, contentW * 0.5f, overlayLyric1Y, bold);
            if (cachedLyricLine2.length() > 0) {
                medium.setTextAlign(Paint.Align.CENTER);
                medium.setTextSize(overlayLyric2Size);
                medium.setColor(theme.secondaryText());
                scaleAlpha(medium, alpha);
                scaleAlpha(medium, 191);
                c.drawText(cachedLyricLine2, contentW * 0.5f,
                        overlayLyric2Y, medium);
            }
        }

        float pr = overlayProgressRect.height() * 0.5f;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.platterSecondary());
        scaleAlpha(fill, alpha);
        c.drawRoundRect(overlayProgressRect, pr, pr, fill);
        if (frac > 0f) {
            tmpRect.set(overlayProgressRect.left, overlayProgressRect.top,
                    overlayProgressRect.left + overlayProgressRect.width() * frac,
                    overlayProgressRect.bottom);
            fill.setColor(theme.accentBlue());
            scaleAlpha(fill, alpha);
            c.drawRoundRect(tmpRect, pr, pr, fill);
        }
        if (dur > 0L) {
            float kx = overlayProgressRect.left + overlayProgressRect.width() * frac;
            float ky = overlayProgressRect.centerY();
            fill.setColor(0xFFFFFFFF);
            scaleAlpha(fill, alpha);
            c.drawCircle(kx, ky, Math.max(pr * 1.25f, 4f), fill);
        }

        // mm:ss timestamps (zero-allocation char buffer).
        medium.setTextSize(overlayTimeSize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        int n = formatMmSs(timeBuf, 0, pos, false);
        medium.setTextAlign(Paint.Align.LEFT);
        c.drawText(timeBuf, 0, n, overlayProgressRect.left, overlayTimeY, medium);
        if (dur > 0L) {
            long remain = dur - pos;
            if (remain < 0L) remain = 0L;
            n = formatMmSs(timeBuf, 0, remain, true);
            medium.setTextAlign(Paint.Align.RIGHT);
            c.drawText(timeBuf, 0, n, overlayProgressRect.right, overlayTimeY, medium);
        }

        float gap = overlayBarW * 0.85f;
        float totalBars = overlayBarW * 5f + gap * 4f;
        drawBouncingBars(c, contentW * 0.5f - totalBars * 0.5f,
                overlayBarsBottom, overlayBarW, overlayBarsMaxH,
                theme.accentBlue(), alpha);

        drawNowPlayingQueueButton(c, overlayQueueBtnRect, alpha);
        drawNowPlayingFavButton(c, overlayFavBtnRect, alpha);

        drawMediaButton(c, overlayPrevRect, 0, overlayPress[0], false, alpha);
        drawMediaButton(c, overlayPlayRect, 1, overlayPress[1], true, alpha);
        drawMediaButton(c, overlayNextRect, 2, overlayPress[2], false, alpha);
    }

    private void drawNowPlayingQueueButton(Canvas c, RectF rect, int alpha) {
        if (rect.width() <= 0f || rect.height() <= 0f) return;
        float cx = rect.centerX();
        float cy = rect.centerY();
        float r = Math.min(rect.width(), rect.height()) * 0.5f;
        drawGlassCircle(c, cx, cy, r, theme.glassPillBg(), true,
                contentLeft, alpha);
        if (isHitPressed(HIT_OVERLAY_QUEUE, 0)) {
            drawPressCircleHighlight(c, cx, cy, r, 1f, alpha);
        }
        float half = r * 0.44f;
        float gap = r * 0.25f;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(2f, r * 0.115f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(theme.primaryText());
        scaleAlpha(stroke, alpha);
        for (int i = -1; i <= 1; i++) {
            float yy = cy + i * gap;
            c.drawLine(cx - half, yy, cx + half, yy, stroke);
        }
        stroke.setAlpha(255);
    }

    private void drawNowPlayingFavButton(Canvas c, RectF rect, int alpha) {
        if (rect.width() <= 0f || rect.height() <= 0f) return;
        float cx = rect.centerX();
        float cy = rect.centerY();
        float r = Math.min(rect.width(), rect.height()) * 0.5f;
        drawGlassCircle(c, cx, cy, r, theme.glassPillBg(), true,
                contentLeft, alpha);
        if (isHitPressed(HIT_OVERLAY_FAV, 0)) {
            drawPressCircleHighlight(c, cx, cy, r, 1f, alpha);
        }
        if (currentTrackFav) {
            drawHeartIcon(c, cx, cy, r * 1.02f, 0xFFFF375F, true, alpha);
        } else {
            drawHeartIcon(c, cx, cy, r * 1.02f, theme.primaryText(), false, alpha);
        }
    }

    private void drawHeartIcon(Canvas c, float cx, float cy, float size,
                               int color, boolean filled, int alpha) {
        float u = size * 0.5f;
        tmpPath.reset();
        tmpPath.moveTo(cx, cy + 0.78f * u);
        tmpPath.cubicTo(cx - 1.22f * u, cy + 0.05f * u,
                cx - 1.02f * u, cy - 0.82f * u,
                cx - 0.48f * u, cy - 0.68f * u);
        tmpPath.cubicTo(cx - 0.17f * u, cy - 0.61f * u,
                cx, cy - 0.42f * u,
                cx, cy - 0.28f * u);
        tmpPath.cubicTo(cx, cy - 0.42f * u,
                cx + 0.17f * u, cy - 0.61f * u,
                cx + 0.48f * u, cy - 0.68f * u);
        tmpPath.cubicTo(cx + 1.02f * u, cy - 0.82f * u,
                cx + 1.22f * u, cy + 0.05f * u,
                cx, cy + 0.78f * u);
        tmpPath.close();
        if (filled) {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(color);
            scaleAlpha(fill, alpha);
            c.drawPath(tmpPath, fill);
            fill.setAlpha(255);
        } else {
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(2f, size * 0.07f));
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setColor(color);
            scaleAlpha(stroke, alpha);
            c.drawPath(tmpPath, stroke);
            stroke.setAlpha(255);
        }
    }

    private void drawMusicBrowseOverlay(Canvas c, int alpha) {
        drawBackPill(c, alpha);
        boolean dark = theme.isDarkMode();

        // Top-center: CPTabBarTemplate pills at root, folder title when drilled down.
        if (browseShowTabs) {
            for (int i = 0; i < browseTabCount; i++) {
                RectF tr = browseTabRect[i];
                float rad = tr.height() * 0.5f;
                boolean active = i == browseTabActive;
                int tabTint = active
                        ? ((theme.accentBlue() & 0x00FFFFFF) | 0xC8000000)
                        : theme.glassPillBg();
                drawLiquidGlass(c, tr, rad, true, contentLeft, alpha, tabTint);
                if (isHitPressed(HIT_BROWSE_TAB, i)) {
                    drawPressHighlight(c, tr, rad, 1f, alpha);
                }
                medium.setTextAlign(Paint.Align.CENTER);
                medium.setTextSize(browseTabTextSize);
                medium.setColor(active ? 0xFFFFFFFF : theme.primaryText());
                scaleAlpha(medium, alpha);
                c.drawText(browseTabTitles[i], tr.centerX(),
                        tr.centerY() + browseTabTextSize * 0.35f, medium);
            }
        } else if (browseHeaderText != null && browseHeaderText.length() > 0) {
            bold.setTextAlign(Paint.Align.CENTER);
            bold.setTextSize(browseHeaderTitleSize);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(browseHeaderText, contentW * 0.5f, browseHeaderBaselineY, bold);
        }

        // Top-right: "正在播放 |||" pill opening CPNowPlayingTemplate.
        boolean playing = isMediaPlaying();
        float nowRad = browseNowRect.height() * 0.5f;
        int nowTint = playing
                ? ((theme.accentBlue() & 0x00FFFFFF) | 0xC8000000)
                : theme.glassPillBg();
        drawLiquidGlass(c, browseNowRect, nowRad, true, contentLeft, alpha, nowTint);
        if (!playing) {
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.2f);
            stroke.setColor(theme.accentBlue());
            scaleAlpha(stroke, alpha);
            c.drawRoundRect(browseNowRect, nowRad, nowRad, stroke);
        }
        if (isHitPressed(HIT_BROWSE_NOW, 0)) {
            drawPressHighlight(c, browseNowRect, nowRad, 1f, alpha);
        }
        medium.setTextSize(browseNowTextSize);
        float nowBaseline = browseNowRect.centerY() + browseNowTextSize * 0.35f;
        if (playing) {
            medium.setTextAlign(Paint.Align.LEFT);
            medium.setColor(0xFFFFFFFF);
            scaleAlpha(medium, alpha);
            c.drawText("正在播放", browseNowTextLeft, nowBaseline, medium);
            drawBouncingBars(c, browseNowBarsX, browseNowBarsBottom,
                    browseBarW, browseBarH, 0xFFFFFFFF, alpha);
        } else {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setColor(theme.primaryText());
            scaleAlpha(medium, alpha);
            c.drawText("正在播放", browseNowRect.centerX(), nowBaseline, medium);
        }

        // Scrollable CPListTemplate-style rows.
        c.save();
        c.clipRect(browseListLeft, browseListTop, browseListRight, browseListBottom);
        if (browseRowCount == 0) {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(clamp(browseTitleSize * 0.82f, 14f, 22f));
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText(browseEmptyText, contentW * 0.5f,
                    browseListTop + browseListH * 0.42f, medium);
        } else {
            float scroll = listScrollSpring.value;
            for (int i = 0; i < browseRowCount; i++) {
                float rowTop = browseListTop + i * browseRowH - scroll;
                float rowBottom = rowTop + browseRowH;
                if (rowBottom <= browseListTop) continue;
                if (rowTop >= browseListBottom) break;

                float iconTop = rowTop + (browseRowH - browseIconSize) * 0.5f;
                tmpRect.set(browseRowIconLeft, iconTop,
                        browseRowIconLeft + browseIconSize, iconTop + browseIconSize);
                Bitmap icon = browseRowIcon[i];
                if (icon != null && !icon.isRecycled()) {
                    float iconRad = browseIconSize * 0.24f;
                    c.save();
                    tmpPath.reset();
                    tmpPath.addRoundRect(tmpRect, iconRad, iconRad, Path.Direction.CW);
                    c.clipPath(tmpPath);
                    bitmapPaint.setAlpha(alpha);
                    c.drawBitmap(icon, null, tmpRect, bitmapPaint);
                    bitmapPaint.setAlpha(255);
                    c.restore();
                } else {
                    float iconRad = browseIconSize * 0.24f;
                    fill.setStyle(Paint.Style.FILL);
                    fill.setColor(theme.platterSecondary());
                    scaleAlpha(fill, alpha);
                    c.drawRoundRect(tmpRect, iconRad, iconRad, fill);
                }

                String sub = browseRowSub[i];
                boolean hasSub = sub != null && sub.length() > 0;
                float titleBase;
                if (hasSub) {
                    titleBase = rowTop + browseRowH * 0.455f;
                } else {
                    titleBase = rowTop + browseRowH * 0.5f + browseTitleSize * 0.35f;
                }
                bold.setTextAlign(Paint.Align.LEFT);
                bold.setTextSize(browseTitleSize);
                bold.setColor(theme.primaryText());
                scaleAlpha(bold, alpha);
                c.drawText(browseRowTitle[i], browseRowTextX, titleBase, bold);
                if (hasSub) {
                    medium.setTextAlign(Paint.Align.LEFT);
                    medium.setTextSize(browseSubSize);
                    medium.setColor(theme.secondaryText());
                    scaleAlpha(medium, alpha);
                    c.drawText(sub, browseRowTextX, rowTop + browseRowH * 0.735f, medium);
                }

                if (browseRowActive[i]) {
                    float barW = clamp(browseRowH * 0.036f, 2.5f, 5f);
                    float gap = barW * 0.85f;
                    float totalBars = barW * 5f + gap * 4f;
                    float barsX = browseListRight - browseRowPad - totalBars;
                    float barsMaxH = browseRowH * 0.34f;
                    drawBouncingBars(c, barsX, rowTop + browseRowH * 0.5f + barsMaxH * 0.5f,
                            barW, barsMaxH, theme.accentBlue(), alpha);
                } else if (browseRowBrowsable[i]) {
                    float s = browseRowChevronSize;
                    float cyChev = rowTop + browseRowH * 0.5f;
                    stroke.setStyle(Paint.Style.STROKE);
                    stroke.setStrokeWidth(Math.max(2f, browseRowH * 0.028f));
                    stroke.setStrokeCap(Paint.Cap.ROUND);
                    stroke.setStrokeJoin(Paint.Join.ROUND);
                    stroke.setColor(theme.secondaryText());
                    scaleAlpha(stroke, alpha);
                    c.drawLine(browseRowChevronX - s * 0.25f, cyChev - s,
                            browseRowChevronX + s * 0.45f, cyChev, stroke);
                    c.drawLine(browseRowChevronX + s * 0.45f, cyChev,
                            browseRowChevronX - s * 0.25f, cyChev + s, stroke);
                }

                if (i < browseRowCount - 1) {
                    stroke.setStyle(Paint.Style.STROKE);
                    stroke.setStrokeWidth(1f);
                    stroke.setStrokeCap(Paint.Cap.BUTT);
                    stroke.setColor(dark ? 0x26FFFFFF : 0x1F000000);
                    scaleAlpha(stroke, alpha);
                    c.drawLine(browseRowTextX, rowBottom,
                            browseListRight - browseRowPad, rowBottom, stroke);
                }
            }
        }
        c.restore();
        stroke.setStrokeCap(Paint.Cap.ROUND);
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
        bitmapPaint.setAlpha(255);
    }

    private static int formatMmSs(char[] buf, int off, long ms, boolean withMinus) {
        if (ms < 0L) ms = 0L;
        int totalSec = (int) (ms / 1000L);
        int min = totalSec / 60;
        int sec = totalSec % 60;
        if (min > 999) min = 999;
        int p = off;
        if (withMinus) buf[p++] = '-';
        if (min >= 100) buf[p++] = (char) ('0' + (min / 100) % 10);
        buf[p++] = (char) ('0' + (min / 10) % 10);
        buf[p++] = (char) ('0' + (min % 10));
        buf[p++] = ':';
        buf[p++] = (char) ('0' + (sec / 10));
        buf[p++] = (char) ('0' + (sec % 10));
        return p - off;
    }

    private void drawMediaButton(Canvas c, RectF rect, int idx,
                                 SpringPhysics.Spring1D press, boolean primary,
                                 int alpha) {
        drawGlassMediaButton(c, rect, idx, press, primary, contentLeft, alpha);
    }

    private void drawPhoneOverlay(Canvas c, int alpha) {
        drawBackPill(c, alpha);

        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(phoneTitleSize);
        bold.setColor(theme.primaryText());
        scaleAlpha(bold, alpha);
        c.drawText("电话", phoneTitleX, phoneTitleBaselineY, bold);

        drawPhoneTabs(c, alpha);
        if (phoneTab == 0) {
            drawPhoneRecents(c, alpha);
        } else if (phoneTab == 1) {
            drawPhoneContacts(c, alpha);
        } else {
            drawPhoneDialpad(c, alpha);
        }
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
    }

    private void drawPhoneTabs(Canvas c, int alpha) {
        float rad = phoneTabsBgRect.height() * 0.5f;
        drawLiquidGlass(c, phoneTabsBgRect, rad, false, contentLeft, alpha,
                theme.glassPillBg());

        RectF active = phoneTab == 0 ? phoneTab0Rect
                : (phoneTab == 1 ? phoneTab1Rect : phoneTab2Rect);
        drawLiquidGlass(c, active, rad * 0.82f, true, contentLeft, alpha,
                (theme.accentBlue() & 0x00FFFFFF) | 0xC8000000);
        if (isHitPressed(HIT_PHONE_TAB0, 0)) {
            drawPressHighlight(c, phoneTab0Rect, rad * 0.82f, 1f, alpha);
        }
        if (isHitPressed(HIT_PHONE_TAB1, 0)) {
            drawPressHighlight(c, phoneTab1Rect, rad * 0.82f, 1f, alpha);
        }
        if (isHitPressed(HIT_PHONE_TAB2, 0)) {
            drawPressHighlight(c, phoneTab2Rect, rad * 0.82f, 1f, alpha);
        }

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(phoneTabTextSize);
        for (int i = 0; i < 3; i++) {
            RectF tr = i == 0 ? phoneTab0Rect
                    : (i == 1 ? phoneTab1Rect : phoneTab2Rect);
            boolean isActive = i == phoneTab;
            medium.setColor(isActive ? 0xFFFFFFFF : theme.primaryText());
            scaleAlpha(medium, alpha);
            c.drawText(PHONE_TAB_LABELS[i], tr.centerX(),
                    tr.centerY() + phoneTabTextSize * 0.35f, medium);
        }
    }

    private void drawPhoneRecents(Canvas c, int alpha) {
        boolean dark = theme.isDarkMode();
        c.save();
        c.clipRect(phoneListLeft, phoneListTop, phoneListRight, phoneListBottom);
        if (phoneRecentCount == 0) {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(clamp(phoneListTitleSize * 0.82f, 14f, 22f));
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            String empty = phoneRecentsLoaded ? "暂无最近通话" : "正在读取最近通话…";
            c.drawText(empty, (phoneListLeft + phoneListRight) * 0.5f,
                    phoneListTop + phoneListH * 0.42f, medium);
        } else {
            float scroll = listScrollSpring.value;
            for (int i = 0; i < phoneRecentCount; i++) {
                float rowTop = phoneListTop + i * phoneRowH - scroll;
                float rowBottom = rowTop + phoneRowH;
                if (rowBottom <= phoneListTop) continue;
                if (rowTop >= phoneListBottom) break;

                boolean missed = phoneRecentType[i] == 3;
                int iconColor = missed ? 0xFFFF3B30
                        : (phoneRecentType[i] == 2 ? 0xFF34C759 : theme.accentBlue());
                float iconCx = phoneListLeft + phoneRowPad + phoneRowIconSize * 0.5f;
                float iconCy = rowTop + phoneRowH * 0.5f;
                float iconR = phoneRowIconSize * 0.5f;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(iconColor);
                scaleAlpha(fill, alpha);
                c.drawCircle(iconCx, iconCy, iconR, fill);

                float s = phoneRowIconSize * 0.20f;
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(Math.max(2f, phoneRowIconSize * 0.075f));
                stroke.setStrokeCap(Paint.Cap.ROUND);
                stroke.setStrokeJoin(Paint.Join.ROUND);
                stroke.setColor(0xFFFFFFFF);
                scaleAlpha(stroke, alpha);
                if (phoneRecentType[i] == 2) {
                    c.drawLine(iconCx - s * 0.55f, iconCy + s * 0.55f,
                            iconCx + s * 0.55f, iconCy - s * 0.55f, stroke);
                    c.drawLine(iconCx + s * 0.55f, iconCy - s * 0.55f,
                            iconCx + s * 0.55f, iconCy - s * 0.05f, stroke);
                    c.drawLine(iconCx + s * 0.55f, iconCy - s * 0.55f,
                            iconCx + s * 0.05f, iconCy - s * 0.55f, stroke);
                } else {
                    c.drawLine(iconCx + s * 0.55f, iconCy - s * 0.55f,
                            iconCx - s * 0.55f, iconCy + s * 0.55f, stroke);
                    c.drawLine(iconCx - s * 0.55f, iconCy + s * 0.55f,
                            iconCx - s * 0.55f, iconCy + s * 0.05f, stroke);
                    c.drawLine(iconCx - s * 0.55f, iconCy + s * 0.55f,
                            iconCx - s * 0.05f, iconCy + s * 0.55f, stroke);
                }

                String sub = phoneRecentSub[i];
                boolean hasSub = sub != null && sub.length() > 0;
                float titleBase = hasSub
                        ? rowTop + phoneRowH * 0.46f
                        : rowTop + phoneRowH * 0.5f + phoneListTitleSize * 0.35f;
                bold.setTextAlign(Paint.Align.LEFT);
                bold.setTextSize(phoneListTitleSize);
                bold.setColor(missed ? 0xFFFF3B30 : theme.primaryText());
                scaleAlpha(bold, alpha);
                c.drawText(phoneRecentTitle[i], phoneRowTextX, titleBase, bold);
                if (hasSub) {
                    medium.setTextAlign(Paint.Align.LEFT);
                    medium.setTextSize(phoneListSubSize);
                    medium.setColor(theme.secondaryText());
                    scaleAlpha(medium, alpha);
                    c.drawText(sub, phoneRowTextX, rowTop + phoneRowH * 0.735f, medium);
                }
                medium.setTextAlign(Paint.Align.RIGHT);
                medium.setTextSize(phoneListTimeSize);
                medium.setColor(missed ? 0xFFFF3B30 : theme.secondaryText());
                scaleAlpha(medium, alpha);
                c.drawText(phoneRecentTime[i], phoneListRight - phoneRowPad,
                        titleBase, medium);

                if (i < phoneRecentCount - 1) {
                    stroke.setStyle(Paint.Style.STROKE);
                    stroke.setStrokeWidth(1f);
                    stroke.setStrokeCap(Paint.Cap.BUTT);
                    stroke.setColor(dark ? 0x26FFFFFF : 0x1F000000);
                    scaleAlpha(stroke, alpha);
                    c.drawLine(phoneRowTextX, rowBottom,
                            phoneListRight - phoneRowPad, rowBottom, stroke);
                }
            }
        }
        c.restore();
        stroke.setStrokeCap(Paint.Cap.ROUND);
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
    }

    private void drawPhoneContacts(Canvas c, int alpha) {
        boolean dark = theme.isDarkMode();
        c.save();
        c.clipRect(phoneListLeft, phoneListTop, phoneListRight, phoneListBottom);
        if (phoneContactCount == 0) {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(clamp(phoneListTitleSize * 0.82f, 14f, 22f));
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            String empty = phoneContactsLoaded ? "暂无联系人" : "正在读取联系人…";
            c.drawText(empty, (phoneListLeft + phoneListRight) * 0.5f,
                    phoneListTop + phoneListH * 0.42f, medium);
        } else {
            float scroll = listScrollSpring.value;
            for (int i = 0; i < phoneContactCount; i++) {
                float rowTop = phoneListTop + i * phoneRowH - scroll;
                float rowBottom = rowTop + phoneRowH;
                if (rowBottom <= phoneListTop) continue;
                if (rowTop >= phoneListBottom) break;

                float iconCx = phoneListLeft + phoneRowPad + phoneRowIconSize * 0.5f;
                float iconCy = rowTop + phoneRowH * 0.5f;
                float iconR = phoneRowIconSize * 0.5f;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(phoneContactColor[i]);
                scaleAlpha(fill, alpha);
                c.drawCircle(iconCx, iconCy, iconR, fill);
                bold.setTextAlign(Paint.Align.CENTER);
                bold.setTextSize(phoneRowIconSize * 0.42f);
                bold.setColor(0xFFFFFFFF);
                scaleAlpha(bold, alpha);
                c.drawText(phoneContactBadge[i], iconCx,
                        iconCy + phoneRowIconSize * 0.42f * 0.35f, bold);

                String sub = phoneContactSub[i];
                boolean hasSub = sub != null && sub.length() > 0;
                float titleBase = hasSub
                        ? rowTop + phoneRowH * 0.46f
                        : rowTop + phoneRowH * 0.5f + phoneListTitleSize * 0.35f;
                bold.setTextAlign(Paint.Align.LEFT);
                bold.setTextSize(phoneListTitleSize);
                bold.setColor(theme.primaryText());
                scaleAlpha(bold, alpha);
                c.drawText(phoneContactTitle[i], phoneRowTextX, titleBase, bold);
                if (hasSub) {
                    medium.setTextAlign(Paint.Align.LEFT);
                    medium.setTextSize(phoneListSubSize);
                    medium.setColor(theme.secondaryText());
                    scaleAlpha(medium, alpha);
                    c.drawText(sub, phoneRowTextX, rowTop + phoneRowH * 0.735f, medium);
                }

                if (i < phoneContactCount - 1) {
                    stroke.setStyle(Paint.Style.STROKE);
                    stroke.setStrokeWidth(1f);
                    stroke.setStrokeCap(Paint.Cap.BUTT);
                    stroke.setColor(dark ? 0x26FFFFFF : 0x1F000000);
                    scaleAlpha(stroke, alpha);
                    c.drawLine(phoneRowTextX, rowBottom,
                            phoneListRight - phoneRowPad, rowBottom, stroke);
                }
            }
        }
        c.restore();
        stroke.setStrokeCap(Paint.Cap.ROUND);
        fill.setAlpha(255);
        stroke.setAlpha(255);
        bold.setAlpha(255);
        medium.setAlpha(255);
    }

    private void drawPhoneDialpad(Canvas c, int alpha) {
        // Dial number display box.
        float boxRad = radiusCard;
        drawLiquidGlass(c, phoneDialBoxRect, boxRad, false, contentLeft, alpha);

        float boxCx = phoneDialBoxRect.centerX();
        float boxCy = phoneDialBoxRect.centerY();
        if (dialDisplayLen > 0) {
            bold.setTextAlign(Paint.Align.CENTER);
            bold.setTextSize(phoneDialTextSize);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(dialDisplay, 0, dialDisplayLen, boxCx,
                    boxCy + phoneDialTextSize * 0.35f, bold);
        } else {
            float emptySize = phoneDialTextSize * 0.52f;
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(emptySize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText("请输入号码", boxCx, boxCy + emptySize * 0.35f, medium);
        }

        // Green circular call button.
        float callCx = phoneCallRect.centerX();
        float callCy = phoneCallRect.centerY();
        float callR = Math.min(phoneCallRect.width(), phoneCallRect.height()) * 0.5f;
        float callScale = 1f - 0.08f * clamp(phoneActionPress[0].value, 0f, 1f);
        c.save();
        c.translate(callCx, callCy);
        c.scale(callScale, callScale);
        c.translate(-callCx, -callCy);
        drawGlassCircle(c, callCx, callCy, callR, 0xC834C759, true,
                contentLeft, alpha);
        drawPressCircleHighlight(c, callCx, callCy, callR,
                phoneActionPress[0].value, alpha);
        bold.setTextAlign(Paint.Align.CENTER);
        bold.setTextSize(phoneCallTextSize);
        bold.setColor(0xFFFFFFFF);
        scaleAlpha(bold, alpha);
        c.drawText("呼叫", callCx, callCy + phoneCallTextSize * 0.35f, bold);
        c.restore();

        // Backspace button.
        float backCx = phoneBackspaceRect.centerX();
        float backCy = phoneBackspaceRect.centerY();
        float backR = Math.min(phoneBackspaceRect.width(), phoneBackspaceRect.height()) * 0.5f;
        float backScale = 1f - 0.08f * clamp(phoneActionPress[1].value, 0f, 1f);
        c.save();
        c.translate(backCx, backCy);
        c.scale(backScale, backScale);
        c.translate(-backCx, -backCy);
        drawGlassCircle(c, backCx, backCy, backR, theme.glassPillBg(), true,
                contentLeft, alpha);
        drawPressCircleHighlight(c, backCx, backCy, backR,
                phoneActionPress[1].value, alpha);
        float bs = backR * 0.52f;
        tmpPath.reset();
        tmpPath.moveTo(backCx - bs * 0.95f, backCy);
        tmpPath.lineTo(backCx - bs * 0.25f, backCy - bs * 0.58f);
        tmpPath.lineTo(backCx + bs * 0.80f, backCy - bs * 0.58f);
        tmpPath.lineTo(backCx + bs * 0.80f, backCy + bs * 0.58f);
        tmpPath.lineTo(backCx - bs * 0.25f, backCy + bs * 0.58f);
        tmpPath.close();
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(2f, backR * 0.085f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(theme.primaryText());
        scaleAlpha(stroke, alpha);
        c.drawPath(tmpPath, stroke);
        c.drawLine(backCx - bs * 0.12f, backCy - bs * 0.26f,
                backCx + bs * 0.34f, backCy + bs * 0.26f, stroke);
        c.drawLine(backCx + bs * 0.34f, backCy - bs * 0.26f,
                backCx - bs * 0.12f, backCy + bs * 0.26f, stroke);
        c.restore();

        // 3x4 circular platter keypad.
        for (int i = 0; i < 12; i++) {
            float kx = phoneKeyCx[i];
            float ky = phoneKeyCy[i];
            float kr = phoneKeyR;
            float scale = 1f - 0.09f * clamp(phoneKeyPress[i].value, 0f, 1f);
            c.save();
            c.translate(kx, ky);
            c.scale(scale, scale);
            c.translate(-kx, -ky);
            drawGlassCircle(c, kx, ky, kr, theme.glassPillBg(), true,
                    contentLeft, alpha);
            drawPressCircleHighlight(c, kx, ky, kr, phoneKeyPress[i].value, alpha);
            bold.setTextAlign(Paint.Align.CENTER);
            bold.setTextSize(phoneKeyTextSize);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(PHONE_KEY_LABELS[i], kx, ky + phoneKeyTextSize * 0.35f, bold);
            c.restore();
        }
    }

    private void drawPhoneQuickDial(Canvas c, int alpha) {
        for (int i = 0; i < 4; i++) {
            RectF qr = phoneQuickRect[i];
            float cx = qr.centerX();
            float cy = qr.centerY();
            float scale = 1f - 0.04f * clamp(phoneQuickPress[i].value, 0f, 1f);
            c.save();
            c.translate(cx, cy);
            c.scale(scale, scale);
            c.translate(-cx, -cy);
            float rad = qr.height() * 0.28f;
            drawLiquidGlass(c, qr, rad, false, contentLeft, alpha);
            drawPressHighlight(c, qr, rad, phoneQuickPress[i].value, alpha);

            float iconCx = qr.left + qr.height() * 0.5f;
            float iconR = qr.height() * 0.25f;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.accentBlue());
            scaleAlpha(fill, alpha);
            c.drawCircle(iconCx, cy, iconR, fill);
            // Small white handset glyph.
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(2f, iconR * 0.26f));
            stroke.setColor(0xFFFFFFFF);
            scaleAlpha(stroke, alpha);
            c.drawLine(iconCx - iconR * 0.35f, cy - iconR * 0.35f,
                    iconCx + iconR * 0.35f, cy + iconR * 0.35f, stroke);

            float textX = qr.left + qr.height() * 0.92f;
            bold.setTextAlign(Paint.Align.LEFT);
            bold.setTextSize(phoneQuickLabelSize);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(QUICK_DIAL_LABELS[i], textX,
                    cy + phoneQuickLabelSize * 0.35f, bold);
            medium.setTextAlign(Paint.Align.RIGHT);
            medium.setTextSize(phoneQuickNumSize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText(QUICK_DIAL_NUMS[i], qr.right - qr.height() * 0.32f,
                    cy + phoneQuickNumSize * 0.35f, medium);
            c.restore();
        }
    }

    private void drawSettingsOverlay(Canvas c, int alpha) {
        if (settingsSubPage == 1) {
            drawSettingsAppsPage(c, alpha);
            return;
        }
        drawBackPill(c, alpha);

        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(overlayBackTextSize * 1.15f);
        bold.setColor(theme.primaryText());
        scaleAlpha(bold, alpha);
        c.drawText("设置", overlayBackRect.right + pagePad,
                overlayBackRect.centerY() + overlayBackTextSize * 0.42f, bold);

        float prune = radiusCard;
        drawLiquidGlass(c, settingsPanelRect, prune, false, contentLeft, alpha);

        float scroll = settingsScrollSpring.value;
        c.save();
        tmpPath.reset();
        tmpPath.addRoundRect(settingsPanelRect, prune, prune, Path.Direction.CW);
        c.clipPath(tmpPath);

        float lineLeft = settingsPanelRect.left + settingsPadX;
        float lineRight = settingsPanelRect.right - settingsPadX;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1f);
        stroke.setColor(theme.platterStroke());
        scaleAlpha(stroke, alpha);
        for (int i = 1; i < settingsRowRects.length; i++) {
            float sy = settingsRowRects[i].top - scroll;
            if (sy >= settingsPanelRect.top && sy <= settingsPanelRect.bottom) {
                c.drawLine(lineLeft, sy, lineRight, sy, stroke);
            }
        }

        float segTextSize = clamp(settingsDarkRect.height() * 0.40f, 13f, 22f);

        // Row 0: appearance mode.
        drawSettingsRowLabel(c, 0, "外观", alpha, scroll);
        shiftRect(settingsShiftA, settingsAutoRect, -scroll);
        shiftRect(settingsShiftB, settingsDarkRect, -scroll);
        shiftRect(settingsShiftC, settingsLightRect, -scroll);
        drawTriSegmentedControl(c, settingsShiftA, settingsShiftB, settingsShiftC,
                "自动", "深色", "浅色", theme.getAppearanceMode(),
                segTextSize, alpha);

        // Row 1: iOS 27 wallpapers.
        RectF wallRow = settingsRowRects[1];
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(settingsLabelSize);
        medium.setColor(theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("墙纸", wallRow.left,
                wallRow.top - scroll + settingsPadY * 0.5f + settingsLabelSize, medium);
        for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
            RectF sr = swatchSquareRect[i];
            float sl = sr.left;
            float st = sr.top - scroll;
            float sw = sr.width();
            if (st + sw < settingsPanelRect.top || st > settingsPanelRect.bottom) {
                continue;
            }
            float srad = sw * 0.25f;
            c.save();
            tmpPath.reset();
            tmpPath.addRoundRect(sl, st, sl + sw, st + sw,
                    srad, srad, Path.Direction.CW);
            c.clipPath(tmpPath);
            Bitmap swb = swatchBitmaps[i];
            if (swb != null && !swb.isRecycled()) {
                tmpRect.set(sl, st, sl + sw, st + sw);
                bitmapPaint.setAlpha(alpha);
                c.drawBitmap(swb, null, tmpRect, bitmapPaint);
                bitmapPaint.setAlpha(255);
            } else {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(0xFF5E5CE6);
                scaleAlpha(fill, alpha);
                c.drawRect(sl, st, sl + sw, st + sw, fill);
            }
            c.restore();
            if (theme.getWallpaperIndex() == i) {
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(Math.max(2.5f, sw * 0.045f));
                stroke.setColor(theme.accentBlue());
                scaleAlpha(stroke, alpha);
                c.drawRoundRect(sl, st, sl + sw, st + sw, srad, srad, stroke);
            }
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(settingsSmallSize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText(WALLPAPER_LABELS[i], sl + sw * 0.5f,
                    swatchLabelY - scroll, medium);
        }

        // Row 2: iOS 27 icon style (默认 / 深色 / 透明).
        drawSettingsRowLabel(c, 2, "图标风格", alpha, scroll);
        shiftRect(settingsShiftA, settingsIconDefaultRect, -scroll);
        shiftRect(settingsShiftB, settingsIconDarkRect, -scroll);
        shiftRect(settingsShiftC, settingsIconClearRect, -scroll);
        drawTriSegmentedControl(c, settingsShiftA, settingsShiftB, settingsShiftC,
                "默认", "深色", "透明", theme.getIconStyle(),
                segTextSize, alpha);

        // Row 3: driver / dock side.
        drawSettingsRowLabel(c, 3, "驾驶位（Dock 位置）", alpha, scroll);
        shiftRect(settingsShiftA, settingsDockLeftRect, -scroll);
        shiftRect(settingsShiftB, settingsDockRightRect, -scroll);
        drawSegmentedControl(c, settingsShiftA, settingsShiftB,
                "左侧", "右侧", theme.isDockOnRight(),
                segTextSize, alpha);

        // Row 4: show album art.
        drawSettingsToggleRow(c, 4, "在“播放中”显示专辑插图",
                theme.isShowAlbumArt(), alpha, scroll);

        // Row 5: show synced lyrics.
        drawSettingsToggleRow(c, 5, "在“播放中”显示同步歌词",
                theme.isShowLyrics(), alpha, scroll);

        // Row 6: message banners.
        drawSettingsToggleRow(c, 6, "微信 / QQ / 短信横幅提醒",
                theme.isMessageBannersEnabled(), alpha, scroll);

        // Row 7: auto announce incoming messages via TTS.
        drawSettingsToggleRow(c, 7, "自动语音播报新消息",
                theme.isAutoAnnounceMessages(), alpha, scroll);

        // Row 8: driving focus.
        drawSettingsToggleRow(c, 8, "驾驶专注模式",
                theme.isDrivingFocus(), alpha, scroll);

        // Row 9: text size (默认 / 110% / 120% / 135%).
        drawSettingsRowLabel(c, 9, "文字大小", alpha, scroll);
        shiftRect(settingsShiftA, settingsTextScaleRect[0], -scroll);
        shiftRect(settingsShiftB, settingsTextScaleRect[1], -scroll);
        shiftRect(settingsShiftC, settingsTextScaleRect[2], -scroll);
        shiftRect(settingsShiftD, settingsTextScaleRect[3], -scroll);
        drawFourSegmentedControl(c, settingsShiftA, settingsShiftB,
                settingsShiftC, settingsShiftD, theme.getTextScaleIndex(),
                segTextSize, alpha);

        // Row 10: bold text.
        drawSettingsToggleRow(c, 10, "粗体文本",
                theme.isBoldText(), alpha, scroll);

        // Row 11: iOS 27 widgets page toggle.
        drawSettingsToggleRow(c, 11, "显示小组件",
                theme.isShowWidgetsPage(), alpha, scroll);

        // Row 12: custom car apps manager entry.
        drawSettingsRowLabel(c, 12, "车机应用管理", alpha, scroll);
        RectF appsRow = settingsRowRects[12];
        float appsSummarySize = clamp(settingsLabelSize * 0.86f, 14f, 24f);
        medium.setTextAlign(Paint.Align.RIGHT);
        medium.setTextSize(appsSummarySize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        c.drawText(settingsAppsSummary, appsRow.right,
                appsRow.top - scroll + appsRow.height() * 0.5f
                        + appsSummarySize * 0.35f, medium);

        // Footer below row 10.
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(settingsFooterSize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        c.drawText(settingsFooter, settingsPanelRect.centerX(),
                settingsFooterY - scroll, medium);
        c.restore();

        // Slim scroll indicator when the list overflows.
        if (settingsMaxScroll > 0f) {
            float trackH = Math.max(10f, settingsPanelRect.height() - 20f);
            float ratio = settingsPanelRect.height()
                    / (settingsPanelRect.height() + settingsMaxScroll);
            float barH = Math.max(28f, trackH * ratio);
            float frac = clamp(settingsScrollSpring.value / settingsMaxScroll, 0f, 1f);
            float barTop = settingsPanelRect.top + 10f + (trackH - barH) * frac;
            tmpRect.set(settingsPanelRect.right - 6f, barTop,
                    settingsPanelRect.right - 2.5f, barTop + barH);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(theme.isDarkMode() ? 0x55FFFFFF : 0x55000000);
            scaleAlpha(fill, alpha);
            c.drawRoundRect(tmpRect, 1.75f, 1.75f, fill);
        }
    }

    private static void shiftRect(RectF dst, RectF src, float dy) {
        dst.set(src.left, src.top + dy, src.right, src.bottom + dy);
    }

    private void drawSettingsRowLabel(Canvas c, int row, String label,
                                      int alpha, float scroll) {
        RectF r = settingsRowRects[row];
        float baseline = r.top - scroll + r.height() * 0.5f
                + settingsLabelSize * 0.35f;
        medium.setTextAlign(Paint.Align.LEFT);
        medium.setTextSize(settingsLabelSize);
        medium.setColor(theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(label, r.left, baseline, medium);
    }

    private void drawSettingsToggleRow(Canvas c, int row, String label,
                                       boolean on, int alpha, float scroll) {
        drawSettingsRowLabel(c, row, label, alpha, scroll);
        shiftRect(settingsShiftA, settingsSwitchRect[row], -scroll);
        drawSettingsSwitch(c, settingsShiftA, on, alpha);
    }

    private void drawSettingsSwitch(Canvas c, RectF r, boolean on, int alpha) {
        if (r == null || r.width() <= 0f || r.height() <= 0f) return;
        float rad = r.height() * 0.5f;
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(on ? 0xFF34C759
                : (theme.isDarkMode() ? 0xFF3A3A3C : 0xFFE5E5EA));
        scaleAlpha(fill, alpha);
        c.drawRoundRect(r, rad, rad, fill);
        float knobR = r.height() * 0.5f - Math.max(2f, r.height() * 0.07f);
        float knobCx = on ? r.right - rad : r.left + rad;
        fill.setColor(0xFFFFFFFF);
        scaleAlpha(fill, alpha);
        c.drawCircle(knobCx, r.centerY(), knobR, fill);
    }

    private void drawFourSegmentedControl(Canvas c, RectF r0, RectF r1,
                                          RectF r2, RectF r3, int activeIndex,
                                          float textSize, int alpha) {
        float left = r0.left;
        float right = r3.right;
        float top = r0.top;
        float bottom = r0.bottom;
        float rad = (bottom - top) * 0.5f;
        float textBase = (top + bottom) * 0.5f + textSize * 0.35f;

        tmpRect.set(left, top, right, bottom);
        drawLiquidGlass(c, tmpRect, rad, false, contentLeft, alpha,
                theme.glassPillBg());

        RectF active = activeIndex == 0 ? r0
                : (activeIndex == 1 ? r1 : (activeIndex == 2 ? r2 : r3));
        drawLiquidGlass(c, active, rad * 0.82f, true, contentLeft, alpha,
                (theme.accentBlue() & 0x00FFFFFF) | 0xC8000000);

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(textSize);
        medium.setColor(activeIndex == 0 ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("默认", r0.centerX(), textBase, medium);
        medium.setColor(activeIndex == 1 ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("110%", r1.centerX(), textBase, medium);
        medium.setColor(activeIndex == 2 ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("120%", r2.centerX(), textBase, medium);
        medium.setColor(activeIndex == 3 ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("135%", r3.centerX(), textBase, medium);
    }

    private void drawSettingsAppsPage(Canvas c, int alpha) {
        drawBackPill(c, alpha, "< 返回设置");

        bold.setTextAlign(Paint.Align.LEFT);
        bold.setTextSize(overlayBackTextSize * 1.15f);
        bold.setColor(theme.primaryText());
        scaleAlpha(bold, alpha);
        c.drawText("车机应用管理", overlayBackRect.right + pagePad,
                overlayBackRect.centerY() + overlayBackTextSize * 0.42f, bold);

        float summarySize = clamp(overlayBackTextSize * 0.82f, 12f, 20f);
        medium.setTextAlign(Paint.Align.RIGHT);
        medium.setTextSize(summarySize);
        medium.setColor(theme.secondaryText());
        scaleAlpha(medium, alpha);
        float summaryRight = managerResetRect.left - pagePad * 0.45f;
        if (summaryRight > overlayBackRect.right + pagePad + bold.measureText("车机应用管理")) {
            c.drawText(settingsAppsSummary, summaryRight,
                    overlayBackRect.centerY() + summarySize * 0.35f, medium);
        }

        float resetRad = managerResetRect.height() * 0.5f;
        drawLiquidGlass(c, managerResetRect, resetRad, true, contentLeft, alpha,
                theme.glassPillBg());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.2f);
        stroke.setColor(theme.accentBlue());
        scaleAlpha(stroke, alpha);
        c.drawRoundRect(managerResetRect, resetRad, resetRad, stroke);
        if (isHitPressed(HIT_SETTINGS_APPS_RESET, 0)) {
            drawPressHighlight(c, managerResetRect, resetRad, 1f, alpha);
        }
        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(clamp(managerResetRect.height() * 0.42f, 12f, 18f));
        medium.setColor(theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText("恢复默认", managerResetRect.centerX(),
                managerResetRect.centerY() + medium.getTextSize() * 0.35f, medium);

        float prune = radiusCard;
        drawLiquidGlass(c, settingsPanelRect, prune, false, contentLeft, alpha);

        if (!managerAppsLoaded) {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(settingsLabelSize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText("正在加载应用列表…", settingsPanelRect.centerX(),
                    settingsPanelRect.centerY(), medium);
            return;
        }
        if (managerApps.isEmpty()) {
            medium.setTextAlign(Paint.Align.CENTER);
            medium.setTextSize(settingsLabelSize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText("暂无可添加的已安装应用", settingsPanelRect.centerX(),
                    settingsPanelRect.centerY(), medium);
            return;
        }

        c.save();
        c.clipRect(managerListLeft, managerListTop,
                managerListRight, managerListBottom);
        float scroll = listScrollSpring.value;
        float rowH = Math.max(1f, managerRowH);
        int first = Math.max(0, (int) (scroll / rowH));
        int last = Math.min(managerApps.size(),
                (int) ((scroll + managerListH) / rowH) + 2);
        for (int i = first; i < last; i++) {
            float rowTop = managerListTop + i * rowH - scroll;
            float rowBottom = rowTop + rowH;
            float cy = rowTop + rowH * 0.5f;
            float iconLeft = managerListLeft + managerRowPad;
            float iconTop = cy - managerIconSize * 0.5f;
            Bitmap bmp = i < managerIcons.length ? managerIcons[i] : null;
            if (bmp != null && !bmp.isRecycled()) {
                tmpRect.set(iconLeft, iconTop,
                        iconLeft + managerIconSize, iconTop + managerIconSize);
                bitmapPaint.setAlpha(alpha);
                c.drawBitmap(bmp, null, tmpRect, bitmapPaint);
                bitmapPaint.setAlpha(255);
            } else {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(0xFF3A3A3C);
                scaleAlpha(fill, alpha);
                tmpRect.set(iconLeft, iconTop,
                        iconLeft + managerIconSize, iconTop + managerIconSize);
                float ir = managerIconSize * 0.25f;
                c.drawRoundRect(tmpRect, ir, ir, fill);
            }

            CarPlayCustomApps.AppEntry entry = managerApps.get(i);
            String title = i < managerTitle.length && managerTitle[i] != null
                    ? managerTitle[i] : entry.label;
            String sub = i < managerSub.length && managerSub[i] != null
                    ? managerSub[i] : entry.pkg;
            bold.setTextAlign(Paint.Align.LEFT);
            bold.setTextSize(managerTitleSize);
            bold.setColor(theme.primaryText());
            scaleAlpha(bold, alpha);
            c.drawText(title, managerTextX, cy - managerSubSize * 0.12f, bold);
            medium.setTextAlign(Paint.Align.LEFT);
            medium.setTextSize(managerSubSize);
            medium.setColor(theme.secondaryText());
            scaleAlpha(medium, alpha);
            c.drawText(sub, managerTextX, cy + managerSubSize * 1.05f, medium);

            boolean on = i < managerEnabled.length
                    ? managerEnabled[i] : entry.enabled;
            if (entry.enabled) {
                float orderR = managerOrderBtnSize * 0.5f;
                drawManagerOrderButton(c, managerOrderUpRight - orderR, cy,
                        orderR, true, HIT_SETTINGS_APP_UP, i, alpha);
                drawManagerOrderButton(c, managerOrderDownRight - orderR, cy,
                        orderR, false, HIT_SETTINGS_APP_DOWN, i, alpha);
            }
            float swLeft = managerSwitchRight - managerSwitchW;
            float swTop = cy - managerSwitchH * 0.5f;
            tmpRect.set(swLeft, swTop,
                    managerSwitchRight, swTop + managerSwitchH);
            if (!entry.canHide) {
                float srad = managerSwitchH * 0.5f;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(theme.isDarkMode() ? 0x2EFFFFFF : 0x18000000);
                scaleAlpha(fill, alpha);
                c.drawRoundRect(tmpRect, srad, srad, fill);
                medium.setTextAlign(Paint.Align.CENTER);
                medium.setTextSize(clamp(managerSwitchH * 0.62f, 10f, 15f));
                medium.setColor(theme.secondaryText());
                scaleAlpha(medium, alpha);
                c.drawText("常驻", tmpRect.centerX(),
                        cy + medium.getTextSize() * 0.35f, medium);
            } else {
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(on ? 0xFF34C759
                        : (theme.isDarkMode() ? 0xFF3A3A3C : 0xFFD1D1D6));
                scaleAlpha(fill, alpha);
                float srad = managerSwitchH * 0.5f;
                c.drawRoundRect(tmpRect, srad, srad, fill);
                float knobR = managerSwitchH * 0.5f - Math.max(2f, managerIconSize * 0.035f);
                float knobCx = on ? managerSwitchRight - srad : swLeft + srad;
                fill.setColor(0xFFFFFFFF);
                scaleAlpha(fill, alpha);
                c.drawCircle(knobCx, cy, knobR, fill);
            }

            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1f);
            stroke.setColor(theme.platterStroke());
            scaleAlpha(stroke, alpha);
            c.drawLine(managerTextX, rowBottom,
                    managerListRight - managerRowPad, rowBottom, stroke);
        }
        c.restore();
    }

    private void drawManagerOrderButton(Canvas c, float cx, float cy, float r,
                                        boolean up, int hitCat, int rowIdx,
                                        int alpha) {
        if (r <= 0f) return;
        drawGlassCircle(c, cx, cy, r, theme.glassPillBg(), true,
                contentLeft, alpha);
        if (isHitPressed(hitCat, rowIdx)) {
            drawPressCircleHighlight(c, cx, cy, r, 1f, alpha);
        }
        float g = r * 0.43f;
        tmpPath.reset();
        if (up) {
            tmpPath.moveTo(cx, cy - g * 0.95f);
            tmpPath.lineTo(cx - g * 0.95f, cy + g * 0.58f);
            tmpPath.lineTo(cx + g * 0.95f, cy + g * 0.58f);
        } else {
            tmpPath.moveTo(cx - g * 0.95f, cy - g * 0.58f);
            tmpPath.lineTo(cx + g * 0.95f, cy - g * 0.58f);
            tmpPath.lineTo(cx, cy + g * 0.95f);
        }
        tmpPath.close();
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(theme.primaryText());
        scaleAlpha(fill, alpha);
        c.drawPath(tmpPath, fill);
        fill.setAlpha(255);
    }

    private void drawTriSegmentedControl(Canvas c, RectF first, RectF second,
                                         RectF third, String firstText,
                                         String secondText, String thirdText,
                                         int activeMode, float textSize, int alpha) {
        float left = first.left;
        float right = third.right;
        float top = first.top;
        float bottom = first.bottom;
        float rad = (bottom - top) * 0.5f;
        float textBase = (top + bottom) * 0.5f + textSize * 0.35f;

        tmpRect.set(left, top, right, bottom);
        drawLiquidGlass(c, tmpRect, rad, false, contentLeft, alpha,
                theme.glassPillBg());

        RectF active = activeMode == CarPlayTheme.APPEARANCE_AUTO ? first
                : (activeMode == CarPlayTheme.APPEARANCE_DARK ? second : third);
        drawLiquidGlass(c, active, rad * 0.82f, true, contentLeft, alpha,
                (theme.accentBlue() & 0x00FFFFFF) | 0xC8000000);

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(textSize);
        medium.setColor(activeMode == CarPlayTheme.APPEARANCE_AUTO
                ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(firstText, first.centerX(), textBase, medium);
        medium.setColor(activeMode == CarPlayTheme.APPEARANCE_DARK
                ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(secondText, second.centerX(), textBase, medium);
        medium.setColor(activeMode == CarPlayTheme.APPEARANCE_LIGHT
                ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(thirdText, third.centerX(), textBase, medium);
    }

    private void drawSegmentedControl(Canvas c, RectF leftHalf, RectF rightHalf,
                                      String leftText, String rightText,
                                      boolean rightActive, float textSize, int alpha) {
        float left = leftHalf.left;
        float right = rightHalf.right;
        float top = leftHalf.top;
        float bottom = leftHalf.bottom;
        float rad = (bottom - top) * 0.5f;
        float textBase = (top + bottom) * 0.5f + textSize * 0.35f;

        tmpRect.set(left, top, right, bottom);
        drawLiquidGlass(c, tmpRect, rad, false, contentLeft, alpha,
                theme.glassPillBg());

        RectF active = rightActive ? rightHalf : leftHalf;
        drawLiquidGlass(c, active, rad * 0.82f, true, contentLeft, alpha,
                (theme.accentBlue() & 0x00FFFFFF) | 0xC8000000);

        medium.setTextAlign(Paint.Align.CENTER);
        medium.setTextSize(textSize);
        medium.setColor(rightActive ? theme.primaryText() : 0xFFFFFFFF);
        scaleAlpha(medium, alpha);
        c.drawText(leftText, leftHalf.centerX(), textBase, medium);
        medium.setColor(rightActive ? 0xFFFFFFFF : theme.primaryText());
        scaleAlpha(medium, alpha);
        c.drawText(rightText, rightHalf.centerX(), textBase, medium);
    }

    // ---------------------------------------------------------------------
    // Hardware keys / steering wheel / rotary focus ring
    // ---------------------------------------------------------------------

    private void activateSiri() {
        siriActive = true;
        siriSpring.target = 1f;
        uiHandler.removeCallbacks(siriAutoDismissRunnable);
        uiHandler.postDelayed(siriAutoDismissRunnable, 6000L);
        runRootCommand("am start --user 0 -a android.intent.action.VOICE_COMMAND");
        ensureFrame();
        invalidate();
    }

    private static boolean isShortVideoPackage(String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        for (int i = 0; i < SHORT_VIDEO_PKGS.length; i++) {
            if (SHORT_VIDEO_PKGS[i].equals(pkg)) return true;
        }
        return pkg.startsWith("com.ss.android.ugc.aweme")
                || pkg.startsWith("com.ss.android.yumme")
                || pkg.startsWith("com.gifshow.kuaishou")
                || pkg.startsWith("com.kuaishou.nebula")
                || pkg.startsWith("com.smile.gifmaker");
    }

    /**
     * OCar+ CarKeyEventHandler parity: steering-wheel media next/prev swipes
     * the short-video feed (Douyin / Kuaishou) instead of skipping tracks.
     */
    private boolean handleShortVideoMediaKey(boolean next) {
        if (activeOverlay != OVERLAY_EMBEDDED_APP) return false;
        if (!isShortVideoPackage(lastEmbeddedPkg)) return false;
        int appDid = SurfaceProvider.getAppDisplayId();
        if (appDid <= 0) {
            Log.i(TAG, "short-video media key ignored: appDisplayId invalid");
            return true;
        }
        int appW = SurfaceProvider.getAppWidth();
        int appH = SurfaceProvider.getAppHeight();
        if (appW <= 0 || appH <= 0) {
            int pad = Math.round(clamp(dockW * 0.08f, 6f, 11f));
            appW = Math.max(1, Math.round(contentW) - pad - Math.round(pad * 0.5f));
            appH = Math.max(1, layoutH - pad * 2);
        }
        int cx = appW / 2;
        int yTop = appH * 25 / 100;
        int yBottom = appH * 75 / 100;
        String cmd = next
                ? "input -d " + appDid + " swipe " + cx + " " + yBottom
                        + " " + cx + " " + yTop + " 180"
                : "input -d " + appDid + " swipe " + cx + " " + yTop
                        + " " + cx + " " + yBottom + " 180";
        Log.i(TAG, "short-video media key " + (next ? "next" : "prev")
                + " swipe pkg=" + lastEmbeddedPkg + " cmd=" + cmd);
        runRootCommand(cmd);
        return true;
    }

    private void sendMediaKey(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (mediaBrowser != null) mediaBrowser.playPause();
            else sysState.sendMediaPlayPause();
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
            if (mediaBrowser != null) mediaBrowser.skipNext();
            else sysState.sendMediaNext();
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (mediaBrowser != null) mediaBrowser.skipPrev();
            else sysState.sendMediaPrev();
        }
        invalidate();
        ensureFrame();
    }

    public boolean handleHardwareKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (handleShortVideoMediaKey(true)) return true;
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (handleShortVideoMediaKey(false)) return true;
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                return true;
            case KeyEvent.KEYCODE_VOICE_ASSIST:
            case KeyEvent.KEYCODE_ASSIST:
            case KeyEvent.KEYCODE_SEARCH:
                activateSiri();
                return true;
            case KeyEvent.KEYCODE_CALL:
                if (callState == CarPlayPhoneManager.CALL_STATE_RINGING) {
                    performCallAction(true);
                } else {
                    openOverlay(OVERLAY_PHONE,
                            contentLeft + contentW * 0.5f, contentH * 0.5f);
                }
                return true;
            case KeyEvent.KEYCODE_ENDCALL:
                if (callState > 0) {
                    performCallAction(false);
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
                if (siriActive) {
                    dismissSiri();
                } else if (activeOverlay == OVERLAY_EMBEDDED_APP) {
                    onDockBackClick();
                } else if (activeOverlay == OVERLAY_SETTINGS
                        && settingsSubPage == 1) {
                    settingsSubPage = 0;
                    focusTarget = HIT_NONE;
                    managerDragging = false;
                    managerCanScroll = false;
                    settingsDragging = false;
                    settingsCanScroll = false;
                    listScrollSpring.snap(0f);
                    invalidate();
                    ensureFrame();
                } else if (activeOverlay != OVERLAY_NONE) {
                    closeOverlay();
                } else if (Math.round(pageSpring.target) != dashPageIndex()) {
                    animateToPage(dashPageIndex());
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_TAB:
                stepFocus(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_UP:
                stepFocus(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (focusModeActive && focusTarget != HIT_NONE) {
                    performClick(decodeCategory(focusTarget),
                            decodeIndex(focusTarget));
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    private void buildFocusTargets(List<Integer> out) {
        out.clear();
        if (activeOverlay == OVERLAY_NONE) {
            int page = Math.max(0, Math.min(pageCount - 1,
                    Math.round(pageSpring.target)));
            if (isWidgetsPage(page)) {
                out.add(pack(HIT_WIDGET_SCHEDULE, 0));
                out.add(pack(HIT_WIDGET_PLAY, 0));
                out.add(pack(HIT_WIDGET_NEXT, 0));
                out.add(pack(HIT_WIDGET_MEDIA, 0));
            } else if (isDashboardPage(page)) {
                out.add(pack(HIT_MAP, 0));
                out.add(pack(HIT_CALENDAR, 0));
                if (activeLiveActivity() != null) {
                    out.add(pack(HIT_STACK_TOGGLE, 0));
                }
                out.add(pack(HIT_APPEARANCE, 0));
                out.add(pack(HIT_MEDIA, 0));
                out.add(pack(HIT_MEDIA, 1));
                out.add(pack(HIT_MEDIA, 2));
                out.add(pack(HIT_NOW_CARD, 0));
            } else {
                int start = (page - firstGridPageIndex()) * 8;
                int end = Math.min(gridEntries.size(), start + 8);
                for (int i = start; i < end; i++) {
                    out.add(pack(HIT_GRID, i));
                }
            }
            out.add(pack(HIT_DOCK, 0));
            out.add(pack(HIT_DOCK, 1));
            out.add(pack(HIT_DOCK, 2));
            out.add(pack(HIT_HOME, 0));
            return;
        }
        if (activeOverlay == OVERLAY_SETTINGS) {
            out.add(pack(HIT_OVERLAY_BACK, 0));
            if (settingsSubPage == 1) {
                for (int i = 0; i < managerApps.size(); i++) {
                    out.add(pack(HIT_SETTINGS_APP_ROW, i));
                }
                return;
            }
            out.add(pack(HIT_SET_AUTO, 0));
            out.add(pack(HIT_SET_DARK, 0));
            out.add(pack(HIT_SET_LIGHT, 0));
            for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
                out.add(pack(HIT_SWATCH, i));
            }
            out.add(pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_DEFAULT));
            out.add(pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_DARK));
            out.add(pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_CLEAR));
            out.add(pack(HIT_DOCK_LEFT, 0));
            out.add(pack(HIT_DOCK_RIGHT, 0));
            for (int i = 0; i < SETTINGS_TOGGLE_ROWS.length; i++) {
                out.add(pack(HIT_SET_TOGGLE, SETTINGS_TOGGLE_ROWS[i]));
            }
            for (int i = 0; i < 4; i++) {
                out.add(pack(HIT_SET_TEXTSCALE, i));
            }
            out.add(pack(HIT_SETTINGS_APPS, 0));
            return;
        }
        if (activeOverlay == OVERLAY_NOW_PLAYING) {
            out.add(pack(HIT_OVERLAY_BACK, 0));
            out.add(pack(HIT_OVERLAY_QUEUE, 0));
            out.add(pack(HIT_OVERLAY_MEDIA, 0));
            out.add(pack(HIT_OVERLAY_MEDIA, 1));
            out.add(pack(HIT_OVERLAY_MEDIA, 2));
            out.add(pack(HIT_OVERLAY_FAV, 0));
            return;
        }
        if (activeOverlay == OVERLAY_PHONE) {
            out.add(pack(HIT_OVERLAY_BACK, 0));
            out.add(pack(HIT_PHONE_TAB0, 0));
            out.add(pack(HIT_PHONE_TAB1, 0));
            out.add(pack(HIT_PHONE_TAB2, 0));
            return;
        }
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            out.add(pack(HIT_DOCK_BACK, 0));
            out.add(pack(HIT_HOME, 0));
            out.add(pack(HIT_DOCK, 0));
            out.add(pack(HIT_DOCK, 1));
            out.add(pack(HIT_DOCK, 2));
            return;
        }
        if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
            out.add(pack(HIT_OVERLAY_BACK, 0));
            out.add(pack(HIT_BROWSE_NOW, 0));
            for (int i = 0; i < browseRowCount; i++) {
                out.add(pack(HIT_BROWSE_ROW, i));
            }
        }
    }

    private void stepFocus(int direction) {
        if (direction == 0) return;
        ArrayList<Integer> targets = new ArrayList<>();
        buildFocusTargets(targets);
        if (targets.isEmpty()) {
            focusTarget = HIT_NONE;
            focusModeActive = false;
            invalidate();
            return;
        }
        int page = Math.max(0, Math.min(pageCount - 1,
                Math.round(pageSpring.target)));
        if (activeOverlay == OVERLAY_NONE && page >= firstGridPageIndex()) {
            int start = (page - firstGridPageIndex()) * 8;
            int end = Math.min(gridEntries.size(), start + 8);
            int cat = decodeCategory(focusTarget);
            int idx = decodeIndex(focusTarget);
            if (cat == HIT_GRID && idx >= start && idx < end) {
                if (direction > 0 && idx == end - 1 && page < pageCount - 1) {
                    animateToPage(page + 1);
                    focusTarget = pack(HIT_GRID, end);
                    focusModeActive = true;
                    invalidate();
                    return;
                }
                if (direction < 0 && idx == start) {
                    if (page > firstGridPageIndex()) {
                        animateToPage(page - 1);
                        int prevStart = (page - 1 - firstGridPageIndex()) * 8;
                        int prevEnd = Math.min(gridEntries.size(), prevStart + 8);
                        focusTarget = pack(HIT_GRID, prevEnd - 1);
                        focusModeActive = true;
                        invalidate();
                        return;
                    } else {
                        animateToPage(dashPageIndex());
                        focusTarget = pack(HIT_MAP, 0);
                        focusModeActive = true;
                        invalidate();
                        return;
                    }
                }
            }
        }
        int index = -1;
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i).intValue() == focusTarget) {
                index = i;
                break;
            }
        }
        int next;
        if (index < 0) {
            next = direction > 0 ? 0 : targets.size() - 1;
        } else {
            next = (index + direction) % targets.size();
            if (next < 0) next += targets.size();
        }
        focusTarget = targets.get(next).intValue();
        focusModeActive = true;
        invalidate();
    }

    private boolean resolveFocusRect(int packed, RectF out) {
        int cat = decodeCategory(packed);
        int idx = decodeIndex(packed);
        switch (cat) {
            case HIT_MAP:
                out.set(mapRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_CALENDAR:
                out.set(calendarCardRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_STACK_TOGGLE:
                if (activeLiveActivity() == null) return false;
                out.set(stackToggleRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_APPEARANCE:
                out.set(appearancePillRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_MEDIA:
                if (idx == 0) out.set(mediaPrevRect);
                else if (idx == 1) out.set(mediaPlayRect);
                else if (idx == 2) out.set(mediaNextRect);
                else return false;
                out.offset(contentLeft, 0f);
                return true;
            case HIT_NOW_CARD:
                out.set(nowCardRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_WIDGET_SCHEDULE:
                out.set(widgetRightTopRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_WIDGET_MEDIA:
                out.set(widgetRightBottomRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_WIDGET_PLAY:
                out.set(widgetPlayRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_WIDGET_NEXT:
                out.set(widgetNextRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_DOCK:
                if (idx < 0 || idx >= 3) return false;
                out.set(slotPillRect[idx]);
                return true;
            case HIT_HOME:
                out.set(homeButtonRect);
                return true;
            case HIT_DOCK_BACK:
                out.set(dockBackRect);
                return true;
            case HIT_GRID:
                if (idx < 0 || idx >= gridCellRect.length) return false;
                out.set(gridCellRect[idx]);
                int gridPage = firstGridPageIndex() + idx / 8;
                out.offset(contentLeft + (gridPage - pageSpring.value) * contentW, 0f);
                return true;
            case HIT_OVERLAY_BACK:
                out.set(overlayBackRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_OVERLAY_MEDIA:
                if (idx == 0) out.set(overlayPrevRect);
                else if (idx == 1) out.set(overlayPlayRect);
                else if (idx == 2) out.set(overlayNextRect);
                else return false;
                out.offset(contentLeft, 0f);
                return true;
            case HIT_OVERLAY_QUEUE:
                out.set(overlayQueueBtnRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_OVERLAY_FAV:
                out.set(overlayFavBtnRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_AUTO:
                out.set(settingsAutoRect);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_DARK:
                out.set(settingsDarkRect);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_LIGHT:
                out.set(settingsLightRect);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_ICON:
                if (idx == CarPlayTheme.ICON_STYLE_DEFAULT) out.set(settingsIconDefaultRect);
                else if (idx == CarPlayTheme.ICON_STYLE_DARK) out.set(settingsIconDarkRect);
                else if (idx == CarPlayTheme.ICON_STYLE_CLEAR) out.set(settingsIconClearRect);
                else return false;
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_TOGGLE:
                if (idx < 0 || idx >= settingsSwitchRect.length
                        || settingsSwitchRect[idx].width() <= 0f) return false;
                out.set(settingsSwitchRect[idx]);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SET_TEXTSCALE:
                if (idx < 0 || idx >= settingsTextScaleRect.length) return false;
                out.set(settingsTextScaleRect[idx]);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SWATCH:
                if (idx < 0 || idx >= CarPlayTheme.WALLPAPER_COUNT) return false;
                out.set(swatchSquareRect[idx]);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_DOCK_LEFT:
                out.set(settingsDockLeftRect);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_DOCK_RIGHT:
                out.set(settingsDockRightRect);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SETTINGS_APPS:
                out.set(settingsRowRects[12]);
                out.offset(0f, -settingsScrollSpring.value);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_SETTINGS_APP_ROW:
                if (idx < 0 || idx >= managerApps.size()) return false;
                float rowH = Math.max(1f, managerRowH);
                float top = managerListTop + idx * rowH - listScrollSpring.value;
                float bottom = top + rowH;
                if (bottom <= managerListTop || top >= managerListBottom) return false;
                out.set(managerListLeft, Math.max(top, managerListTop),
                        managerListRight, Math.min(bottom, managerListBottom));
                out.offset(contentLeft, 0f);
                return true;
            case HIT_PHONE_TAB0:
                out.set(phoneTab0Rect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_PHONE_TAB1:
                out.set(phoneTab1Rect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_PHONE_TAB2:
                out.set(phoneTab2Rect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_BROWSE_NOW:
                out.set(browseNowRect);
                out.offset(contentLeft, 0f);
                return true;
            case HIT_BROWSE_ROW:
                if (idx < 0 || idx >= browseRowCount) return false;
                float browH = Math.max(1f, browseRowH);
                float btop = browseListTop + idx * browH - listScrollSpring.value;
                float bbottom = btop + browH;
                if (bbottom <= browseListTop || btop >= browseListBottom) return false;
                out.set(browseListLeft, Math.max(btop, browseListTop),
                        browseListRight, Math.min(bbottom, browseListBottom));
                out.offset(contentLeft, 0f);
                return true;
            default:
                return false;
        }
    }

    private float focusCornerRadius(int packed, RectF r) {
        int cat = decodeCategory(packed);
        switch (cat) {
            case HIT_MAP:
            case HIT_CALENDAR:
            case HIT_NOW_CARD:
            case HIT_WIDGET_SCHEDULE:
            case HIT_WIDGET_MEDIA:
                return radiusCard;
            case HIT_WIDGET_PLAY:
            case HIT_WIDGET_NEXT:
                return r.width() * 0.5f;
            case HIT_APPEARANCE:
            case HIT_STACK_TOGGLE:
            case HIT_OVERLAY_BACK:
            case HIT_PHONE_TAB0:
            case HIT_PHONE_TAB1:
            case HIT_PHONE_TAB2:
            case HIT_SET_AUTO:
            case HIT_SET_DARK:
            case HIT_SET_LIGHT:
            case HIT_SET_ICON:
            case HIT_SET_TOGGLE:
            case HIT_SET_TEXTSCALE:
            case HIT_DOCK_LEFT:
            case HIT_DOCK_RIGHT:
            case HIT_BROWSE_NOW:
                return r.height() * 0.5f;
            case HIT_DOCK:
                return r.width() * 0.32f;
            case HIT_SWATCH:
                return r.width() * 0.25f;
            case HIT_GRID:
                return Math.min(r.width(), r.height()) * 0.14f;
            case HIT_SETTINGS_APPS:
                return radiusCard * 0.6f;
            case HIT_MEDIA:
            case HIT_OVERLAY_MEDIA:
            case HIT_OVERLAY_QUEUE:
            case HIT_OVERLAY_FAV:
            case HIT_CALL_MUTE:
            case HIT_HOME:
            case HIT_DOCK_BACK:
                return r.width() * 0.5f;
            default:
                return 12f;
        }
    }

    private void drawFocusRing(Canvas c) {
        if (!focusModeActive || focusTarget == HIT_NONE) return;
        if (!resolveFocusRect(focusTarget, focusDrawRect)) return;
        float radius = focusCornerRadius(focusTarget, focusDrawRect);
        c.save();
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        tmpRect.set(focusDrawRect);
        tmpRect.inset(-3.5f, -3.5f);
        stroke.setStrokeWidth(1.5f);
        stroke.setColor(0xCCFFFFFF);
        c.drawRoundRect(tmpRect, radius + 3.5f, radius + 3.5f, stroke);
        stroke.setStrokeWidth(4.5f);
        stroke.setColor(0xFF0A84FF);
        c.drawRoundRect(focusDrawRect, radius, radius, stroke);
        c.restore();
        stroke.setAlpha(255);
    }

    // ---------------------------------------------------------------------
    // Back handling
    // ---------------------------------------------------------------------

    public boolean handleBackAction() {
        if (siriActive) {
            dismissSiri();
            return true;
        }
        if (activeOverlay == OVERLAY_SETTINGS && settingsSubPage == 1) {
            settingsSubPage = 0;
            focusTarget = HIT_NONE;
            managerDragging = false;
            managerCanScroll = false;
            settingsDragging = false;
            settingsCanScroll = false;
            listScrollSpring.snap(0f);
            invalidate();
            ensureFrame();
            return true;
        }
        if (activeOverlay == OVERLAY_NOW_PLAYING && returnToMusicBrowse) {
            activeOverlay = OVERLAY_MUSIC_BROWSE;
            returnToMusicBrowse = false;
            invalidate();
            ensureFrame();
            return true;
        }
        if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
            if (mediaBrowser != null && mediaBrowser.navigateUp()) {
                listScrollSpring.snap(0f);
                invalidate();
                ensureFrame();
            } else {
                closeOverlay();
            }
            return true;
        }
        if (activeOverlay != OVERLAY_NONE) {
            closeOverlay();
            return true;
        }
        if (Math.round(pageSpring.target) != dashPageIndex()) {
            animateToPage(dashPageIndex());
            return true;
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // Touch handling
    // ---------------------------------------------------------------------

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        float x = e.getX();
        float y = e.getY();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                if (focusModeActive) {
                    focusModeActive = false;
                    invalidate();
                }
                pointerDown = true;
                dragging = false;
                longPressTriggered = false;
                downX = x;
                downY = y;
                if (siriActive) {
                    siriDismissOnUp = true;
                    pressedCategory = HIT_NONE;
                    pressedIndex = -1;
                    if (velocityTracker != null) {
                        velocityTracker.recycle();
                        velocityTracker = null;
                    }
                    invalidate();
                    return true;
                }
                siriDismissOnUp = false;
                seekDragging = false;
                browseDragging = false;
                phoneDragging = false;
                managerDragging = false;
                settingsDragging = false;
                float lxDown = x - contentLeft;
                browseCanScroll = activeOverlay == OVERLAY_MUSIC_BROWSE
                        && zoomSpring.value >= 0.70f
                        && lxDown >= browseListLeft && lxDown <= browseListRight
                        && y >= browseListTop && y <= browseListBottom;
                phoneCanScroll = activeOverlay == OVERLAY_PHONE
                        && phoneTab != 2
                        && zoomSpring.value >= 0.70f
                        && lxDown >= phoneListLeft && lxDown <= phoneListRight
                        && y >= phoneListTop && y <= phoneListBottom;
                managerCanScroll = activeOverlay == OVERLAY_SETTINGS
                        && settingsSubPage == 1
                        && zoomSpring.value >= 0.70f
                        && lxDown >= managerListLeft && lxDown <= managerListRight
                        && y >= managerListTop && y <= managerListBottom;
                settingsCanScroll = activeOverlay == OVERLAY_SETTINGS
                        && settingsSubPage == 0
                        && zoomSpring.value >= 0.70f
                        && lxDown >= settingsPanelRect.left
                        && lxDown <= settingsPanelRect.right
                        && y >= settingsPanelRect.top && y <= settingsPanelRect.bottom;
                int hit = hitTest(x, y);
                pressedCategory = decodeCategory(hit);
                pressedIndex = decodeIndex(hit);
                if (pressedCategory == HIT_NOW_PROGRESS) {
                    seekDragging = true;
                    updateSeekFrac(x);
                }
                pressDownPressed(pressedCategory, pressedIndex);
                if (pressedCategory == HIT_HOME) {
                    uiHandler.removeCallbacks(homeLongPressRunnable);
                    longPressPending = true;
                    uiHandler.postDelayed(homeLongPressRunnable, 500L);
                }
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                }
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(e);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (siriDismissOnUp || siriActive) return true;
                if (velocityTracker != null) velocityTracker.addMovement(e);
                if (seekDragging) {
                    updateSeekFrac(x);
                    invalidate();
                    return true;
                }
                if (longPressPending && pressedCategory == HIT_HOME) {
                    if (!isInHomeHit(x, y)) {
                        cancelHomeLongPress();
                        releasePresses();
                    }
                    return true;
                }
                if (!dragging && !browseDragging && !phoneDragging
                        && !managerDragging && !settingsDragging && pointerDown) {
                    float dx = x - downX;
                    float dy = y - downY;
                    if (settingsCanScroll && activeOverlay == OVERLAY_SETTINGS
                            && settingsSubPage == 0
                            && Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                        settingsDragging = true;
                        settingsDragStartScroll = settingsScrollSpring.value;
                        releasePresses();
                    } else if (phoneCanScroll && activeOverlay == OVERLAY_PHONE
                            && Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                        phoneDragging = true;
                        phoneDragStartScroll = listScrollSpring.value;
                        releasePresses();
                    } else if (managerCanScroll && activeOverlay == OVERLAY_SETTINGS
                            && settingsSubPage == 1
                            && Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                        managerDragging = true;
                        managerDragStartScroll = listScrollSpring.value;
                        releasePresses();
                    } else if (browseCanScroll && activeOverlay == OVERLAY_MUSIC_BROWSE
                            && Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                        browseDragging = true;
                        browseDragStartScroll = listScrollSpring.value;
                        releasePresses();
                    } else if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                        boolean dockStart = isInDockColumn(downX);
                        if (!dockStart && activeOverlay == OVERLAY_NONE) {
                            dragging = true;
                            dragStartPage = pageSpring.value;
                            releasePresses();
                            syncDashboardLiveMap();
                            ensureFrame();
                        } else {
                            releasePresses();
                        }
                    } else if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx)) {
                        releasePresses();
                    }
                }
                if (settingsDragging) {
                    float desired = settingsDragStartScroll - (y - downY);
                    float maxS = settingsMaxScroll;
                    float dim = Math.max(1f, browseOverscrollMax / 0.55f);
                    float val;
                    if (desired < 0f) {
                        val = -SpringPhysics.rubberBand(-desired, dim);
                    } else if (desired > maxS) {
                        val = maxS + SpringPhysics.rubberBand(desired - maxS, dim);
                    } else {
                        val = desired;
                    }
                    settingsScrollSpring.value = val;
                    settingsScrollSpring.target = val;
                    settingsScrollSpring.velocity = 0f;
                    invalidate();
                    return true;
                }
                if (phoneDragging) {
                    float desired = phoneDragStartScroll - (y - downY);
                    float maxS = phoneMaxScroll;
                    float dim = Math.max(1f, browseOverscrollMax / 0.55f);
                    float val;
                    if (desired < 0f) {
                        val = -SpringPhysics.rubberBand(-desired, dim);
                    } else if (desired > maxS) {
                        val = maxS + SpringPhysics.rubberBand(desired - maxS, dim);
                    } else {
                        val = desired;
                    }
                    listScrollSpring.value = val;
                    listScrollSpring.target = val;
                    listScrollSpring.velocity = 0f;
                    invalidate();
                    return true;
                }
                if (managerDragging) {
                    float desired = managerDragStartScroll - (y - downY);
                    float maxS = managerMaxScroll;
                    float dim = Math.max(1f, browseOverscrollMax / 0.55f);
                    float val;
                    if (desired < 0f) {
                        val = -SpringPhysics.rubberBand(-desired, dim);
                    } else if (desired > maxS) {
                        val = maxS + SpringPhysics.rubberBand(desired - maxS, dim);
                    } else {
                        val = desired;
                    }
                    listScrollSpring.value = val;
                    listScrollSpring.target = val;
                    listScrollSpring.velocity = 0f;
                    invalidate();
                    return true;
                }
                if (browseDragging) {
                    float desired = browseDragStartScroll - (y - downY);
                    float maxS = browseMaxScroll;
                    float dim = Math.max(1f, browseOverscrollMax / 0.55f);
                    float val;
                    if (desired < 0f) {
                        val = -SpringPhysics.rubberBand(-desired, dim);
                    } else if (desired > maxS) {
                        val = maxS + SpringPhysics.rubberBand(desired - maxS, dim);
                    } else {
                        val = desired;
                    }
                    listScrollSpring.value = val;
                    listScrollSpring.target = val;
                    listScrollSpring.velocity = 0f;
                    invalidate();
                    return true;
                }
                if (dragging) {
                    float raw = dragStartPage - (x - downX) / Math.max(1f, contentW);
                    float maxPage = Math.max(0, pageCount - 1);
                    if (raw < 0f) {
                        raw = SpringPhysics.rubberBand(raw, 1f);
                    } else if (raw > maxPage) {
                        raw = maxPage + SpringPhysics.rubberBand(raw - maxPage, 1f);
                    }
                    pageSpring.value = raw;
                    pageSpring.velocity = 0f;
                    invalidate();
                    ensureFrame();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                float vx = 0f;
                float vy = 0f;
                if (velocityTracker != null) {
                    velocityTracker.computeCurrentVelocity(1000);
                    vx = velocityTracker.getXVelocity();
                    vy = velocityTracker.getYVelocity();
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                cancelHomeLongPress();
                if (seekDragging) {
                    updateSeekFrac(x);
                    seekDragging = false;
                    long dur = currentMediaDurMs();
                    if (dur > 0L && mediaBrowser != null) {
                        mediaBrowser.seekTo((long) (dur * seekFrac));
                    }
                    pointerDown = false;
                    invalidate();
                    ensureFrame();
                    return true;
                }
                if (settingsDragging) {
                    finishSettingsDrag(vy);
                    settingsDragging = false;
                    settingsCanScroll = false;
                    releasePresses();
                    pointerDown = false;
                    invalidate();
                    ensureFrame();
                    return true;
                }
                if (phoneDragging) {
                    finishPhoneDrag(vy);
                    phoneDragging = false;
                    phoneCanScroll = false;
                    releasePresses();
                    pointerDown = false;
                    invalidate();
                    ensureFrame();
                    return true;
                }
                if (managerDragging) {
                    finishManagerDrag(vy);
                    managerDragging = false;
                    managerCanScroll = false;
                    releasePresses();
                    pointerDown = false;
                    invalidate();
                    ensureFrame();
                    return true;
                }
                if (browseDragging) {
                    finishBrowseDrag(vy);
                    browseDragging = false;
                    releasePresses();
                    pointerDown = false;
                    invalidate();
                    ensureFrame();
                    return true;
                }
                if (siriDismissOnUp) {
                    siriDismissOnUp = false;
                    pointerDown = false;
                    dismissSiri();
                    return true;
                }
                if (longPressTriggered) {
                    longPressTriggered = false;
                    pointerDown = false;
                    return true;
                }
                if (siriActive) {
                    pointerDown = false;
                    dismissSiri();
                    return true;
                }
                if (dragging) {
                    finishPageDrag(vx);
                    dragging = false;
                    releasePresses();
                    syncDashboardLiveMap();
                } else {
                    int hit = hitTest(x, y);
                    int cat = decodeCategory(hit);
                    int idx = decodeIndex(hit);
                    int downCat = pressedCategory;
                    int downIdx = pressedIndex;
                    releasePresses();
                    if (cat != HIT_NONE && cat == downCat && idx == downIdx) {
                        performClick(cat, idx);
                    }
                }
                pointerDown = false;
                invalidate();
                ensureFrame();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                cancelHomeLongPress();
                longPressTriggered = false;
                siriDismissOnUp = false;
                seekDragging = false;
                if (settingsDragging) {
                    settingsDragging = false;
                    settingsCanScroll = false;
                    settingsScrollSpring.target = clamp(settingsScrollSpring.value,
                            0f, settingsMaxScroll);
                    settingsScrollSpring.velocity = 0f;
                }
                if (browseDragging) {
                    browseDragging = false;
                    browseCanScroll = false;
                    listScrollSpring.target = clamp(listScrollSpring.value, 0f, browseMaxScroll);
                    listScrollSpring.velocity = 0f;
                }
                if (phoneDragging) {
                    phoneDragging = false;
                    phoneCanScroll = false;
                    listScrollSpring.target = clamp(listScrollSpring.value, 0f, phoneMaxScroll);
                    listScrollSpring.velocity = 0f;
                }
                if (managerDragging) {
                    managerDragging = false;
                    managerCanScroll = false;
                    listScrollSpring.target = clamp(listScrollSpring.value, 0f, managerMaxScroll);
                    listScrollSpring.velocity = 0f;
                }
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
                if (dragging) {
                    dragging = false;
                    int target = Math.max(0, Math.min(Math.max(0, pageCount - 1),
                            Math.round(pageSpring.value)));
                    pageSpring.target = target;
                    syncDashboardLiveMap();
                    ensureFrame();
                }
                releasePresses();
                pointerDown = false;
                invalidate();
                ensureFrame();
                return true;
            }
            default:
                return true;
        }
    }

    private void cancelHomeLongPress() {
        uiHandler.removeCallbacks(homeLongPressRunnable);
        longPressPending = false;
    }

    private void dismissSiri() {
        uiHandler.removeCallbacks(siriAutoDismissRunnable);
        if (!siriActive && siriSpring.target == 0f) return;
        siriActive = false;
        siriSpring.target = 0f;
        ensureFrame();
        invalidate();
    }

    private void finishSettingsDrag(float vy) {
        float value = settingsScrollSpring.value;
        float maxS = settingsMaxScroll;
        float clampedVel = Math.max(-4200f, Math.min(4200f, -vy));
        float projected = value + clampedVel * 0.10f;
        if (projected < 0f) projected = 0f;
        if (projected > maxS) projected = maxS;
        settingsScrollSpring.stiffness = 170f;
        settingsScrollSpring.damping = 25f;
        settingsScrollSpring.target = projected;
        settingsScrollSpring.velocity = Math.max(-2500f, Math.min(2500f, clampedVel * 0.35f));
    }

    private void finishPhoneDrag(float vy) {
        float value = listScrollSpring.value;
        float maxS = phoneMaxScroll;
        float clampedVel = Math.max(-4200f, Math.min(4200f, -vy));
        float projected = value + clampedVel * 0.10f;
        if (projected < 0f) projected = 0f;
        if (projected > maxS) projected = maxS;
        listScrollSpring.stiffness = 170f;
        listScrollSpring.damping = 25f;
        listScrollSpring.target = projected;
        listScrollSpring.velocity = Math.max(-2500f, Math.min(2500f, clampedVel * 0.35f));
    }

    private void finishManagerDrag(float vy) {
        float value = listScrollSpring.value;
        float maxS = managerMaxScroll;
        float clampedVel = Math.max(-4200f, Math.min(4200f, -vy));
        float projected = value + clampedVel * 0.10f;
        if (projected < 0f) projected = 0f;
        if (projected > maxS) projected = maxS;
        listScrollSpring.stiffness = 170f;
        listScrollSpring.damping = 25f;
        listScrollSpring.target = projected;
        listScrollSpring.velocity = Math.max(-2500f, Math.min(2500f, clampedVel * 0.35f));
    }

    private void finishBrowseDrag(float vy) {
        float value = listScrollSpring.value;
        float maxS = browseMaxScroll;
        float clampedVel = Math.max(-4200f, Math.min(4200f, -vy));
        float projected = value + clampedVel * 0.10f;
        if (projected < 0f) projected = 0f;
        if (projected > maxS) projected = maxS;
        listScrollSpring.stiffness = 170f;
        listScrollSpring.damping = 25f;
        listScrollSpring.target = projected;
        listScrollSpring.velocity = Math.max(-2500f, Math.min(2500f, clampedVel * 0.35f));
    }

    private void updateSeekFrac(float x) {
        float w = overlayProgressRect.width();
        if (w <= 0f) return;
        float lx = x - contentLeft;
        float f = (lx - overlayProgressRect.left) / w;
        seekFrac = clamp(f, 0f, 1f);
    }

    private boolean isInHomeHit(float x, float y) {
        if (!isInDockColumn(x)) return false;
        if (homeButtonRect.contains(x, y)) return true;
        float hx = homeButtonRect.centerX();
        float hy = homeButtonRect.centerY();
        float hr = homeButtonRect.width() * 0.62f;
        float dx = x - hx;
        float dy = y - hy;
        return dx * dx + dy * dy <= hr * hr;
    }

    private void finishPageDrag(float vx) {
        float val = pageSpring.value;
        float flick = Math.max(520f, layoutW * 0.50f);
        int maxPage = Math.max(0, pageCount - 1);
        int target;
        if (vx < -flick) {
            target = Math.min(maxPage, (int) Math.floor(val + 0.08f) + 1);
        } else if (vx > flick) {
            target = Math.max(0, (int) Math.ceil(val - 0.08f) - 1);
        } else {
            target = Math.round(val);
        }
        target = Math.max(0, Math.min(maxPage, target));
        pageSpring.target = target;
        pageSpring.stiffness = SpringPhysics.PAGE_STIFF;
        pageSpring.damping = SpringPhysics.PAGE_DAMP;
        pageSpring.velocity = Math.max(-6f, Math.min(6f,
                -vx / Math.max(1f, contentW)));
    }

    private void pressDownPressed(int category, int index) {
        SpringPhysics.Spring1D s = springFor(category, index);
        if (s != null) {
            s.target = 1f;
            ensureFrame();
        }
    }

    private SpringPhysics.Spring1D springFor(int category, int index) {
        if (category == HIT_GRID && index >= 0 && index < gridPress.length) {
            return gridPress[index];
        }
        if (category == HIT_DOCK && index >= 0 && index < 3) {
            return dockPress[index];
        }
        if (category == HIT_HOME) {
            return homePress;
        }
        if (category == HIT_DOCK_BACK) {
            return dockBackPress;
        }
        if (category == HIT_MEDIA && index >= 0 && index < 3) {
            return mediaPress[index];
        }
        if (category == HIT_WIDGET_PLAY) return widgetPlayPress;
        if (category == HIT_WIDGET_NEXT) return widgetNextPress;
        if (category == HIT_OVERLAY_MEDIA && index >= 0 && index < 3) {
            return overlayPress[index];
        }
        if (category == HIT_PHONE_KEY && index >= 0 && index < 12) {
            return phoneKeyPress[index];
        }
        if (category == HIT_PHONE_QUICK && index >= 0 && index < 4) {
            return phoneQuickPress[index];
        }
        if (category == HIT_PHONE_CALL && index >= 0 && index < 3) {
            return phoneActionPress[0];
        }
        if (category == HIT_PHONE_BACKSPACE) {
            return phoneActionPress[1];
        }
        if (category == HIT_PHONE_TAB0 || category == HIT_PHONE_TAB1
                || category == HIT_PHONE_TAB2) {
            return phoneActionPress[2];
        }
        return null;
    }

    private void releasePresses() {
        boolean any = false;
        if (homePress.value != 0f || homePress.velocity != 0f) any = true;
        homePress.target = 0f;
        if (dockBackPress.value != 0f || dockBackPress.velocity != 0f) any = true;
        dockBackPress.target = 0f;
        if (widgetPlayPress.value != 0f || widgetPlayPress.velocity != 0f) any = true;
        widgetPlayPress.target = 0f;
        if (widgetNextPress.value != 0f || widgetNextPress.velocity != 0f) any = true;
        widgetNextPress.target = 0f;
        for (int i = 0; i < gridPress.length; i++) {
            if (gridPress[i].value != 0f || gridPress[i].velocity != 0f) any = true;
            gridPress[i].target = 0f;
        }
        for (int i = 0; i < 3; i++) {
            if (dockPress[i].value != 0f || dockPress[i].velocity != 0f) any = true;
            if (mediaPress[i].value != 0f || mediaPress[i].velocity != 0f) any = true;
            if (overlayPress[i].value != 0f || overlayPress[i].velocity != 0f) any = true;
            if (phoneActionPress[i].value != 0f || phoneActionPress[i].velocity != 0f) any = true;
            dockPress[i].target = 0f;
            mediaPress[i].target = 0f;
            overlayPress[i].target = 0f;
            phoneActionPress[i].target = 0f;
        }
        for (int i = 0; i < 12; i++) {
            if (phoneKeyPress[i].value != 0f || phoneKeyPress[i].velocity != 0f) any = true;
            phoneKeyPress[i].target = 0f;
        }
        for (int i = 0; i < 4; i++) {
            if (phoneQuickPress[i].value != 0f || phoneQuickPress[i].velocity != 0f) any = true;
            phoneQuickPress[i].target = 0f;
        }
        pressedCategory = HIT_NONE;
        pressedIndex = -1;
        if (any) ensureFrame();
    }

    private boolean isInDockColumn(float x) {
        if (!layoutDockRight) return x < dockW;
        return x > layoutW - dockW;
    }

    private int hitTest(float x, float y) {
        if (isInDockColumn(x)) {
            if (activeOverlay == OVERLAY_EMBEDDED_APP && dockBackRect.contains(x, y)) {
                return pack(HIT_DOCK_BACK, 0);
            }
            if (isInHomeHit(x, y)) return pack(HIT_HOME, 0);
            for (int i = 0; i < 3; i++) {
                if (slotHitRect[i].contains(x, y)) return pack(HIT_DOCK, i);
            }
            return 0;
        }
        if (callState != CarPlayPhoneManager.CALL_STATE_IDLE
                && callBannerRect.width() > 0f) {
            float lx = x - contentLeft;
            float ly = y;
            if (callState == CarPlayPhoneManager.CALL_STATE_RINGING
                    && callAnswerRect.contains(lx, ly)) {
                return pack(HIT_CALL_ANSWER, 0);
            }
            if (callState == CarPlayPhoneManager.CALL_STATE_OFFHOOK
                    && callMuteRect.contains(lx, ly)) {
                return pack(HIT_CALL_MUTE, 0);
            }
            if (callHangupRect.contains(lx, ly)) {
                return pack(HIT_CALL_HANGUP, 0);
            }
            if (callBannerRect.contains(lx, ly)) return 0;
        }
        if (bannerSpring.value > 0.5f && bannerH > 0f) {
            float blx = x - contentLeft;
            float bly = y;
            float bv = clamp(bannerSpring.value, 0f, 1f);
            float bTop = -bannerH + (bannerRestTop + bannerH) * bv;
            if (blx >= bannerRect.left && blx <= bannerRect.right
                    && bly >= bTop && bly <= bTop + bannerH) {
                return pack(HIT_BANNER, 0);
            }
        }
        if (activeOverlay != OVERLAY_NONE) {
            float lx = x - contentLeft;
            float ly = y;
            if (overlayBackRect.contains(lx, ly)) return pack(HIT_OVERLAY_BACK, 0);
            if (zoomSpring.value < 0.70f) return 0;
            if (activeOverlay == OVERLAY_NOW_PLAYING) {
                if (overlayQueueBtnRect.contains(lx, ly)) return pack(HIT_OVERLAY_QUEUE, 0);
                if (overlayFavBtnRect.contains(lx, ly)) return pack(HIT_OVERLAY_FAV, 0);
                if (overlayPrevRect.contains(lx, ly)) return pack(HIT_OVERLAY_MEDIA, 0);
                if (overlayPlayRect.contains(lx, ly)) return pack(HIT_OVERLAY_MEDIA, 1);
                if (overlayNextRect.contains(lx, ly)) return pack(HIT_OVERLAY_MEDIA, 2);
                if (currentMediaDurMs() > 0L && overlayProgressHitRect.contains(lx, ly)) {
                    return pack(HIT_NOW_PROGRESS, 0);
                }
                return 0;
            }
            if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
                if (browseNowRect.contains(lx, ly)) return pack(HIT_BROWSE_NOW, 0);
                if (browseShowTabs) {
                    for (int i = 0; i < browseTabCount; i++) {
                        if (browseTabRect[i].contains(lx, ly)) {
                            return pack(HIT_BROWSE_TAB, i);
                        }
                    }
                }
                if (lx >= browseListLeft && lx <= browseListRight
                        && ly >= browseListTop && ly <= browseListBottom) {
                    float rel = ly - browseListTop + listScrollSpring.value;
                    if (rel >= 0f) {
                        int idx = (int) (rel / Math.max(1f, browseRowH));
                        if (idx >= 0 && idx < browseRowCount) {
                            return pack(HIT_BROWSE_ROW, idx);
                        }
                    }
                }
                return 0;
            }
            if (activeOverlay == OVERLAY_PHONE) {
                if (phoneTab0Rect.contains(lx, ly)) return pack(HIT_PHONE_TAB0, 0);
                if (phoneTab1Rect.contains(lx, ly)) return pack(HIT_PHONE_TAB1, 0);
                if (phoneTab2Rect.contains(lx, ly)) return pack(HIT_PHONE_TAB2, 0);
                if (phoneTab == 0 || phoneTab == 1) {
                    if (lx >= phoneListLeft && lx <= phoneListRight
                            && ly >= phoneListTop && ly <= phoneListBottom) {
                        int count = phoneTab == 0 ? phoneRecentCount : phoneContactCount;
                        float rel = ly - phoneListTop + listScrollSpring.value;
                        if (rel >= 0f) {
                            int idx = (int) (rel / Math.max(1f, phoneRowH));
                            if (idx >= 0 && idx < count) {
                                return pack(HIT_PHONE_ROW, idx);
                            }
                        }
                    }
                } else if (phoneTab == 2) {
                    float hitR = phoneKeyR * 1.18f;
                    float hitR2 = hitR * hitR;
                    for (int i = 0; i < 12; i++) {
                        float dx = lx - phoneKeyCx[i];
                        float dy = ly - phoneKeyCy[i];
                        if (dx * dx + dy * dy <= hitR2) return pack(HIT_PHONE_KEY, i);
                    }
                    if (phoneCallRect.contains(lx, ly)) return pack(HIT_PHONE_CALL, 0);
                    if (phoneBackspaceRect.contains(lx, ly)) return pack(HIT_PHONE_BACKSPACE, 0);
                }
                return 0;
            }
            if (activeOverlay == OVERLAY_SETTINGS) {
                if (settingsSubPage == 1) {
                    if (managerResetRect.contains(lx, ly)) {
                        return pack(HIT_SETTINGS_APPS_RESET, 0);
                    }
                    if (lx >= managerListLeft && lx <= managerListRight
                            && ly >= managerListTop && ly <= managerListBottom) {
                        float rel = ly - managerListTop + listScrollSpring.value;
                        if (rel >= 0f) {
                            int idx = (int) (rel / Math.max(1f, managerRowH));
                            if (idx >= 0 && idx < managerApps.size()) {
                                CarPlayCustomApps.AppEntry entry = managerApps.get(idx);
                                if (entry.enabled) {
                                    float rowTop = managerListTop + idx * managerRowH
                                            - listScrollSpring.value;
                                    float cy = rowTop + managerRowH * 0.5f;
                                    float half = managerOrderBtnSize * 0.5f;
                                    if (lx >= managerOrderUpRight - managerOrderBtnSize
                                            && lx <= managerOrderUpRight
                                            && ly >= cy - half && ly <= cy + half) {
                                        return pack(HIT_SETTINGS_APP_UP, idx);
                                    }
                                    if (lx >= managerOrderDownRight - managerOrderBtnSize
                                            && lx <= managerOrderDownRight
                                            && ly >= cy - half && ly <= cy + half) {
                                        return pack(HIT_SETTINGS_APP_DOWN, idx);
                                    }
                                }
                                return pack(HIT_SETTINGS_APP_ROW, idx);
                            }
                        }
                    }
                    return 0;
                }
                if (lx < settingsPanelRect.left || lx > settingsPanelRect.right
                        || ly < settingsPanelRect.top || ly > settingsPanelRect.bottom) {
                    return 0;
                }
                float cy = ly + settingsScrollSpring.value;
                if (settingsAutoRect.contains(lx, cy)) return pack(HIT_SET_AUTO, 0);
                if (settingsDarkRect.contains(lx, cy)) return pack(HIT_SET_DARK, 0);
                if (settingsLightRect.contains(lx, cy)) return pack(HIT_SET_LIGHT, 0);
                if (settingsIconDefaultRect.contains(lx, cy)) {
                    return pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_DEFAULT);
                }
                if (settingsIconDarkRect.contains(lx, cy)) {
                    return pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_DARK);
                }
                if (settingsIconClearRect.contains(lx, cy)) {
                    return pack(HIT_SET_ICON, CarPlayTheme.ICON_STYLE_CLEAR);
                }
                if (settingsDockLeftRect.contains(lx, cy)) return pack(HIT_DOCK_LEFT, 0);
                if (settingsDockRightRect.contains(lx, cy)) return pack(HIT_DOCK_RIGHT, 0);
                for (int i = 0; i < CarPlayTheme.WALLPAPER_COUNT; i++) {
                    RectF sr = swatchSquareRect[i];
                    if (sr.contains(lx, cy)
                            || (lx >= sr.left - 4f && lx <= sr.right + 4f
                            && cy >= sr.top - 4f && cy <= swatchLabelY + 6f)) {
                        return pack(HIT_SWATCH, i);
                    }
                }
                for (int k = 0; k < SETTINGS_TOGGLE_ROWS.length; k++) {
                    int row = SETTINGS_TOGGLE_ROWS[k];
                    if (settingsSwitchRect[row].contains(lx, cy)
                            || settingsRowRects[row].contains(lx, cy)) {
                        return pack(HIT_SET_TOGGLE, row);
                    }
                }
                for (int i = 0; i < settingsTextScaleRect.length; i++) {
                    if (settingsTextScaleRect[i].contains(lx, cy)) {
                        return pack(HIT_SET_TEXTSCALE, i);
                    }
                }
                if (settingsRowRects[12].contains(lx, cy)) {
                    return pack(HIT_SETTINGS_APPS, 0);
                }
                return 0;
            }
        }

        float px = pageSpring.value;
        int maxPage = Math.max(0, pageCount - 1);
        int page = Math.max(0, Math.min(maxPage, Math.round(px)));
        if (Math.abs(px - page) > 0.12f) return 0;
        float lx = x - contentLeft - (page - px) * contentW;
        float ly = y;
        if (lx < 0f || lx > contentW) return 0;

        for (int i = 0; i < pageCount && i < dotRect.length; i++) {
            if (dotRect[i].contains(lx, ly)) return pack(HIT_DOT, i);
        }
        if (isWidgetsPage(page)) {
            if (widgetPlayRect.contains(lx, ly)) return pack(HIT_WIDGET_PLAY, 0);
            if (widgetNextRect.contains(lx, ly)) return pack(HIT_WIDGET_NEXT, 0);
            if (widgetRightTopRect.contains(lx, ly)) {
                return pack(HIT_WIDGET_SCHEDULE, 0);
            }
            if (widgetRightBottomRect.contains(lx, ly)) {
                return pack(HIT_WIDGET_MEDIA, 0);
            }
        } else if (isDashboardPage(page)) {
            if (mediaPrevRect.contains(lx, ly)) return pack(HIT_MEDIA, 0);
            if (mediaPlayRect.contains(lx, ly)) return pack(HIT_MEDIA, 1);
            if (mediaNextRect.contains(lx, ly)) return pack(HIT_MEDIA, 2);
            if (quickHomeRect.contains(lx, ly)) return pack(HIT_QUICK_HOME, 0);
            if (quickWorkRect.contains(lx, ly)) return pack(HIT_QUICK_WORK, 0);
            if (quickSearchRect.contains(lx, ly)) return pack(HIT_QUICK_SEARCH, 0);
            if (appearancePillRect.contains(lx, ly)) return pack(HIT_APPEARANCE, 0);
            if (activeLiveActivity() != null && stackToggleRect.contains(lx, ly)) {
                return pack(HIT_STACK_TOGGLE, 0);
            }
            if (calendarCardRect.contains(lx, ly)) return pack(HIT_CALENDAR, 0);
            if (nowCardRect.contains(lx, ly)) return pack(HIT_NOW_CARD, 0);
            if (mapRect.contains(lx, ly)) return pack(HIT_MAP, 0);
        } else {
            int start = (page - firstGridPageIndex()) * 8;
            int end = Math.min(gridEntries.size(), start + 8);
            for (int i = start; i < end; i++) {
                if (gridCellRect[i].contains(lx, ly)) return pack(HIT_GRID, i);
            }
        }
        return 0;
    }

    private static int pack(int category, int index) {
        return (category << 12) | (index & 0xFFF);
    }

    private static int decodeCategory(int packed) {
        return (packed >>> 12) & 0xFF;
    }

    private static int decodeIndex(int packed) {
        return packed & 0xFFF;
    }

    private void performClick(int category, int index) {
        switch (category) {
            case HIT_GRID:
                onGridClick(index);
                break;
            case HIT_DOCK:
                onDockClick(index);
                break;
            case HIT_HOME:
                onHomeClick();
                break;
            case HIT_DOCK_BACK:
                onDockBackClick();
                break;
            case HIT_MAP:
            case HIT_QUICK_HOME:
            case HIT_QUICK_WORK:
            case HIT_QUICK_SEARCH:
                setSlot(0, "amap", "高德地图", PKG_AMAP, SLOT_APP);
                showBanner("amap", "正在打开高德地图", "高德地图");
                launchApp("amap", "高德地图", PKG_AMAP);
                break;
            case HIT_APPEARANCE:
                cycleAppearance();
                break;
            case HIT_CALENDAR: {
                CarPlayNotificationListener.LiveActivityState la = activeLiveActivity();
                if (la != null && !preferCalendarOverLive) {
                    launchPackageOnDisplay(la.appLabel, la.pkg);
                } else {
                    launchApp("calendar", "日历", "com.coloros.calendar");
                }
                break;
            }
            case HIT_STACK_TOGGLE:
                if (activeLiveActivity() != null) {
                    preferCalendarOverLive = !preferCalendarOverLive;
                    invalidate();
                }
                break;
            case HIT_CALL_ANSWER:
                performCallAction(true);
                break;
            case HIT_CALL_HANGUP:
                performCallAction(false);
                break;
            case HIT_CALL_MUTE:
                callMicMuted = CarPlayPhoneManager.toggleMicMute(context);
                invalidate();
                break;
            case HIT_OVERLAY_QUEUE:
                openQueueFromNowPlaying();
                break;
            case HIT_OVERLAY_FAV:
                currentTrackFav = !currentTrackFav;
                if (mediaBrowser != null) {
                    mediaBrowser.setHeartFavorite(currentTrackFav);
                }
                showBanner("music",
                        currentTrackFav ? "已添加到喜欢" : "已取消喜欢", "");
                invalidate();
                ensureFrame();
                break;
            case HIT_MEDIA:
            case HIT_OVERLAY_MEDIA:
                onMediaClick(index);
                break;
            case HIT_NOW_CARD:
                openOverlay(OVERLAY_NOW_PLAYING,
                        contentLeft + nowCardRect.centerX(),
                        nowCardRect.top + nowCardRect.height() * 0.24f);
                break;
            case HIT_WIDGET_PLAY:
                onMediaClick(1);
                break;
            case HIT_WIDGET_NEXT:
                onMediaClick(2);
                break;
            case HIT_WIDGET_SCHEDULE: {
                CarPlayNotificationListener.LiveActivityState la = activeLiveActivity();
                if (la != null) {
                    launchPackageOnDisplay(la.appLabel, la.pkg);
                } else {
                    launchApp("calendar", "日历", "com.coloros.calendar");
                }
                break;
            }
            case HIT_WIDGET_MEDIA:
                openOverlay(OVERLAY_NOW_PLAYING,
                        contentLeft + widgetRightBottomRect.centerX(),
                        widgetRightBottomRect.top
                                + widgetRightBottomRect.height() * 0.24f);
                break;
            case HIT_DOT:
                animateToPage(index);
                break;
            case HIT_OVERLAY_BACK:
                if (activeOverlay == OVERLAY_SETTINGS && settingsSubPage == 1) {
                    settingsSubPage = 0;
                    focusTarget = HIT_NONE;
                    managerDragging = false;
                    managerCanScroll = false;
                    settingsDragging = false;
                    settingsCanScroll = false;
                    listScrollSpring.snap(0f);
                    invalidate();
                    ensureFrame();
                } else if (activeOverlay == OVERLAY_NOW_PLAYING && returnToMusicBrowse) {
                    activeOverlay = OVERLAY_MUSIC_BROWSE;
                    returnToMusicBrowse = false;
                    invalidate();
                    ensureFrame();
                } else if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
                    if (mediaBrowser != null && mediaBrowser.navigateUp()) {
                        listScrollSpring.snap(0f);
                        invalidate();
                        ensureFrame();
                    } else {
                        closeOverlay();
                    }
                } else {
                    closeOverlay();
                }
                break;
            case HIT_BROWSE_NOW:
                if (activeOverlay == OVERLAY_MUSIC_BROWSE) {
                    activeOverlay = OVERLAY_NOW_PLAYING;
                    returnToMusicBrowse = true;
                    seekDragging = false;
                    invalidate();
                    ensureFrame();
                }
                break;
            case HIT_BROWSE_TAB:
                if (mediaBrowser != null && activeOverlay == OVERLAY_MUSIC_BROWSE) {
                    mediaBrowser.selectRootTab(index);
                    listScrollSpring.snap(0f);
                    browseDragging = false;
                    invalidate();
                    ensureFrame();
                }
                break;
            case HIT_BROWSE_ROW:
                onBrowseRowClick(index);
                break;
            case HIT_SET_AUTO:
                applyAppearanceMode(CarPlayTheme.APPEARANCE_AUTO);
                break;
            case HIT_SET_DARK:
                applyAppearanceMode(CarPlayTheme.APPEARANCE_DARK);
                break;
            case HIT_SET_LIGHT:
                applyAppearanceMode(CarPlayTheme.APPEARANCE_LIGHT);
                break;
            case HIT_SET_ICON:
                applyIconStyle(index);
                break;
            case HIT_SET_TOGGLE:
                onSettingsToggle(index);
                break;
            case HIT_SET_TEXTSCALE:
                applyTextScale(index);
                break;
            case HIT_SWATCH:
                setWallpaperIndex(index);
                break;
            case HIT_DOCK_LEFT:
                setDockOnRight(false);
                break;
            case HIT_DOCK_RIGHT:
                setDockOnRight(true);
                break;
            case HIT_SETTINGS_APPS:
                if (activeOverlay == OVERLAY_SETTINGS && settingsSubPage == 0) {
                    settingsSubPage = 1;
                    focusTarget = HIT_NONE;
                    managerDragging = false;
                    managerCanScroll = false;
                    listScrollSpring.snap(0f);
                    loadManagerApps();
                    invalidate();
                    ensureFrame();
                }
                break;
            case HIT_SETTINGS_APP_ROW:
                onManagerRowClick(index);
                break;
            case HIT_SETTINGS_APP_UP:
                onManagerMove(index, -1);
                break;
            case HIT_SETTINGS_APP_DOWN:
                onManagerMove(index, 1);
                break;
            case HIT_SETTINGS_APPS_RESET:
                CarPlayCustomApps.resetLayout(context);
                showBanner("settings", "已恢复默认桌面布局", "");
                loadManagerApps();
                break;
            case HIT_BANNER:
                if (bannerIsMessage && bannerSpeakText != null
                        && bannerSpeakText.length() > 0) {
                    if (ttsAnnouncer.isSpeaking()) {
                        ttsAnnouncer.stop();
                    } else {
                        ttsAnnouncer.speak(bannerSpeakText);
                        long now = SystemClock.uptimeMillis();
                        long base = Math.max(bannerHideAtMs, now);
                        bannerHideAtMs = base + 5500L;
                        uiHandler.removeCallbacks(bannerHideRunnable);
                        uiHandler.postDelayed(bannerHideRunnable,
                                Math.max(0L, bannerHideAtMs - now));
                    }
                    invalidate();
                    ensureFrame();
                } else if (bannerIsMedia) {
                    uiHandler.removeCallbacks(bannerHideRunnable);
                    bannerSpring.target = 0f;
                    if (activeOverlay != OVERLAY_NOW_PLAYING) {
                        openOverlay(OVERLAY_NOW_PLAYING,
                                contentLeft + contentW * 0.5f, contentH * 0.35f);
                    }
                    ensureFrame();
                    invalidate();
                } else {
                    dismissBanner();
                }
                break;
            case HIT_PHONE_TAB0:
                setPhoneTab(0);
                break;
            case HIT_PHONE_TAB1:
                setPhoneTab(1);
                break;
            case HIT_PHONE_TAB2:
                setPhoneTab(2);
                break;
            case HIT_PHONE_ROW:
                dialPhoneRow(index);
                break;
            case HIT_PHONE_KEY:
                if (phoneTab == 2 && index >= 0 && index < 12) {
                    appendDialChar(PHONE_KEY_LABELS[index].charAt(0));
                }
                break;
            case HIT_PHONE_CALL:
                dialCurrentNumber();
                break;
            case HIT_PHONE_BACKSPACE:
                backspaceDial();
                break;
            case HIT_PHONE_QUICK:
                if (index >= 0 && index < 4) {
                    setDialNumber(QUICK_DIAL_NUMS[index]);
                    dialNumber(QUICK_DIAL_NUMS[index], QUICK_DIAL_LABELS[index]);
                }
                break;
            default:
                break;
        }
    }

    private void onGridClick(int idx) {
        if (idx < 0 || idx >= gridEntries.size()) return;
        GridEntry entry = gridEntries.get(idx);
        String id = entry.id;
        String label = entry.label;
        if ("oem".equals(id)) {
            returnToOemCar();
            return;
        }
        if (entry.isCustom) {
            setSlot(2, "pkg:" + entry.pkg, entry.label, entry.pkg, SLOT_APP);
            launchPackageOnDisplay(entry.label, entry.pkg);
            return;
        }
        int page = firstGridPageIndex() + idx / 8;
        float originX = contentLeft + gridIconCx[idx]
                + (page - pageSpring.value) * contentW;
        float originY = gridIconCy[idx];

        if ("nowplaying".equals(id)) {
            setSlot(2, "nowplaying", "正在播放", "", SLOT_NOWPLAYING);
            openOverlay(OVERLAY_NOW_PLAYING, originX, originY);
            return;
        }
        if ("settings".equals(id)) {
            setSlot(2, "settings", "设置", "", SLOT_SETTINGS);
            openOverlay(OVERLAY_SETTINGS, originX, originY);
            return;
        }
        if ("wallpaper".equals(id)) {
            theme.cycleWallpaper();
            reloadThemeAssets();
            int wi = theme.getWallpaperIndex();
            if (wi >= 0 && wi < WALLPAPER_LABELS.length) {
                showBanner("wallpaper", "壁纸已切换", WALLPAPER_LABELS[wi]);
            } else {
                showBanner("wallpaper", "壁纸已切换", "壁纸");
            }
            invalidate();
            return;
        }
        if ("exit".equals(id)) {
            finishToCar();
            return;
        }
        if ("phone".equals(id)) {
            String pkg = packageCandidatesFor(id)[0];
            setSlot(2, id, label, pkg, SLOT_APP);
            openOverlay(OVERLAY_PHONE, originX, originY);
            return;
        }
        if ("amap".equals(id)) {
            setSlot(0, "amap", label, PKG_AMAP, SLOT_APP);
            showBanner("amap", "正在打开高德地图", "高德地图");
            launchApp("amap", label, PKG_AMAP);
        } else if ("baidumap".equals(id)) {
            setSlot(0, "baidumap", label, PKG_BAIDUMAP, SLOT_APP);
            showBanner("baidumap", "正在打开" + label, label);
            launchApp("baidumap", label, PKG_BAIDUMAP);
        } else if ("tencentmap".equals(id)) {
            setSlot(0, "tencentmap", label, PKG_TENCENTMAP, SLOT_APP);
            showBanner("tencentmap", "正在打开" + label, label);
            launchApp("tencentmap", label, PKG_TENCENTMAP);
        } else if ("weather".equals(id)) {
            String pkg = firstInstalledPackage(packageCandidatesFor(id), PKG_WEATHER);
            setSlot(2, "weather", label, pkg, SLOT_APP);
            showBanner("weather", "正在打开" + label, label);
            launchApp("weather", label, pkg);
        } else if ("auraplay".equals(id)) {
            setSlot(1, "auraplay", "AuraPlay", PKG_AURAPLAY, SLOT_APP);
            showBanner("auraplay", "正在打开 AuraPlay", "AuraPlay");
            launchAuraPlay();
        } else if (isMusicId(id)) {
            openMusicApp(id, label, musicPkgForId(id), originX, originY);
        } else if ("wemeet".equals(id) || "feishu".equals(id)
                || "dingtalk".equals(id) || "zoom".equals(id)
                || "smarthome".equals(id)) {
            String pkg = firstInstalledPackage(packageCandidatesFor(id),
                    packageCandidatesFor(id)[0]);
            setSlot(2, id, label, pkg, SLOT_APP);
            showBanner(id, "正在打开" + label, label);
            launchApp(id, label, pkg);
        } else if ("messages".equals(id)
                || "podcasts".equals(id) || "audiobooks".equals(id)
                || "calendar".equals(id)) {
            String pkg = packageCandidatesFor(id)[0];
            setSlot(2, id, label, pkg, SLOT_APP);
            launchApp(id, label, pkg);
        }
    }

    private void onDockClick(int idx) {
        if (idx < 0 || idx >= 3) return;
        activeSlot = idx;
        String id = slotIds[idx];
        String label = slotLabels[idx];
        float originX = (dockRect.left + dockRect.right) * 0.5f;
        float originY = slotCy[idx];
        if (id != null && id.startsWith("pkg:")) {
            String pkg = slotPackages[idx];
            if (pkg == null || pkg.length() == 0) pkg = id.substring(4);
            launchPackageOnDisplay(label, pkg);
        } else if (isMusicId(id)) {
            String pkg = slotPackages[idx];
            if (pkg == null || pkg.length() == 0) pkg = musicPkgForId(id);
            openMusicApp(id, label, pkg, originX, originY);
        } else if ("auraplay".equals(id)) {
            setSlot(1, "auraplay", "AuraPlay", PKG_AURAPLAY, SLOT_APP);
            showBanner("auraplay", "正在打开 AuraPlay", "AuraPlay");
            launchAuraPlay();
        } else if ("phone".equals(id)) {
            openOverlay(OVERLAY_PHONE, originX, originY);
        } else if (slotKinds[idx] == SLOT_NOWPLAYING) {
            openOverlay(OVERLAY_NOW_PLAYING, originX, originY);
        } else if (slotKinds[idx] == SLOT_SETTINGS) {
            openOverlay(OVERLAY_SETTINGS, originX, originY);
        } else if ("amap".equals(id)) {
            showBanner("amap", "正在打开高德地图", "高德地图");
            launchApp(id, label, slotPackages[idx]);
        } else {
            launchApp(id, label, slotPackages[idx]);
        }
        invalidate();
    }

    private void openQueueFromNowPlaying() {
        if (mediaBrowser != null) {
            ArrayList<CarPlayMediaBrowser.BrowseItem> tabs = mediaBrowser.getRootTabs();
            int queueIdx = -1;
            for (int i = 0; i < tabs.size(); i++) {
                CarPlayMediaBrowser.BrowseItem tab = tabs.get(i);
                if (tab == null) continue;
                String id = tab.mediaId == null ? "" : tab.mediaId;
                String title = tab.title == null ? "" : tab.title;
                if ("__carplay_queue__".equals(id) || title.contains("队列")) {
                    queueIdx = i;
                    break;
                }
            }
            if (queueIdx >= 0) {
                mediaBrowser.selectRootTab(queueIdx);
            }
        }
        returnToMusicBrowse = false;
        seekDragging = false;
        browseDragging = false;
        listScrollSpring.snap(0f);
        activeOverlay = OVERLAY_MUSIC_BROWSE;
        refreshBrowseStrings();
        invalidate();
        ensureFrame();
    }

    private void onBrowseRowClick(int index) {
        if (mediaBrowser == null || activeOverlay != OVERLAY_MUSIC_BROWSE) return;
        ArrayList<CarPlayMediaBrowser.BrowseItem> list = mediaBrowser.getItems();
        if (index < 0 || index >= list.size()) return;
        CarPlayMediaBrowser.BrowseItem item = list.get(index);
        if (item == null) return;
        if (item.mediaId != null && item.mediaId.startsWith(LAUNCH_APP_PREFIX)) {
            String pkg = item.mediaId.substring(LAUNCH_APP_PREFIX.length());
            String appLabel = mediaBrowser.getAppName();
            if (appLabel == null || appLabel.length() == 0) appLabel = item.title;
            launchPackageOnDisplay(appLabel, pkg);
            return;
        }
        if (item.browsable && item.mediaId != null && item.mediaId.length() > 0) {
            mediaBrowser.openFolder(item);
            listScrollSpring.snap(0f);
            invalidate();
            ensureFrame();
        } else {
            if (item.playable) {
                mediaBrowser.playItem(item);
            }
            activeOverlay = OVERLAY_NOW_PLAYING;
            returnToMusicBrowse = true;
            seekDragging = false;
            invalidate();
            ensureFrame();
        }
    }

    private void openMusicApp(String id, String label, String pkg,
                              float originX, float originY) {
        String chosenPkg = resolveMusicPackage(id, pkg);
        if (chosenPkg == null || chosenPkg.length() == 0) chosenPkg = musicPkgForId(id);
        setSlot(1, id, label, chosenPkg, SLOT_APP);
        if ("qishui".equals(id)) mediaAppIconId = "qishui";
        else if ("qqmusic".equals(id)) mediaAppIconId = "qqmusic";
        else if ("netease".equals(id)) mediaAppIconId = "netease";
        else if ("kugou".equals(id)) mediaAppIconId = "kugou";
        else if ("kuwo".equals(id)) mediaAppIconId = "kuwo";
        else if ("migu".equals(id)) mediaAppIconId = "migu";
        else if ("ximalaya".equals(id)) mediaAppIconId = "ximalaya";
        else if ("yunting".equals(id)) mediaAppIconId = "yunting";
        else if ("fanqiefm".equals(id)) mediaAppIconId = "fanqiefm";
        else if ("fanshu".equals(id)) mediaAppIconId = "fanshu";
        else if ("qingting".equals(id)) mediaAppIconId = "qingting";
        else if ("ifengfm".equals(id)) mediaAppIconId = "ifengfm";
        else mediaAppIconId = "music";
        if (mediaBrowser != null) mediaBrowser.connectPackage(chosenPkg, label);
        returnToMusicBrowse = false;
        seekDragging = false;
        browseDragging = false;
        listScrollSpring.snap(0f);
        refreshBrowseStrings();
        openOverlay(OVERLAY_MUSIC_BROWSE, originX, originY);
        invalidate();
    }

    private String resolveMusicPackage(String id, String pkg) {
        if (!"music".equals(id)) {
            return pkg != null && pkg.length() > 0 ? pkg : musicPkgForId(id);
        }
        PackageManager pm = context.getPackageManager();
        for (int i = 0; i < PKG_MUSIC_PREFERENCE.length; i++) {
            String cand = PKG_MUSIC_PREFERENCE[i];
            try {
                if (pm.getPackageInfo(cand, 0) != null) return cand;
            } catch (Throwable ignored) {
            }
        }
        return PKG_MUSIC_PREFERENCE[0];
    }

    private void appendDialChar(char ch) {
        if (dialLen >= 20) return;
        dialDigits[dialLen++] = ch;
        updateDialDisplay();
        invalidate();
    }

    private void backspaceDial() {
        if (dialLen <= 0) return;
        dialLen--;
        updateDialDisplay();
        invalidate();
    }

    private void setDialNumber(String num) {
        dialLen = 0;
        if (num != null) {
            int n = Math.min(num.length(), 20);
            for (int i = 0; i < n; i++) {
                dialDigits[dialLen++] = num.charAt(i);
            }
        }
        updateDialDisplay();
        invalidate();
    }

    private void updateDialDisplay() {
        boolean allDigits = true;
        for (int i = 0; i < dialLen; i++) {
            char c = dialDigits[i];
            if (c == '*' || c == '#') {
                allDigits = false;
                break;
            }
        }
        int p = 0;
        if (!allDigits) {
            for (int i = 0; i < dialLen && p < dialDisplay.length; i++) {
                dialDisplay[p++] = dialDigits[i];
            }
        } else {
            for (int i = 0; i < dialLen && p < dialDisplay.length - 1; i++) {
                if (i == 3 || i == 7) dialDisplay[p++] = ' ';
                dialDisplay[p++] = dialDigits[i];
            }
        }
        dialDisplayLen = p;
    }

    private void dialCurrentNumber() {
        if (dialLen <= 0) return;
        String num = new String(dialDigits, 0, dialLen);
        String clean = sanitizeDialNumber(num);
        if (clean.length() == 0) return;
        showBanner("phone", "正在呼叫 " + num, clean);
        runRootCommand(buildDialCommand(clean));
    }

    private void onHomeClick() {
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            closeOverlay();
            animateToPage(dashPageIndex());
            return;
        }
        if (activeOverlay != OVERLAY_NONE) {
            closeOverlay();
            return;
        }
        int near = Math.round(pageSpring.value);
        if (near == dashPageIndex()) {
            animateToPage(firstGridPageIndex());
        } else {
            animateToPage(dashPageIndex());
        }
    }

    private void onMediaClick(int idx) {
        if (idx == 0) {
            if (mediaBrowser != null) mediaBrowser.skipPrev();
            else sysState.sendMediaPrev();
        } else if (idx == 1) {
            if (mediaBrowser != null) mediaBrowser.playPause();
            else sysState.sendMediaPlayPause();
        } else if (idx == 2) {
            if (mediaBrowser != null) mediaBrowser.skipNext();
            else sysState.sendMediaNext();
        }
        invalidate();
        ensureFrame();
    }

    private void setSlot(int index, String id, String label, String pkg, int kind) {
        slotIds[index] = id;
        slotLabels[index] = label;
        slotPackages[index] = pkg;
        slotKinds[index] = kind;
        activeSlot = index;
        refreshDockIcons();
        invalidate();
    }

    private void animateToPage(int page) {
        page = Math.max(0, Math.min(Math.max(0, pageCount - 1), page));
        pageSpring.stiffness = SpringPhysics.PAGE_STIFF;
        pageSpring.damping = SpringPhysics.PAGE_DAMP;
        pageSpring.target = page;
        pageSpring.velocity = 0f;
        ensureFrame();
        invalidate();
    }

    private void openOverlay(int mode, float originX, float originY) {
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            exitEmbeddedApp();
        }
        activeOverlay = mode;
        focusTarget = HIT_NONE;
        returnToMusicBrowse = false;
        seekDragging = false;
        browseDragging = false;
        browseCanScroll = false;
        phoneDragging = false;
        phoneCanScroll = false;
        zoomClosing = false;
        zoomOriginX = clamp(originX, contentLeft, contentRight);
        zoomOriginY = clamp(originY, 0f, contentH);
        zoomSpring.stiffness = SpringPhysics.ZOOM_STIFF;
        zoomSpring.damping = SpringPhysics.ZOOM_DAMP;
        zoomSpring.value = 0f;
        zoomSpring.target = 1f;
        zoomSpring.velocity = 0f;
        if (mode == OVERLAY_PHONE) {
            listScrollSpring.snap(0f);
            startPhoneLoad();
        } else if (mode == OVERLAY_SETTINGS) {
            settingsSubPage = 0;
            managerDragging = false;
            managerCanScroll = false;
            settingsDragging = false;
            settingsCanScroll = false;
            settingsScrollSpring.snap(0f);
        }
        syncDashboardLiveMap();
        ensureFrame();
        invalidate();
    }

    private void closeOverlay() {
        if (activeOverlay == OVERLAY_NONE) return;
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            exitEmbeddedApp();
            return;
        }
        focusTarget = HIT_NONE;
        returnToMusicBrowse = false;
        seekDragging = false;
        browseDragging = false;
        browseCanScroll = false;
        phoneDragging = false;
        phoneCanScroll = false;
        settingsSubPage = 0;
        managerDragging = false;
        managerCanScroll = false;
        settingsDragging = false;
        settingsCanScroll = false;
        settingsScrollSpring.snap(0f);
        zoomClosing = true;
        zoomSpring.target = 0f;
        zoomSpring.velocity = 0f;
        syncDashboardLiveMap();
        ensureFrame();
        invalidate();
    }

    public void goHomeFromHost() {
        if (activeOverlay == OVERLAY_EMBEDDED_APP) {
            exitEmbeddedApp();
        } else if (activeOverlay != OVERLAY_NONE) {
            closeOverlay();
        }
    }

    private void exitEmbeddedApp() {
        if (activeOverlay != OVERLAY_EMBEDDED_APP) return;
        activeOverlay = OVERLAY_NONE;
        focusTarget = HIT_NONE;
        returnToMusicBrowse = false;
        seekDragging = false;
        browseDragging = false;
        browseCanScroll = false;
        phoneDragging = false;
        phoneCanScroll = false;
        zoomClosing = false;
        zoomSpring.value = 0f;
        zoomSpring.velocity = 0f;
        zoomSpring.target = 0f;
        if (embeddedAppHost != null) {
            embeddedAppHost.setEmbeddedAppVisible(false, Math.round(contentLeft),
                    0, Math.round(contentW), layoutH, 0f);
            embeddedAppHost.onEmbeddedAppStateChanged(false, 0, 0);
        }
        dashCardShowing = false;
        syncDashboardLiveMap();
        layoutCallCard();
        ensureFrame();
        invalidate();
    }

    private int prepareLaunchDisplay() {
        int appDid = SurfaceProvider.getAppDisplayId();
        if (appDid > 0 && appDid != displayId && embeddedAppHost != null) {
            activeOverlay = OVERLAY_EMBEDDED_APP;
            returnToMusicBrowse = false;
            seekDragging = false;
            browseDragging = false;
            browseCanScroll = false;
            zoomClosing = false;
            zoomSpring.value = 1f;
            zoomSpring.velocity = 0f;
            zoomSpring.target = 1f;
            int pad = Math.round(clamp(dockW * 0.08f, 6f, 11f));
            int appL = Math.round(contentLeft)
                    + (layoutDockRight ? pad : Math.round(pad * 0.5f));
            int appT = pad;
            int appW = Math.max(1,
                    Math.round(contentW) - pad - Math.round(pad * 0.5f));
            int appH = Math.max(1, layoutH - pad * 2);
            embeddedAppHost.setEmbeddedAppVisible(true, appL, appT,
                    appW, appH, radiusCard);
            embeddedAppHost.onEmbeddedAppStateChanged(true, appL, appL + appW);
            ensureFrame();
            invalidate();
            return appDid;
        }
        return displayId;
    }

    private void onDockBackClick() {
        final int targetDid = SurfaceProvider.getAppDisplayId();
        if (targetDid <= 0) {
            exitEmbeddedApp();
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Process p = null;
                BufferedReader br = null;
                try {
                    ProcessBuilder pb = new ProcessBuilder("/system/bin/su", "0", "-c",
                            "input -d " + targetDid + " keyevent KEYCODE_BACK");
                    pb.redirectErrorStream(true);
                    p = pb.start();
                    br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
                    while (br.readLine() != null) {
                    }
                    p.waitFor();
                } catch (Throwable t) {
                    Log.i(TAG, "dock back failed: " + t);
                } finally {
                    if (br != null) {
                        try {
                            br.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (p != null) {
                        try {
                            p.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                }

                try {
                    Thread.sleep(280);
                } catch (InterruptedException e) {
                    return;
                }

                boolean hasApp = false;
                Process q = null;
                BufferedReader qr = null;
                try {
                    String cmd = "dumpsys activity activities | awk '/^Display #"
                            + targetDid
                            + " /{f=1;next} /^Display #/{if(f)exit} f && /mResumedActivity|topResumedActivity/{print}'";
                    q = Runtime.getRuntime().exec(new String[]{"/system/bin/su", "0", "-c", cmd});
                    qr = new BufferedReader(new InputStreamReader(q.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = qr.readLine()) != null) {
                        String trimmed = line.trim();
                        if ((trimmed.contains("mResumedActivity:") || trimmed.contains("topResumedActivity:"))
                                && !trimmed.endsWith("null")
                                && trimmed.contains("ActivityRecord{")) {
                            hasApp = true;
                            break;
                        }
                    }
                    q.waitFor();
                } catch (Throwable t) {
                    Log.i(TAG, "dock back activity check failed: " + t);
                } finally {
                    if (qr != null) {
                        try {
                            qr.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (q != null) {
                        try {
                            q.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                }

                if (!hasApp) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            exitEmbeddedApp();
                        }
                    });
                }
            }
        }, "carui-dock-back");
        t.setDaemon(true);
        t.start();
    }

    private String appearanceModeLabel() {
        int mode = theme.getAppearanceMode();
        if (mode == CarPlayTheme.APPEARANCE_DARK) return "深色";
        if (mode == CarPlayTheme.APPEARANCE_LIGHT) return "浅色";
        return "自动";
    }

    private void cycleAppearance() {
        int cur = theme.getAppearanceMode();
        int next;
        if (cur == CarPlayTheme.APPEARANCE_AUTO) {
            next = CarPlayTheme.APPEARANCE_LIGHT;
        } else if (cur == CarPlayTheme.APPEARANCE_LIGHT) {
            next = CarPlayTheme.APPEARANCE_DARK;
        } else {
            next = CarPlayTheme.APPEARANCE_AUTO;
        }
        applyAppearanceMode(next);
    }

    private void applyAppearanceMode(int mode) {
        if (theme.getAppearanceMode() == mode) return;
        theme.setAppearanceMode(mode);
        if (getWidth() > 0 && getHeight() > 0) {
            updateLayout(getWidth(), getHeight());
        }
        String label;
        if (mode == CarPlayTheme.APPEARANCE_DARK) {
            label = "深色模式";
        } else if (mode == CarPlayTheme.APPEARANCE_LIGHT) {
            label = "浅色模式";
        } else {
            label = "自动模式";
        }
        showBanner("settings", label, "外观已切换");
        invalidate();
        ensureFrame();
    }

    /** Called by the Activity when the system Day/Night configuration changes. */
    public void onSystemUiModeChanged() {
        if (theme.getAppearanceMode() != CarPlayTheme.APPEARANCE_AUTO) return;
        if (getWidth() > 0 && getHeight() > 0) {
            updateLayout(getWidth(), getHeight());
        } else {
            reloadThemeAssets();
        }
        invalidate();
        ensureFrame();
    }

    private void setWallpaperIndex(int index) {
        if (index < 0 || index >= CarPlayTheme.WALLPAPER_COUNT) return;
        if (theme.getWallpaperIndex() == index) return;
        theme.setWallpaperIndex(index);
        reloadThemeAssets();
        showBanner("wallpaper", "壁纸已切换", WALLPAPER_LABELS[index]);
        invalidate();
    }

    private void setDockOnRight(boolean right) {
        if (theme.isDockOnRight() == right) return;
        theme.setDockOnRight(right);
        if (getWidth() > 0 && getHeight() > 0) {
            updateLayout(getWidth(), getHeight());
        }
        invalidate();
        ensureFrame();
    }

    private void applyIconStyle(int style) {
        if (style < CarPlayTheme.ICON_STYLE_DEFAULT
                || style > CarPlayTheme.ICON_STYLE_CLEAR) return;
        if (theme.getIconStyle() == style) return;
        theme.setIconStyle(style);
        overlayArtId = "";
        overlayArtwork = null;
        reloadThemeAssets();
        String label = style == CarPlayTheme.ICON_STYLE_DARK ? "深色"
                : (style == CarPlayTheme.ICON_STYLE_CLEAR ? "透明" : "默认");
        showBanner("settings", "图标风格：" + label, "图标已更新");
        invalidate();
        ensureFrame();
    }

    private void onSettingsToggle(int row) {
        switch (row) {
            case 4: {
                boolean next = !theme.isShowAlbumArt();
                theme.setShowAlbumArt(next);
                showBanner("settings", next ? "已显示专辑插图" : "已隐藏专辑插图",
                        "“播放中”外观已更新");
                break;
            }
            case 5: {
                boolean next = !theme.isShowLyrics();
                theme.setShowLyrics(next);
                showBanner("settings", next ? "已显示同步歌词" : "已隐藏同步歌词",
                        "“播放中”外观已更新");
                break;
            }
            case 6: {
                boolean next = !theme.isMessageBannersEnabled();
                theme.setMessageBannersEnabled(next);
                showBanner("settings", next ? "消息横幅提醒已开启" : "消息横幅提醒已关闭",
                        next ? "微信 / QQ / 短信提醒" : "来电提醒仍会保留");
                break;
            }
            case 7: {
                boolean next = !theme.isAutoAnnounceMessages();
                theme.setAutoAnnounceMessages(next);
                if (!next) ttsAnnouncer.stop();
                showBanner("settings", next ? "自动语音播报已开启" : "自动语音播报已关闭",
                        next ? "新消息将自动朗读" : "新消息不再自动朗读");
                break;
            }
            case 8:
                setDrivingFocus(!theme.isDrivingFocus());
                break;
            case 10: {
                boolean next = !theme.isBoldText();
                theme.setBoldText(next);
                reloadThemeAssets();
                if (layoutW > 0 && layoutH > 0) {
                    updateLayout(layoutW, layoutH);
                }
                showBanner("settings", next ? "粗体文本已开启" : "粗体文本已关闭",
                        "文字外观已更新");
                break;
            }
            case 11:
                setShowWidgetsPage(!theme.isShowWidgetsPage());
                break;
            default:
                break;
        }
        invalidate();
        ensureFrame();
    }

    private void setShowWidgetsPage(boolean show) {
        if (theme.isShowWidgetsPage() == show) return;
        int oldDash = dashPageIndex();
        int near = Math.round(pageSpring.value);
        boolean onDash = near == oldDash;
        theme.setShowWidgetsPage(show);
        pageCount = firstGridPageIndex()
                + Math.max(1, (gridEntries.size() + 7) / 8);
        int maxPage = Math.max(0, pageCount - 1);
        if (onDash) {
            pageSpring.snap(dashPageIndex());
        } else {
            if (pageSpring.value > maxPage) {
                pageSpring.value = maxPage;
                pageSpring.velocity = 0f;
            }
            if (pageSpring.target > maxPage) pageSpring.target = maxPage;
        }
        focusTarget = HIT_NONE;
        layoutIndicator();
        updateWidgetTexts();
        showBanner("settings", show ? "小组件页已开启" : "小组件页已关闭",
                show ? "从仪表盘向右轻扫查看" : "桌面仅保留仪表盘");
        invalidate();
        ensureFrame();
    }

    private void applyTextScale(int idx) {
        if (idx < 0 || idx >= 4) return;
        if (theme.getTextScaleIndex() == idx) return;
        theme.setTextScaleIndex(idx);
        if (layoutW > 0 && layoutH > 0) {
            updateLayout(layoutW, layoutH);
        }
        invalidate();
        ensureFrame();
    }

    private void setDrivingFocus(boolean enabled) {
        if (theme.isDrivingFocus() == enabled) return;
        theme.setDrivingFocus(enabled);
        try {
            AudioManager am = (AudioManager) context.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am != null) {
                if (enabled) {
                    int cur = am.getRingerMode();
                    if (cur != AudioManager.RINGER_MODE_SILENT
                            && cur != AudioManager.RINGER_MODE_VIBRATE) {
                        savedRingerMode = cur;
                        am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
                    }
                } else if (savedRingerMode >= 0) {
                    am.setRingerMode(savedRingerMode);
                    savedRingerMode = -1;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "driving focus ringer mode failed: " + t);
        }
        showBanner("settings",
                enabled ? "驾驶专注模式已开启" : "已关闭",
                enabled ? "手机通知已静音，来电仍会提醒" : "通知提醒已恢复");
        invalidate();
        ensureFrame();
    }

    private void returnToOemCar() {
        showBanner("oem", "正在返回原车系统…", "返回原车");
        uiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Intent stopIntent = new Intent("com.n.ocarhost.action.STOP");
                    stopIntent.setPackage(context.getPackageName());
                    context.startService(stopIntent);
                } catch (Throwable ignored) {
                }
                runRootCommand(
                        "P=/data/local/tmp/carplay; "
                        + "if [ -f $P/wireless_daemon.pid ]; then "
                        + "kill -TERM $(cat $P/wireless_daemon.pid) 2>/dev/null; "
                        + "rm -f $P/wireless_daemon.pid; fi; "
                        + "if [ -f $P/daemon.pid ]; then "
                        + "kill -TERM $(cat $P/daemon.pid) 2>/dev/null; fi; "
                        + "pkill -TERM -f carplay_usb_daemon 2>/dev/null");
            }
        }, 260L);
    }

    private void finishToCar() {
        if (activeOverlay != OVERLAY_NONE) {
            closeOverlay();
        }
        animateToPage(dashPageIndex());
    }

    private boolean isPackageInstalled(String pkg) {
        if (pkg == null || pkg.length() == 0) return false;
        try {
            return context.getPackageManager().getPackageInfo(pkg, 0) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void launchAuraPlay() {
        String pkg = isPackageInstalled(PKG_AURAPLAY) ? PKG_AURAPLAY : PKG_AURAPLAY_SHARE;
        int targetDid = prepareLaunchDisplay();
        lastEmbeddedPkg = pkg;
        String cmd = "am start --user 0 --display " + targetDid
                + " -n " + pkg + "/btm.m.auraplayer.car.CarUcarActivity";
        Log.i(TAG, "launch AuraPlay pkg=" + pkg + " cmd=" + cmd);
        runRootCommand(cmd);
    }

    private void launchPackageOnDisplay(String label, String pkg) {
        if (pkg == null || pkg.length() == 0) return;
        PackageManager pm = context.getPackageManager();
        Intent launch = null;
        try {
            launch = pm.getLaunchIntentForPackage(pkg);
        } catch (Throwable ignored) {
        }
        if (launch == null) {
            try {
                launch = pm.getLeanbackLaunchIntentForPackage(pkg);
            } catch (Throwable ignored) {
            }
        }
        if (launch == null) {
            try {
                Toast.makeText(context, "无法启动 " + label, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "launch row app has no launcher: " + pkg);
            return;
        }
        ComponentName cn = launch.getComponent();
        int targetDid = prepareLaunchDisplay();
        lastEmbeddedPkg = pkg;
        String cmd;
        if (cn != null) {
            cmd = "am start --user 0 --display " + targetDid + " --windowingMode 1"
                    + " -n " + cn.flattenToString();
        } else {
            cmd = "am start --user 0 --display " + targetDid + " --windowingMode 1"
                    + " -a " + launch.getAction();
        }
        cmd = applyLandscapeAdapt(cmd, pkg, targetDid);
        Log.i(TAG, "launch " + label + " pkg=" + pkg + " cmd=" + cmd);
        runRootCommand(cmd);
    }

    private void launchApp(String id, String label, String primaryPkg) {
        PackageManager pm = context.getPackageManager();
        Intent launch = null;
        String chosenPkg = null;
        String[] candidates = packageCandidatesFor(id);
        for (int i = 0; i < candidates.length; i++) {
            String pkg = candidates[i];
            if (pkg == null || pkg.length() == 0) continue;
            try {
                Intent li = pm.getLaunchIntentForPackage(pkg);
                if (li != null) {
                    launch = li;
                    chosenPkg = pkg;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (launch == null && primaryPkg != null && primaryPkg.length() > 0) {
            try {
                launch = pm.getLaunchIntentForPackage(primaryPkg);
                if (launch != null) chosenPkg = primaryPkg;
            } catch (Throwable ignored) {
            }
        }
        if (launch == null) {
            try {
                Toast.makeText(context, "未安装 " + label, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "app not installed: " + label + " (" + primaryPkg + ")");
            return;
        }
        ComponentName cn = launch.getComponent();
        int targetDid = prepareLaunchDisplay();
        lastEmbeddedPkg = chosenPkg;
        String cmd;
        if (cn != null) {
            cmd = "am start --user 0 --display " + targetDid + " --windowingMode 1"
                    + " -n " + cn.flattenToString();
        } else {
            cmd = "am start --user 0 --display " + targetDid + " --windowingMode 1"
                    + " -a " + launch.getAction();
        }
        cmd = applyLandscapeAdapt(cmd, chosenPkg, targetDid);
        Log.i(TAG, "launch " + label + " pkg=" + chosenPkg + " cmd=" + cmd);
        runRootCommand(cmd);
    }

    private static String applyLandscapeAdapt(String cmd, String pkg, int targetDid) {
        if (pkg == null || pkg.isEmpty() || LANDSCAPE_ADAPTED_PKGS.contains(pkg)) return cmd;
        if (PKG_AMAP.equals(pkg) || PKG_AURAPLAY.equals(pkg)
                || PKG_AURAPLAY_SHARE.equals(pkg) || "com.n.ocarhost".equals(pkg)) {
            return cmd;
        }
        LANDSCAPE_ADAPTED_PKGS.add(pkg);
        String adaptPrefix = "wm set-ignore-orientation-request -d " + targetDid + " true 2>/dev/null; "
                + "wm fixed-to-user-rotation -d " + targetDid + " enabled 2>/dev/null; "
                + "am compat enable FORCE_RESIZE_APP " + pkg + " 2>/dev/null; "
                + "am compat enable OVERRIDE_ANY_ORIENTATION " + pkg + " 2>/dev/null; "
                + "am compat enable OVERRIDE_ANY_ORIENTATION_TO_USER " + pkg + " 2>/dev/null; "
                + "am compat enable OVERRIDE_ENABLE_COMPAT_IGNORE_REQUESTED_ORIENTATION " + pkg + " 2>/dev/null; "
                + "am compat enable OVERRIDE_USE_DISPLAY_LANDSCAPE_NATURAL_ORIENTATION " + pkg + " 2>/dev/null; "
                + "am compat enable UNIVERSAL_RESIZABLE_BY_DEFAULT " + pkg + " 2>/dev/null; ";
        return adaptPrefix + cmd;
    }

    private static String[] packageCandidatesFor(String id) {
        if ("amap".equals(id) || "maps".equals(id)) {
            return new String[]{PKG_AMAP, "com.autonavi.amapauto"};
        }
        if ("music".equals(id)) {
            return new String[]{
                    PKG_HEYTAP, PKG_MIUI, PKG_NETEASE
            };
        }
        if ("qqmusic".equals(id)) {
            return new String[]{PKG_QQMUSIC, "com.tencent.qqmusiccar",
                    "com.tencent.qqmusicpad"};
        }
        if ("qishui".equals(id)) {
            return new String[]{PKG_QISHUI};
        }
        if ("baidumap".equals(id)) {
            return new String[]{
                    "com.baidu.BaiduMap", "com.baidu.naviauto", "com.baidu.mapauto"
            };
        }
        if ("tencentmap".equals(id)) {
            return new String[]{"com.tencent.map", "com.tencent.wecarnavi"};
        }
        if ("netease".equals(id)) {
            return new String[]{
                    "com.netease.cloudmusic", "com.netease.cloudmusic.iot"
            };
        }
        if ("kugou".equals(id)) {
            return new String[]{
                    "com.kugou.android", "com.kugou.android.lite", "com.kugou.android.auto"
            };
        }
        if ("kuwo".equals(id)) {
            return new String[]{
                    "cn.kuwo.player", "cn.kuwo.kwmusiccar", "cn.kuwo.kwmusichd"
            };
        }
        if ("migu".equals(id)) {
            return new String[]{"cmccwm.mobilemusic"};
        }
        if ("ximalaya".equals(id)) {
            return new String[]{"com.ximalaya.ting.android", "com.ximalaya.ting.lite"};
        }
        if ("yunting".equals(id)) {
            return new String[]{"com.shinyv.cnr"};
        }
        if ("fanqiefm".equals(id)) {
            return new String[]{"com.xs.fm", "com.xs.fm.lite"};
        }
        if ("fanshu".equals(id)) {
            return new String[]{"io.dushu.fandengreader"};
        }
        if ("qingting".equals(id)) {
            return new String[]{"com.miui.fm", "fm.qingting.qtradio"};
        }
        if ("ifengfm".equals(id)) {
            return new String[]{"com.ifeng.fhdt"};
        }
        if ("wemeet".equals(id)) {
            return new String[]{"com.tencent.wemeet.app"};
        }
        if ("feishu".equals(id)) {
            return new String[]{"com.ss.android.lark"};
        }
        if ("dingtalk".equals(id)) {
            return new String[]{"com.alibaba.android.rimet"};
        }
        if ("zoom".equals(id)) {
            return new String[]{"us.zoom.videomeetings"};
        }
        if ("smarthome".equals(id)) {
            return new String[]{"com.xiaomi.smarthome"};
        }
        if ("weather".equals(id)) {
            return new String[]{
                    "com.coloros.weather2", "com.miui.weather2", "com.heytap.weather",
                    "com.samsung.android.weather", "com.google.android.apps.weather"
            };
        }
        if ("phone".equals(id)) {
            return new String[]{
                    "com.android.dialer", "com.google.android.dialer",
                    "com.samsung.android.dialer"
            };
        }
        if ("messages".equals(id)) {
            return new String[]{
                    "com.google.android.apps.messaging", "com.android.mms",
                    "com.samsung.android.messaging"
            };
        }
        if ("podcasts".equals(id)) {
            return new String[]{
                    "com.google.android.apps.podcasts", "com.apple.android.podcasts"
            };
        }
        if ("audiobooks".equals(id)) {
            return new String[]{
                    "com.google.android.apps.books", "com.apple.android.books",
                    "com.audible.application", "com.ximalaya.ting.android"
            };
        }
        if ("calendar".equals(id)) {
            return new String[]{
                    "com.coloros.calendar",
                    "com.oplus.calendar",
                    "com.xiaomi.calendar",
                    "com.google.android.calendar",
                    "com.android.calendar",
                    "com.oneplus.calendar",
                    "com.samsung.android.calendar"
            };
        }
        return new String[]{""};
    }

    private void runRootCommand(final String command) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Process p = null;
                BufferedReader br = null;
                try {
                    ProcessBuilder pb;
                    if (new java.io.File("/system/bin/su").exists()) {
                        pb = new ProcessBuilder("/system/bin/su", "-c", command);
                    } else {
                        pb = new ProcessBuilder("/system/bin/sh", "-c", command);
                    }
                    pb.redirectErrorStream(true);
                    p = pb.start();
                    br = new BufferedReader(new InputStreamReader(
                            p.getInputStream(), "UTF-8"));
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.length() > 0) Log.i(TAG, "am: " + line);
                    }
                    p.waitFor();
                } catch (Throwable t) {
                    Log.i(TAG, "launch command failed: " + command + " -> " + t);
                } finally {
                    if (br != null) {
                        try {
                            br.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (p != null) {
                        try {
                            p.destroy();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "carui-launch");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------

    private static float clamp(float v, float min, float max) {
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    private static int clamp(int v, int min, int max) {
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    private static void scaleAlpha(Paint p, int alpha) {
        if (alpha >= 255) return;
        if (alpha <= 0) {
            p.setAlpha(0);
            return;
        }
        p.setAlpha((p.getAlpha() * alpha) / 255);
    }
}
