package com.n.ocarhost;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** Deep aurora canvas that gives translucent glass surfaces something to refract. */
public class AuroraBackgroundView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long born = System.currentTimeMillis();
    private ValueAnimator animator;

    private static final class Blob {
        float x, y, radius, ax, ay, phase, speed;
        int color;
        Blob(float x, float y, float radius, float ax, float ay,
             float phase, float speed, int color) {
            this.x = x; this.y = y; this.radius = radius;
            this.ax = ax; this.ay = ay; this.phase = phase;
            this.speed = speed; this.color = color;
        }
    }

    private final Blob[] blobs = new Blob[]{
            new Blob(0.14f, 0.16f, 0.72f, 0.06f, 0.05f, 0.0f, 0.55f, 0xFF176BFF),
            new Blob(0.88f, 0.10f, 0.62f, 0.07f, 0.05f, 1.7f, 0.42f, 0xFF7A4DFF),
            new Blob(0.76f, 0.50f, 0.70f, 0.08f, 0.06f, 3.1f, 0.36f, 0xFF00C6FF),
            new Blob(0.10f, 0.72f, 0.78f, 0.07f, 0.08f, 4.4f, 0.48f, 0xFF2D4BFF),
            new Blob(0.56f, 0.94f, 0.60f, 0.08f, 0.05f, 5.2f, 0.32f, 0xFFFF4D8D),
            new Blob(0.90f, 0.86f, 0.42f, 0.06f, 0.07f, 2.4f, 0.50f, 0xFF00E0B8)
    };

    public AuroraBackgroundView(Context context) {
        super(context);
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(18000);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> invalidate());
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
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        canvas.drawColor(Color.rgb(4, 7, 14));
        float t = (System.currentTimeMillis() - born) / 1000f;
        float base = Math.min(w, h);

        for (Blob b : blobs) {
            float cx = w * b.x + (float) Math.sin(t * b.speed + b.phase) * w * b.ax;
            float cy = h * b.y + (float) Math.cos(t * b.speed * 0.83f + b.phase) * h * b.ay;
            float r = base * b.radius * (0.92f + 0.08f * (float) Math.sin(t * 0.21f + b.phase));
            int c = b.color;
            int core = Color.argb(205, Color.red(c), Color.green(c), Color.blue(c));
            int mid = Color.argb(96, Color.red(c), Color.green(c), Color.blue(c));
            int edge = Color.argb(0, Color.red(c), Color.green(c), Color.blue(c));
            paint.setShader(new RadialGradient(cx, cy, r,
                    new int[]{core, mid, edge},
                    new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, paint);
        }

        paint.setShader(new LinearGradient(0, 0, 0, h,
                new int[]{0x66000000, 0x00000000, 0x22000000, 0xCC000000},
                new float[]{0f, 0.22f, 0.72f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(null);
    }
}
