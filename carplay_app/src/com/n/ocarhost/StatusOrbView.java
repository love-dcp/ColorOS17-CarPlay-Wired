package com.n.ocarhost;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** Circular liquid-glass status orb; tap toggles the connection. */
public class StatusOrbView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private String state = "idle";
    private float phase = 0f;
    private float press = 0f;
    private float touchX;
    private float touchY;
    private ValueAnimator animator;
    private final Path clip = new Path();

    public StatusOrbView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(false);
        textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setState(String s) {
        if (s == null) s = "idle";
        if (!s.equals(state)) {
            state = s;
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
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(4500);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchX = event.getX();
                touchY = event.getY();
                animatePress(1f);
                return true;
            case MotionEvent.ACTION_MOVE:
                touchX = event.getX();
                touchY = event.getY();
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
                animatePress(0f);
                if (event.getX() >= 0 && event.getX() <= getWidth() &&
                        event.getY() >= 0 && event.getY() <= getHeight()) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                animatePress(0f);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void animatePress(float target) {
        ValueAnimator a = ValueAnimator.ofFloat(press, target);
        a.setDuration(target > press ? 130 : 280);
        a.addUpdateListener(an -> {
            press = (float) an.getAnimatedValue();
            invalidate();
        });
        a.start();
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
        int ac = accent();
        float pulse = (float) (0.5f + 0.5f * Math.sin(phase * Math.PI * 2f));

        canvas.save();
        float scale = 1f - 0.04f * press;
        canvas.scale(scale, scale, cx, cy);

        // Outer atmospheric glow.
        paint.setShader(new RadialGradient(cx, cy, radius * 1.45f,
                new int[]{Color.argb(90, Color.red(ac), Color.green(ac), Color.blue(ac)),
                        Color.argb(24, Color.red(ac), Color.green(ac), Color.blue(ac)),
                        0x00000000},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius * 1.45f, paint);

        // Glass disc.
        clip.reset();
        clip.addCircle(cx, cy, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        paint.setShader(new LinearGradient(cx - radius, cy - radius,
                cx + radius, cy + radius,
                new int[]{0x55FFFFFF, 0x18FFFFFF, 0x22000000},
                new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, paint);
        paint.setShader(new RadialGradient(cx, cy, radius,
                new int[]{Color.argb(55, Color.red(ac), Color.green(ac), Color.blue(ac)),
                        Color.argb(15, Color.red(ac), Color.green(ac), Color.blue(ac)),
                        0x00000000},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, paint);
        // specular top-left
        paint.setShader(new RadialGradient(cx - radius * 0.34f, cy - radius * 0.42f,
                radius * 0.85f,
                new int[]{0x80FFFFFF, 0x20FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.34f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, paint);
        if (press > 0.01f) {
            float tx = touchX > 0 ? touchX : cx;
            float ty = touchY > 0 ? touchY : cy;
            paint.setShader(new RadialGradient(tx, ty, radius * 0.95f,
                    new int[]{Color.argb((int) (85 * press), 255, 255, 255), 0x00FFFFFF},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, radius, paint);
        }
        canvas.restore();

        // Rotating sweep ring.
        if (!"idle".equals(state)) {
            strokePaint.setStrokeWidth(dp(4));
            float ringR = radius - dp(2);
            oval.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
            SweepGradient sg = new SweepGradient(cx, cy,
                    new int[]{0x00FFFFFF, Color.argb(20, Color.red(ac), Color.green(ac), Color.blue(ac)),
                            Color.argb(220, Color.red(ac), Color.green(ac), Color.blue(ac)),
                            0x00FFFFFF},
                    new float[]{0f, 0.42f, 0.70f, 1f});
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setRotate(phase * 360f, cx, cy);
            sg.setLocalMatrix(m);
            strokePaint.setShader(sg);
            canvas.drawArc(oval, 0f, 360f, false, strokePaint);
            strokePaint.setShader(null);
        } else {
            strokePaint.setStrokeWidth(dp(2));
            float pulseR = radius * (0.72f + 0.10f * pulse);
            strokePaint.setColor(Color.argb(70, Color.red(ac), Color.green(ac), Color.blue(ac)));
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
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        canvas.drawText(title(), cx, cy - (fm.ascent + fm.descent) * 0.5f + dp(3), textPaint);
        textPaint.setTextSize(dp(9.5f));
        textPaint.setColor(0xA8FFFFFF);
        canvas.drawText("C A R P L A Y", cx, cy + dp(30), textPaint);
        canvas.restore();
    }
}
