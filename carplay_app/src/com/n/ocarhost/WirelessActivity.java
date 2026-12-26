package com.n.ocarhost;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Reserved entry for the future wireless CarPlay transport. */
public class WirelessActivity extends Activity {
    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setLineSpacing(dp(4), 1f);
        return v;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(11, 15, 22));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(root);
        root.addView(text("无线连接", 26, Color.WHITE, true));
        TextView sub = text("预留入口 · 后续版本接入 Wi-Fi / 无线 CarPlay 通道",
                14, Color.rgb(143, 153, 168), false);
        sub.setPadding(0, dp(8), 0, dp(20));
        root.addView(sub);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(18));
        g.setColor(Color.rgb(22, 28, 38));
        card.setBackground(g);
        card.addView(text("当前版本：仅 USB 有线直连", 17, Color.WHITE, true));
        TextView body = text("无线入口已经预留，后续会在同一 APK 内加入：\n"
                + "• 手机热点/Wi-Fi Direct 发现车机\n"
                + "• 无线 AirPlay 会话与触控/音频通道\n"
                + "• 与有线模式共用状态、分辨率保护和悬浮返回按钮\n\n"
                + "目前点击下方按钮不会发起连接。", 14, Color.rgb(170, 181, 198), false);
        body.setPadding(0, dp(10), 0, dp(14));
        card.addView(body);
        Button placeholder = new Button(this);
        placeholder.setText("无线连接 · 开发中");
        placeholder.setAllCaps(false);
        placeholder.setTextColor(Color.rgb(120, 130, 145));
        placeholder.setEnabled(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.rgb(38, 45, 58));
        placeholder.setBackground(bg);
        card.addView(placeholder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button back = new Button(this);
        back.setText("返回");
        back.setAllCaps(false);
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        blp.topMargin = dp(18);
        root.addView(back, blp);

        setContentView(scroll);
    }
}
