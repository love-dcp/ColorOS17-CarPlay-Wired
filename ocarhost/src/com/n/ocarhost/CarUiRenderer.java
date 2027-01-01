package com.n.ocarhost;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Context-free renderer used when drawing directly into a MediaCodec input Surface. */
public final class CarUiRenderer {
    private static final String[] TITLES = {
            "地图", "音乐", "电话", "导航", "设置", "天气", "播客", "应用"
    };
    private static final String[] SUBTITLES = {
            "导航", "正在播放", "通话", "路线", "连接", "车外", "音频", "全部"
    };
    private static final int COLS = 4;
    private static final int ROWS = 2;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final SimpleDateFormat clock =
            new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final Typeface typeface;

    public CarUiRenderer() {
        Typeface tf = null;
        try {
            tf = Typeface.createFromFile("/system/fonts/NotoSansCJK-Regular.ttc");
        } catch (Throwable t) {
            Log.e("CARUI", "typeface file failed: " + t);
        }
        typeface = tf;
    }

    public boolean hasTypeface() {
        return typeface != null;
    }

    /** Text-free fallback used while bootstrapping direct encoder-surface rendering. */
    public void drawSimple(Canvas c, int w, int h) {
        if (w <= 0 || h <= 0) return;
        c.drawColor(0xFF080B10);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF0A0E14);
        c.drawRect(0, 0, w, 72, p);
        p.setColor(0xFF122236);
        c.drawRoundRect(new RectF(24, 88, w * 0.58f, h * 0.44f), 24, 24, p);
        p.setColor(0xFF101B29);
        c.drawRoundRect(new RectF(w * 0.60f, 88, w - 24, h * 0.44f), 24, 24, p);
        p.setColor(0xFF35D69A);
        c.drawCircle(64, 36, 10, p);
        p.setColor(0xFF142131);
        float left = 28, top = h * 0.48f, right = w - 28, bottom = h - 92;
        float gap = 14;
        float cw = (right - left - gap * 3) / 4;
        float ch = (bottom - top - gap) / 2;
        for (int i = 0; i < 8; i++) {
            float x = left + (i % 4) * (cw + gap);
            float y = top + (i / 4) * (ch + gap);
            c.drawRoundRect(new RectF(x, y, x + cw, y + ch), 18, 18, p);
        }
        p.setColor(0xFF0A0E14);
        c.drawRect(0, h - 76, w, h, p);
    }

    public void draw(Canvas c, int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (typeface != null) p.setTypeface(typeface);
        c.drawColor(0xFF080B10);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF0E1824);
        c.drawRect(0, 0, w, h, p);
        p.setColor(0xFF122236);
        r.set(24, 88, w * 0.58f, h * 0.44f);
        c.drawRoundRect(r, 24, 24, p);
        p.setColor(0xFF101B29);
        r.set(w * 0.60f, 88, w - 24, h * 0.44f);
        c.drawRoundRect(r, 24, 24, p);

        p.setColor(0xFF0A0E14);
        c.drawRect(0, 0, w, 72, p);
        p.setColor(0xFFB8C7D9);
        p.setTextSize(26);
        c.drawText("CarPlay", 32, 46, p);
        String t = clock.format(new Date());
        float tw = p.measureText(t);
        c.drawText(t, w - 32 - tw, 46, p);
        p.setColor(0xFF35D69A);
        c.drawCircle(w - 166, 36, 7, p);
        p.setColor(0xFF9FB0C4);
        p.setTextSize(20);
        c.drawText("已连接", w - 152, 44, p);

        drawMapCard(c, w, h);
        drawNowPlayingCard(c, w, h);
        drawGrid(c, w, h);

        p.setColor(0xFF0A0E14);
        c.drawRect(0, h - 76, w, h, p);
        p.setTextSize(23);
        String[] nav = {"主页", "地图", "媒体", "电话", "设置"};
        float cell = w / (float) nav.length;
        for (int i = 0; i < nav.length; i++) {
            p.setColor(i == 0 ? 0xFF35D69A : 0xFF7E91A8);
            float x = i * cell + cell / 2 - p.measureText(nav[i]) / 2;
            c.drawText(nav[i], x, h - 28, p);
        }
    }

    private void drawMapCard(Canvas c, int w, int h) {
        p.setColor(0xFFD8E4F2);
        p.setTextSize(30);
        c.drawText("地图", 48, 140, p);
        p.setColor(0xFF93A8BF);
        p.setTextSize(22);
        c.drawText("未启动导航", 48, 180, p);
        p.setColor(0xFF1F6ED4);
        p.setStrokeWidth(12);
        p.setStyle(Paint.Style.STROKE);
        c.drawLine(80, h * 0.34f, w * 0.30f, h * 0.30f, p);
        c.drawLine(w * 0.30f, h * 0.30f, w * 0.42f, h * 0.36f, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF35D69A);
        c.drawCircle(w * 0.42f, h * 0.36f, 12, p);
    }

    /** Original CarPlay BouncingBars.caml: 5 bars, 0.5s autoreverse, offsets 0/.5/.32/.5/.1. */
    public static void drawBouncingBars(Canvas c, float x, float y, float scale, long nowMs) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF5AC8FA);
        float phase = (nowMs % 500L) / 500f;
        if (phase > 0.5f) phase = 1f - phase;
        float[] offset = {0f, 0.5f, 0.32f, 0.5f, 0.1f};
        for (int i = 0; i < 5; i++) {
            float q = (phase + offset[i]) % 1f;
            if (q > 0.5f) q = 1f - q;
            float h = (16f + (34f - 16f) * (q * 2f)) * scale;
            float bx = x + (2f + i * 7f) * scale;
            c.drawRoundRect(new RectF(bx, y, bx + 4f * scale, y + h),
                    2f * scale, 2f * scale, p);
        }
    }

    private void drawNowPlayingCard(Canvas c, int w, int h) {
        float x = w * 0.60f + 24;
        p.setColor(0xFFD8E4F2);
        p.setTextSize(30);
        c.drawText("正在播放", x, 140, p);
        p.setColor(0xFF93A8BF);
        p.setTextSize(22);
        c.drawText("未播放媒体", x, 180, p);
        p.setColor(0xFF26384C);
        c.drawRoundRect(new RectF(x, 220, w - 48, 270), 18, 18, p);
        p.setColor(0xFF35D69A);
        c.drawRoundRect(new RectF(x, 228, x + 48, 262), 12, 12, p);
        drawBouncingBars(c, x + 30, 320, 1.5f, System.currentTimeMillis());
    }

    private void drawGrid(Canvas c, int w, int h) {
        float left = 28, top = h * 0.48f, right = w - 28, bottom = h - 92;
        float gap = 14;
        float cw = (right - left - gap * (COLS - 1)) / COLS;
        float ch = (bottom - top - gap * (ROWS - 1)) / ROWS;
        for (int i = 0; i < COLS * ROWS; i++) {
            int col = i % COLS, row = i / COLS;
            float x = left + col * (cw + gap);
            float y = top + row * (ch + gap);
            r.set(x, y, x + cw, y + ch);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF142131);
            c.drawRoundRect(r, 18, 18, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1);
            p.setColor(0xFF26384C);
            c.drawRoundRect(r, 18, 18, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFD8E4F2);
            p.setTextSize(26);
            c.drawText(TITLES[i], x + 22, y + ch * 0.46f, p);
            p.setColor(0xFF8297AE);
            p.setTextSize(19);
            c.drawText(SUBTITLES[i], x + 22, y + ch * 0.68f, p);
        }
    }
}
