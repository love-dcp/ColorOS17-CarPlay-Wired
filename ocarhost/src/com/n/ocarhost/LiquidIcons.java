package com.n.ocarhost;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/** Small hand-drawn line icons used by the liquid-glass controls. */
public final class LiquidIcons {
    public static final int LINK = 1;
    public static final int LIST = 2;
    public static final int WIFI = 3;
    public static final int SHIELD = 4;
    public static final int POWER = 5;
    public static final int BACK = 6;
    public static final int REFRESH = 7;
    public static final int PLAY = 8;
    public static final int DASHBOARD = 9;

    private LiquidIcons() {
    }

    public static void draw(Canvas canvas, int kind, float cx, float cy, float size,
                            int color, float stroke) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(stroke);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        float s = size;
        switch (kind) {
            case LINK: {
                canvas.save();
                canvas.rotate(-38f, cx, cy);
                RectF a = new RectF(cx - s * 0.62f, cy - s * 0.20f,
                        cx + s * 0.10f, cy + s * 0.20f);
                RectF b = new RectF(cx - s * 0.10f, cy - s * 0.20f,
                        cx + s * 0.62f, cy + s * 0.20f);
                canvas.drawRoundRect(a, s * 0.2f, s * 0.2f, p);
                canvas.drawRoundRect(b, s * 0.2f, s * 0.2f, p);
                canvas.restore();
                break;
            }
            case LIST: {
                for (int i = -1; i <= 1; i++) {
                    float y = cy + i * s * 0.34f;
                    canvas.drawCircle(cx - s * 0.52f, y, stroke * 0.75f, p);
                    canvas.drawLine(cx - s * 0.26f, y, cx + s * 0.58f, y, p);
                }
                break;
            }
            case WIFI: {
                float left = cx - s * 0.62f;
                for (int i = 0; i < 3; i++) {
                    float r = s * (0.28f + i * 0.28f);
                    RectF rf = new RectF(cx - r, cy - r + s * 0.56f,
                            cx + r, cy + r + s * 0.56f);
                    canvas.drawArc(rf, 225f, 90f, false, p);
                }
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + s * 0.55f, stroke * 1.1f, p);
                break;
            }
            case SHIELD: {
                Path path = new Path();
                path.moveTo(cx, cy - s * 0.66f);
                path.lineTo(cx + s * 0.52f, cy - s * 0.40f);
                path.lineTo(cx + s * 0.44f, cy + s * 0.16f);
                path.quadTo(cx + s * 0.32f, cy + s * 0.52f, cx, cy + s * 0.70f);
                path.quadTo(cx - s * 0.32f, cy + s * 0.52f, cx - s * 0.44f, cy + s * 0.16f);
                path.lineTo(cx - s * 0.52f, cy - s * 0.40f);
                path.close();
                canvas.drawPath(path, p);
                canvas.drawLine(cx - s * 0.16f, cy, cx + s * 0.16f, cy, p);
                canvas.drawLine(cx, cy - s * 0.16f, cx, cy + s * 0.16f, p);
                break;
            }
            case POWER: {
                RectF rf = new RectF(cx - s * 0.56f, cy - s * 0.52f,
                        cx + s * 0.56f, cy + s * 0.60f);
                canvas.drawArc(rf, -55f, 290f, false, p);
                canvas.drawLine(cx, cy - s * 0.70f, cx, cy - s * 0.10f, p);
                break;
            }
            case BACK: {
                canvas.drawLine(cx + s * 0.34f, cy - s * 0.52f,
                        cx - s * 0.28f, cy, p);
                canvas.drawLine(cx - s * 0.28f, cy,
                        cx + s * 0.34f, cy + s * 0.52f, p);
                canvas.drawLine(cx - s * 0.26f, cy, cx + s * 0.62f, cy, p);
                break;
            }
            case REFRESH: {
                RectF rf = new RectF(cx - s * 0.52f, cy - s * 0.52f,
                        cx + s * 0.52f, cy + s * 0.52f);
                canvas.drawArc(rf, -50f, 290f, false, p);
                Path arrow = new Path();
                arrow.moveTo(cx + s * 0.58f, cy - s * 0.30f);
                arrow.lineTo(cx + s * 0.20f, cy - s * 0.42f);
                arrow.lineTo(cx + s * 0.46f, cy - s * 0.04f);
                canvas.drawPath(arrow, p);
                break;
            }
            case PLAY: {
                Path path = new Path();
                path.moveTo(cx - s * 0.34f, cy - s * 0.52f);
                path.lineTo(cx + s * 0.56f, cy);
                path.lineTo(cx - s * 0.34f, cy + s * 0.52f);
                path.close();
                canvas.drawPath(path, p);
                break;
            }
            case DASHBOARD: {
                float cell = s * 0.42f;
                float off = s * 0.27f;
                float corner = cell * 0.28f;
                for (int ix = -1; ix <= 1; ix += 2) {
                    for (int iy = -1; iy <= 1; iy += 2) {
                        float kx = cx + ix * off;
                        float ky = cy + iy * off;
                        RectF rf = new RectF(kx - cell * 0.5f, ky - cell * 0.5f,
                                kx + cell * 0.5f, ky + cell * 0.5f);
                        canvas.drawRoundRect(rf, corner, corner, p);
                    }
                }
                break;
            }
            default:
                break;
        }
    }
}
