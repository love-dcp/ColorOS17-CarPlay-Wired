package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.Choreographer;
import android.view.View;

/**
 * Deep aurora canvas that gives translucent glass surfaces something to
 * refract.  Choreographer drives the animation at display cadence capped to
 * ~60 fps; all gradients, matrices and color arrays are allocated once and
 * only their local matrices change per frame (zero allocation in onDraw).
 */
public class AuroraBackgroundView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private final RadialGradient[] blobShaders;
    private final LinearGradient vignette;
    private final float[] vignetteStops = new float[]{0f, 0.22f, 0.72f, 1f};
    private final float[] blobStops = new float[]{0f, 0.42f, 1f};
    private final long bornNanos = System.nanoTime();
    private float timeSec = 0f;
    private boolean attached = false;
    private long lastVsyncNs = 0L;
    private Choreographer choreographer;

    private static final class Blob {
        final float x, y, radius, ax, ay, phase, speed;
        final int core, mid, edge;
        Blob(float x, float y, float radius, float ax, float ay,
             float phase, float speed, int color) {
            this.x = x; this.y = y; this.radius = radius;
            this.ax = ax; this.ay = ay; this.phase = phase;
            this.speed = speed;
            this.core = Color.argb(205, Color.red(color), Color.green(color), Color.blue(color));
            this.mid = Color.argb(96, Color.red(color), Color.green(color), Color.blue(color));
            this.edge = Color.argb(0, Color.red(color), Color.green(color), Color.blue(color));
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

    private final Choreographer.FrameCallback frameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!attached) return;
                    if (lastVsyncNs == 0L) lastVsyncNs = frameTimeNanos;
                    if (frameTimeNanos - lastVsyncNs >= 16_000_000L) {
                        lastVsyncNs = frameTimeNanos;
                        timeSec = (frameTimeNanos - bornNanos) / 1_000_000_000f;
                        invalidate();
                    }
                    if (choreographer != null) {
                        choreographer.postFrameCallback(this);
                    }
                }
            };

    public AuroraBackgroundView(Context context) {
        super(context);
        blobShaders = new RadialGradient[blobs.length];
        for (int i = 0; i < blobs.length; i++) {
            Blob b = blobs[i];
            blobShaders[i] = new RadialGradient(0f, 0f, 1f,
                    new int[]{b.core, b.mid, b.edge}, blobStops,
                    Shader.TileMode.CLAMP);
        }
        vignette = new LinearGradient(0f, 0f, 0f, 1f,
                new int[]{0x66000000, 0x00000000, 0x22000000, 0xCC000000},
                vignetteStops, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        choreographer = Choreographer.getInstance();
        lastVsyncNs = 0L;
        choreographer.postFrameCallback(frameCallback);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        if (choreographer != null) {
            choreographer.removeFrameCallback(frameCallback);
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        canvas.drawColor(Color.rgb(4, 7, 14));
        float t = timeSec;
        float base = Math.min(w, h);

        for (int i = 0; i < blobs.length; i++) {
            Blob b = blobs[i];
            float cx = w * b.x + (float) Math.sin(t * b.speed + b.phase) * w * b.ax;
            float cy = h * b.y + (float) Math.cos(t * b.speed * 0.83f + b.phase) * h * b.ay;
            float r = base * b.radius * (0.92f + 0.08f * (float) Math.sin(t * 0.21f + b.phase));
            matrix.setScale(r, r);
            matrix.postTranslate(cx, cy);
            blobShaders[i].setLocalMatrix(matrix);
            paint.setShader(blobShaders[i]);
            canvas.drawCircle(cx, cy, r, paint);
        }

        matrix.setScale(1f, h);
        vignette.setLocalMatrix(matrix);
        paint.setShader(vignette);
        canvas.drawRect(0f, 0f, w, h, paint);
        paint.setShader(null);
    }
}
