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
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

public class MainActivity extends Activity {
    private static final String DIR = AssetInstaller.CARPLAY_DIR;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView rootView;
    private TextView stateView;
    private TextView infoView;
    private TextView logView;
    private Button primaryBtn;
    private boolean rootChecked = false;
    private boolean rootChecking = false;
    private volatile String rootState = "检查中…";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setLineSpacing(dp(3), 1f);
        return v;
    }

    private Button button(String s, int bg, int fg) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextColor(fg);
        b.setTextSize(16);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(14));
        g.setColor(bg);
        b.setBackground(g);
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        return b;
    }

    private LinearLayout card(int bg) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(18));
        g.setColor(bg);
        l.setBackground(g);
        return l;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getActionBar() != null) getActionBar().hide();
        boolean darkText = false;

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(11, 15, 22));
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(text("CarPlay 直连", 28, Color.rgb(245, 247, 250), true));
        TextView sub = text("OPPO 模拟 iPhone · USB 直连 · AirPlay 视频/音频/触控", 13,
                Color.rgb(143, 153, 168), false);
        sub.setPadding(0, dp(4), 0, dp(16));
        root.addView(sub);

        LinearLayout statusCard = card(Color.rgb(22, 28, 38));
        root.addView(statusCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootView = text("Root：检查中…", 14, Color.rgb(174, 184, 200), false);
        stateView = text("状态：未连接", 20, Color.WHITE, true);
        stateView.setPadding(0, dp(8), 0, dp(8));
        infoView = text("分辨率保护：自动保持 1080×2376 / 480dpi\n"
                        + "音频：REMOTE_SUBMIX → AirPlay（PCM/AAC 自动）\n"
                        + "显示：虚拟车机屏 1024×600 · OCar Car+ 桌面",
                13, Color.rgb(145, 156, 172), false);
        statusCard.addView(stateView);
        statusCard.addView(rootView);
        statusCard.addView(infoView);

        Button ksuBtn = button("打开 KernelSU 授权", Color.rgb(35, 43, 58),
                Color.rgb(218, 225, 236));
        ksuBtn.setTextSize(14);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        klp.topMargin = dp(10);
        ksuBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = getPackageManager()
                        .getLaunchIntentForPackage("me.weishu.kernelsu");
                if (i == null) {
                    Toast.makeText(MainActivity.this,
                            "未找到 KernelSU 管理器", Toast.LENGTH_SHORT).show();
                } else {
                    startActivity(i);
                }
            }
        });
        statusCard.addView(ksuBtn, klp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        lp.topMargin = dp(16);
        primaryBtn = button("开始连接车机", Color.rgb(38, 170, 108), Color.WHITE);
        primaryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String st = CarPlayService.readState();
                Intent svc = new Intent(MainActivity.this, CarPlayService.class);
                if (st.equals("idle")) {
                    svc.setAction(CarPlayService.ACTION_START);
                    startForegroundCompat(svc);
                    Toast.makeText(MainActivity.this,
                            "正在启动，如弹出 Root 授权请选择允许", Toast.LENGTH_LONG).show();
                } else {
                    svc.setAction(CarPlayService.ACTION_STOP);
                    startForegroundCompat(svc);
                    Toast.makeText(MainActivity.this, "正在断开并恢复手机 USB",
                            Toast.LENGTH_SHORT).show();
                }
                handler.postDelayed(tick, 400);
            }
        });
        root.addView(primaryBtn, lp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp.topMargin = dp(12);
        rlp.rightMargin = dp(10);
        Button wireless = button("无线连接 · 预留", Color.rgb(35, 43, 58), Color.rgb(218, 225, 236));
        wireless.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, WirelessActivity.class));
            }
        });
        row.addView(wireless, rlp);
        Button logs = button("查看日志", Color.rgb(35, 43, 58), Color.rgb(218, 225, 236));
        LinearLayout.LayoutParams rlp2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rlp2.topMargin = dp(12);
        logs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, LogActivity.class));
            }
        });
        row.addView(logs, rlp2);
        root.addView(row);

        LinearLayout logCard = card(Color.rgb(18, 23, 32));
        LinearLayout.LayoutParams lcp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lcp.topMargin = dp(16);
        logCard.addView(text("最近日志", 14, Color.rgb(210, 218, 230), true));
        logView = text("", 11, Color.rgb(148, 162, 182), false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(0, dp(6), 0, 0);
        logCard.addView(logView);
        root.addView(logCard, lcp);

        setContentView(scroll);
        checkRoot();
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
                        PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
        }
    }

    @SuppressWarnings("deprecation")
    private void startForegroundCompat(Intent svc) {
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
    }

    private void checkRoot() {
        rootChecked = true;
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
                        rootState = ok ? "已授权" :
                                "未授权（" + (detail.length() > 80
                                        ? detail.substring(0, 80) : detail) + "）";
                        refreshUi();
                    }
                });
            }
        }).start();
    }

    private void refreshUi() {
        String st = CarPlayService.readState();
        String stateText;
        if (st.equals("running")) stateText = "已连接 · Car+ 投屏中";
        else if (st.equals("starting")) stateText = "正在连接车机…";
        else if (st.equals("stopping")) stateText = "正在断开并恢复手机…";
        else stateText = "未连接";
        String err = CarPlayService.getLastError();
        if (err != null && !err.isEmpty() && st.equals("idle")) stateText += "\n" + err;
        stateView.setText("状态：" + stateText);
        rootView.setText("Root：" + rootState);
        boolean busy = st.equals("starting") || st.equals("running") || st.equals("stopping");
        primaryBtn.setText(busy ? "断开连接" : "开始连接车机");
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(14));
        g.setColor(busy ? Color.rgb(176, 62, 62) : Color.rgb(38, 170, 108));
        primaryBtn.setBackground(g);
        primaryBtn.setEnabled(!st.equals("stopping"));

        File daemonLog = new File(DIR, "daemon.log");
        File sessionLog = new File(DIR, "apk_session.log");
        File startLog = new File(DIR, "start.log");
        String tail = LogReader.tailLines(daemonLog, 8);
        if (tail.isEmpty()) tail = LogReader.tailLines(sessionLog, 8);
        if (tail.isEmpty()) tail = LogReader.tailLines(startLog, 8);
        if (tail.isEmpty()) tail = "暂无日志。点击“开始连接车机”，并在 KernelSU 允许 Root。";
        logView.setText(tail);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!"已授权".equals(rootState)) checkRoot();
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }
}
