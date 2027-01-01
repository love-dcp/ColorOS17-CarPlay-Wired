package com.n.ocarhost;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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

/** Liquid-glass runtime log viewer. */
public class LogActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView logView;
    private boolean loading = false;

    private final Runnable reload = new Runnable() {
        @Override
        public void run() {
            loadLogs();
            handler.postDelayed(this, 2000);
        }
    };

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(4, 7, 14));
        root.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(26), dp(20), dp(132));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LiquidButton back = new LiquidButton(this);
        back.setGlassStyle(0xFFFFFFFF);
        back.setIconKind(LiquidIcons.BACK);
        back.setLabel("");
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(52), dp(46));
        backLp.rightMargin = dp(12);
        header.addView(back, backLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = new TextView(this);
        title.setText("运行日志");
        title.setTextColor(0xF5FFFFFF);
        title.setTextSize(25);
        title.setTypeface(LiquidButton.TypefaceHelper.medium());
        titles.addView(title);
        TextView tiny = new TextView(this);
        tiny.setText("L I Q U I D   L I N K   ·   L I V E");
        tiny.setTextColor(0x88FFFFFF);
        tiny.setTextSize(9.5f);
        tiny.setLetterSpacing(0.12f);
        titles.addView(tiny);
        header.addView(titles);

        LiquidButton refresh = new LiquidButton(this);
        refresh.setGlassStyle(0xFF38B7FF);
        refresh.setIconKind(LiquidIcons.REFRESH);
        refresh.setLabel("刷新");
        refresh.setTextSizeSp(12f);
        refresh.setOnClickListener(v -> loadLogs());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(90), dp(46));
        header.addView(refresh, rlp);
        content.addView(header);

        GlassPanel panel = new GlassPanel(this);
        panel.setPadding(dp(18), dp(16), dp(18), dp(16));
        panel.setTintColor(0xFF7A4DFF);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(16);
        logView = new TextView(this);
        logView.setTextColor(0xC8FFFFFF);
        logView.setTextSize(10.5f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(2), 1f);
        logView.setText("正在读取日志…");
        panel.addView(logView);
        content.addView(panel, plp);

        scroll.addView(content);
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

        LiquidBottomBar bar = new LiquidBottomBar(this);
        bar.setSelectedItem(3);
        bar.setOnItemSelectedListener(index -> {
            if (index == 0) {
                startActivity(new android.content.Intent(this, MainActivity.class)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP |
                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            } else if (index == 1) {
                startActivity(new android.content.Intent(this, WirelessActivity.class));
            } else if (index == 2) {
                startActivity(new android.content.Intent(this, CarSystemActivity.class));
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        blp.gravity = Gravity.BOTTOM;
        blp.leftMargin = dp(20);
        blp.rightMargin = dp(20);
        blp.bottomMargin = dp(18);
        root.addView(bar, blp);

        setContentView(root);
    }

    private void loadLogs() {
        if (loading) return;
        loading = true;
        new Thread(() -> {
            final String s = LogReader.collect();
            runOnUiThread(() -> {
                loading = false;
                logView.setText(s);
            });
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(reload);
        handler.post(reload);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(reload);
        super.onPause();
    }
}
