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
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

/** Small circular liquid-glass back control rendered on the OCar virtual display. */
public class GlassOverlayButton extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private float press = 0f;

    public GlassOverlayButton(Context context) {
        super(context);
        setClickable(true);
        setFocusable(false);
        setContentDescription("返回");
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void animate(float target) {
        ValueAnimator a = ValueAnimator.ofFloat(press, target);
        a.setDuration(target > press ? 110 : 260);
        a.setInterpolator(target > press ? new DecelerateInterpolator()
                : new OvershootInterpolator(1.2f));
        a.addUpdateListener(an -> {
            press = (float) an.getAnimatedValue();
            invalidate();
        });
        a.start();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animate(1f);
                return true;
            case MotionEvent.ACTION_UP:
                animate(0f);
                if (event.getX() >= 0 && event.getX() <= getWidth() &&
                        event.getY() >= 0 && event.getY() <= getHeight()) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                animate(0f);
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
        float r = Math.min(w, h) * 0.47f;
        float scale = 1f - 0.07f * press;
        canvas.save();
        canvas.scale(scale, scale, cx, cy);

        // dark glass body
        clip.reset();
        clip.addCircle(cx, cy, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        paint.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0xCC263243, 0x99141C2A, 0xCC0B111C},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, paint);
        paint.setShader(new RadialGradient(cx - r * 0.35f, cy - r * 0.42f, r * 1.1f,
                new int[]{0x88FFFFFF, 0x22FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, paint);
        paint.setShader(new RadialGradient(cx, cy, r,
                new int[]{0x2238B7FF, 0x00000000},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, paint);
        // lower shade for glass depth
        paint.setShader(new LinearGradient(cx, cy, cx, cy + r,
                0x00000000, 0x55000000, Shader.TileMode.CLAMP));
        canvas.drawRect(cx - r, cy, cx + r, cy + r, paint);
        canvas.restore();

        // rim
        stroke.setStrokeWidth(Math.max(1.2f, dp(1.1f)));
        stroke.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0xD8FFFFFF, 0x38FFFFFF, 0x66FFFFFF},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r - 0.6f, stroke);
        stroke.setShader(null);

        // arrow
        LiquidIcons.draw(canvas, LiquidIcons.BACK, cx + dp(1f), cy,
                r * 0.86f, 0xF4FFFFFF, Math.max(2f, dp(2.1f)));
        canvas.restore();
    }
}
