package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

/** Three-segment liquid-glass selector for the OPPO Car+, Xiaomi CarWith and self-drawn engines. */
public class CarSourceSelectorView extends View {
    public interface OnSourceClickListener {
        void onSourceClicked(String source, boolean available);
    }

    private static final String[] SOURCES = new String[]{
            CastSourceConfig.SOURCE_OCAR,
            CastSourceConfig.SOURCE_CARWITH,
            CastSourceConfig.SOURCE_SELFUI
    };
    private static final String[] TITLES = new String[]{
            "OPPO Car+", "小米 CarWith", "自研界面"
    };

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF rect = new RectF();
    private final RectF selRect = new RectF();
    private final Matrix matrix = new Matrix();

    private LinearGradient baseShader;
    private LinearGradient topShader;
    private LinearGradient bottomShader;
    private LinearGradient rimShader;
    private final LinearGradient[] selectedShaders = new LinearGradient[3];
    private RadialGradient pressGlowShader;
    private int builtW = -1, builtH = -1;

    private boolean ocarOk = false;
    private boolean carwithOk = false;
    private int selectedIndex = 2;
    private int pressedIndex = -1;
    private float press = 0f;
    private float touchX = 0f;
    private float touchY = 0f;
    private OnSourceClickListener listener;

    private Choreographer choreographer;
    private boolean attached = false;
    private boolean animating = false;
    private float animFrom, animTo;
    private long animStartNs, animDurationNs;

