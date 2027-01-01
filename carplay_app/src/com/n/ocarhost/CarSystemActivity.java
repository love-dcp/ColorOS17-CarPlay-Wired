package com.n.ocarhost;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Car-system engine selector and capability overview. */
public class CarSystemActivity extends Activity {
    private CarSourceSelectorView sourceSelector;
    private String activeSource;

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

    private TextView addRow(GlassPanel panel, String label, String value, int valueColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        TextView l = text(label, 13f, 0xA8FFFFFF, false);
        l.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f));
        TextView r = text(value, 12.5f, valueColor, true);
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

    private void refreshSelector() {
        if (sourceSelector == null) return;
        activeSource = CastSourceConfig.load(this);
        sourceSelector.setAvailability(
                CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_OCAR),
                CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_CARWITH));
        sourceSelector.setSelectedSource(activeSource);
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

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(26), dp(20), dp(132));

        // Header.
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
        titles.addView(text("车机系统", 25f, 0xF5FFFFFF, true));
        TextView tiny = text("L I Q U I D   L I N K   ·   S O U R C E", 9.5f,
                0x88FFFFFF, false);
        tiny.setLetterSpacing(0.12f);
        titles.addView(tiny);
        header.addView(titles);
        content.addView(header);

        // Card 1: frame source shared by wired and wireless.
        boolean ocarOk = CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_OCAR);
        boolean carwithOk = CastSourceConfig.isInstalled(this, CastSourceConfig.SOURCE_CARWITH);

        GlassPanel card1 = new GlassPanel(this);
        card1.setPadding(dp(18), dp(16), dp(18), dp(16));
        card1.setTintColor(0xFF2E8BFF);
        LinearLayout.LayoutParams c1lp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        c1lp.topMargin = dp(16);
        content.addView(card1, c1lp);
        card1.addView(text("选择车机系统", 15f, 0xF5FFFFFF, true));

        sourceSelector = new CarSourceSelectorView(this);
        sourceSelector.setAvailability(ocarOk, carwithOk);
        sourceSelector.setSelectedSource(activeSource);
        sourceSelector.setOnSourceClickListener(new CarSourceSelectorView.OnSourceClickListener() {
            @Override
            public void onSourceClicked(String source, boolean available) {
                if (available) {
                    CastSourceConfig.save(CarSystemActivity.this, source);
                    activeSource = source;
                    sourceSelector.setSelectedSource(source);
                    Toast.makeText(CarSystemActivity.this,
                            "已切换为 " + CastSourceConfig.displayName(source) + "（有线/无线同步生效）",
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(CarSystemActivity.this,
                            "本机未安装 " + CastSourceConfig.displayName(source)
                                    + "（" + CastSourceConfig.packageName(source) + "）",
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        LinearLayout.LayoutParams sslp = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(68));
        sslp.topMargin = dp(12);
        card1.addView(sourceSelector, sslp);

        addRow(card1, "OPPO / 真我 Car+",
                ocarOk ? "已安装 (com.oplus.ocar)" : "未安装",
                ocarOk ? 0xFF62E6B4 : 0x88FFFFFF);
        addRow(card1, "小米 CarWith",
                carwithOk ? "已安装 (com.miui.carlink)" : "未安装",
                carwithOk ? 0xFF62E6B4 : 0x88FFFFFF);
        addRow(card1, "自研 CarPlay UI", "内置 · 预览版", 0xFF7AD7FF);

        TextView note = text("切换后对有线 USB 与无线 Wi-Fi 同时生效，重新连接车机后应用。",
                12f, 0x88FFFFFF, false);
        note.setPadding(0, dp(10), 0, dp(2));
        card1.addView(note);

        // Card 2: current engine capabilities.
        GlassPanel card2 = new GlassPanel(this);
        card2.setPadding(dp(18), dp(16), dp(18), dp(12));
        card2.setTintColor(0xFF1FE0B6);
        LinearLayout.LayoutParams c2lp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        c2lp.topMargin = dp(14);
        content.addView(card2, c2lp);
        card2.addView(text("当前引擎特性", 15f, 0xF5FFFFFF, true));
        addRow(card2, "触控引擎", "60Hz 进程内注入 · 支持锁屏", 0xF2FFFFFF);
        addRow(card2, "退出手势", "底部边缘上滑退出当前软件", 0xF2FFFFFF);
        addRow(card2, "音频通道", "REMOTE_SUBMIX · 满幅输出", 0xF2FFFFFF);
        addRow(card2, "保活机制", "VDM 隐藏屏 30s 自愈", 0xF2FFFFFF);

        // Card 3: self-drawn UI roadmap.
        GlassPanel card3 = new GlassPanel(this);
        card3.setPadding(dp(18), dp(16), dp(18), dp(12));
        card3.setTintColor(0xFF9B6BFF);
        LinearLayout.LayoutParams c3lp = lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        c3lp.topMargin = dp(14);
        content.addView(card3, c3lp);
        card3.addView(text("自研界面扩展（规划中）", 15f, 0xF5FFFFFF, true));
        addRow(card3, "默认导航", "高德 / 百度地图 · 即将开放", 0xD8FFFFFF);
        addRow(card3, "默认音乐", "汽水 / Aura Play · 即将开放", 0xD8FFFFFF);
        addRow(card3, "布局主题", "分栏卡片 / 壁纸 · 即将开放", 0xD8FFFFFF);

        scroll.addView(content);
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

        LiquidBottomBar bar = new LiquidBottomBar(this);
        bar.setSelectedItem(2);
        bar.setOnItemSelectedListener(index -> {
            if (index == 0) {
                startActivity(new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP |
                                Intent.FLAG_ACTIVITY_SINGLE_TOP));
            } else if (index == 1) {
                startActivity(new Intent(this, WirelessActivity.class));
            } else if (index == 3) {
                startActivity(new Intent(this, LogActivity.class));
            }
        });
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        barLp.gravity = Gravity.BOTTOM;
        barLp.leftMargin = dp(20);
        barLp.rightMargin = dp(20);
        barLp.bottomMargin = dp(18);
        root.addView(bar, barLp);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSelector();
    }
}
