package com.n.ocarhost;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.io.InputStream;

/**
 * First-frame CarPlay-style splash rendered on the cast VirtualDisplay before
 * OCar starts. Shows the official iOS 27 Liquid Glass CarPlay logo + label
 * assets on a dark glass background, with a graceful vector fallback.
 */
public class CarPlaySplashActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setContentView(new SplashView(this));
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    finish();
                } catch (Throwable ignored) {
                }
            }
        }, 2600);
    }

    private static final class SplashView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bg = new Paint();
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint word = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint filter = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint glassFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glassStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF logoRect = new RectF();
        private final RectF labelRect = new RectF();
        private final RectF glassRect = new RectF();
        private final Path play = new Path();
        private final Bitmap logo;
        private final Bitmap label;
        private Shader bgShader;
        private Shader glassShader;

        SplashView(Context context) {
            super(context);
            bg.setColor(0xFF08090C);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(0xFFFFFFFF);
            stroke.setStrokeWidth(dp(2.4f));
            word.setColor(0xFFFFFFFF);
            word.setTextAlign(Paint.Align.CENTER);
            word.setTypeface(LiquidButton.TypefaceHelper.medium());
            paint.setColor(0xFFFFFFFF);
            glassFill.setColor(0x33181A20);
            glassStroke.setStyle(Paint.Style.STROKE);
            glassStroke.setStrokeWidth(dp(1.2f));
            glassStroke.setColor(0x44FFFFFF);
            logo = loadAsset(context, "icons/carplay_glass_logo.png");
            label = loadAsset(context, "icons/carplay_label.png");
        }

        private static Bitmap loadAsset(Context context, String path) {
            InputStream in = null;
            try {
                in = context.getAssets().open(path);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inScaled = false;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                return BitmapFactory.decodeStream(in, null, opts);
            } catch (Throwable t) {
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        private float dp(float v) {
            return v * getResources().getDisplayMetrics().density;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w > 0 && h > 0) {
                bgShader = new LinearGradient(0f, 0f, 0f, h,
                        new int[]{0xFF151821, 0xFF08090C, 0xFF040507},
                        new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
                bg.setShader(bgShader);
                glassShader = new LinearGradient(0f, 0f, 0f, h,
                        new int[]{0x33FFFFFF, 0x08FFFFFF},
                        new float[]{0f, 1f}, Shader.TileMode.CLAMP);
                glassFill.setShader(glassShader);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            canvas.drawRect(0, 0, w, h, bg);

            float cx = w * 0.5f;
            if (logo == null && label == null) {
                // Graceful vector fallback when packaged assets are missing.
                float cy = h * 0.46f;
                float s = Math.min(w, h) * 0.22f;
                rect.set(cx - s, cy - s, cx + s, cy + s);
                stroke.setStrokeWidth(dp(2.4f));
                canvas.drawRoundRect(rect, s * 0.28f, s * 0.28f, stroke);
                play.reset();
                play.moveTo(cx - s * 0.22f, cy - s * 0.32f);
                play.lineTo(cx - s * 0.22f, cy + s * 0.32f);
                play.lineTo(cx + s * 0.34f, cy);
                play.close();
                canvas.drawPath(play, paint);
                word.setTextSize(Math.min(w, h) * 0.105f);
                canvas.drawText("CarPlay", cx, h * 0.66f, word);
                return;
            }

            // Dark glass platter behind the centered iOS 27 CarPlay artwork.
            float cardW = Math.min(w * 0.52f, h * 1.10f);
            float cardH = h * 0.66f;
            float cardTop = h * 0.17f;
            glassRect.set(cx - cardW * 0.5f, cardTop,
                    cx + cardW * 0.5f, cardTop + cardH);
            canvas.drawRoundRect(glassRect, cardH * 0.22f, cardH * 0.22f, glassFill);
            canvas.drawRoundRect(glassRect, cardH * 0.22f, cardH * 0.22f, glassStroke);

            float logoSize = Math.min(w, h) * 0.34f;
            float logoCy = h * 0.43f;
            if (logo != null && !logo.isRecycled()) {
                logoRect.set(cx - logoSize * 0.5f, logoCy - logoSize * 0.5f,
                        cx + logoSize * 0.5f, logoCy + logoSize * 0.5f);
                canvas.drawBitmap(logo, null, logoRect, filter);
            }
            if (label != null && !label.isRecycled()) {
                float labelW = Math.min(w * 0.36f, Math.min(w, h) * 0.50f);
                float ratio = label.getHeight() / (float) Math.max(1, label.getWidth());
                float labelH = labelW * ratio;
                float ly = logo != null
                        ? logoCy + logoSize * 0.5f + h * 0.035f
                        : h * 0.46f - labelH * 0.5f;
                labelRect.set(cx - labelW * 0.5f, ly,
                        cx + labelW * 0.5f, ly + labelH);
                canvas.drawBitmap(label, null, labelRect, filter);
            }
        }
    }
}
