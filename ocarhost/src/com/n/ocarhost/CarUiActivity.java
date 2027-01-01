package com.n.ocarhost;

import android.app.Activity;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.n.ocarhost.carui.CarPlayDesktopView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Self-drawn CarPlay car UI with in-process loopback touch dispatch. */
public class CarUiActivity extends Activity {
    static final String TAG = "CARUI";
    static final String SELFUI_PORT_FILE =
            "/data/local/tmp/carplay/selfui_touch.port";
    static final int DEFAULT_SELFUI_TOUCH_PORT = 47291;

    private CarPlayDesktopView view;
    private TextureView appSurfaceView;
    private FrameLayout appCardContainer;
    private FrameLayout rootContainer;
    private Surface appSurface;
    private volatile boolean embeddedActive;
    private volatile boolean dashCardVisible;
    private volatile int dashCardLeft;
    private volatile int dashCardTop;
    private volatile int dashCardRight;
    private volatile int dashCardBottom;
    private volatile float dashCardScale = 1f;
    private volatile float dashCardTx = 0f;
    private volatile float dashCardTy = 0f;
    private volatile int embeddedLeft;
    private volatile int embeddedRight;
    private int appBufferW;
    private int appBufferH;
    private float appCornerRadius;
    private final Object touchWriteLock = new Object();
    private final java.util.concurrent.ExecutorService touchWriteExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private int currentDisplayId = -1;
    private volatile boolean isResumed;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean touchRunning;
    private ServerSocket touchServer;
    private volatile Socket activeTouchClient;
    private Thread touchThread;
    private volatile int ownedTouchPort = -1;

