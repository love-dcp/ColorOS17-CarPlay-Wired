package com.n.ocarhost;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.util.Log;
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
            final TextView btn = new TextView(dc);
            btn.setText("←");
            btn.setTextColor(Color.WHITE);
            btn.setTextSize(22f);
            btn.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(0xA0000000);
            btn.setBackground(bg);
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
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 10;
            lp.y = 10;
            lp.setTitle("OcarBackButton");
            overlayWm.addView(btn, lp);
            overlayView = btn;
            Log.i(TAG, "overlay added on display " + displayId);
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
        removeOverlay();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
