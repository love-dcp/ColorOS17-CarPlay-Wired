package com.n.ocarhost;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Reserved liquid-glass entry for the future wireless transport. */
public class WirelessActivity extends Activity {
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
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(52), dp(46));
        blp.rightMargin = dp(12);
        header.addView(back, blp);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = text("无线连接", 25f, 0xF5FFFFFF, true);
        titles.addView(title);
        TextView tiny = text("L I Q U I D   L I N K   ·   R E S E R V E D", 9.5f,
                0x88FFFFFF, false);
        tiny.setLetterSpacing(0.12f);
        titles.addView(tiny);
        header.addView(titles);
        content.addView(header);

        // Large tappable glass orb.
        LiquidButton wirelessOrb = new LiquidButton(this);
        wirelessOrb.setGlassStyle(0xFF00C6FF);
        wirelessOrb.setIconKind(LiquidIcons.WIFI);
        wirelessOrb.setLabel("无线通道 · 预留");
        wirelessOrb.setTextSizeSp(13f);
        wirelessOrb.setOnClickListener(v -> Toast.makeText(this,
                "无线连接将在后续版本接入", Toast.LENGTH_SHORT).show());
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(dp(176), dp(176));
        olp.gravity = Gravity.CENTER_HORIZONTAL;
        olp.topMargin = dp(18);
        content.addView(wirelessOrb, olp);

        TextView hint = text("Wi-Fi 发现 · 无线 AirPlay · 音频与触控通道", 13f,
                0xA8FFFFFF, false);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        content.addView(hint, hlp);

        GlassPanel plan = new GlassPanel(this);
        plan.setPadding(dp(18), dp(16), dp(18), dp(14));
        plan.setTintColor(0xFF00C6FF);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(18);
        plan.addView(text("后续接入", 15f, 0xF5FFFFFF, true));
        String[] lines = new String[]{
                "手机热点 / Wi-Fi Direct 自动发现车机",
                "无线 AirPlay 会话与 H.264 视频通道",
                "音频采集、触控与悬浮返回按钮",
                "和有线模式共用分辨率保护与日志"
        };
        for (String line : lines) {
            TextView row = text("  ·  " + line, 13f, 0xB8FFFFFF, false);
            row.setPadding(0, dp(8), 0, 0);
            plan.addView(row);
        }
        content.addView(plan, plp);

        GlassPanel now = new GlassPanel(this);
        now.setPadding(dp(18), dp(14), dp(18), dp(14));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(14);
        now.addView(text("当前版本", 13f, 0xA8FFFFFF, true));
        TextView cur = text("仅 USB 有线直连。无线入口已经预留，点击上方圆球不会发起连接。",
                13f, 0xC8FFFFFF, false);
        cur.setPadding(0, dp(6), 0, 0);
        now.addView(cur);
        content.addView(now, nlp);

        scroll.addView(content);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LiquidBottomBar bar = new LiquidBottomBar(this);
        bar.setSelectedItem(2);
        bar.setOnItemSelectedListener(index -> {
            if (index == 0) {
                startActivity(new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP |
                                Intent.FLAG_ACTIVITY_SINGLE_TOP));
            } else if (index == 1) {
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
}
