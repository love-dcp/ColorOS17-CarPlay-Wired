package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

/** Floating liquid-glass bottom bar with four interactive items. */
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
    private final Matrix matrix = new Matrix();

    private LinearGradient baseShader;
    private LinearGradient blueShader;
    private LinearGradient topShader;
    private RadialGradient bloomShader;
    private LinearGradient bottomShader;
    private LinearGradient rimShader;
    private final LinearGradient[] selectedShaders = new LinearGradient[4];
    private RadialGradient pressGlowShader;
    private int builtW = -1, builtH = -1;

    private static final String[] LABELS = new String[]{"连接", "无线", "车机", "日志"};
    private static final int[] ICONS = new int[]{
            LiquidIcons.LINK, LiquidIcons.WIFI, LiquidIcons.DASHBOARD, LiquidIcons.LIST};
    private final float[] press = new float[]{0f, 0f, 0f, 0f};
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
        // No elevation/shadow pass: §2.1 prefers pure HWUI fills.
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() * 0.5f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void buildShaders(int w, int h) {
        baseShader = new LinearGradient(0, 0, w, h,
                new int[]{0x52FFFFFF, 0x20FFFFFF, 0x16FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        blueShader = new LinearGradient(0, 0, w, h,
                new int[]{0x442A8FFF, 0x12000000, 0x221B36FF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        topShader = new LinearGradient(0, 0, 0, h * 0.5f,
                0x54FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        bloomShader = new RadialGradient(w * 0.18f, h * 0.12f, w * 0.55f,
                new int[]{0x58FFFFFF, 0x10FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.4f, 1f}, Shader.TileMode.CLAMP);
        bottomShader = new LinearGradient(0, h * 0.55f, 0, h,
                0x00000000, 0x33000000, Shader.TileMode.CLAMP);
        rimShader = new LinearGradient(0, 0, w, h,
                new int[]{0xB0FFFFFF, 0x38FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
        float itemW = w / 4f;
        for (int i = 0; i < 4; i++) {
            float left = i * itemW + dp(5);
            float right = (i + 1) * itemW - dp(5);
            selectedShaders[i] = new LinearGradient(left, dp(7), right, h - dp(7),
                    new int[]{0x3DFFFFFF, 0x1AFFFFFF}, null, Shader.TileMode.CLAMP);
        }
        pressGlowShader = new RadialGradient(0f, 0f, 1f,
                new int[]{0x50FFFFFF, 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        builtW = w;
        builtH = h;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) buildShaders(w, h);
    }

    public void setOnItemSelectedListener(OnItemSelectedListener l) {
        listener = l;
    }

    public void setSelectedItem(int index) {
        if (index < 0 || index > 3) return;
        selected = index;
        invalidate();
    }

    private int itemAt(float x) {
        int w = getWidth();
        if (w <= 0 || x < 0 || x >= w) return -1;
        return Math.min(3, (int) (x / (w / 4f)));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                touchX = e.getX();
                touchY = e.getY();
                pressedItem = itemAt(touchX);
                if (pressedItem >= 0) {
                    pressedItem = Math.max(0, Math.min(3, pressedItem));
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
        if (builtW != w || builtH != h) buildShaders(w, h);
        float r = h * 0.5f;
        rect.set(0, 0, w, h);
        clip.reset();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(clip);
        paint.setStyle(Paint.Style.FILL);
        // Deep frosted dark glass base so page content never bleeds through
        // sharply while the Liquid Glass specular layers stay on top.
        paint.setShader(null);
        paint.setColor(0xEB101420);
        paint.setAlpha(255);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(baseShader);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(blueShader);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(topShader);
        canvas.drawRect(0, 0, w, h * 0.5f, paint);
        paint.setShader(bloomShader);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(bottomShader);
        canvas.drawRect(0, h * 0.35f, w, h, paint);
        canvas.restore();

        strokePaint.setStrokeWidth(dp(1.1f));
        strokePaint.setShader(rimShader);
        canvas.drawRoundRect(0.6f, 0.6f, w - 0.6f, h - 0.6f, r, r, strokePaint);

        float itemW = w / 4f;
        int si = Math.max(0, Math.min(3, selected));
        float in = dp(7);
        float selTop = dp(7);
        float selBottom = h - dp(7);
        float selLeft = si * itemW + dp(5);
        float selRight = (si + 1) * itemW - dp(5);
        indicator.set(selLeft, selTop, selRight, selBottom);
        float selR = (selBottom - selTop) * 0.5f;
        paint.setShader(selectedShaders[si]);
        canvas.drawRoundRect(indicator, selR, selR, paint);
        strokePaint.setStrokeWidth(dp(1f));
        strokePaint.setColor(0x66FFFFFF);
        strokePaint.setShader(null);
        canvas.drawRoundRect(indicator, selR, selR, strokePaint);

        for (int i = 0; i < 4; i++) {
            float cx = itemW * i + itemW * 0.5f;
            float scale = 1f - 0.07f * press[i];
            canvas.save();
            canvas.scale(scale, scale, cx, h * 0.5f);
            boolean sel = i == selected;
            int col = sel ? 0xF2FFFFFF : 0x99FFFFFF;
            float iconSize = dp(21);
            LiquidIcons.draw(canvas, ICONS[i], cx, h * 0.38f, iconSize * 0.92f,
                    col, dp(1.8f));
            textPaint.setColor(col);
            textPaint.setTextSize(dp(11f));
            textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
            canvas.drawText(LABELS[i], cx, h * 0.76f, textPaint);
            if (press[i] > 0.02f) {
                float pr = itemW * 0.55f;
                matrix.reset();
                matrix.setScale(pr, pr);
                matrix.postTranslate(touchX, touchY);
                pressGlowShader.setLocalMatrix(matrix);
                paint.setShader(pressGlowShader);
                paint.setAlpha((int) (80 * press[i]));
                canvas.drawCircle(cx, h * 0.5f, pr, paint);
                paint.setAlpha(255);
            }
            canvas.restore();
        }
        paint.setShader(null);
        strokePaint.setShader(null);
    }
}