    private final TextureView.SurfaceTextureListener appSurfaceListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                    try {
                        if (appSurface != null) {
                            SurfaceProvider.clearAppSurface(appSurface);
                            try {
                                appSurface.release();
                            } catch (Throwable ignored) {
                            }
                        }
                        appSurface = new Surface(st);
                        if (appBufferW <= 0 || appBufferH <= 0) {
                            appBufferW = width;
                            appBufferH = height;
                        }
                        SurfaceProvider.setAppSurface(appSurface, appBufferW, appBufferH);
                        Log.i(TAG, "appSurfaceView available " + width + "x" + height
                                + " buffer=" + appBufferW + "x" + appBufferH);
                    } catch (Throwable t) {
                        Log.e(TAG, "appSurfaceView available failed", t);
                    }
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
                    // appSurfaceView stays at constant appBufferW x appBufferH forever.
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                    Surface s = appSurface;
                    appSurface = null;
                    if (s != null) {
                        SurfaceProvider.clearAppSurface(s);
                        try {
                            s.release();
                        } catch (Throwable ignored) {
                        }
                    }
                    Log.i(TAG, "appSurfaceView destroyed");
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture st) {
                }
            };

    private final CarPlayDesktopView.EmbeddedAppHost embeddedHost =
            new CarPlayDesktopView.EmbeddedAppHost() {
                @Override
                public void setEmbeddedAppVisible(boolean visible, int leftPx,
                                                  int topPx, int widthPx, int heightPx,
                                                  float cornerRadiusPx) {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        applyEmbeddedLayout(visible, leftPx, topPx, widthPx,
                                heightPx, cornerRadiusPx, false);
                    } else {
                        final boolean fv = visible;
                        final int fl = leftPx;
                        final int ft = topPx;
                        final int fw = widthPx;
                        final int fh = heightPx;
                        final float fr = cornerRadiusPx;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                applyEmbeddedLayout(fv, fl, ft, fw, fh, fr, false);
                            }
                        });
                    }
                }

                @Override
                public void setEmbeddedAppCard(boolean visible, int leftPx, int topPx,
                                               int widthPx, int heightPx, float cornerRadiusPx) {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        applyEmbeddedLayout(visible, leftPx, topPx, widthPx, heightPx,
                                cornerRadiusPx, true);
                    } else {
                        final boolean fv = visible;
                        final int fl = leftPx;
                        final int ft = topPx;
                        final int fw = widthPx;
                        final int fh = heightPx;
                        final float fr = cornerRadiusPx;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                applyEmbeddedLayout(fv, fl, ft, fw, fh, fr, true);
                            }
                        });
                    }
                }

                @Override
                public void onEmbeddedAppStateChanged(boolean active, int appLeft, int appRight) {
                    embeddedActive = active;
                    embeddedLeft = appLeft;
                    embeddedRight = appRight;
                    pushEmbeddedState(activeTouchClient);
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getIntent() != null && getIntent().getBooleanExtra("renderBitmap", false)) {
            renderTextBitmap();
            finish();
            return;
        }
        if (getDisplay() != null && getDisplay().getDisplayId() == 0) {
            // Never take over the phone's normal display. Self UI is only
            // allowed on the CarPlay virtual display.
            Log.i(TAG, "refusing display 0");
            finish();
            return;
        }
        Window w = getWindow();
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            setShowWhenLocked(true);
        }
        w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        int displayId = -1;
        if (getIntent() != null) {
            displayId = getIntent().getIntExtra("displayId", -1);
        }
        if (displayId <= 0 && getDisplay() != null) {
            displayId = getDisplay().getDisplayId();
        }
        if (displayId <= 0) displayId = 1;
        currentDisplayId = displayId;

        view = new CarPlayDesktopView(this, displayId, this);
        view.setEmbeddedAppHost(embeddedHost);

        rootContainer = new FrameLayout(this);
        appCardContainer = new FrameLayout(this);
        appCardContainer.setClipChildren(true);
        appCardContainer.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View v, android.graphics.Outline outline) {
                float r = appCornerRadius;
                if (r > 0f) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r);
                } else {
                    outline.setRect(0, 0, v.getWidth(), v.getHeight());
                }
            }
        });
        appCardContainer.setClipToOutline(true);

        appSurfaceView = new TextureView(this);
        appSurfaceView.setSurfaceTextureListener(appSurfaceListener);
        appSurfaceView.setAlpha(1f);
        appSurfaceView.setPivotX(0f);
        appSurfaceView.setPivotY(0f);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        try {
            Point sz = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(sz);
            if (sz.x > 0 && sz.y > 0) {
                screenW = sz.x;
                screenH = sz.y;
            }
        } catch (Throwable ignored) {
        }
        if (screenW <= 0) screenW = 1920;
        if (screenH <= 0) screenH = 1080;
        float dockW = clampDockWidth(screenW * 0.088f);
        boolean dockRight = view.getTheme().isDockOnRight();
        int initLeft = dockRight ? 0 : Math.round(dockW);
        int initContentW = Math.max(1, screenW - Math.round(dockW));
        appBufferW = initContentW;
        appBufferH = screenH;
        appCardContainer.addView(appSurfaceView,
                new FrameLayout.LayoutParams(initContentW, screenH));
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(initContentW, screenH);
        alp.leftMargin = initLeft;
        alp.topMargin = 0;
        rootContainer.addView(appCardContainer, alp);
        rootContainer.addView(view,
                new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
        rootContainer.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                int rw = r - l;
                int rh = b - t;
                int ow = or - ol;
                int oh = ob - ot;
                if (rw <= 0 || rh <= 0 || (rw == ow && rh == oh)
                        || embeddedActive || dashCardVisible || view == null) return;
                float dw = clampDockWidth(rw * 0.088f);
                boolean right = view.getTheme().isDockOnRight();
                int cleft = right ? 0 : Math.round(dw);
                int cw = Math.max(1, rw - Math.round(dw));
                applyEmbeddedLayout(false, cleft, 0, cw, rh, 0f, false);
            }
        });

        setContentView(rootContainer);
        view.requestFocus();
        SurfaceProvider.setAppDisplayListener(new SurfaceProvider.AppDisplayListener() {
            @Override
            public void onAppDisplayIdChanged(final int did) {
                if (did > 0) {
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (view != null) {
                                view.onAppDisplayReady(did);
                            }
                        }
                    });
                }
            }
        });
        SurfaceProvider.setAppDisplayId(-1);
        startSelfUiTouchServer();
        playConnectChime();
        Log.i(TAG, "CarUiActivity created display=" + displayId);
    }

    private void playConnectChime() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException ignored) {
                    return;
                }
                final AssetFileDescriptor afd;
                try {
                    afd = getAssets().openFd("sounds/carplay_connect.wav");
                } catch (Throwable t) {
                    Log.w(TAG, "connect chime asset open failed: " + t);
                    return;
                }
                MediaPlayer created = null;
                try {
                    MediaPlayer mp = new MediaPlayer();
                    created = mp;
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
                    mp.setDataSource(afd.getFileDescriptor(),
                            afd.getStartOffset(), afd.getLength());
                    mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                        @Override
                        public void onCompletion(MediaPlayer m) {
                            releaseChime(m, afd);
                        }
                    });
                    mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                        @Override
                        public boolean onError(MediaPlayer m, int what, int extra) {
                            releaseChime(m, afd);
                            return true;
                        }
                    });
                    mp.prepare();
                    mp.start();
                } catch (Throwable t) {
                    Log.w(TAG, "connect chime play failed: " + t);
                    releaseChime(created, afd);
                }
            }
        }, "carui-connect-chime");
        t.setDaemon(true);
        t.start();
    }

    private static void releaseChime(MediaPlayer mp, AssetFileDescriptor afd) {
        if (mp != null) {
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        }
        if (afd != null) {
            try {
                afd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (view != null) {
            view.onSystemUiModeChanged();
        }
    }

    private void applyEmbeddedLayout(boolean visible, int leftPx, int topPx,
                                     int widthPx, int heightPx,
                                     float cornerRadiusPx, boolean centerCrop) {
        if (appSurfaceView == null || appCardContainer == null) return;
        int left = Math.max(0, leftPx);
        int top = Math.max(0, topPx);
        int width = Math.max(1, widthPx);
        int height = Math.max(1, heightPx);
        ViewGroup.LayoutParams raw = appCardContainer.getLayoutParams();
        if (raw instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
            if (lp.width != width || lp.height != height
                    || lp.leftMargin != left || lp.topMargin != top) {
                lp.width = width;
                lp.height = height;
                lp.leftMargin = left;
                lp.topMargin = top;
                appCardContainer.setLayoutParams(lp);
            }
        }
        appCornerRadius = Math.max(0f, cornerRadiusPx);
        appCardContainer.invalidateOutline();
        boolean prevCardVisible = dashCardVisible;
        int prevCardLeft = dashCardLeft;
        int prevCardTop = dashCardTop;
        int prevCardRight = dashCardRight;
        int prevCardBottom = dashCardBottom;
        float prevCardScale = dashCardScale;
        float prevCardTx = dashCardTx;
        float prevCardTy = dashCardTy;
        boolean newCardVisible = visible && centerCrop;
        if (centerCrop && appBufferW > 0 && appBufferH > 0
                && width > 0 && height > 0) {
            // Uniform scale (1:1 aspect ratio, zero distortion) + center-crop
            // inside the rounded-corner container; appSurfaceView never resizes.
            float scale = Math.max((float) width / (float) appBufferW,
                    (float) height / (float) appBufferH);
            float tx = (width - appBufferW * scale) * 0.5f;
            float ty = (height - appBufferH * scale) * 0.5f;
            appSurfaceView.setPivotX(0f);
            appSurfaceView.setPivotY(0f);
            appSurfaceView.setScaleX(scale);
            appSurfaceView.setScaleY(scale);
            appSurfaceView.setTranslationX(tx);
            appSurfaceView.setTranslationY(ty);
            dashCardLeft = left;
            dashCardTop = top;
            dashCardRight = left + width;
            dashCardBottom = top + height;
            dashCardScale = scale;
            dashCardTx = tx;
            dashCardTy = ty;
        } else {
            // Full embedded app mode: fit 100% of the app buffer inside the
            // rounded inset window with zero edge clipping.
            float sx = 1f;
            float sy = 1f;
            if (appBufferW > 0 && appBufferH > 0) {
                sx = (float) width / (float) appBufferW;
                sy = (float) height / (float) appBufferH;
            }
            appSurfaceView.setPivotX(0f);
            appSurfaceView.setPivotY(0f);
            appSurfaceView.setScaleX(sx);
            appSurfaceView.setScaleY(sy);
            appSurfaceView.setTranslationX(0f);
            appSurfaceView.setTranslationY(0f);
        }
        dashCardVisible = newCardVisible;
        boolean cardChanged = newCardVisible != prevCardVisible
                || (newCardVisible
                && (dashCardLeft != prevCardLeft
                || dashCardTop != prevCardTop
                || dashCardRight != prevCardRight
                || dashCardBottom != prevCardBottom
                || dashCardScale != prevCardScale
                || dashCardTx != prevCardTx
                || dashCardTy != prevCardTy));
        if (cardChanged) {
            pushCardState(activeTouchClient);
        }
        appSurfaceView.setAlpha(1f);
        if (visible) {
            if (rootContainer != null
                    && rootContainer.indexOfChild(appCardContainer)
                    != rootContainer.getChildCount() - 1) {
                appCardContainer.bringToFront();
            }
        } else {
            if (view != null && rootContainer != null
                    && rootContainer.indexOfChild(view)
                    != rootContainer.getChildCount() - 1) {
                view.bringToFront();
            }
        }
    }

    private void applyCenterCropTransform(int width, int height) {
        if (appSurfaceView == null) return;
        if (appBufferW > 0 && appBufferH > 0 && width > 0 && height > 0) {
            float bufAspect = (float) appBufferW / (float) appBufferH;
            float viewAspect = (float) width / (float) height;
            float sx = 1f;
            float sy = 1f;
            if (bufAspect > viewAspect) {
                sx = bufAspect / viewAspect;
            } else {
                sy = viewAspect / bufAspect;
            }
            Matrix m = new Matrix();
            m.setScale(sx, sy, width * 0.5f, height * 0.5f);
            appSurfaceView.setTransform(m);
        } else {
            appSurfaceView.setTransform(new Matrix());
        }
    }

    private void pushEmbeddedState(final Socket s) {
        final boolean active = embeddedActive;
        final int left = embeddedLeft;
        final int right = embeddedRight;
        touchWriteExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (s == null || s.isClosed() || !s.isConnected()) return;
                    String msg = "APP " + (active ? 1 : 0) + " "
                            + left + " " + right + "\n";
                    synchronized (touchWriteLock) {
                        java.io.OutputStream out = s.getOutputStream();
                        out.write(msg.getBytes("UTF-8"));
                        out.flush();
                    }
                    Log.i(TAG, "pushEmbeddedState sent: " + msg.trim());
                } catch (Throwable t) {
                    Log.w(TAG, "pushEmbeddedState failed: " + t);
                }
            }
        });
    }

    private void pushCardState(final Socket s) {
        final boolean vis = dashCardVisible;
        final int cl = dashCardLeft;
        final int ct = dashCardTop;
        final int cr = dashCardRight;
        final int cb = dashCardBottom;
        final float sc = dashCardScale;
        final float tx = dashCardTx;
        final float ty = dashCardTy;
        touchWriteExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (s == null || s.isClosed() || !s.isConnected()) return;
                    String msg = "CARD " + (vis ? 1 : 0) + " "
                            + cl + " " + ct + " " + cr + " " + cb + " "
                            + sc + " " + tx + " " + ty + "\n";
                    synchronized (touchWriteLock) {
                        java.io.OutputStream out = s.getOutputStream();
                        out.write(msg.getBytes("UTF-8"));
                        out.flush();
                    }
                    Log.i(TAG, "pushCardState sent: " + msg.trim());
                } catch (Throwable t) {
                    Log.w(TAG, "pushCardState failed: " + t);
                }
            }
        });
    }

    private static float clampDockWidth(float w) {
        if (w < 76f) return 76f;
        if (w > 136f) return 136f;
        return w;
    }

    private void renderTextBitmap() {
        try {
            Bitmap b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            int displayId = 1;
            if (getIntent() != null) {
                displayId = getIntent().getIntExtra("displayId", 1);
            }
            if (displayId <= 0) displayId = 1;
            CarPlayDesktopView v = new CarPlayDesktopView(this, displayId, null);
            v.layout(0, 0, 1920, 1080);
            v.draw(c);
            File f = new File(getFilesDir(), "carui_text.png");
            f.getParentFile().mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
            out.close();
            v.release();
            Log.i(TAG, "text bitmap written " + f.length());
        } catch (Throwable t) {
            Log.e(TAG, "text bitmap failed", t);
        }
    }

    private void startSelfUiTouchServer() {
        final File portFile = new File(SELFUI_PORT_FILE);
        touchRunning = true;
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                int port = -1;
                try {
                    File dir = portFile.getParentFile();
                    if (dir != null) dir.mkdirs();
                    ServerSocket fixed = null;
                    try {
                        fixed = new ServerSocket();
                        fixed.setReuseAddress(true);
                        fixed.bind(new InetSocketAddress(
                                InetAddress.getByName("127.0.0.1"),
                                DEFAULT_SELFUI_TOUCH_PORT), 8);
                        ss = fixed;
                    } catch (Throwable fixedFailed) {
                        if (fixed != null) {
                            try {
                                fixed.close();
                            } catch (Throwable ignored) {
                            }
                        }
                        ss = new ServerSocket(0, 8,
                                InetAddress.getByName("127.0.0.1"));
                    }
                    port = ss.getLocalPort();
                    touchServer = ss;
                    ownedTouchPort = port;
                    try {
                        if (portFile.exists()) portFile.delete();
                        FileOutputStream fos = new FileOutputStream(portFile);
                        fos.write(Integer.toString(port).getBytes("UTF-8"));
                        fos.close();
                    } catch (Throwable ignored) {
                    }
                    Log.i(TAG, "selfui touch server port=" + port);
                    while (touchRunning && !ss.isClosed()) {
                        Socket s = null;
                        try {
                            s = ss.accept();
                            activeTouchClient = s;
                            s.setTcpNoDelay(true);
                            pushEmbeddedState(s);
                            pushCardState(s);
                            BufferedReader br = new BufferedReader(
                                    new InputStreamReader(s.getInputStream(), "UTF-8"));
                            long downTime = 0L;
                            String line;
                            while (touchRunning && (line = br.readLine()) != null) {
                                String trimmed = line.trim();
                                if (trimmed.length() == 0) continue;
                                String[] p = trimmed.split(" +");
                                if (p.length >= 2 && "KEY".equalsIgnoreCase(p[0])) {
                                    final int kc;
                                    try {
                                        kc = Integer.parseInt(p[1]);
                                    } catch (Throwable t) {
                                        continue;
                                    }
                                    uiHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (view != null) view.handleHardwareKey(kc);
                                        }
                                    });
                                    continue;
                                }
                                if (p.length < 3) continue;
                                if ("HOME".equalsIgnoreCase(p[0])) {
                                    uiHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (view != null) {
                                                view.goHomeFromHost();
                                            }
                                        }
                                    });
                                    continue;
                                }
                                int action;
                                if ("DOWN".equalsIgnoreCase(p[0])) {
                                    action = MotionEvent.ACTION_DOWN;
                                } else if ("MOVE".equalsIgnoreCase(p[0])) {
                                    action = MotionEvent.ACTION_MOVE;
                                } else if ("UP".equalsIgnoreCase(p[0])) {
                                    action = MotionEvent.ACTION_UP;
                                } else if ("CANCEL".equalsIgnoreCase(p[0])) {
                                    action = MotionEvent.ACTION_CANCEL;
                                } else {
                                    continue;
                                }
                                float x;
                                float y;
                                try {
                                    x = Float.parseFloat(p[1]);
                                    y = Float.parseFloat(p[2]);
                                } catch (NumberFormatException nfe) {
                                    continue;
                                }
                                long now = SystemClock.uptimeMillis();
                                if (action == MotionEvent.ACTION_DOWN || downTime == 0L) {
                                    downTime = now;
                                }
                                final int fAction = action;
                                final float fx = x;
                                final float fy = y;
                                final long fDownTime = downTime;
                                final long fNow = now;
                                uiHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isResumed && view != null) {
                                            final MotionEvent ev = MotionEvent.obtain(
                                                    fDownTime, fNow, fAction, fx, fy, 0);
                                            ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                                            view.dispatchTouchEvent(ev);
                                            ev.recycle();
                                        }
                                    }
                                });
                                if (action == MotionEvent.ACTION_UP
                                        || action == MotionEvent.ACTION_CANCEL) {
                                    downTime = 0L;
                                }
                            }
                        } catch (Throwable t) {
                            if (touchRunning) {
                                Log.i(TAG, "selfui touch client: " + t);
                            }
                        } finally {
                            if (s != null) {
                                if (activeTouchClient == s) {
                                    activeTouchClient = null;
                                }
                                try {
                                    s.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "selfui touch server failed", t);
                } finally {
                    if (ss != null) {
                        try {
                            ss.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    deletePortFileIfMatches(portFile, port);
                }
            }
        }, "selfui-touch");
        th.setDaemon(true);
        touchThread = th;
        th.start();
    }

    private static void deletePortFileIfMatches(File portFile, int port) {
        if (port < 0 || !portFile.exists()) return;
        try {
            FileInputStream in = new FileInputStream(portFile);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            in.close();
            String content = n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "";
            if (content.equals(Integer.toString(port))) {
                portFile.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onBackPressed() {
        if (view != null) {
            view.handleBackAction();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) setIntent(intent);
        if (view != null && intent != null) {
            view.handleExternalAction(intent.getStringExtra("action"));
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                && view != null && view.handleHardwareKey(event.getKeyCode())) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (view != null) view.handleBackAction();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        hideSystemUi();
        if (view != null) {
            view.requestFocus();
        }
    }

    @Override
    protected void onPause() {
        isResumed = false;
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
    }

    private void hideSystemUi() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    @Override
    protected void onDestroy() {
        SurfaceProvider.setAppDisplayListener(null);
        try {
            touchWriteExec.shutdownNow();
        } catch (Throwable ignored) {
        }
        touchRunning = false;
        Socket cs = activeTouchClient;
        activeTouchClient = null;
        if (cs != null) {
            try {
                cs.close();
            } catch (Throwable ignored) {
            }
        }
        ServerSocket ss = touchServer;
        touchServer = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
        if (ownedTouchPort > 0) {
            deletePortFileIfMatches(new File(SELFUI_PORT_FILE), ownedTouchPort);
            ownedTouchPort = -1;
        }
        Thread th = touchThread;
        touchThread = null;
        if (th != null) th.interrupt();
        if (appSurfaceView != null) {
            appSurfaceView.setSurfaceTextureListener(null);
        }
        Surface s = appSurface;
        appSurface = null;
        if (s != null) {
            SurfaceProvider.clearAppSurface(s);
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
        if (view != null) {
            view.release();
            view = null;
        }
        super.onDestroy();
    }
}
