package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

/** Circular liquid-glass status orb; tap toggles the connection. */
public class StatusOrbView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path clip = new Path();
    private final Matrix matrix = new Matrix();
    private final Paint.FontMetrics fm = new Paint.FontMetrics();

    private String state = "idle";
    private float phase = 0f;
    private float press = 0f;
    private float touchX;
    private float touchY;

    private RadialGradient glowShader;
    private RadialGradient accentShader;
    private RadialGradient specShader;
    private RadialGradient pressShader;
    private LinearGradient glassShader;
    private SweepGradient sweepShader;

    private boolean attached = false;
    private long startNs = 0L;
    private long lastVsyncNs = 0L;
    private Choreographer choreographer;

    private final Choreographer.FrameCallback frameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!attached) return;
                    if (startNs == 0L) startNs = frameTimeNanos;
                    if (lastVsyncNs == 0L) lastVsyncNs = frameTimeNanos;
                    if (frameTimeNanos - lastVsyncNs >= 16_000_000L) {
                        lastVsyncNs = frameTimeNanos;
                        phase = ((frameTimeNanos - startNs) % 4_500_000_000L) / 4_500_000_000f;
                        invalidate();
                    }
                    if (choreographer != null) {
                        choreographer.postFrameCallback(this);
                    }
                }
            };

    public StatusOrbView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(false);
        textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        rebuildShaders(accent());
    }

    /** Build all state-dependent shaders once per state, never in onDraw. */
    private void rebuildShaders(int ac) {
        int ac90 = Color.argb(90, Color.red(ac), Color.green(ac), Color.blue(ac));
        int ac24 = Color.argb(24, Color.red(ac), Color.green(ac), Color.blue(ac));
        int ac55 = Color.argb(55, Color.red(ac), Color.green(ac), Color.blue(ac));
        int ac15 = Color.argb(15, Color.red(ac), Color.green(ac), Color.blue(ac));
        int ac20 = Color.argb(20, Color.red(ac), Color.green(ac), Color.blue(ac));
        int ac220 = Color.argb(220, Color.red(ac), Color.green(ac), Color.blue(ac));
        glowShader = new RadialGradient(0f, 0f, 1f,
                new int[]{ac90, ac24, 0x00000000},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        accentShader = new RadialGradient(0f, 0f, 1f,
                new int[]{ac55, ac15, 0x00000000},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        specShader = new RadialGradient(0f, 0f, 1f,
                new int[]{0x80FFFFFF, 0x20FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.34f, 1f}, Shader.TileMode.CLAMP);
        pressShader = new RadialGradient(0f, 0f, 1f,
                new int[]{0x80FFFFFF, 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP);
        glassShader = new LinearGradient(0f, 0f, 1f, 1f,
                new int[]{0x55FFFFFF, 0x18FFFFFF, 0x22000000},
                new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        sweepShader = new SweepGradient(0f, 0f,
                new int[]{0x00FFFFFF, ac20, ac220, 0x00FFFFFF},
                new float[]{0f, 0.42f, 0.70f, 1f});
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setState(String s) {
        if (s == null) s = "idle";
        if (!s.equals(state)) {
            state = s;
            rebuildShaders(accent());
            invalidate();
        }
    }

    private int accent() {
        switch (state) {
            case "running":
                return 0xFF46E6A4;
            case "starting":
                return 0xFFFFC15E;
            case "stopping":
                return 0xFFFF6D7A;
            default:
                return 0xFF62C8FF;
        }
    }

    private String title() {
        switch (state) {
            case "running":
                return "已连接";
            case "starting":
                return "连接中";
            case "stopping":
                return "断开中";
            default:
                return "待连接";
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        startNs = 0L;
        lastVsyncNs = 0L;
        choreographer = Choreographer.getInstance();
        choreographer.postFrameCallback(frameCallback);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        if (choreographer != null) choreographer.removeFrameCallback(frameCallback);
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX = event.getX();
                touchY = event.getY();
                press = 1f;
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                touchX = event.getX();
                touchY = event.getY();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                press = 0f;
                invalidate();
                if (event.getX() >= 0 && event.getX() <= getWidth() &&
                        event.getY() >= 0 && event.getY() <= getHeight()) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                press = 0f;
                invalidate();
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
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float radius = Math.min(w, h) * 0.46f;
        float pulse = (float) (0.5f + 0.5f * Math.sin(phase * Math.PI * 2f));

        canvas.save();
        float scale = 1f - 0.04f * press;
        canvas.scale(scale, scale, cx, cy);

        // Outer atmospheric glow.
        matrix.setScale(radius * 1.45f, radius * 1.45f);
        matrix.postTranslate(cx, cy);
        glowShader.setLocalMatrix(matrix);
        paint.setShader(glowShader);
        canvas.drawCircle(cx, cy, radius * 1.45f, paint);

        // Glass disc.
        clip.reset();
        clip.addCircle(cx, cy, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        matrix.setScale(radius * 2f, radius * 2f);
        matrix.postTranslate(cx - radius, cy - radius);
        glassShader.setLocalMatrix(matrix);
        paint.setShader(glassShader);
        canvas.drawCircle(cx, cy, radius, paint);

        matrix.setScale(radius, radius);
        matrix.postTranslate(cx, cy);
        accentShader.setLocalMatrix(matrix);
        paint.setShader(accentShader);
        canvas.drawCircle(cx, cy, radius, paint);

        matrix.setScale(radius * 0.85f, radius * 0.85f);
        matrix.postTranslate(cx - radius * 0.34f, cy - radius * 0.42f);
        specShader.setLocalMatrix(matrix);
        paint.setShader(specShader);
        canvas.drawCircle(cx, cy, radius, paint);
        if (press > 0.01f) {
            float tx = touchX > 0 ? touchX : cx;
            float ty = touchY > 0 ? touchY : cy;
            matrix.setScale(radius * 0.95f, radius * 0.95f);
            matrix.postTranslate(tx, ty);
            pressShader.setLocalMatrix(matrix);
            paint.setShader(pressShader);
            canvas.drawCircle(cx, cy, radius, paint);
        }
        canvas.restore();

        // Rotating sweep ring.
        if (!"idle".equals(state)) {
            strokePaint.setStrokeWidth(dp(4));
            float ringR = radius - dp(2);
            oval.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
            matrix.reset();
            matrix.setRotate(phase * 360f, 0f, 0f);
            matrix.postTranslate(cx, cy);
            sweepShader.setLocalMatrix(matrix);
            strokePaint.setShader(sweepShader);
            canvas.drawArc(oval, 0f, 360f, false, strokePaint);
            strokePaint.setShader(null);
        } else {
            strokePaint.setStrokeWidth(dp(2));
            float pulseR = radius * (0.72f + 0.10f * pulse);
            strokePaint.setColor(Color.argb(70, Color.red(accent()),
                    Color.green(accent()), Color.blue(accent())));
            oval.set(cx - pulseR, cy - pulseR, cx + pulseR, cy + pulseR);
            canvas.drawCircle(cx, cy, pulseR, strokePaint);
        }

        // Rim.
        strokePaint.setStrokeWidth(dp(1.2f));
        strokePaint.setColor(0x8CFFFFFF);
        canvas.drawCircle(cx, cy, radius - dp(0.6f), strokePaint);
        strokePaint.setStrokeWidth(dp(1f));
        strokePaint.setColor(0x30FFFFFF);
        canvas.drawCircle(cx, cy, radius - dp(6), strokePaint);

        // Texts.
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xF4FFFFFF);
        textPaint.setTextSize(dp(22));
        textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        textPaint.getFontMetrics(fm);
        canvas.drawText(title(), cx, cy - (fm.ascent + fm.descent) * 0.5f + dp(3), textPaint);
        textPaint.setTextSize(dp(9.5f));
        textPaint.setColor(0xA8FFFFFF);
        canvas.drawText("C A R P L A Y", cx, cy + dp(30), textPaint);
        canvas.restore();
    }
}
