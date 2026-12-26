package com.n.ocarhost;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Root app_process host that reproduces the original OCar CarCast display:
 * a real VirtualDisplay (car resolution/density) backed by a MediaCodec
 * H.264 input surface, with OCar's Cast UI launched inside that display.
 * H.264 Annex-B is written to stdout (consumed by the AirPlay daemon);
 * all diagnostics go to stderr.
 */
public final class OcarCastHost {
    private static final String TAG = "OCARCAST";
    private static final String DISPLAY_FILE =
            "/data/local/tmp/carplay/ocar_cast_display_id";
    private static final String PID_FILE =
            "/data/local/tmp/carplay/ocar_cast.pid";

    private static OutputStream rawOut;
    private static VirtualDisplay vdisplay;
    private static MediaCodec codec;

    private static void log(String s) {
        try {
            System.err.println(TAG + " " + s);
            System.err.flush();
        } catch (Throwable ignored) {
        }
    }

    private static int runSh(String cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File("/dev/null"));
            Process p = pb.start();
            return p.waitFor();
        } catch (Throwable t) {
            log("runSh failed: " + cmd + " -> " + t);
            return -1;
        }
    }

    private static void writeText(String path, String value) {
        try {
            FileOutputStream fos = new FileOutputStream(path);
            fos.write(value.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            log("write " + path + " failed: " + t);
        }
    }

    private static boolean isAnnexB(byte[] d) {
        return d.length >= 4 && d[0] == 0 && d[1] == 0
                && (d[2] == 1 || (d[2] == 0 && d[3] == 1));
    }

    private static List<byte[]> parseNals(byte[] data) {
        List<byte[]> out = new ArrayList<byte[]>();
        if (data == null || data.length < 4) return out;
        if (isAnnexB(data)) {
            int start = -1;
            int i = 0;
            while (i + 3 < data.length) {
                int sc = 0;
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0
                        && data[i + 3] == 1) {
                    sc = 4;
                } else if (data[i] == 0 && data[i + 1] == 0
                        && data[i + 2] == 1) {
                    sc = 3;
                }
                if (sc > 0) {
                    if (start >= 0 && i > start) {
                        out.add(Arrays.copyOfRange(data, start, i));
                    }
                    i += sc;
                    start = i;
                } else {
                    i++;
                }
            }
            if (start >= 0 && start < data.length) {
                out.add(Arrays.copyOfRange(data, start, data.length));
            }
        } else {
            int i = 0;
            while (i + 4 <= data.length) {
                int len = ((data[i] & 0xff) << 24) | ((data[i + 1] & 0xff) << 16)
                        | ((data[i + 2] & 0xff) << 8) | (data[i + 3] & 0xff);
                i += 4;
                if (len <= 0 || i + len > data.length) break;
                out.add(Arrays.copyOfRange(data, i, i + len));
                i += len;
            }
        }
        return out;
    }

    private static int nalType(byte[] n) {
        return (n == null || n.length == 0) ? 0 : (n[0] & 0x1f);
    }

    private static void writeNal(ByteArrayOutputStream out, byte[] nal)
            throws Exception {
        out.write(new byte[]{0, 0, 0, 1});
        out.write(nal);
    }

    private static byte[] byteBufferBytes(ByteBuffer bb) {
        if (bb == null) return null;
        ByteBuffer dup = bb.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    private static void cleanup() {
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (vdisplay != null) vdisplay.release();
        } catch (Throwable ignored) {
        }
        try {
            new File(DISPLAY_FILE).delete();
            new File(PID_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    public static void main(String[] args) {
        int w = args.length > 0 ? Integer.parseInt(args[0]) : 1024;
        int h = args.length > 1 ? Integer.parseInt(args[1]) : 600;
        int dpi = args.length > 2 ? Integer.parseInt(args[2]) : 128;
        int bitrate = args.length > 3 ? Integer.parseInt(args[3]) : 6000000;
        try {
            log("start " + w + "x" + h + "@" + dpi + " bitrate=" + bitrate);
            runSh("am force-stop com.oplus.ocar; am force-stop com.n.carplayui");

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface inputSurface = codec.createInputSurface();
            codec.start();

            android.os.Looper.prepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context ctx = (Context) at.getMethod("getSystemContext")
                    .invoke(thread);
            DisplayManager dm = (DisplayManager) ctx.getSystemService(
                    Context.DISPLAY_SERVICE);
            // PUBLIC(1) | PRESENTATION(2) | ALWAYS_UNLOCKED(64) |
            // TOUCH(128) | OWN_FOCUS(256) | TRUSTED(512) |
            // DESTROY_CONTENT_ON_REMOVAL(2048)
            int flags = 1 | 2 | 64 | 128 | 256 | 512 | 2048;
            vdisplay = dm.createVirtualDisplay("OcarCast", w, h, dpi,
                    inputSurface, flags);
            if (vdisplay == null) {
                throw new IllegalStateException("createVirtualDisplay returned null");
            }
            int displayId = vdisplay.getDisplay().getDisplayId();
            writeText(DISPLAY_FILE, Integer.toString(displayId));
            writeText(PID_FILE, Integer.toString(android.os.Process.myPid()));
            log("virtual display id=" + displayId);

            String call = "content call --uri "
                    + "content://com.oplus.ocar.OCarEntryProvider "
                    + "--method startOCarLauncher "
                    + "--extra android.activity.launchDisplayId:i:" + displayId
                    + " --extra com.oplus.ocar.screenWidthPx:i:" + w
                    + " --extra com.oplus.ocar.screenHeightPx:i:" + h
                    + " --extra com.oplus.ocar.screenDpi:i:" + dpi
                    + " --extra com.oplus.ocar.screenZoomLevel:i:1";
            log("provider rc=" + runSh(call));
            Thread.sleep(2000);
            log("launcher rc=" + runSh("am start --display " + displayId
                    + " -n com.oplus.ocar/.launcher.OCarLauncherImprovedActivity"));
            // OCar's cast startup may also bring a phone-side link page to
            // the main display; put the physical phone screen back on HOME
            // without disturbing the virtual cast display.
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(2500);
                        runSh("input -d 0 keyevent KEYCODE_HOME");
                    } catch (Throwable ignored) {
                    }
                }
            }).start();

            rawOut = new FileOutputStream(FileDescriptor.out);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] sps = null;
            byte[] pps = null;
            long frames = 0;
            while (true) {
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, 100000);
                } catch (IllegalStateException ise) {
                    log("dequeue state: " + ise);
                    break;
                }
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    log("output format " + of);
                    if (of.containsKey("csd-0")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-0")))) {
                            if (nalType(n) == 7) sps = n;
                            else if (nalType(n) == 8) pps = n;
                        }
                    }
                    if (of.containsKey("csd-1")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-1")))) {
                            if (nalType(n) == 7) sps = n;
                            else if (nalType(n) == 8) pps = n;
                        }
                    }
                    continue;
                }
                if (idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
                if (idx < 0) continue;
                try {
                    ByteBuffer out = codec.getOutputBuffer(idx);
                    boolean config = (info.flags
                            & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (out != null && info.size > 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        out.get(data);
                        List<byte[]> nals = parseNals(data);
                        for (byte[] n : nals) {
                            int t = nalType(n);
                            if (t == 7) sps = n;
                            else if (t == 8) pps = n;
                        }
                        if (!config && !nals.isEmpty()) {
                            boolean hasIdr = false;
                            boolean hasSps = false;
                            boolean hasPps = false;
                            for (byte[] n : nals) {
                                int t = nalType(n);
                                if (t == 5) hasIdr = true;
                                if (t == 7) hasSps = true;
                                if (t == 8) hasPps = true;
                            }
                            ByteArrayOutputStream au = new ByteArrayOutputStream();
                            if (hasIdr && sps != null && !hasSps) {
                                writeNal(au, sps);
                            }
                            if (hasIdr && pps != null && !hasPps) {
                                writeNal(au, pps);
                            }
                            for (byte[] n : nals) writeNal(au, n);
                            byte[] bytes = au.toByteArray();
                            try {
                                rawOut.write(bytes);
                                rawOut.flush();
                            } catch (Throwable ioe) {
                                log("stdout closed: " + ioe);
                                break;
                            }
                            frames++;
                            if (frames <= 3 || frames % 120 == 0) {
                                log("frame " + frames + " size=" + bytes.length
                                        + " idr=" + hasIdr);
                            }
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(idx, false);
                }
            }
        } catch (Throwable t) {
            log("FAIL " + t);
            t.printStackTrace(System.err);
            cleanup();
            System.exit(1);
        }
        cleanup();
        System.exit(0);
    }
}
