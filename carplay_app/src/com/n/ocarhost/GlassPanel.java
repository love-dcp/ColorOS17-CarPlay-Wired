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
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.LinearLayout;

/** Translucent rounded panel with gradient rim, top highlight and specular bloom. */
public class GlassPanel extends LinearLayout {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final Path glint = new Path();
    private final RectF rect = new RectF();
    private float radiusPx;
    private int tintColor = 0;

    private LinearGradient baseShader;
    private LinearGradient tintShader;
    private LinearGradient topShader;
    private RadialGradient bloomShader;
    private LinearGradient bottomShader;
    private LinearGradient rimShader;
    private LinearGradient glintShader;
    private int builtW = -1, builtH = -1, builtTint = Integer.MIN_VALUE;

    public GlassPanel(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setWillNotDraw(false);
        radiusPx = dp(30);
        // No setElevation / outline shadow: §2.1 avoids shadow passes to keep
        // the HWUI frame within 16.7 ms.
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void buildShaders(int w, int h) {
        baseShader = new LinearGradient(0f, 0f, w, h,
                new int[]{0x3AFFFFFF, 0x16FFFFFF, 0x0AFFFFFF},
                new float[]{0f, 0.48f, 1f}, Shader.TileMode.CLAMP);
        if (tintColor != 0) {
            int c0 = Color.argb(54, Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            int c1 = Color.argb(18, Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            int c2 = Color.argb(0, Color.red(tintColor), Color.green(tintColor), Color.blue(tintColor));
            tintShader = new LinearGradient(0f, 0f, w, h,
                    new int[]{c0, c1, c2}, new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP);
        } else {
            tintShader = null;
        }
        topShader = new LinearGradient(0f, 0f, 0f, h * 0.42f,
                0x46FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        bloomShader = new RadialGradient(w * 0.22f, h * 0.06f, Math.max(w, h) * 0.55f,
                new int[]{0x5AFFFFFF, 0x12FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP);
        bottomShader = new LinearGradient(0f, h * 0.55f, 0f, h,
                0x00000000, 0x25000000, Shader.TileMode.CLAMP);
        rimShader = new LinearGradient(0f, 0f, w, h,
                new int[]{0x99FFFFFF, 0x2EFFFFFF, 0x55FFFFFF},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
        glintShader = new LinearGradient(0f, 0f, 0f, h * 0.3f,
                0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        builtW = w;
        builtH = h;
        builtTint = tintColor;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) buildShaders(w, h);
    }

    public void setRadiusDp(float r) {
        radiusPx = dp(r);
        invalidateOutline();
        invalidate();
    }

    public void setTintColor(int color) {
        tintColor = color;
        if (getWidth() > 0 && getHeight() > 0) buildShaders(getWidth(), getHeight());
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (builtW != w || builtH != h || builtTint != tintColor) {
            buildShaders(w, h);
        }
        float r = Math.min(radiusPx, Math.min(w, h) * 0.5f);

        rect.set(0, 0, w, h);
        clip.reset();
        clip.addRoundRect(rect, r, r, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(baseShader);
        canvas.drawRect(0, 0, w, h, paint);
        if (tintShader != null) {
            paint.setShader(tintShader);
            canvas.drawRect(0, 0, w, h, paint);
        }
        paint.setShader(topShader);
        canvas.drawRect(0, 0, w, h * 0.42f, paint);
        paint.setShader(bloomShader);
        canvas.drawRect(0, 0, w, h, paint);
        paint.setShader(bottomShader);
        canvas.drawRect(0, h * 0.55f, w, h, paint);
        canvas.restore();

        // Refractive rim.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1.1f));
        paint.setShader(rimShader);
        canvas.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, paint);

        // Inner top glint (Path reused, never allocated in onDraw).
        paint.setStrokeWidth(dp(1f));
        paint.setShader(glintShader);
        glint.reset();
        float inset = Math.max(dp(10), r * 0.55f);
        glint.moveTo(inset, dp(1.2f));
        glint.lineTo(w - inset, dp(1.2f));
        canvas.drawPath(glint, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(null);
    }
}