    private final Choreographer.FrameCallback frameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!attached || !animating) return;
                    float p = Math.min(1f, (frameTimeNanos - animStartNs) /
                            (float) Math.max(1L, animDurationNs));
                    float eased = p * p * (3f - 2f * p);
                    press = animFrom + (animTo - animFrom) * eased;
                    invalidate();
                    if (p < 1f) {
                        choreographer.postFrameCallback(this);
                    } else {
                        press = animTo;
                        animating = false;
                    }
                }
            };

    public CarSourceSelectorView(Context context) {
        super(context);
        setClickable(true);
        titlePaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        titlePaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        subPaint.setTextAlign(Paint.Align.LEFT);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = Math.min(dp(22), view.getHeight() * 0.5f);
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void buildShaders(int w, int h) {
        baseShader = new LinearGradient(0f, 0f, w, h,
                new int[]{0x3AFFFFFF, 0x16FFFFFF, 0x0AFFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        topShader = new LinearGradient(0f, 0f, 0f, h * 0.5f,
                0x46FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        bottomShader = new LinearGradient(0f, h * 0.55f, 0f, h,
                0x00000000, 0x25000000, Shader.TileMode.CLAMP);
        rimShader = new LinearGradient(0f, 0f, w, h,
                new int[]{0x70FFFFFF, 0x3CFFFFFF, 0x24FFFFFF},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        float pad = dp(5);
        float segW = (w - pad * 2f) / 3f;
        for (int i = 0; i < 3; i++) {
            float left = pad + i * segW + dp(1);
            float right = pad + (i + 1) * segW - dp(1);
            int a = CastSourceConfig.accentStart(SOURCES[i]);
            int b = CastSourceConfig.accentEnd(SOURCES[i]);
            int c0 = Color.argb(0x70, Color.red(a), Color.green(a), Color.blue(a));
            int c1 = Color.argb(0x5C, Color.red(b), Color.green(b), Color.blue(b));
            selectedShaders[i] = new LinearGradient(left, pad, right, h - pad,
                    new int[]{c0, c1}, null, Shader.TileMode.CLAMP);
        }
        pressGlowShader = new RadialGradient(0f, 0f, 1f,
                new int[]{0x55FFFFFF, 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        builtW = w;
        builtH = h;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) buildShaders(w, h);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        choreographer = Choreographer.getInstance();
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        animating = false;
        if (choreographer != null) choreographer.removeFrameCallback(frameCallback);
        super.onDetachedFromWindow();
    }

    public void setAvailability(boolean ocarOk, boolean carwithOk) {
        if (this.ocarOk != ocarOk || this.carwithOk != carwithOk) {
            this.ocarOk = ocarOk;
            this.carwithOk = carwithOk;
            invalidate();
        }
    }

    public void setSelectedSource(String source) {
        int idx = 2;
        for (int i = 0; i < 3; i++) {
            if (SOURCES[i].equals(source)) {
                idx = i;
                break;
            }
        }
        if (idx != selectedIndex) {
            selectedIndex = idx;
            invalidate();
        }
    }

    public void setOnSourceClickListener(OnSourceClickListener l) {
        listener = l;
    }

    private boolean availableAt(int index) {
        if (index == 0) return ocarOk;
        if (index == 1) return carwithOk;
        return true;
    }

    private String subLabelAt(int index) {
        if (index == 0) return ocarOk ? "已就绪" : "未安装";
        if (index == 1) return carwithOk ? "已就绪" : "未安装";
        return "预览版";
    }

    private int indexAt(float x) {
        int w = getWidth();
        if (w <= 0 || x < 0 || x >= w) return -1;
        float pad = dp(5);
        float segW = (w - pad * 2f) / 3f;
        int idx = (int) ((x - pad) / segW);
        if (idx < 0) idx = 0;
        if (idx > 2) idx = 2;
        return idx;
    }

    private void animatePress(float target, boolean release) {
        if (!attached) {
            press = target;
            invalidate();
            return;
        }
        animFrom = press;
        animTo = target;
        animStartNs = System.nanoTime();
        animDurationNs = release ? 280_000_000L : 110_000_000L;
        animating = true;
        if (choreographer != null) {
            choreographer.removeFrameCallback(frameCallback);
            choreographer.postFrameCallback(frameCallback);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                touchX = e.getX();
                touchY = e.getY();
                pressedIndex = indexAt(touchX);
                if (pressedIndex >= 0) {
                    animatePress(1f, false);
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                touchX = e.getX();
                touchY = e.getY();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int up = indexAt(e.getX());
                int old = pressedIndex;
                pressedIndex = -1;
                animatePress(0f, true);
                if (up >= 0 && up == old) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    performClick();
                    if (listener != null) {
                        listener.onSourceClicked(SOURCES[up], availableAt(up));
                    }
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                pressedIndex = -1;
                animatePress(0f, true);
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

        float scale = 1f - 0.018f * press;
        canvas.save();
        canvas.scale(scale, scale, w * 0.5f, h * 0.5f);

        float r = Math.min(dp(22), h * 0.5f);
        rect.set(0f, 0f, w, h);
        clip.reset();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(clip);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(baseShader);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(topShader);
        canvas.drawRect(0, 0, w, h * 0.5f, paint);
        paint.setShader(bottomShader);
        canvas.drawRect(0, h * 0.55f, w, h, paint);
        if (press > 0.02f) {
            float gr = Math.max(w, h) * 0.42f;
            matrix.reset();
            matrix.setScale(gr, gr);
            matrix.postTranslate(touchX, touchY);
            pressGlowShader.setLocalMatrix(matrix);
            paint.setShader(pressGlowShader);
            paint.setAlpha((int) (70 * press));
            canvas.drawCircle(touchX, touchY, gr, paint);
            paint.setAlpha(255);
        }
        canvas.restore();

        strokePaint.setStrokeWidth(dp(1.1f));
        strokePaint.setShader(rimShader);
        canvas.drawRoundRect(0.6f, 0.6f, w - 0.6f, h - 0.6f, r, r, strokePaint);

        float pad = dp(5);
        float segW = (w - pad * 2f) / 3f;
        float segH = h - pad * 2f;
        float segR = segH * 0.5f;
        int si = Math.max(0, Math.min(2, selectedIndex));
        selRect.set(pad + si * segW + dp(1), pad,
                pad + (si + 1) * segW - dp(1), h - pad);
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(selectedShaders[si]);
        canvas.drawRoundRect(selRect, segR, segR, paint);
        strokePaint.setStrokeWidth(dp(1.2f));
        strokePaint.setShader(null);
        strokePaint.setColor(0x99FFFFFF);
        canvas.drawRoundRect(selRect, segR, segR, strokePaint);

        titlePaint.setTextSize(dp(13.5f));
        subPaint.setTextSize(dp(10.5f));
        float dotR = dp(2.7f);
        float dotGap = dp(4.5f);
        float subBaseline = h * 0.70f;
        float titleBaseline = h * 0.43f;
        for (int i = 0; i < 3; i++) {
            float cx = pad + i * segW + segW * 0.5f;
            boolean sel = i == si;
            boolean avail = availableAt(i);
            int titleColor = sel ? 0xF8FFFFFF : (avail ? 0xC8FFFFFF : 0x50FFFFFF);
            int subColor = sel ? 0xD8FFFFFF : (avail ? 0x80FFFFFF : 0x40FFFFFF);

            titlePaint.setColor(titleColor);
            canvas.drawText(TITLES[i], cx, titleBaseline, titlePaint);

            String sub = subLabelAt(i);
            subPaint.setColor(subColor);
            float tw = subPaint.measureText(sub);
            float total = dotR * 2f + dotGap + tw;
            float startX = cx - total * 0.5f;
            float dotCx = startX + dotR;
            float dotCy = subBaseline - dp(3.6f);
            int accent = CastSourceConfig.accentStart(SOURCES[i]);
            paint.setShader(null);
            paint.setStyle(Paint.Style.FILL);
            if (sel) {
                paint.setColor((accent & 0x00FFFFFF) | 0x55000000);
                canvas.drawCircle(dotCx, dotCy, dotR * 2.3f, paint);
                paint.setColor(accent);
                canvas.drawCircle(dotCx, dotCy, dotR, paint);
            } else {
                paint.setColor(avail ? 0xAA62E6B4 : 0x44FFFFFF);
                canvas.drawCircle(dotCx, dotCy, dotR, paint);
            }
            canvas.drawText(sub, startX + dotR * 2f + dotGap, subBaseline, subPaint);
        }
        strokePaint.setShader(null);
        paint.setShader(null);
        canvas.restore();
    }
}
