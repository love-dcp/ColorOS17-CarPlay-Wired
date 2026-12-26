package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

/** Floating liquid-glass bottom bar with three interactive items. */
public class LiquidBottomBar extends View {
    public interface OnItemSelectedListener {
        void onItemSelected(int index);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF rect = new RectF();
    private final RectF indicator = new RectF();

    private static final String[] LABELS = new String[]{"连接", "日志", "无线"};
    private static final int[] ICONS = new int[]{
            LiquidIcons.LINK, LiquidIcons.LIST, LiquidIcons.WIFI};
    private final float[] press = new float[]{0f, 0f, 0f};
    private int selected = 0;
    private int pressedItem = -1;
    private float touchX;
    private float touchY;
    private OnItemSelectedListener listener;

    public LiquidBottomBar(Context context) {
        super(context);
        setClickable(true);
        textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        textPaint.setTextAlign(Paint.Align.CENTER);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        setElevation(dp(16));
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() * 0.5f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        if (Build.VERSION.SDK_INT >= 28) {
            setOutlineSpotShadowColor(0x99000000);
            setOutlineAmbientShadowColor(0x55000000);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setOnItemSelectedListener(OnItemSelectedListener l) {
        listener = l;
    }

    public void setSelectedItem(int index) {
        if (index < 0 || index > 2) return;
        selected = index;
        invalidate();
    }

    private int itemAt(float x) {
        int w = getWidth();
        if (w <= 0 || x < 0 || x >= w) return -1;
        return Math.min(2, (int) (x / (w / 3f)));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                touchX = e.getX();
                touchY = e.getY();
                pressedItem = itemAt(touchX);
                if (pressedItem >= 0) {
                    pressedItem = Math.max(0, Math.min(2, pressedItem));
                    press[pressedItem] = 1f;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                touchX = e.getX();
                touchY = e.getY();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP: {
                int up = itemAt(e.getX());
                int old = pressedItem;
                if (old >= 0) {
                    press[old] = 0f;
                    pressedItem = -1;
                }
                if (up >= 0 && up == old) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    performClick();
                    if (listener != null) listener.onItemSelected(up);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                if (pressedItem >= 0) press[pressedItem] = 0f;
                pressedItem = -1;
                invalidate();
                return true;
            }
            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h * 0.5f;
        rect.set(0, 0, w, h);
        clip.reset();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(clip);
        paint.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0x52FFFFFF, 0x20FFFFFF, 0x16FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0x442A8FFF, 0x12000000, 0x221B36FF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(new LinearGradient(0, 0, 0, h * 0.5f,
                0x54FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h * 0.5f, paint);
        paint.setShader(new RadialGradient(w * 0.18f, h * 0.12f, w * 0.55f,
                new int[]{0x58FFFFFF, 0x10FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(new LinearGradient(0, h * 0.55f, 0, h,
                0x00000000, 0x33000000, Shader.TileMode.CLAMP));
        canvas.drawRect(0, h * 0.35f, w, h, paint);
        canvas.restore();

        // Glass rim.
        strokePaint.setStrokeWidth(dp(1.1f));
        strokePaint.setShader(new LinearGradient(0, 0, w, h,
                new int[]{0xB0FFFFFF, 0x38FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(0.6f, 0.6f, w - 0.6f, h - 0.6f, r, r, strokePaint);

        float itemW = w / 3f;
        // Selected glass capsule.
        int si = Math.max(0, Math.min(2, selected));
        float in = dp(7);
        float selTop = dp(7);
        float selBottom = h - dp(7);
        float selLeft = si * itemW + dp(5);
        float selRight = (si + 1) * itemW - dp(5);
        indicator.set(selLeft, selTop, selRight, selBottom);
        float selR = (selBottom - selTop) * 0.5f;
        paint.setShader(new LinearGradient(selLeft, selTop, selRight, selBottom,
                new int[]{0x3DFFFFFF, 0x1AFFFFFF}, null, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(indicator, selR, selR, paint);
        strokePaint.setStrokeWidth(dp(1f));
        strokePaint.setColor(0x66FFFFFF);
        strokePaint.setShader(null);
        canvas.drawRoundRect(indicator, selR, selR, strokePaint);

        for (int i = 0; i < 3; i++) {
            float cx = itemW * i + itemW * 0.5f;
            float scale = 1f - 0.07f * press[i];
            canvas.save();
            canvas.scale(scale, scale, cx, h * 0.5f);
            boolean sel = i == selected;
            int col = sel ? 0xF2FFFFFF : 0x99FFFFFF;
            float iconSize = dp(23);
            LiquidIcons.draw(canvas, ICONS[i], cx, h * 0.38f, iconSize * 0.92f,
                    col, dp(1.8f));
            textPaint.setColor(col);
            textPaint.setTextSize(dp(11.5f));
            textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
            canvas.drawText(LABELS[i], cx, h * 0.76f, textPaint);
            if (press[i] > 0.02f) {
                paint.setShader(new RadialGradient(touchX, touchY, itemW * 0.55f,
                        new int[]{Color.argb((int) (80 * press[i]), 255, 255, 255), 0x00FFFFFF},
                        new float[]{0f, 1f}, Shader.TileMode.CLAMP));
                canvas.drawCircle(cx, h * 0.5f, itemW * 0.55f, paint);
            }
            canvas.restore();
        }
        paint.setShader(null);
        strokePaint.setShader(null);
    }
}
