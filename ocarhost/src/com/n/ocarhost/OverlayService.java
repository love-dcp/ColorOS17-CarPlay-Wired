package com.n.ocarhost;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Tiny normal-app service that places a persistent "back/exit" button on the
 * OCar virtual car display.  It runs in the real com.n.ocarhost app process
 * (so ApplicationSharedMemory/ViewRootImpl are properly initialized).
 * A button click writes files/back_request; the root OcarCastHost helper
 * watches that file and performs BACK / force-stop on the correct display.
 */
public class OverlayService extends Service {
    private static final String TAG = "OcarOverlay";
    private View overlayView;
    private WindowManager overlayWm;
    private TextView latencyView;
    private WindowManager latencyWm;
    private Choreographer latencyChoreographer;
    private long latencyFrames = 0;
    private long latencyLastUpdate = 0;
    private final Choreographer.FrameCallback latencyCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (latencyView == null) return;
                    latencyFrames++;
                    long now = SystemClock.uptimeMillis();
                    if (now - latencyLastUpdate >= 16) {
                        latencyLastUpdate = now;
                        latencyView.setText("F" + latencyFrames + "  T" + now);
                    }
                    if (latencyChoreographer != null) {
                        latencyChoreographer.postFrameCallback(this);
                    }
                }
            };

    private void removeLatencyOverlay() {
        if (latencyChoreographer != null) {
            latencyChoreographer.removeFrameCallback(latencyCallback);
        }
        latencyChoreographer = null;
        if (latencyView != null && latencyWm != null) {
            try {
                latencyWm.removeView(latencyView);
            } catch (Throwable ignored) {
            }
        }
        latencyView = null;
        latencyWm = null;
    }

    private void installLatencyOverlay(Context dc) {
        try {
            File enable = new File("/data/local/tmp/carplay/latency_overlay_enable");
            if (!enable.exists()) return;
            TextView tv = new TextView(dc);
            tv.setTextColor(0xFFFFD24A);
            tv.setTextSize(9f);
            tv.setBackgroundColor(0x99000000);
            tv.setPadding(4, 2, 4, 2);
            tv.setText("F0  T0");
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = 10;
            lp.y = 10;
            lp.setTitle("CarPlayLatencyOverlay");
            WindowManager wm = (WindowManager) dc.getSystemService(Context.WINDOW_SERVICE);
            wm.addView(tv, lp);
            latencyView = tv;
            latencyWm = wm;
            latencyChoreographer = Choreographer.getInstance();
            latencyFrames = 0;
            latencyLastUpdate = 0;
            latencyChoreographer.postFrameCallback(latencyCallback);
        } catch (Throwable ignored) {
            removeLatencyOverlay();
        }
    }

    private void removeOverlay() {
        if (overlayView != null && overlayWm != null) {
            try {
                overlayWm.removeView(overlayView);
            } catch (Throwable ignored) {
            }
        }
        overlayView = null;
        overlayWm = null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final int displayId = intent != null ? intent.getIntExtra("displayId", 0) : 0;
        removeOverlay();
        try {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display display = dm != null ? dm.getDisplay(displayId) : null;
            if (display == null) {
                Log.e(TAG, "display " + displayId + " not found");
                stopSelf();
                return START_NOT_STICKY;
            }
            Context dc = createDisplayContext(display);
            overlayWm = (WindowManager) dc.getSystemService(Context.WINDOW_SERVICE);
            final GlassOverlayButton btn = new GlassOverlayButton(dc);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        File f = new File(getFilesDir(), "back_request");
                        FileOutputStream fos = new FileOutputStream(f);
                        fos.write(String.valueOf(System.currentTimeMillis()).getBytes());
                        fos.close();
                    } catch (Throwable t) {
                        Log.e(TAG, "write back_request failed", t);
                    }
                }
            });
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    56, 56,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 10;
            lp.y = 10;
            lp.setTitle("OcarBackButton");
            overlayWm.addView(btn, lp);
            overlayView = btn;
            Log.i(TAG, "overlay added on display " + displayId);
            installLatencyOverlay(dc);
        } catch (Throwable t) {
            Log.e(TAG, "overlay add failed", t);
            removeOverlay();
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        removeLatencyOverlay();
        removeOverlay();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
