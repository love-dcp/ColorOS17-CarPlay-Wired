package com.n.carplayui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.util.Calendar;

/**
 * CarPlay-style landscape home UI captured by the phone's screenrecord and
 * streamed to the head unit as the AirPlay screen stream.
 */
public class CarPlayHomeActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        setContentView(new CarPlayHomeView(this));
        hideSystemUi();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars()
                        | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                return;
            }
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private static class CarPlayHomeView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Typeface tfLight = Typeface.create("sans-serif-light", Typeface.NORMAL);
        private final Typeface tfReg = Typeface.create("sans-serif", Typeface.NORMAL);
        private final Typeface tfMed = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        private final Typeface tfBold = Typeface.create("sans-serif", Typeface.BOLD);

        CarPlayHomeView(Context context) {
            super(context);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }

        @Override
        protected void onDraw(Canvas c) {
            final int W = getWidth();
            final int H = getHeight();
            // Background fill.
            p.setShader(new LinearGradient(0, 0, 0, H, 0xFF10141B, 0xFF07090D, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            c.drawRect(0, 0, W, H, p);

            float sc = Math.min(W / 1280f, H / 720f);
            float ox = (W - 1280f * sc) / 2f;
            float oy = (H - 720f * sc) / 2f;
            c.save();
            c.translate(ox, oy);
            c.scale(sc, sc);
            drawSidebar(c);
            drawStatus(c);
            drawGrid(c);
            drawPageDots(c);
            c.restore();

            // Keep the clock fresh and produce one lightweight frame per second.
            postInvalidateDelayed(1000);
        }

        private void fillRound(Canvas c, float x, float y, float w, float h, float r, int color) {
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            c.drawRoundRect(new RectF(x, y, x + w, y + h), r, r, p);
        }

        private void txt(Canvas c, String s, float x, float yCenter, float size,
                         int color, Typeface tf, Paint.Align align) {
            text.setTypeface(tf);
            text.setTextSize(size);
            text.setColor(color);
            text.setTextAlign(align);
            Paint.FontMetrics fm = text.getFontMetrics();
            float baseline = yCenter - (fm.ascent + fm.descent) / 2f;
            c.drawText(s, x, baseline, text);
        }

        private void drawSidebar(Canvas c) {
            // Left panel.
            p.setShader(new LinearGradient(0, 0, 320, 0, 0xFF1B1F27, 0xFF0D1015, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            c.drawRect(0, 0, 300, 720, p);
            p.setShader(null);
            p.setColor(0x1AFFFFFF);
            c.drawRect(299, 0, 300, 720, p);

            Calendar cal = Calendar.getInstance();
            int hh = cal.get(Calendar.HOUR_OF_DAY);
            int mm = cal.get(Calendar.MINUTE);
            String sep = (cal.get(Calendar.SECOND) % 2 == 0) ? ":" : " ";
            String clock = String.format("%02d%s%02d", hh, sep, mm);
            txt(c, clock, 42, 122, 76, 0xFFF4F6FA, tfLight, Paint.Align.LEFT);

            String[] wd = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
            String date = (cal.get(Calendar.MONTH) + 1) + "月"
                    + cal.get(Calendar.DAY_OF_MONTH) + "日 " + wd[cal.get(Calendar.DAY_OF_WEEK) - 1];
            txt(c, date, 46, 182, 21, 0xFFC9CED8, tfReg, Paint.Align.LEFT);

            // Weather line.
            txt(c, "9°", 46, 238, 34, 0xFFFFFFFF, tfMed, Paint.Align.LEFT);
            txt(c, "晴   开平市", 106, 240, 20, 0xFFAEB5C2, tfReg, Paint.Align.LEFT);

            p.setColor(0x26FFFFFF);
            c.drawRect(40, 280, 260, 281, p);

            txt(c, "最近使用", 46, 316, 17, 0xFF8D96A6, tfMed, Paint.Align.LEFT);

            // Three recent app icons stacked vertically.
            drawIcon(c, "map", 46, 348, 78);
            drawIcon(c, "music", 46, 444, 78);
            drawIcon(c, "phone", 46, 540, 78);

            txt(c, "CarPlay", 46, 676, 18, 0xFF6F7786, tfMed, Paint.Align.LEFT);
        }

        private void drawStatus(Canvas c) {
            // Signal bars.
            float bx = 1096, by = 44;
            for (int i = 0; i < 4; i++) {
                float h = 6 + i * 4;
                fillRound(c, bx + i * 8, by - h, 5, h, 1.5f, 0xFFE8ECF2);
            }
            txt(c, "5G", bx + 38, by - 9, 16, 0xFFE8ECF2, tfMed, Paint.Align.LEFT);

            // Wi-Fi arcs.
            float wx = 1180, wy = 44;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3.2f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(0xFFE8ECF2);
            c.drawArc(new RectF(wx - 14, wy - 10, wx + 14, wy + 18), -135, 90, false, p);
            c.drawArc(new RectF(wx - 9, wy - 3, wx + 9, wy + 15), -135, 90, false, p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(wx, wy + 11, 2.6f, p);

            // Battery outline + level.
            fillRound(c, 1214, 26, 44, 22, 5, 0x00000000);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.4f);
            p.setColor(0xFFDDE2EA);
            c.drawRoundRect(new RectF(1214, 25, 1258, 47), 5, 5, p);
            p.setStyle(Paint.Style.FILL);
            c.drawRoundRect(new RectF(1259, 31, 1262, 41), 1.5f, 1.5f, p);
            fillRound(c, 1218, 29, 30, 14, 3, 0xFF34C759);
        }

        private void drawGrid(Canvas c) {
            // 4 columns x 2 rows, centered in the main area right of the sidebar.
            final String[] names = {"地图", "音乐", "电话", "信息", "播客", "有声书", "日历", "设置"};
            final String[] kinds = {"map", "music", "phone", "msg", "podcast", "book", "calendar", "settings"};
            float areaLeft = 320, areaRight = 1280;
            float cellW = (areaRight - areaLeft) / 4f;
            float rowY[] = {232, 478};
            for (int i = 0; i < 8; i++) {
                int row = i / 4;
                int col = i % 4;
                float cx = areaLeft + cellW * (col + 0.5f) - 20;
                float cy = rowY[row];
                drawIcon(c, kinds[i], cx - 66, cy - 82, 132);
                txt(c, names[i], cx, cy + 82, 22, 0xFFF1F4F9, tfMed, Paint.Align.CENTER);
            }
        }

        private void drawPageDots(Canvas c) {
            float cx = 780, y = 678;
            for (int i = 0; i < 3; i++) {
                p.setShader(null);
                p.setColor(i == 0 ? 0xFFF2F4F8 : 0xFF4A515E);
                c.drawCircle(cx + (i - 1) * 20, y, i == 0 ? 4.2f : 3.4f, p);
            }
        }

        private void drawIcon(Canvas c, String kind, float x, float y, float sz) {
            float r = sz * 0.235f;
            p.setShader(null);
            // Soft shadow.
            p.setColor(0x55000000);
            c.drawRoundRect(new RectF(x + 2, y + 6, x + sz + 2, y + sz + 6), r, r, p);

            if ("calendar".equals(kind)) {
                fillRound(c, x, y, sz, sz, r, 0xFFF6F7F9);
            } else {
                int[] cols = gradientFor(kind);
                p.setShader(new LinearGradient(x, y, x + sz, y + sz, cols[0], cols[1],
                        Shader.TileMode.CLAMP));
                c.drawRoundRect(new RectF(x, y, x + sz, y + sz), r, r, p);
                p.setShader(null);
            }

            float cx = x + sz / 2f, cy = y + sz / 2f;
            if ("map".equals(kind)) {
                // Park, roads and navigation arrow.
                p.setColor(0xFF2F8F63);
                c.drawRoundRect(new RectF(x, y + sz * 0.55f, x + sz, y + sz), r, r, p);
                // cover top corners restored by clip not needed: overlay rounded square base first
                fillRound(c, x, y + sz * 0.55f, sz, sz * 0.45f, r, 0xFF2F8F63);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(sz * 0.075f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setColor(0xFFE9F0D8);
                Path road = new Path();
                road.moveTo(x + sz * 0.10f, y + sz * 0.72f);
                road.lineTo(x + sz * 0.42f, y + sz * 0.48f);
                road.lineTo(x + sz * 0.90f, y + sz * 0.30f);
                c.drawPath(road, p);
                p.setStyle(Paint.Style.FILL);
                // Navigation arrow.
                p.setColor(0xFF2E7CF6);
                Path arrow = new Path();
                arrow.moveTo(cx + sz * 0.10f, cy - sz * 0.10f);
                arrow.lineTo(cx + sz * 0.32f, cy + sz * 0.28f);
                arrow.lineTo(cx + sz * 0.12f, cy + sz * 0.20f);
                arrow.lineTo(cx - sz * 0.03f, cy + sz * 0.30f);
                arrow.close();
                c.drawPath(arrow, p);
            } else if ("music".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                p.setStyle(Paint.Style.FILL);
                float noteH = sz * 0.36f;
                // Two note heads and stems + beam.
                c.drawCircle(cx - sz * 0.17f, cy + sz * 0.16f, sz * 0.095f, p);
                c.drawCircle(cx + sz * 0.17f, cy + sz * 0.10f, sz * 0.095f, p);
                p.setStrokeWidth(sz * 0.055f);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStyle(Paint.Style.STROKE);
                c.drawLine(cx - sz * 0.07f, cy + sz * 0.12f, cx - sz * 0.07f, cy - noteH * 0.62f, p);
                c.drawLine(cx + sz * 0.27f, cy + sz * 0.06f, cx + sz * 0.27f, cy - noteH * 0.78f, p);
                p.setStrokeWidth(sz * 0.08f);
                c.drawLine(cx - sz * 0.07f, cy - noteH * 0.62f, cx + sz * 0.27f, cy - noteH * 0.78f, p);
                p.setStyle(Paint.Style.FILL);
            } else if ("phone".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(sz * 0.11f);
                p.setStrokeCap(Paint.Cap.ROUND);
                c.drawArc(new RectF(cx - sz * 0.24f, cy - sz * 0.24f, cx + sz * 0.24f, cy + sz * 0.24f),
                        -62, 236, false, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFFFFFFFF);
                // Receiver ends.
                c.save();
                c.rotate(-42, cx - sz * 0.20f, cy - sz * 0.20f);
                fillRound(c, cx - sz * 0.30f, cy - sz * 0.33f, sz * 0.17f, sz * 0.13f, sz * 0.05f, 0xFFFFFFFF);
                c.restore();
                c.save();
                c.rotate(-42, cx + sz * 0.20f, cy + sz * 0.20f);
                fillRound(c, cx + sz * 0.13f, cy + sz * 0.20f, sz * 0.17f, sz * 0.13f, sz * 0.05f, 0xFFFFFFFF);
                c.restore();
            } else if ("msg".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                Path bubble = new Path();
                bubble.addRoundRect(new RectF(cx - sz * 0.27f, cy - sz * 0.23f, cx + sz * 0.27f, cy + sz * 0.17f),
                        sz * 0.11f, sz * 0.11f, Path.Direction.CW);
                bubble.moveTo(cx - sz * 0.17f, cy + sz * 0.14f);
                bubble.lineTo(cx - sz * 0.20f, cy + sz * 0.30f);
                bubble.lineTo(cx - sz * 0.06f, cy + sz * 0.16f);
                c.drawPath(bubble, p);
                p.setColor(0xFF27AE4B);
                c.drawCircle(cx - sz * 0.12f, cy - sz * 0.03f, sz * 0.035f, p);
                c.drawCircle(cx, cy - sz * 0.03f, sz * 0.035f, p);
                c.drawCircle(cx + sz * 0.12f, cy - sz * 0.03f, sz * 0.035f, p);
            } else if ("podcast".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(sz * 0.055f);
                p.setStrokeCap(Paint.Cap.ROUND);
                c.drawArc(new RectF(cx - sz * 0.23f, cy - sz * 0.23f, cx + sz * 0.23f, cy + sz * 0.23f),
                        45, 90, false, p);
                c.drawArc(new RectF(cx - sz * 0.23f, cy - sz * 0.23f, cx + sz * 0.23f, cy + sz * 0.23f),
                        225, 90, false, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(cx, cy - sz * 0.05f, sz * 0.075f, p);
                fillRound(c, cx - sz * 0.055f, cy - sz * 0.02f, sz * 0.11f, sz * 0.22f, sz * 0.055f, 0xFFFFFFFF);
                p.setStyle(Paint.Style.STROKE);
                c.drawArc(new RectF(cx - sz * 0.13f, cy + sz * 0.05f, cx + sz * 0.13f, cy + sz * 0.31f),
                        200, 140, false, p);
                p.setStyle(Paint.Style.FILL);
            } else if ("book".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                // Open book: two page shapes.
                Path left = new Path();
                left.moveTo(cx - sz * 0.30f, cy - sz * 0.18f);
                left.quadTo(cx - sz * 0.16f, cy - sz * 0.23f, cx, cy - sz * 0.13f);
                left.lineTo(cx, cy + sz * 0.24f);
                left.quadTo(cx - sz * 0.16f, cy + sz * 0.14f, cx - sz * 0.30f, cy + sz * 0.18f);
                left.close();
                c.drawPath(left, p);
                Path right = new Path();
                right.moveTo(cx + sz * 0.30f, cy - sz * 0.18f);
                right.quadTo(cx + sz * 0.16f, cy - sz * 0.23f, cx, cy - sz * 0.13f);
                right.lineTo(cx, cy + sz * 0.24f);
                right.quadTo(cx + sz * 0.16f, cy + sz * 0.14f, cx + sz * 0.30f, cy + sz * 0.18f);
                right.close();
                c.drawPath(right, p);
            } else if ("calendar".equals(kind)) {
                txt(c, "周六", cx, cy - sz * 0.22f, sz * 0.16f, 0xFFE23B3B, tfMed, Paint.Align.CENTER);
                txt(c, "26", cx, cy + sz * 0.07f, sz * 0.40f, 0xFF1B1D22, tfLight, Paint.Align.CENTER);
            } else if ("settings".equals(kind)) {
                p.setColor(0xFFFFFFFF);
                p.setStyle(Paint.Style.FILL);
                float rr = sz * 0.20f;
                for (int i = 0; i < 8; i++) {
                    c.save();
                    c.rotate(i * 45f, cx, cy);
                    c.drawRoundRect(new RectF(cx - sz * 0.045f, cy - rr - sz * 0.10f,
                            cx + sz * 0.045f, cy - rr + sz * 0.10f), sz * 0.025f, sz * 0.025f, p);
                    c.restore();
                }
                c.drawCircle(cx, cy, rr, p);
                p.setColor(gradientFor("settings")[0]);
                c.drawCircle(cx, cy, rr * 0.45f, p);
            }
        }

        private int[] gradientFor(String kind) {
            if ("map".equals(kind)) return new int[]{0xFF3F9BE8, 0xFF1F6EBD};
            if ("music".equals(kind)) return new int[]{0xFFFF435C, 0xFFE51E44};
            if ("phone".equals(kind)) return new int[]{0xFF41D36A, 0xFF23A649};
            if ("msg".equals(kind)) return new int[]{0xFF55D96B, 0xFF2DBD4B};
            if ("podcast".equals(kind)) return new int[]{0xFFB366FF, 0xFF7E3FE0};
            if ("book".equals(kind)) return new int[]{0xFFFFB340, 0xFFF08A12};
            if ("calendar".equals(kind)) return new int[]{0xFFF6F7F9, 0xFFDDE1E8};
            return new int[]{0xFF9AA0A8, 0xFF6C727A};
        }
    }
}
