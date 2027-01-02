package com.n.ocarhost;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Liquid-glass control surface for the wired CarPlay bridge. */
public class MainActivity extends Activity {
    private static final String DIR = AssetInstaller.CARPLAY_DIR;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private StatusOrbView orb;
    private TextView stateView;
    private TextView detailView;
    private TextView subView;
    private TextView rootView;
    private TextView rootValue;
    private TextView canvasValue;
    private TextView logView;
    private CarSourceSelectorView sourceSelector;
    private String activeSource;
    private LiquidButton primaryBtn;
    private LiquidBottomBar bottomBar;

    private volatile String rootState = "检查中…";
    private volatile boolean rootOk = false;
    private boolean rootChecking = false;
    private boolean autoConnectAttempted = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, float sp, int color, boolean medium) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (medium) v.setTypeface(LiquidButton.TypefaceHelper.medium());
        v.setLineSpacing(dp(3), 1f);
        return v;
    }

    private LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    private TextView addRow(GlassPanel panel, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        TextView l = text(label, 13.5f, 0xA8FFFFFF, false);
        l.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f));
        TextView r = text(value, 13.5f, 0xF2FFFFFF, true);
        r.setGravity(Gravity.END);
        r.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f));
        row.addView(l);
        row.addView(r);
        panel.addView(row);
        View div = new View(this);
        div.setBackgroundColor(0x16FFFFFF);
        panel.addView(div, lp(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
        return r;
    }

    private String readVersionTag() {
        try {
            String vn = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            if (vn != null && vn.length() > 0) return "V" + vn;
        } catch (Throwable ignored) {
        }
        return "V2.1.32";
    }

    private LinearLayout buildContent() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(28), dp(20), dp(132));

        TextView tiny = text("L I Q U I D   L I N K", 10.5f, 0x99FFFFFF, true);
        tiny.setLetterSpacing(0.18f);
        content.addView(tiny);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("CarPlay 直连", 32f, 0xF5FFFFFF, true);
        headerRow.addView(title);

        TextView versionBadge = text(readVersionTag(), 12f, 0xE6FFFFFF, true);
        versionBadge.setPadding(dp(9), dp(3), dp(9), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.RECTANGLE);
        badgeBg.setCornerRadius(dp(999));
        badgeBg.setColor(0x1FFFFFFF);
        badgeBg.setStroke(Math.max(1, dp(0.8f)), 0x40FFFFFF);
        versionBadge.setBackground(badgeBg);
        LinearLayout.LayoutParams vlp = lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = dp(10);
        headerRow.addView(versionBadge, vlp);

        LinearLayout.LayoutParams tlp = lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(4);
        content.addView(headerRow, tlp);

        subView = text(CastSourceConfig.displayName(activeSource) + " · 有线 / 无线",
                13f, 0x99FFFFFF, false);
        LinearLayout.LayoutParams slp = lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(3);
        content.addView(subView, slp);

        orb = new StatusOrbView(this);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(dp(228), dp(228));
        olp.gravity = Gravity.CENTER_HORIZONTAL;
        olp.topMargin = dp(8);
        orb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleConnection();
            }
        });
        content.addView(orb, olp);

        stateView = text("CarPlay 连接", 20f, 0xF5FFFFFF, true);
        stateView.setGravity(Gravity.CENTER);
        content.addView(stateView, lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        detailView = text("轻触圆球开始 · 首次连接需允许 Root", 12.5f, 0x99FFFFFF, false);
        detailView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dlp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        content.addView(detailView, dlp);

        // Engine selector: OPPO Car+ / Xiaomi CarWith / self-drawn UI.
        sourceSelector = new CarSourceSelectorView(this);
        sourceSelector.setAvailability(
                CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_OCAR),
                CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_CARWITH));
        sourceSelector.setSelectedSource(activeSource);
        sourceSelector.setOnSourceClickListener(new CarSourceSelectorView.OnSourceClickListener() {
            @Override
            public void onSourceClicked(String source, boolean available) {
                if (available) {
                    CastSourceConfig.save(MainActivity.this, source);
                    activeSource = source;
                    sourceSelector.setSelectedSource(source);
                    refreshSourceLabels();
                    Toast.makeText(MainActivity.this,
                            "已切换为 " + CastSourceConfig.displayName(source) + "（有线/无线同步生效）",
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "本机未安装 " + CastSourceConfig.displayName(source)
                                    + "（" + CastSourceConfig.packageName(source) + "）",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        LinearLayout.LayoutParams sslp = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(68));
        sslp.topMargin = dp(16);
        content.addView(sourceSelector, sslp);

        // Primary liquid capsule.
        primaryBtn = new LiquidButton(this);
        primaryBtn.setTextSizeSp(17f);
        primaryBtn.setIconKind(LiquidIcons.POWER);
        primaryBtn.setLabel("开始连接车机");
        primaryBtn.setPrimaryStyle(0xFF1FE0B6, 0xFF1E6BFF);
        primaryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleConnection();
            }
        });
        LinearLayout.LayoutParams blp = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
        blp.topMargin = dp(14);
        content.addView(primaryBtn, blp);

        // Floating glass status card.
        GlassPanel status = new GlassPanel(this);
        status.setPadding(dp(18), dp(14), dp(18), dp(12));
        status.setTintColor(0xFF2E8BFF);
        LinearLayout.LayoutParams stlp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(14);
        content.addView(status, stlp);
        rootValue = addRow(status, "Root", "检查中…");
        addRow(status, "分辨率", "1080×2376 · 480dpi");
        addRow(status, "音频", "REMOTE_SUBMIX · PCM/AAC");
        canvasValue = addRow(status, "车机画布",
                "1024×600 · " + CastSourceConfig.displayName(activeSource));

        // Secondary glass capsules: car system settings + Root manager.
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        content.addView(row, rlp);

        LiquidButton system = secondary("车机设置", LiquidIcons.DASHBOARD, 0xFF00C6FF);
        system.setOnClickListener(v -> startActivity(new Intent(this, CarSystemActivity.class)));
        row.addView(system, secondaryLp(true));

        LiquidButton ksu = secondary("Root 管理", LiquidIcons.SHIELD, 0xFF39D6A0);
        ksu.setOnClickListener(v -> openKernelSu());
        row.addView(ksu, secondaryLp(false));

        LiquidButton customApps = secondary("自定义车机应用", LiquidIcons.LIST, 0xFF7A4DFF);
        customApps.setOnClickListener(v ->
                startActivity(new Intent(this, CustomAppsActivity.class)));
        LinearLayout.LayoutParams calp = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        calp.topMargin = dp(10);
        content.addView(customApps, calp);

        // Log preview card.
        GlassPanel logPanel = new GlassPanel(this);
        logPanel.setPadding(dp(18), dp(14), dp(18), dp(14));
        logPanel.setTintColor(0xFF7A4DFF);
        LinearLayout.LayoutParams llp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(16);
        content.addView(logPanel, llp);
        LinearLayout lh = new LinearLayout(this);
        lh.setOrientation(LinearLayout.HORIZONTAL);
        lh.setGravity(Gravity.CENTER_VERTICAL);
        TextView ltitle = text("最近日志", 13.5f, 0xF0FFFFFF, true);
        ltitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        lh.addView(ltitle);
        TextView live = text("LIVE", 10f, 0x99FFFFFF, true);
        lh.addView(live);
        logPanel.addView(lh);
        logView = new TextView(this);
        logView.setTextColor(0xA8FFFFFF);
        logView.setTextSize(10.5f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(2), 1f);
        logView.setPadding(0, dp(8), 0, 0);
        logPanel.addView(logView);
        return content;
    }

    private LiquidButton secondary(String label, int icon, int tint) {
        LiquidButton b = new LiquidButton(this);
        b.setGlassStyle(tint);
        b.setIconKind(icon);
        b.setLabel(label);
        b.setTextSizeSp(13f);
        return b;
    }

    private LinearLayout.LayoutParams secondaryLp(boolean first) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                dp(52), 1f);
        if (!first) p.leftMargin = dp(8);
        return p;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeSource = CastSourceConfig.load(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(4, 7, 14));
        root.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.addView(buildContent());
        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.scrollTo(0, 0);
            }
        });
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View bottomVeil = new View(this);
        bottomVeil.setClickable(false);
        bottomVeil.setFocusable(false);
        bottomVeil.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x000A0E18, 0xCC0A0E18, 0xF20A0E18}));
        FrameLayout.LayoutParams veilLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(116));
        veilLp.gravity = Gravity.BOTTOM;
        root.addView(bottomVeil, veilLp);

        bottomBar = new LiquidBottomBar(this);
        bottomBar.setSelectedItem(0);
        bottomBar.setOnItemSelectedListener(new LiquidBottomBar.OnItemSelectedListener() {
            @Override
            public void onItemSelected(int index) {
                if (index == 1) {
                    startActivity(new Intent(MainActivity.this, WirelessActivity.class));
                } else if (index == 2) {
                    startActivity(new Intent(MainActivity.this, CarSystemActivity.class));
                } else if (index == 3) {
                    startActivity(new Intent(MainActivity.this, LogActivity.class));
                }
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        blp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        blp.leftMargin = dp(20);
        blp.rightMargin = dp(20);
        blp.bottomMargin = dp(18);
        root.addView(bottomBar, blp);

        setContentView(root);
        checkRoot();
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
                        PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
        }
    }

    private void openKernelSu() {
        Intent i = getPackageManager().getLaunchIntentForPackage("me.weishu.kernelsu");
        if (i != null) {
            startActivity(i);
            return;
        }
        // Android 11+ package visibility can hide the manager from a plain query.
        // Fall back to an explicit root launch of KernelSU's launcher activity.
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.Result r = Shell.root(
                        "am start -n me.weishu.kernelsu/.ui.MainActivity", 10000);
                if (r.code != 0) {
                    Shell.root("monkey -p me.weishu.kernelsu "
                            + "-c android.intent.category.LAUNCHER 1", 10000);
                }
            }
        }).start();
        Toast.makeText(this, "正在打开 KernelSU", Toast.LENGTH_SHORT).show();
    }

    @SuppressWarnings("deprecation")
    private void toggleConnection() {
        String st = CarPlayService.readState();
        Intent svc = new Intent(this, CarPlayService.class);
        if (st.equals("idle")) {
            autoConnectAttempted = true;
            svc.setAction(CarPlayService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "正在启动 · 如弹出 Root 授权请允许", Toast.LENGTH_LONG).show();
        } else {
            svc.setAction(CarPlayService.ACTION_STOP);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
            Toast.makeText(this, "正在断开并恢复手机", Toast.LENGTH_SHORT).show();
        }
        handler.postDelayed(tick, 350);
    }

    private void checkRoot() {
        if (rootChecking) return;
        rootChecking = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.Result rr = Shell.root("id", 15000);
                final boolean ok = rr.code == 0 && rr.output.contains("uid=0");
                final String detail = rr.output == null ? "" :
                        rr.output.trim().replace("\n", " ");
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        rootChecking = false;
                        rootOk = ok;
                        rootState = ok ? "已授权" :
                                "未授权（" + (detail.length() > 70
                                        ? detail.substring(0, 70) : detail) + "）";
                        refreshUi();
                        maybeAutoConnect();
                    }
                });
            }
        }).start();
    }

    /** Auto-start on launch unless the previous session was manually disconnected. */
    private void maybeAutoConnect() {
        if (autoConnectAttempted || !rootOk) return;
        if (new java.io.File(DIR, "auto_connect_paused").exists()) {
            autoConnectAttempted = true;
            refreshUi();
            return;
        }
        autoConnectAttempted = true;
        String st = CarPlayService.readState();
        if (!st.equals("idle")) {
            return;
        }
        Intent svc = new Intent(this, CarPlayService.class);
        svc.setAction(CarPlayService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
        Toast.makeText(this, "已自动开始连接", Toast.LENGTH_SHORT).show();
        handler.postDelayed(tick, 350);
    }

    private void refreshSourceLabels() {
        if (subView != null) {
            subView.setText(CastSourceConfig.displayName(activeSource) + " · 有线 / 无线");
        }
        if (canvasValue != null) {
            canvasValue.setText("1024×600 · " + CastSourceConfig.displayName(activeSource));
        }
        if (sourceSelector != null) {
            sourceSelector.setSelectedSource(activeSource);
        }
    }

    private void refreshUi() {
        activeSource = CastSourceConfig.load(this);
        refreshSourceLabels();
        if (sourceSelector != null) {
            sourceSelector.setAvailability(
                    CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_OCAR),
                    CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_CARWITH));
            sourceSelector.setSelectedSource(activeSource);
        }
        String st = CarPlayService.readState();
        String stateText;
        String detail;
        if (st.equals("running")) {
            stateText = "已连接";
            detail = CastSourceConfig.displayName(activeSource)
                    + " 已投射到车机 · 音频与触控已接管";
        } else if (st.equals("starting")) {
            stateText = "正在连接";
            detail = "准备 USB 与 AirPlay 会话…";
        } else if (st.equals("stopping")) {
            stateText = "正在断开";
            detail = "释放 USB 并恢复手机状态…";
        } else {
            stateText = "待连接";
            boolean paused = new java.io.File(DIR,
                    "auto_connect_paused").exists();
            detail = paused
                    ? "自动连接已暂停（上次手动断开）· 点击开始连接"
                    : "打开 App 自动连接 · 也可手动点击";
        }
        String err = CarPlayService.getLastError();
        if (err != null && !err.isEmpty() && st.equals("idle")) {
            stateText = "发生错误";
            detail = err;
        }
        if (stateView != null) stateView.setText(stateText);
        if (detailView != null) detailView.setText(detail);
        if (orb != null) orb.setState(st);
        if (rootValue != null) {
            rootValue.setText(rootOk ? "已授权" : "未授权");
            rootValue.setTextColor(rootOk ? 0xFF62E6B4 : 0xFFFFC15E);
        }
        if (primaryBtn != null) {
            primaryBtn.setEnabled(!st.equals("stopping"));
            if (st.equals("running")) {
                primaryBtn.setLabel("断开连接");
                primaryBtn.setPrimaryStyle(0xFFFF7E90, 0xFFD83A56);
            } else if (st.equals("starting")) {
                primaryBtn.setLabel("取消连接");
                primaryBtn.setPrimaryStyle(0xFFFFC15E, 0xFFF08A24);
            } else if (st.equals("stopping")) {
                primaryBtn.setLabel("正在断开…");
                primaryBtn.setPrimaryStyle(0xFF7C8799, 0xFF4F5868);
            } else {
                primaryBtn.setLabel("开始连接车机");
                primaryBtn.setPrimaryStyle(0xFF1FE0B6, 0xFF1E6BFF);
            }
        }

        String tail = LogReader.tailLines(new java.io.File(DIR, "daemon.log"), 7);
        if (tail.isEmpty()) tail = LogReader.tailLines(new java.io.File(DIR, "apk_session.log"), 7);
        if (tail.isEmpty()) tail = LogReader.tailLines(new java.io.File(DIR, "start.log"), 7);
        if (tail.isEmpty()) tail = "等待首次连接…";
        if (logView != null) logView.setText(tail);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeSource = CastSourceConfig.load(this);
        refreshSourceLabels();
        if (sourceSelector != null) {
            sourceSelector.setAvailability(
                    CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_OCAR),
                    CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_CARWITH));
            sourceSelector.setSelectedSource(activeSource);
        }
        if (!rootOk) checkRoot();
        else maybeAutoConnect();
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}
