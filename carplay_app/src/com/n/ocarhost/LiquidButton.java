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
import android.os.Build;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;

/** Interactive liquid-glass capsule button with press-scale and specular highlight. */
public class LiquidButton extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics fm = new Paint.FontMetrics();
    private final Path clip = new Path();
    private final RectF rect = new RectF();
    private final RectF outlineRect = new RectF();
    private final Matrix matrix = new Matrix();

    private String label = "";
    private int iconKind = 0;
    private boolean primary = false;
    private int colorA = 0xFF19D3AE;
    private int colorB = 0xFF0A7CFF;
    private float textSizeSp = 16f;
    private float press = 0f;
    private float touchX = 0f;
    private float touchY = 0f;
    private int builtW = -1, builtH = -1;
    private boolean shadersDirty = true;

    private LinearGradient bgShader;
    private LinearGradient tintShader;
    private LinearGradient topShader;
    private LinearGradient bottomShader;
    private LinearGradient rimShader;
    private RadialGradient glowShader;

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

    public LiquidButton(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(false);
        textPaint.setTypeface(TypefaceHelper.medium());
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outlineRect.set(0, 0, view.getWidth(), view.getHeight());
                float r = Math.min(view.getWidth(), view.getHeight()) * 0.5f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void buildShaders(int w, int h) {
        int a = isEnabled() ? colorA : Color.rgb(120, 128, 145);
        int b = isEnabled() ? colorB : Color.rgb(82, 90, 108);
        if (primary) {
            int c0 = Color.argb(232, Color.red(a), Color.green(a), Color.blue(a));
            int c1 = Color.argb(220, Color.red(b), Color.green(b), Color.blue(b));
            bgShader = new LinearGradient(0f, 0f, w, h, new int[]{c0, c1},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            tintShader = null;
            topShader = new LinearGradient(0f, 0f, 0f, h * 0.55f,
                    0x7AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
            bottomShader = new LinearGradient(0f, h * 0.5f, 0f, h,
                    0x00000000, 0x33000000, Shader.TileMode.CLAMP);
        } else {
            bgShader = new LinearGradient(0f, 0f, w, h,
                    new int[]{0x4AFFFFFF, 0x1FFFFFFF, 0x12FFFFFF},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            int ta = Color.argb(44, Color.red(a), Color.green(a), Color.blue(a));
            int tb = Color.argb(10, Color.red(a), Color.green(a), Color.blue(a));
            tintShader = new LinearGradient(0f, 0f, w, h,
                    new int[]{ta, tb, Color.argb(0, Color.red(a),
                            Color.green(a), Color.blue(a))},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            topShader = new LinearGradient(0f, 0f, 0f, h * 0.45f,
                    0x4AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
            bottomShader = null;
        }
        rimShader = new LinearGradient(0f, 0f, w, h,
                new int[]{0xAAFFFFFF, 0x38FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        if (glowShader == null) {
            glowShader = new RadialGradient(0f, 0f, 1f,
                    new int[]{0xFFFFFFFF, 0x00FFFFFF},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        }
        builtW = w;
        builtH = h;
        shadersDirty = false;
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

    public void setLabel(String s) {
        label = s == null ? "" : s;
        setContentDescription(label);
        invalidate();
    }

    public void setIconKind(int kind) {
        iconKind = kind;
        invalidate();
    }

    public void setTextSizeSp(float sp) {
        textSizeSp = sp;
        invalidate();
    }

    public void setPrimaryStyle(int a, int b) {
        primary = true;
        colorA = a;
        colorB = b;
        shadersDirty = true;
        invalidate();
    }

    public void setGlassStyle(int tint) {
        primary = false;
        colorA = tint;
        shadersDirty = true;
        invalidate();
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
        animDurationNs = release ? 320_000_000L : 130_000_000L;
        animating = true;
        if (choreographer != null) {
            choreographer.removeFrameCallback(frameCallback);
            choreographer.postFrameCallback(frameCallback);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX = event.getX();
                touchY = event.getY();
                animatePress(1f, false);
                return true;
            case MotionEvent.ACTION_MOVE:
                touchX = event.getX();
                touchY = event.getY();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                animatePress(0f, true);
                if (event.getX() >= 0 && event.getX() <= getWidth() &&
                        event.getY() >= 0 && event.getY() <= getHeight()) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                animatePress(0f, true);
                return true;
            default:
                return super.onTouchEvent(event);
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
        if (shadersDirty || builtW != w || builtH != h) buildShaders(w, h);

        float scale = 1f - 0.045f * press;
        canvas.save();
        canvas.scale(scale, scale, w * 0.5f, h * 0.5f);

        float r = h * 0.5f;
        rect.set(0, 0, w, h);
        clip.reset();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);

        boolean enabled = isEnabled();
        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(bgShader);
        canvas.drawRect(0, 0, w, h, paint);
        if (tintShader != null) {
            paint.setShader(tintShader);
            canvas.drawRect(0, 0, w, h, paint);
        }
        paint.setShader(topShader);
        canvas.drawRect(0, 0, w, h * 0.55f, paint);
        if (bottomShader != null) {
            paint.setShader(bottomShader);
            canvas.drawRect(0, h * 0.5f, w, h, paint);
        }

        // Specular bloom follows the finger (unit shader + reused matrix).
        float sx = touchX > 0 ? touchX : w * 0.28f;
        float sy = touchY > 0 ? touchY : h * 0.15f;
        int glowAlpha = (int) (50 + 95 * press);
        float gr = Math.max(w, h) * 0.55f;
        matrix.reset();
        matrix.setScale(gr, gr);
        matrix.postTranslate(sx, sy);
        glowShader.setLocalMatrix(matrix);
        paint.setShader(glowShader);
        paint.setAlpha(glowAlpha);
        canvas.drawCircle(sx, sy, gr, paint);
        paint.setAlpha(255);
        canvas.restore();

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1.1f));
        paint.setShader(rimShader);
        canvas.drawRoundRect(0.6f, 0.6f, w - 0.6f, h - 0.6f, r, r, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(null);
        if (isFocused()) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2.2f));
            paint.setColor(0xFF7AD7FF);
            canvas.drawRoundRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, r, r, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        textPaint.setTextSize(textSizeSp * getResources().getDisplayMetrics().scaledDensity);
        textPaint.setColor(enabled ? 0xF2FFFFFF : 0x88FFFFFF);
        float tw = textPaint.measureText(label);
        float iconSize = Math.min(h * 0.42f, dp(22));
        float gap = iconKind != 0 && label.length() > 0 ? dp(8) : 0;
        float total = tw + (iconKind != 0 ? iconSize + gap : 0);
        float startX = (w - total) * 0.5f;
        if (iconKind != 0) {
            LiquidIcons.draw(canvas, iconKind, startX + iconSize * 0.5f, h * 0.5f,
                    iconSize * 0.94f, enabled ? 0xF2FFFFFF : 0x88FFFFFF, dp(1.9f));
            startX += iconSize + gap;
        }
        textPaint.getFontMetrics(fm);
        float baseline = h * 0.5f - (fm.ascent + fm.descent) * 0.5f;
        if (label.length() > 0) canvas.drawText(label, startX, baseline, textPaint);
        canvas.restore();
    }

    /** Minimal typeface helper to avoid allocations inside draw loops. */
    static final class TypefaceHelper {
        private static android.graphics.Typeface medium;

        static android.graphics.Typeface medium() {
            if (medium == null) {
                medium = android.graphics.Typeface.create("sans-serif-medium",
                        android.graphics.Typeface.NORMAL);
            }
            return medium;
        }
    }
}
