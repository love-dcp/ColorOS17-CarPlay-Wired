package com.n.ocarhost;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.Display;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Loopback bridge that lets CarWith's official CarLife 4.1 server render the
 * virtual display while this process forwards its H.264 stream as OCF1 to the
 * AirPlay/CarPlay daemon and translates touch input back over CarLife CTRL.
 */
public final class CarWithBridgeHost {
    private static final String TAG = "CARWITH";
    private static final String HOST = "127.0.0.1";

    private static final int PORT_CMD = 7240;
    private static final int PORT_VIDEO = 8240;
    private static final int PORT_MEDIA = 9240;
    private static final int PORT_TTS = 9241;
    private static final int PORT_VR = 9242;
    private static final int PORT_CTRL = 9340;
    private static final int PORT_DATA = 9440;

    private static final int CMD_HU_PROTOCOL_VERSION = 0x00018001;
    private static final int CMD_VERSION_MATCH_STATUS = 0x00010002;
    private static final int CMD_HU_INFO = 0x00018003;
    private static final int CMD_MD_INFO = 0x00010004;
    private static final int CMD_VIDEO_ENCODER_INIT = 0x00018007;
    private static final int CMD_VIDEO_ENCODER_INIT_DONE = 0x00010008;
    private static final int CMD_VIDEO_ENCODER_START = 0x00018009;
    private static final int CMD_VIDEO_ENCODER_PAUSE = 0x0001800A;
    private static final int CMD_SCREEN_ON = 0x00010018;
    private static final int CMD_FOREGROUND = 0x0001001B;
    private static final int CMD_HU_GO_TO_FOREGROUND = 0x00018025;
    private static final int CMD_HU_STATISTIC_INFO = 0x00018027;
    private static final int CMD_HU_AUTHEN_REQUEST = 0x00018048;
    private static final int CMD_MD_AUTHEN_RESPONSE = 0x00010049;
    private static final int CMD_HU_AUTHEN_RESULT = 0x0001804A;
    private static final int CMD_MD_AUTHEN_RESULT = 0x0001004B;
    private static final int CMD_HU_MD_AUTH_RESULT_ACK = 0x0001804C;
    private static final int CMD_MD_FEATURE_CONFIG_REQUEST = 0x00010051;
    private static final int CMD_HU_FEATURE_CONFIG_RESPONSE = 0x00018052;
    private static final int CMD_MD_EXIT = 0x00010059;
    private static final int CMD_MD_RSA_KEY_REQUEST = 0x0001006A;
    private static final int CMD_HU_RSA_PUBLIC_KEY = 0x0001806B;
    private static final int CMD_MD_AES_SEED = 0x0001006C;
    private static final int CMD_HU_AES_ACK = 0x0001806D;
    private static final int CMD_MD_ENCRYPT_READY = 0x0001006E;

    private static final int VIDEO_DATA = 0x00020001;
    private static final int VIDEO_HEARTBEAT = 0x00020002;

    private static final int MEDIA_INIT = 0x00030001;
    private static final int MEDIA_STOP = 0x00030002;
    private static final int MEDIA_PAUSE = 0x00030003;
    private static final int MEDIA_RESUME = 0x00030004;
    private static final int MEDIA_DATA = 0x00030006;

    private static final int TTS_INIT = 0x00040001;
    private static final int TTS_STOP = 0x00040002;
    private static final int TTS_DATA = 0x00040003;

    private static final int CTRL_TOUCH_ACTION = 0x00068001;
    private static final int CTRL_TOUCH_DOWN = 0x00068002;
    private static final int CTRL_TOUCH_UP = 0x00068003;
    private static final int CTRL_TOUCH_MOVE = 0x00068004;

    private static final String TOUCH_PORT_FILE =
            "/data/local/tmp/carplay/touch.port";
    private static final String AUDIO_PORT_FILE =
            "/data/local/tmp/carplay/carwith_audio.port";
    private static final String DISPLAY_ID_FILE =
            "/data/local/tmp/carplay/ocar_cast_display_id";
    private static final String PID_FILE =
            "/data/local/tmp/carplay/ocar_cast.pid";
    private static final String LAUNCH_ACTIVITY_CMD =
            "P=/data/user/0/com.miui.carlink/shared_prefs/ucar_settings_data_bg.xml; "
                    + "D=/data/user/0/com.miui.carlink/shared_prefs; "
                    + "grep -q 'is_agree_carlife\" value=\"true\"' \"$P\" 2>/dev/null || { "
                    + "printf \"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\\n"
                    + "<map>\\n    <boolean name=\\\"is_agree_carlife\\\" value=\\\"true\\\" />\\n</map>\\n\" > \"$P\"; "
                    + "chown \"$(stat -c '%u:%g' \"$D\")\" \"$P\"; "
                    + "chmod 660 \"$P\"; "
                    + "am force-stop com.miui.carlink; sleep 1; }; "
                    + "am start --user 0 -n com.miui.carlink/com.miui.carlink.castfwk.usb.CarlifeAdbActivity";

    private static final int MAX_CMD_PAYLOAD = 128 * 1024;
    private static final int MAX_VIDEO_PAYLOAD = 4 * 1024 * 1024;
    private static final int MAX_AUDIO_PAYLOAD = 512 * 1024;
    private static final int AUDIO_RING_CAPACITY = 192000;
    private static final int AUDIO_TICK_BYTES = 1920;
    private static final long AUDIO_TICK_NANOS = 10_000_000L;
    private static final byte[] EMPTY = new byte[0];
    private static final Object OUT_LOCK = new Object();
    private static final Object PORT_LOCK = new Object();
    private static final Object AUDIO_CLIENT_LOCK = new Object();
    private static final PcmRing mediaRing =
            new PcmRing(AUDIO_RING_CAPACITY);
    private static final PcmRing ttsRing =
            new PcmRing(AUDIO_RING_CAPACITY);

    private static volatile OutputStream rawOut;
    private static volatile Round currentRound;
    private static volatile int reqW = 1024;
    private static volatile int reqH = 600;
    private static volatile int reqFps = 30;
    private static int reqBitrate = 12000000;
    private static long touchOkCount = 0L;
    private static boolean touchServerStarted = false;
    private static boolean audioServerStarted = false;
    private static volatile Socket audioClient;

    private static final class Frame {
        final int type;
        final byte[] payload;

        Frame(int type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }
    }

    private static final class PcmRing {
        private final byte[] buf;
        private int head;
        private int size;

        PcmRing(int capacity) {
            this.buf = new byte[capacity];
        }

        synchronized void clear() {
            head = 0;
            size = 0;
        }

        synchronized void push(byte[] data, int len) {
            if (data == null || len <= 0) return;
            if (len > buf.length) {
                System.arraycopy(data, len - buf.length, buf, 0,
                        buf.length);
                head = 0;
                size = buf.length;
                return;
            }
            int overflow = size + len - buf.length;
            if (overflow > 0) {
                head = (head + overflow) % buf.length;
                size -= overflow;
            }
            int tail = (head + size) % buf.length;
            int first = Math.min(len, buf.length - tail);
            System.arraycopy(data, 0, buf, tail, first);
            if (first < len) {
                System.arraycopy(data, first, buf, 0, len - first);
            }
            size += len;
        }

        synchronized int read(byte[] dst, int max) {
            int n = Math.min(size, max);
            if (n <= 0) return 0;
            int first = Math.min(n, buf.length - head);
            System.arraycopy(buf, head, dst, 0, first);
            if (first < n) {
                System.arraycopy(buf, 0, dst, first, n - first);
            }
            head = (head + n) % buf.length;
            size -= n;
            return n;
        }
    }

    private static final class Round {
        final Socket cmdSock;
        final Socket videoSock;
        final Socket mediaSock;
        final Socket ttsSock;
        final Socket vrSock;
        final Socket ctrlSock;
        final Socket dataSock;

        final InputStream cmdIn;
        final OutputStream cmdOut;
        final InputStream videoIn;
        final OutputStream ctrlOut;

        final Object cmdWriteLock = new Object();
        final Object ctrlWriteLock = new Object();
        final Object keyLock = new Object();

        volatile byte[] aesKey;
        volatile boolean encryptReady;
        volatile boolean aesAckSent;
        volatile boolean pauseSent;
        volatile boolean encoderStarted;
        volatile boolean hqMirrorActive;
        volatile boolean hqMirrorStarted;
        volatile boolean hqMirrorFailed;
        volatile long hqMirrorStartMs;
        volatile boolean featureConfigSent;
        volatile boolean videoInitSent;
        volatile boolean closed;

        volatile int encW = reqW;
        volatile int encH = reqH;
        volatile int encFps = reqFps;

        volatile String brand = "";
        volatile String model = "";
        volatile String sdk = "";
        volatile String challengeHex = "";
        volatile boolean versionMatched;
        volatile boolean mdInfoSeen;
        volatile boolean challengeIssued;
        volatile KeyPair rsaKeyPair;
        volatile int decryptFallbacks;

        Round(Socket cmdSock, Socket videoSock, Socket mediaSock,
              Socket ttsSock, Socket vrSock, Socket ctrlSock,
              Socket dataSock) throws IOException {
            this.cmdSock = cmdSock;
            this.videoSock = videoSock;
            this.mediaSock = mediaSock;
            this.ttsSock = ttsSock;
            this.vrSock = vrSock;
            this.ctrlSock = ctrlSock;
            this.dataSock = dataSock;
            this.cmdIn = cmdSock.getInputStream();
            this.cmdOut = cmdSock.getOutputStream();
            this.videoIn = videoSock.getInputStream();
            this.ctrlOut = ctrlSock.getOutputStream();
        }

        void closeAll(String why) {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            log("round closed: " + why);
            closeQuietly(cmdSock);
            closeQuietly(videoSock);
            closeQuietly(mediaSock);
            closeQuietly(ttsSock);
            closeQuietly(vrSock);
            closeQuietly(ctrlSock);
            closeQuietly(dataSock);
            synchronized (keyLock) {
                keyLock.notifyAll();
            }
        }
    }

    private CarWithBridgeHost() {
    }

    public static void run(int w, int h, int frameRate) {
        run(w, h, frameRate, (w >= 1280 && h >= 720) ? 12000000 : 6000000);
    }

    public static void run(int w, int h, int frameRate, int bitrate) {
        reqW = w > 0 ? w : 1024;
        reqH = h > 0 ? h : 600;
        reqFps = frameRate > 0 ? frameRate : 30;
        reqBitrate = bitrate > 0 ? bitrate
                : ((reqW >= 1280 && reqH >= 720) ? 12000000 : 6000000);
        try {
            rawOut = new FileOutputStream(FileDescriptor.out);
            writeText(PID_FILE, Integer.toString(android.os.Process.myPid()));
            log("bridge starting req=" + reqW + "x" + reqH + "@" + reqFps);
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                    @Override
                    public void run() {
                        Round r = currentRound;
                        if (r != null) {
                            sendPauseBestEffort(r);
                            r.closeAll("shutdown");
                        }
                    }
                }, "carwith-shutdown"));
            } catch (Throwable ignored) {
            }
            startTouchServer();
            startAudioServer();
            int consecutiveFails = 0;
            while (true) {
                Round round = tryDial(consecutiveFails == 0 || consecutiveFails % 10 == 0);
                if (round == null) {
                    if (consecutiveFails == 0 || consecutiveFails % 50 == 0) {
                        launchCarlifeActivity();
                    }
                    consecutiveFails++;
                    sleepQuietly(150);
                    continue;
                }
                consecutiveFails = 0;
                currentRound = round;
                log("connected all 7 ports");
                startVideoThread(round);
                startAudioChannel(round, round.mediaSock, false);
                startAudioChannel(round, round.ttsSock, true);
                startDrain(round, round.vrSock, "vr");
                startDrain(round, round.dataSock, "data");
                try {
                    cmdLoop(round);
                } catch (Throwable t) {
                    if (!round.closed) {
                        log("round ended: " + t);
                    }
                } finally {
                    round.closeAll("round end");
                    if (currentRound == round) {
                        currentRound = null;
                    }
                }
                sleepQuietly(600);
            }
        } catch (Throwable t) {
            log("FATAL " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void launchCarlifeActivity() {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/su", "0", "-c", LAUNCH_ACTIVITY_CMD);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new File("/dev/null"));
            Process p = pb.start();
            int rc = p.waitFor();
            log("launch CarlifeAdbActivity rc=" + rc);
        } catch (Throwable t) {
            log("launch CarlifeAdbActivity failed: " + t);
        }
    }

    private static Round tryDial(boolean logFailure) {
        Socket cmd = null;
        Socket video = null;
        Socket media = null;
        Socket tts = null;
        Socket vr = null;
        Socket ctrl = null;
        Socket data = null;
        try {
            cmd = connectPort(PORT_CMD);
            video = connectPort(PORT_VIDEO);
            ctrl = connectPort(PORT_CTRL);
            media = connectPort(PORT_MEDIA);
            tts = connectPort(PORT_TTS);
            vr = connectPort(PORT_VR);
            data = connectPort(PORT_DATA);
            Round round = new Round(cmd, video, media, tts, vr, ctrl, data);
            cmd.setSoTimeout(30000);
            return round;
        } catch (Throwable t) {
            if (logFailure) {
                log("dial failed: " + t.getMessage());
            }
            closeQuietly(cmd);
            closeQuietly(video);
            closeQuietly(media);
            closeQuietly(tts);
            closeQuietly(vr);
            closeQuietly(ctrl);
            closeQuietly(data);
            return null;
        }
    }

    private static Socket connectPort(int port) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(InetAddress.getByName(HOST), port),
                    500);
            s.setTcpNoDelay(true);
            return s;
        } catch (IOException e) {
            closeQuietly(s);
            throw new IOException("port " + port + ": " + e.getMessage(), e);
        }
    }

    private static void cmdLoop(final Round r) throws Exception {
        writeCmd(r, CMD_HU_PROTOCOL_VERSION, encodeProtocolVersion());
        int unknownLogs = 0;
        while (!r.closed) {
            Frame f;
            try {
                f = readFrame(r.cmdIn, false, MAX_CMD_PAYLOAD);
            } catch (EOFException e) {
                log("cmd EOF");
                return;
            }
            if (f.type == CMD_MD_EXIT) {
                log("md exit");
                return;
            }
            byte[] payload = decryptIncoming(r, f.payload,
                    "CMD 0x" + hex32(f.type));
            boolean handled = handleCmd(r, f.type, payload);
            if (!handled && unknownLogs++ < 12) {
                log("cmd rx unhandled 0x" + hex32(f.type)
                        + " len=" + payload.length);
            }
        }
    }

    private static boolean handleCmd(final Round r, int type, byte[] payload)
            throws Exception {
        switch (type) {
            case CMD_VERSION_MATCH_STATUS: {
                long status = readVarintField(payload, 1);
                if (status == 1L) {
                    r.versionMatched = true;
                    log("handshake version ok");
                    maybeIssueChallenge(r);
                } else {
                    log("handshake version mismatch status=" + status);
                }
                return true;
            }
            case CMD_MD_INFO: {
                String b = readStringField(payload, 4);
                String m = readStringField(payload, 14);
                String s = readStringField(payload, 20);
                r.brand = b == null ? "" : b;
                r.model = m == null ? "" : m;
                r.sdk = s == null ? "" : s;
                r.mdInfoSeen = true;
                log("md_info brand=" + r.brand + " model=" + r.model
                        + " sdk=" + r.sdk);
                maybeIssueChallenge(r);
                return true;
            }
            case CMD_MD_AUTHEN_RESPONSE: {
                String proof = readStringField(payload, 1);
                String challengeHex = r.challengeHex == null
                        ? "" : r.challengeHex;
                String challengeBody = challengeHex.startsWith("2.0;")
                        ? challengeHex.substring(4) : challengeHex;
                String expected = md5Hex("CARLIFE" + r.brand + r.model
                        + r.sdk + challengeBody);
                boolean ok = proof != null && expected.equalsIgnoreCase(proof);
                if (ok) {
                    writeCmd(r, CMD_HU_AUTHEN_RESULT, encodeSingleBool(true));
                    log("auth ok");
                    writeCmd(r, CMD_HU_INFO, encodeHuInfo());
                    writeCmd(r, CMD_HU_STATISTIC_INFO, encodeStatisticInfo());
                } else {
                    log("auth failed proof=" + proof
                            + " expected=" + expected);
                    writeCmd(r, CMD_HU_AUTHEN_RESULT, encodeSingleBool(false));
                }
                return true;
            }
            case CMD_MD_AUTHEN_RESULT: {
                long status = readVarintField(payload, 1);
                if (status == 1L) {
                    writeCmd(r, CMD_HU_MD_AUTH_RESULT_ACK, EMPTY);
                    log("md auth result ok");
                } else {
                    log("md auth result rejected status=" + status);
                    r.closeAll("md auth rejected");
                }
                return true;
            }
            case CMD_MD_FEATURE_CONFIG_REQUEST: {
                if (!r.featureConfigSent) {
                    r.featureConfigSent = true;
                    writeCmd(r, CMD_HU_FEATURE_CONFIG_RESPONSE,
                            encodeFeatureConfigResponse());
                    log("feature config response sent");
                }
                return true;
            }
            case CMD_MD_RSA_KEY_REQUEST: {
                if (r.rsaKeyPair == null) {
                    KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                    kpg.initialize(2048);
                    r.rsaKeyPair = kpg.generateKeyPair();
                }
                String pubB64 = Base64.encodeToString(
                        r.rsaKeyPair.getPublic().getEncoded(),
                        Base64.NO_WRAP);
                writeCmd(r, CMD_HU_RSA_PUBLIC_KEY,
                        encodeSingleString(pubB64));
                log("rsa pub sent");
                return true;
            }
            case CMD_MD_AES_SEED: {
                String seed = readStringField(payload, 1);
                KeyPair kp = r.rsaKeyPair;
                if (kp == null || seed == null || seed.isEmpty()) {
                    log("aes seed missing");
                    return true;
                }
                byte[] wrapped = Base64.decode(seed, Base64.DEFAULT);
                Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                rsa.init(Cipher.DECRYPT_MODE, kp.getPrivate());
                byte[] key = rsa.doFinal(wrapped);
                if (key.length != 16 && key.length != 24
                        && key.length != 32) {
                    log("aes seed bad len=" + key.length);
                    return true;
                }
                synchronized (r.keyLock) {
                    r.aesKey = key;
                    r.keyLock.notifyAll();
                }
                log("aes seed ok len=" + key.length);
                writeCmd(r, CMD_HU_AES_ACK, EMPTY);
                r.aesAckSent = true;
                return true;
            }
            case CMD_MD_ENCRYPT_READY: {
                r.encryptReady = true;
                synchronized (r.keyLock) {
                    r.keyLock.notifyAll();
                }
                log("encrypt ready");
                if (!r.videoInitSent) {
                    r.videoInitSent = true;
                    writeCmd(r, CMD_VIDEO_ENCODER_INIT,
                            encodeVideoEncoderInit(reqW, reqH, reqFps));
                }
                return true;
            }
            case CMD_VIDEO_ENCODER_INIT_DONE: {
                int ew = (int) readVarintField(payload, 1);
                int eh = (int) readVarintField(payload, 2);
                int ef = (int) readVarintField(payload, 3);
                if (ew > 0) r.encW = ew;
                if (eh > 0) r.encH = eh;
                if (ef > 0) r.encFps = ef;
                log("video init_done " + r.encW + "x" + r.encH
                        + "@" + r.encFps);
                if (!r.hqMirrorStarted) {
                    r.hqMirrorStarted = true;
                    r.hqMirrorStartMs = System.currentTimeMillis();
                    startHqMirror(r);
                }
                writeCmd(r, CMD_VIDEO_ENCODER_START, EMPTY);
                r.encoderStarted = true;
                try {
                    r.cmdSock.setSoTimeout(0);
                } catch (Throwable ignored) {
                }
                return true;
            }
            case CMD_SCREEN_ON:
            case CMD_FOREGROUND: {
                writeCmd(r, CMD_HU_GO_TO_FOREGROUND, EMPTY);
                log("foreground reply");
                return true;
            }
            default:
                return false;
        }
    }

    private static void maybeIssueChallenge(Round r) throws IOException {
        if (r.challengeIssued || !r.versionMatched || !r.mdInfoSeen) {
            return;
        }
        r.challengeHex = UUID.randomUUID().toString().replace("-", "");
        r.challengeIssued = true;
        writeCmd(r, CMD_HU_AUTHEN_REQUEST,
                encodeSingleString("2.0;" + r.challengeHex));
        log("auth challenge sent");
    }

    private static byte[] encodeProtocolVersion() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, 4);
        writeVarintField(out, 2, 1);
        return out.toByteArray();
    }

    private static byte[] encodeHuInfo() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeStringField(out, 1, "Android");
        writeStringField(out, 13, "CarPlay");
        writeStringField(out, 14, "CarPlay HU");
        writeStringField(out, 19, "14");
        writeStringField(out, 23, "02:00:5e:43:50:01");
        writeStringField(out, 24, "CarPlay");
        return out.toByteArray();
    }

    private static byte[] encodeStatisticInfo() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeStringField(out, 1, "carplay");
        writeStringField(out, 2, "4.0.0");
        writeVarintField(out, 3, 16);
        writeStringField(out, 4, "20352101");
        writeVarintField(out, 5, 0);
        writeVarintField(out, 6, 0);
        writeVarintField(out, 7, 0);
        return out.toByteArray();
    }

    private static byte[] encodeVideoEncoderInit(int w, int h, int fps) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, w);
        writeVarintField(out, 2, h);
        writeVarintField(out, 3, fps);
        return out.toByteArray();
    }

    private static byte[] encodeSingleString(String value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeStringField(out, 1, value);
        return out.toByteArray();
    }

    private static byte[] encodeSingleBool(boolean value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, value ? 1 : 0);
        return out.toByteArray();
    }

    private static byte[] encodeFeatureConfigResponse() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, 3);
        writeFeatureEntry(out, "CONTENT_ENCRYPTION", 1);
        writeFeatureEntry(out, "VOICE_MIC", 1);
        writeFeatureEntry(out, "DISABLE_RESOLUTION_OPTION", 1);
        return out.toByteArray();
    }

    private static void writeFeatureEntry(ByteArrayOutputStream out,
                                          String key, int value) {
        ByteArrayOutputStream entry = new ByteArrayOutputStream();
        writeStringField(entry, 1, key);
        writeVarintField(entry, 2, value);
        byte[] bytes = entry.toByteArray();
        writeVarint(out, (2 << 3) | 2);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static byte[] encodeXY(int x, int y) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, x);
        writeVarintField(out, 2, y);
        return out.toByteArray();
    }

    private static byte[] encodeTouchAction(int action, int x, int y) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, 1, action);
        writeVarintField(out, 2, x);
        writeVarintField(out, 3, y);
        return out.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out,
                                         int field, long value) {
        writeVarint(out, (field << 3) | 0);
        writeVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out,
                                         int field, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) (v & 0x7FL));
    }

    private static long readVarint(byte[] data, int[] pos) throws IOException {
        long result = 0L;
        int shift = 0;
        int i = pos[0];
        while (i < data.length && shift < 64) {
            int b = data[i++] & 0xff;
            result |= ((long) (b & 0x7f)) << shift;
            if ((b & 0x80) == 0) {
                pos[0] = i;
                return result;
            }
            shift += 7;
        }
        throw new IOException("bad varint");
    }

    private static long readVarintField(byte[] data, int targetField) {
        if (data == null) return -1L;
        int[] pos = new int[]{0};
        try {
            while (pos[0] < data.length) {
                long tag = readVarint(data, pos);
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7L);
                if (wire == 0) {
                    long v = readVarint(data, pos);
                    if (field == targetField) return v;
                } else if (wire == 1) {
                    pos[0] += 8;
                    if (pos[0] > data.length) return -1L;
                } else if (wire == 2) {
                    long lenLong = readVarint(data, pos);
                    if (lenLong < 0 || lenLong > data.length - pos[0]) {
                        return -1L;
                    }
                    pos[0] += (int) lenLong;
                } else if (wire == 5) {
                    pos[0] += 4;
                    if (pos[0] > data.length) return -1L;
                } else {
                    return -1L;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    private static String readStringField(byte[] data, int targetField) {
        if (data == null) return null;
        int[] pos = new int[]{0};
        try {
            while (pos[0] < data.length) {
                long tag = readVarint(data, pos);
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7L);
                if (wire == 0) {
                    readVarint(data, pos);
                } else if (wire == 1) {
                    pos[0] += 8;
                    if (pos[0] > data.length) return null;
                } else if (wire == 2) {
                    long lenLong = readVarint(data, pos);
                    if (lenLong < 0 || lenLong > data.length - pos[0]) {
                        return null;
                    }
                    int len = (int) lenLong;
                    if (field == targetField) {
                        return new String(data, pos[0], len,
                                StandardCharsets.UTF_8);
                    }
                    pos[0] += len;
                } else if (wire == 5) {
                    pos[0] += 4;
                    if (pos[0] > data.length) return null;
                } else {
                    return null;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String md5Hex(String value) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
        char[] out = new char[digest.length * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static void writeCmd(Round r, int type, byte[] plainPayload)
            throws IOException {
        byte[] plain = plainPayload == null ? EMPTY : plainPayload;
        byte[] key = r.aesKey;
        byte[] wire = key != null
                ? aesCrypt(Cipher.ENCRYPT_MODE, key, plain) : plain;
        byte[] header = new byte[8];
        int len = wire.length;
        header[0] = (byte) ((len >>> 8) & 0xff);
        header[1] = (byte) (len & 0xff);
        header[2] = 0;
        header[3] = 0;
        putBe32(header, 4, type);
        synchronized (r.cmdWriteLock) {
            if (r.closed) throw new IOException("round closed");
            OutputStream out = r.cmdOut;
            out.write(header);
            if (len > 0) out.write(wire);
            out.flush();
        }
    }

    private static boolean writeCtrl(Round r, int type, byte[] plainPayload)
            throws IOException {
        byte[] key = r.aesKey;
        if (key == null) return false;
        byte[] plain = plainPayload == null ? EMPTY : plainPayload;
        byte[] wire = aesCrypt(Cipher.ENCRYPT_MODE, key, plain);
        byte[] header = new byte[8];
        int len = wire.length;
        header[0] = (byte) ((len >>> 8) & 0xff);
        header[1] = (byte) (len & 0xff);
        header[2] = 0;
        header[3] = 0;
        putBe32(header, 4, type);
        synchronized (r.ctrlWriteLock) {
            if (r.closed) throw new IOException("round closed");
            OutputStream out = r.ctrlOut;
            out.write(header);
            out.write(wire);
            out.flush();
        }
        return true;
    }

    private static byte[] aesCrypt(int mode, byte[] key, byte[] input)
            throws IOException {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
            c.init(mode, new SecretKeySpec(key, "AES"));
            return c.doFinal(input);
        } catch (Throwable t) {
            throw new IOException("AES failed: " + t, t);
        }
    }

    private static byte[] aesDecrypt(byte[] key, byte[] input)
            throws IOException {
        return aesCrypt(Cipher.DECRYPT_MODE, key, input);
    }

    private static byte[] decryptIncoming(Round r, byte[] payload,
                                          String what) {
        byte[] key = r.aesKey;
        if (key == null || payload == null || payload.length == 0) {
            return payload;
        }
        try {
            return aesDecrypt(key, payload);
        } catch (Throwable t) {
            if (r.decryptFallbacks++ < 4) {
                log("decrypt fallback on " + what + " len="
                        + payload.length + ": " + t);
            }
            return payload;
        }
    }

    private static Frame readFrame(InputStream in, boolean timestamped,
                                   int maxPayload) throws IOException {
        int headLen = timestamped ? 12 : 8;
        byte[] head = readN(in, headLen);
        int len;
        int type;
        if (timestamped) {
            len = getBe32(head, 0);
            type = getBe32(head, 8);
        } else {
            len = ((head[0] & 0xff) << 8) | (head[1] & 0xff);
            type = getBe32(head, 4);
        }
        if (len < 0 || len > maxPayload) {
            throw new IOException("bad frame len=" + len + " type=0x"
                    + hex32(type));
        }
        byte[] payload = len == 0 ? EMPTY : readN(in, len);
        return new Frame(type, payload);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int got = in.read(buf, off, n - off);
            if (got < 0) {
                throw new EOFException("eof after " + off + "/" + n);
            }
            off += got;
        }
        return buf;
    }

    private static void startVideoThread(final Round r) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                videoLoop(r);
            }
        }, "carwith-video");
        th.setDaemon(true);
        th.start();
    }

    private static void videoLoop(final Round r) {
        byte[] sps = null;
        byte[] pps = null;
        long frames = 0L;
        int videoDecryptFallbacks = 0;
        int nonDataLogs = 0;
        try {
            while (!r.closed) {
                Frame f = readFrame(r.videoIn, true, MAX_VIDEO_PAYLOAD);
                if (f.type == VIDEO_HEARTBEAT) {
                    continue;
                }
                if (f.type != VIDEO_DATA) {
                    if (nonDataLogs++ < 5) {
                        log("video non-data 0x" + hex32(f.type)
                                + " len=" + f.payload.length);
                    }
                    continue;
                }
                if (f.payload.length == 0) continue;
                if (r.hqMirrorActive) {
                    continue;
                }

                byte[] key;
                synchronized (r.keyLock) {
                    while (!r.closed && r.aesKey == null
                            && !r.encryptReady) {
                        try {
                            r.keyLock.wait(500);
                        } catch (InterruptedException ie) {
                            return;
                        }
                    }
                    key = r.aesKey;
                }
                if (r.closed) break;

                byte[] plain;
                if (key != null) {
                    try {
                        plain = aesDecrypt(key, f.payload);
                    } catch (Throwable t) {
                        if (videoDecryptFallbacks++ < 5) {
                            log("video decrypt failed len="
                                    + f.payload.length + ": " + t);
                        }
                        plain = f.payload;
                    }
                } else {
                    plain = f.payload;
                }
                if (plain == null || plain.length == 0) continue;

                List<byte[]> nals = parseNals(plain);
                if (nals.isEmpty()) continue;
                boolean hasVcl = false;
                boolean hasIdr = false;
                boolean hasSps = false;
                boolean hasPps = false;
                for (byte[] nal : nals) {
                    int t = nalType(nal);
                    if (t == 7) {
                        sps = nal;
                        hasSps = true;
                    } else if (t == 8) {
                        pps = nal;
                        hasPps = true;
                    }
                    if (t == 1 || t == 5) hasVcl = true;
                    if (t == 5) hasIdr = true;
                }
                if (!hasVcl) {
                    // SPS/PPS/SEI-only packet: cached, no empty AU emitted.
                    continue;
                }
                ByteArrayOutputStream au = new ByteArrayOutputStream();
                if (hasIdr) {
                    if (!hasSps && sps != null) writeNal(au, sps);
                    if (!hasPps && pps != null) writeNal(au, pps);
                }
                for (byte[] nal : nals) writeNal(au, nal);
                byte[] bytes = au.toByteArray();
                try {
                    writeOcf1(bytes);
                } catch (IOException ioe) {
                    log("stdout closed: " + ioe);
                    sendPauseBestEffort(r);
                    System.exit(0);
                    return;
                }
                frames++;
                if (frames <= 3) {
                    log("video frame #" + frames + " size=" + bytes.length
                            + " idr=" + hasIdr);
                }
            }
        } catch (EOFException e) {
            if (!r.closed) {
                log("video EOF");
                r.closeAll("video eof");
            }
        } catch (Throwable t) {
            if (!r.closed) {
                log("video error: " + t);
                r.closeAll("video error");
            }
        }
    }

    private static void startHqMirror(final Round r) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                hqMirrorLoop(r);
            }
        }, "carwith-hq-mirror");
        th.setDaemon(true);
        th.start();
    }

    private static void hqMirrorLoop(Round r) {
        VirtualDisplay vd = null;
        Surface inputSurface = null;
        MediaCodec codec = null;
        boolean activated = false;
        try {
            Context ctx = obtainHqContext();
            DisplayManager dm = null;
            try {
                java.lang.reflect.Constructor<DisplayManager> ctor =
                        DisplayManager.class.getDeclaredConstructor(
                                Context.class);
                ctor.setAccessible(true);
                dm = ctor.newInstance(ctx);
            } catch (Throwable t) {
                log("hq mirror display manager ctor failed: "
                        + rootCause(t));
            }
            if (dm == null) {
                dm = (DisplayManager) ctx.getSystemService(
                        Context.DISPLAY_SERVICE);
            }
            if (dm == null) {
                throw new IllegalStateException("DisplayManager unavailable");
            }

            final int encW = r.encW > 0 ? r.encW : reqW;
            final int encH = r.encH > 0 ? r.encH : reqH;
            int fps = r.encFps > 0 ? r.encFps : reqFps;
            if (fps < 30) fps = 30;
            if (fps > 60) fps = 60;

            int targetId = -1;
            long deadline = System.currentTimeMillis() + 6000L;
            while (!r.closed && targetId <= 0) {
                targetId = findCarlinkDisplayId(dm, encW, encH);
                if (targetId > 0) break;
                if (System.currentTimeMillis() >= deadline) break;
                sleepQuietly(100);
            }
            if (r.closed) return;
            if (targetId <= 0) {
                throw new IOException("no active com.miui.carlink display");
            }
            log("hq mirror target displayId=" + targetId + " size=" + encW
                    + "x" + encH + " bitrate=" + reqBitrate + " fps=" + fps);

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc",
                    encW, encH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, reqBitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            try {
                fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                fmt.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                fmt.setInteger(MediaFormat.KEY_LEVEL,
                        (encW >= 1920)
                                ? MediaCodecInfo.CodecProfileLevel.AVCLevel42
                                : MediaCodecInfo.CodecProfileLevel.AVCLevel4);
                fmt.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES,
                        1);
                fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                        1000000);
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
            } catch (Throwable t) {
                log("hq mirror optional encoder params skipped: " + t);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                } catch (Throwable ignored) {
                }
            }
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 28);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 30);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 12);
                    fmt.setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 14);
                    fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER,
                            (float) fps);
                } catch (Throwable t) {
                    log("hq mirror qp cap skipped: " + t);
                }
            }
            codec = MediaCodec.createEncoderByType("video/avc");
            try {
                codec.configure(fmt, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable t) {
                log("hq mirror preferred encoder config rejected (" + t
                        + "), retrying safe defaults");
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
                codec = null;
                MediaFormat safe = MediaFormat.createVideoFormat("video/avc",
                        encW, encH);
                safe.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                safe.setInteger(MediaFormat.KEY_BIT_RATE, reqBitrate);
                safe.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                safe.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                try {
                    safe.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    safe.setInteger(
                            MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                            1000000);
                    safe.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                    safe.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    safe.setInteger(
                            MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
                } catch (Throwable ignored) {
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        safe.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    } catch (Throwable ignored) {
                    }
                }
                codec = MediaCodec.createEncoderByType("video/avc");
                codec.configure(safe, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            inputSurface = codec.createInputSurface();
            codec.start();

            final int flagAutoMirror = 16;
            final int flagSecure = 4;
            if (android.os.Process.myUid() == 2000) {
                vd = createMirrorVirtualDisplay(dm, inputSurface, encW, encH,
                        fps, targetId, flagAutoMirror);
            } else {
                try {
                    vd = createMirrorVirtualDisplay(dm, inputSurface, encW,
                            encH, fps, targetId, flagAutoMirror | flagSecure);
                } catch (Throwable t) {
                    log("hq mirror secure virtual display failed: "
                            + rootCause(t));
                    vd = createMirrorVirtualDisplay(dm, inputSurface, encW,
                            encH, fps, targetId, flagAutoMirror);
                }
            }
            if (vd == null) {
                throw new IOException("virtual display create failed");
            }
            log("hq mirror virtual display created id="
                    + vd.getDisplay().getDisplayId());

            final MediaCodec syncCodec = codec;
            final Bundle syncBundle = new Bundle();
            syncBundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            Thread syncThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        sleepQuietly(350);
                        if (r.closed) return;
                        syncCodec.setParameters(syncBundle);
                        sleepQuietly(650);
                        if (r.closed) return;
                        syncCodec.setParameters(syncBundle);
                    } catch (Throwable ignored) {
                    }
                }
            }, "carwith-hq-sync");
            syncThread.setDaemon(true);
            syncThread.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] sps = null;
            byte[] pps = null;
            long frames = 0L;
            boolean sawConfig = false;
            while (!r.closed) {
                int idx;
                try {
                    idx = codec.dequeueOutputBuffer(info, 50000);
                } catch (IllegalStateException ise) {
                    if (!r.closed) throw ise;
                    break;
                }
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    log("hq mirror output format " + of);
                    if (of.containsKey("csd-0")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-0")))) {
                            int t = nalType(n);
                            if (t == 7) {
                                sps = n;
                                sawConfig = true;
                            } else if (t == 8) {
                                pps = n;
                                sawConfig = true;
                            }
                        }
                    }
                    if (of.containsKey("csd-1")) {
                        for (byte[] n : parseNals(byteBufferBytes(
                                of.getByteBuffer("csd-1")))) {
                            int t = nalType(n);
                            if (t == 7) {
                                sps = n;
                                sawConfig = true;
                            } else if (t == 8) {
                                pps = n;
                                sawConfig = true;
                            }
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
                            if (t == 7) {
                                sps = n;
                                sawConfig = true;
                            } else if (t == 8) {
                                pps = n;
                                sawConfig = true;
                            }
                        }
                        if (config) {
                            sawConfig = true;
                        } else if (!nals.isEmpty()) {
                            boolean hasVcl = false;
                            boolean hasIdr = false;
                            boolean hasSps = false;
                            boolean hasPps = false;
                            for (byte[] n : nals) {
                                int t = nalType(n);
                                if (t == 1 || t == 5) hasVcl = true;
                                if (t == 5) hasIdr = true;
                                if (t == 7) hasSps = true;
                                if (t == 8) hasPps = true;
                            }
                            if (hasVcl) {
                                ByteArrayOutputStream au =
                                        new ByteArrayOutputStream();
                                if (hasIdr) {
                                    if (!hasSps && sps != null) {
                                        writeNal(au, sps);
                                    }
                                    if (!hasPps && pps != null) {
                                        writeNal(au, pps);
                                    }
                                }
                                for (byte[] n : nals) writeNal(au, n);
                                byte[] bytes = au.toByteArray();
                                if (!r.hqMirrorActive
                                        && (hasIdr || sawConfig
                                                || frames == 0)) {
                                    r.hqMirrorActive = true;
                                    activated = true;
                                    log("hq mirror active frame #1 size="
                                            + bytes.length + " idr="
                                            + hasIdr);
                                }
                                try {
                                    writeOcf1(bytes);
                                } catch (IOException ioe) {
                                    log("stdout closed: " + ioe);
                                    return;
                                }
                                frames++;
                                if (frames <= 3) {
                                    log("hq mirror frame #" + frames
                                            + " size=" + bytes.length
                                            + " idr=" + hasIdr);
                                }
                            }
                        }
                    }
                } finally {
                    try {
                        codec.releaseOutputBuffer(idx, false);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            r.hqMirrorFailed = true;
            if (!activated) {
                log("hq mirror unavailable, using carlife video: " + t);
            } else {
                log("hq mirror stopped, using carlife video: " + t);
            }
        } finally {
            r.hqMirrorActive = false;
            if (vd != null) {
                try {
                    vd.release();
                } catch (Throwable ignored) {
                }
            }
            if (inputSurface != null) {
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Context obtainHqContext() throws Exception {
        try {
            if (android.os.Looper.getMainLooper() == null) {
                android.os.Looper.prepareMainLooper();
            } else if (android.os.Looper.myLooper() == null) {
                android.os.Looper.prepare();
            }
        } catch (Throwable ignored) {
        }
        Throwable last = null;
        Context base = null;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = null;
            try {
                thread = at.getMethod("systemMain").invoke(null);
            } catch (Throwable t) {
                last = rootCause(t);
            }
            if (thread == null) {
                try {
                    thread = at.getMethod("currentActivityThread").invoke(null);
                } catch (Throwable t) {
                    if (last == null) last = rootCause(t);
                }
            }
            if (thread != null) {
                base = (Context) at.getMethod("getSystemContext")
                        .invoke(thread);
            }
        } catch (Throwable t) {
            if (last == null) last = rootCause(t);
        }
        if (base == null) {
            if (last != null) {
                throw new IllegalStateException("context unavailable: " + last,
                        last);
            }
            throw new IllegalStateException("context unavailable");
        }
        if (android.os.Process.myUid() == 2000) {
            base = createShellAttrContext(base);
        }
        return base;
    }

    private static Context createShellAttrContext(Context base)
            throws Exception {
        final String pkg = "com.android.shell";
        Context pkgCtx = base;
        try {
            pkgCtx = base.createPackageContext(pkg, 0);
        } catch (Throwable t) {
            log("createPackageContext(shell) failed: " + rootCause(t));
        }
        final android.content.AttributionSource attr =
                new android.content.AttributionSource.Builder(
                        android.os.Process.myUid())
                        .setPackageName(pkg)
                        .build();
        return new android.content.ContextWrapper(pkgCtx) {
            @Override
            public String getPackageName() {
                return pkg;
            }

            @Override
            public String getOpPackageName() {
                return pkg;
            }

            @Override
            public android.content.AttributionSource getAttributionSource() {
                return attr;
            }

            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public android.content.pm.ApplicationInfo getApplicationInfo() {
                try {
                    return getPackageManager().getApplicationInfo(pkg, 0);
                } catch (Throwable t) {
                    return super.getApplicationInfo();
                }
            }
        };
    }

    private static int findCarlinkDisplayId(DisplayManager dm, int encW,
                                            int encH) {
        if (dm == null) return -1;
        int bestId = -1;
        int bestScore = -1;
        try {
            Display[] displays = dm.getDisplays();
            if (displays == null) return -1;
            for (Display d : displays) {
                if (d == null) continue;
                int id = d.getDisplayId();
                if (id <= 0) continue;
                if (d.getState() != Display.STATE_ON) continue;
                if (!"com.miui.carlink".equals(d.getName())) continue;
                int dw = 0;
                int dh = 0;
                try {
                    Display.Mode mode = d.getMode();
                    if (mode != null) {
                        dw = mode.getPhysicalWidth();
                        dh = mode.getPhysicalHeight();
                    }
                } catch (Throwable ignored) {
                }
                if (dw <= 0) {
                    try {
                        Point p = new Point();
                        d.getRealSize(p);
                        dw = p.x;
                        dh = p.y;
                    } catch (Throwable ignored) {
                    }
                }
                if (dw <= 0) continue;
                if (dw != encW && dw < 800) continue;
                int score;
                if (dw == encW && dh == encH) {
                    score = 3000 + dw;
                } else if (dw == encW) {
                    score = 2000 + dw;
                } else {
                    score = 1000 + dw;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestId = id;
                }
            }
        } catch (Throwable t) {
            log("hq mirror display query failed: " + rootCause(t));
        }
        return bestId;
    }

    private static VirtualDisplay createMirrorVirtualDisplay(DisplayManager dm,
            Surface surface, int encW, int encH, int fps, int targetId,
            int flags) throws Exception {
        Class<?> builderCls = Class.forName(
                "android.hardware.display.VirtualDisplayConfig$Builder");
        Object builder = builderCls.getConstructor(String.class, int.class,
                int.class, int.class).newInstance("carwith_hq_mirror", encW,
                encH, 320);
        builderCls.getMethod("setSurface", Surface.class)
                .invoke(builder, surface);
        Method setId = null;
        try {
            setId = builderCls.getMethod("setDisplayIdToMirror", int.class);
        } catch (NoSuchMethodException nsme) {
            try {
                setId = builderCls.getDeclaredMethod("setDisplayIdToMirror",
                        int.class);
                setId.setAccessible(true);
            } catch (NoSuchMethodException ignored) {
            }
        }
        if (setId == null) {
            throw new NoSuchMethodException("setDisplayIdToMirror");
        }
        setId.invoke(builder, targetId);
        try {
            builderCls.getMethod("setRequestedRefreshRate", float.class)
                    .invoke(builder, (float) fps);
        } catch (Throwable ignored) {
        }
        builderCls.getMethod("setFlags", int.class).invoke(builder, flags);
        Object cfg = builderCls.getMethod("build").invoke(builder);
        Class<?> cfgCls = Class.forName(
                "android.hardware.display.VirtualDisplayConfig");
        Method create = null;
        try {
            create = DisplayManager.class.getMethod("createVirtualDisplay",
                    cfgCls);
        } catch (NoSuchMethodException nsme) {
            for (Method m : DisplayManager.class.getMethods()) {
                if ("createVirtualDisplay".equals(m.getName())
                        && m.getParameterTypes().length > 0
                        && m.getParameterTypes()[0] == cfgCls) {
                    create = m;
                    break;
                }
            }
        }
        if (create == null) {
            throw new NoSuchMethodException("createVirtualDisplay(config)");
        }
        Class<?>[] pts = create.getParameterTypes();
        Object[] args = new Object[pts.length];
        args[0] = cfg;
        for (int i = 1; i < pts.length; i++) {
            if (pts[i] == boolean.class) {
                args[i] = Boolean.FALSE;
            } else if (pts[i] == int.class) {
                args[i] = Integer.valueOf(0);
            } else if (pts[i] == long.class) {
                args[i] = Long.valueOf(0L);
            } else {
                args[i] = null;
            }
        }
        Object vd = create.invoke(dm, args);
        if (vd == null) {
            throw new IOException("createVirtualDisplay returned null");
        }
        return (VirtualDisplay) vd;
    }

    private static byte[] byteBufferBytes(ByteBuffer buf) {
        if (buf == null) return EMPTY;
        ByteBuffer dup = buf.duplicate();
        byte[] out = new byte[dup.remaining()];
        dup.get(out);
        return out;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c != null && c.getCause() != null
                && c instanceof java.lang.reflect.InvocationTargetException) {
            c = c.getCause();
        }
        return c == null ? t : c;
    }

    private static void startAudioChannel(final Round r, final Socket sock,
                                          final boolean tts) {
        final PcmRing ring = tts ? ttsRing : mediaRing;
        ring.clear();
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                audioChannelLoop(r, sock, tts, ring);
            }
        }, tts ? "carwith-audio-tts" : "carwith-audio-media");
        th.setDaemon(true);
        th.start();
    }

    private static void audioChannelLoop(Round r, Socket sock, boolean tts,
                                         PcmRing ring) {
        final String name = tts ? "tts" : "media";
        final int initType = tts ? TTS_INIT : MEDIA_INIT;
        final int stopType = tts ? TTS_STOP : MEDIA_STOP;
        final int dataType = tts ? TTS_DATA : MEDIA_DATA;
        int rate = tts ? 16000 : 44100;
        int ch = tts ? 1 : 2;
        boolean paused = false;
        int dataChunks = 0;
        int decryptFallbacks = 0;
        int unknownLogs = 0;
        try {
            InputStream in = sock.getInputStream();
            while (!r.closed) {
                Frame f = readFrame(in, true, MAX_AUDIO_PAYLOAD);
                byte[] plain;
                if (f.payload.length == 0) {
                    plain = EMPTY;
                } else if (!tts && f.type == MEDIA_DATA) {
                    plain = f.payload;
                } else {
                    byte[] key;
                    synchronized (r.keyLock) {
                        while (!r.closed && r.aesKey == null
                                && !r.encryptReady) {
                            try {
                                r.keyLock.wait(500);
                            } catch (InterruptedException ie) {
                                return;
                            }
                        }
                        key = r.aesKey;
                    }
                    if (r.closed) break;
                    if (key != null) {
                        try {
                            plain = aesDecrypt(key, f.payload);
                        } catch (Throwable t) {
                            if (decryptFallbacks++ < 5) {
                                log(name + " decrypt failed len="
                                        + f.payload.length + ": " + t);
                            }
                            plain = f.payload;
                        }
                    } else {
                        plain = f.payload;
                    }
                }

                if (f.type == initType) {
                    long rateVal = readVarintField(plain, 1);
                    if (rateVal < 8000 || rateVal > 96000) {
                        rateVal = readVarintField(plain, 3);
                    }
                    if (rateVal >= 8000 && rateVal <= 96000) {
                        rate = (int) rateVal;
                    }
                    long rawCh = readVarintField(plain, 2);
                    if (rawCh < 0) {
                        rawCh = readVarintField(plain, 4);
                    }
                    ch = (rawCh == 1 || rawCh == 4 || rawCh == 16) ? 1 : 2;
                    paused = false;
                    log(name + " init " + rate + "Hz " + ch + "ch");
                    continue;
                }
                if (f.type == stopType) {
                    paused = true;
                    ring.clear();
                    log(name + " stop");
                    continue;
                }
                if (!tts && f.type == MEDIA_PAUSE) {
                    paused = true;
                    ring.clear();
                    log("media pause");
                    continue;
                }
                if (!tts && f.type == MEDIA_RESUME) {
                    paused = false;
                    log("media resume");
                    continue;
                }
                if (f.type == dataType) {
                    if (!paused && plain != null && plain.length >= 2) {
                        byte[] pcm48 = resampleTo48kStereo(plain, rate, ch);
                        if (pcm48.length > 0) {
                            ring.push(pcm48, pcm48.length);
                            dataChunks++;
                            if (dataChunks <= 3) {
                                log(name + " pcm #" + dataChunks
                                        + " bytes=" + plain.length);
                            }
                        }
                    }
                    continue;
                }
                if (unknownLogs++ < 5) {
                    log(name + " non-data 0x" + hex32(f.type)
                            + " len=" + plain.length);
                }
            }
        } catch (EOFException e) {
            if (!r.closed) {
                log(name + " EOF");
                r.closeAll(name + " eof");
            }
        } catch (Throwable t) {
            if (!r.closed) {
                log(name + " error: " + t);
                r.closeAll(name + " error");
            }
        }
    }

    private static byte[] resampleTo48kStereo(byte[] pcm, int rate, int ch) {
        if (pcm == null || pcm.length < 2 || rate <= 0
                || (ch != 1 && ch != 2)) {
            return EMPTY;
        }
        int frameBytes = ch * 2;
        int inFrames = pcm.length / frameBytes;
        if (inFrames <= 0) return EMPTY;
        int outFrames = (int) Math.round(
                (double) inFrames * 48000.0 / (double) rate);
        if (outFrames <= 0) outFrames = 1;
        byte[] out = new byte[outFrames * 4];
        double step = (double) rate / 48000.0;
        for (int i = 0; i < outFrames; i++) {
            double pos = i * step;
            int idx = (int) pos;
            double frac = pos - idx;
            int idx0;
            int idx1;
            if (idx >= inFrames - 1) {
                idx0 = inFrames - 1;
                idx1 = idx0;
                frac = 0.0;
            } else {
                idx0 = idx;
                idx1 = idx + 1;
            }
            int off0 = idx0 * frameBytes;
            int off1 = idx1 * frameBytes;
            int l0 = (short) ((pcm[off0] & 0xff)
                    | ((pcm[off0 + 1] & 0xff) << 8));
            int l1 = (short) ((pcm[off1] & 0xff)
                    | ((pcm[off1 + 1] & 0xff) << 8));
            int r0;
            int r1;
            if (ch == 1) {
                r0 = l0;
                r1 = l1;
            } else {
                r0 = (short) ((pcm[off0 + 2] & 0xff)
                        | ((pcm[off0 + 3] & 0xff) << 8));
                r1 = (short) ((pcm[off1 + 2] & 0xff)
                        | ((pcm[off1 + 3] & 0xff) << 8));
            }
            int l = clamp16((int) Math.round(l0 + (l1 - l0) * frac));
            int rr = clamp16((int) Math.round(r0 + (r1 - r0) * frac));
            int o = i * 4;
            out[o] = (byte) l;
            out[o + 1] = (byte) (l >> 8);
            out[o + 2] = (byte) rr;
            out[o + 3] = (byte) (rr >> 8);
        }
        return out;
    }

    private static void startAudioServer() {
        synchronized (PORT_LOCK) {
            if (audioServerStarted) return;
            audioServerStarted = true;
        }
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(0, 8,
                            InetAddress.getByName(HOST));
                    writeText(AUDIO_PORT_FILE,
                            Integer.toString(ss.getLocalPort()));
                    log("audio server port=" + ss.getLocalPort());
                    while (true) {
                        final Socket s = ss.accept();
                        try {
                            s.setTcpNoDelay(true);
                        } catch (Throwable ignored) {
                        }
                        Socket prev;
                        synchronized (AUDIO_CLIENT_LOCK) {
                            prev = audioClient;
                            audioClient = s;
                        }
                        closeQuietly(prev);
                        Thread ch = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                audioClientLoop(s);
                            }
                        }, "carwith-audio-client");
                        ch.setDaemon(true);
                        ch.start();
                    }
                } catch (Throwable t) {
                    log("audio server: " + t);
                } finally {
                    closeQuietly(ss);
                }
            }
        }, "carwith-audio-server");
        th.setDaemon(true);
        th.start();
    }

    private static void audioClientLoop(Socket s) {
        byte[] pm = new byte[AUDIO_TICK_BYTES];
        byte[] pt = new byte[AUDIO_TICK_BYTES];
        byte[] pkt = new byte[AUDIO_TICK_BYTES];
        try {
            OutputStream out = s.getOutputStream();
            long nextTick = System.nanoTime();
            while (true) {
                synchronized (AUDIO_CLIENT_LOCK) {
                    if (audioClient != s) return;
                }
                int nm = mediaRing.read(pm, AUDIO_TICK_BYTES);
                int nt = ttsRing.read(pt, AUDIO_TICK_BYTES);
                for (int i = 0; i < AUDIO_TICK_BYTES; i += 2) {
                    int m = (i + 1 < nm)
                            ? (short) ((pm[i] & 0xff)
                                    | ((pm[i + 1] & 0xff) << 8)) : 0;
                    int t = (i + 1 < nt)
                            ? (short) ((pt[i] & 0xff)
                                    | ((pt[i + 1] & 0xff) << 8)) : 0;
                    int v = clamp16(m + t);
                    pkt[i] = (byte) v;
                    pkt[i + 1] = (byte) (v >> 8);
                }
                out.write(pkt);
                out.flush();
                nextTick += AUDIO_TICK_NANOS;
                long remaining = nextTick - System.nanoTime();
                if (remaining > 0) {
                    sleepNanos(remaining);
                } else if (remaining < -100_000_000L) {
                    nextTick = System.nanoTime();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(s);
        }
    }

    private static int clamp16(int v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return v;
    }

    private static void sleepNanos(long nanos) {
        if (nanos <= 0) return;
        long ms = nanos / 1000000L;
        int ns = (int) (nanos % 1000000L);
        try {
            Thread.sleep(ms, ns);
        } catch (InterruptedException ignored) {
        }
    }

    private static void startDrain(final Round r, final Socket sock,
                                   final String name) {
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[8192];
                try {
                    InputStream in = sock.getInputStream();
                    while (!r.closed) {
                        int n = in.read(buf);
                        if (n < 0) {
                            if (!r.closed) {
                                log(name + " EOF");
                                r.closeAll(name + " eof");
                            }
                            return;
                        }
                    }
                } catch (Throwable e) {
                    if (!r.closed) {
                        log(name + " io " + e);
                        r.closeAll(name + " io");
                    }
                }
            }
        }, "carwith-drain-" + name);
        th.setDaemon(true);
        th.start();
    }

    private static void sendPauseBestEffort(Round r) {
        if (r == null) return;
        synchronized (r) {
            if (r.pauseSent) return;
            r.pauseSent = true;
        }
        try {
            if (!r.closed) {
                writeCmd(r, CMD_VIDEO_ENCODER_PAUSE, EMPTY);
                log("video pause sent");
            }
        } catch (Throwable ignored) {
        }
    }

    private static void writeOcf1(byte[] au) throws IOException {
        int len = au.length;
        byte[] pkt = new byte[8 + len];
        pkt[0] = 'O';
        pkt[1] = 'C';
        pkt[2] = 'F';
        pkt[3] = '1';
        putBe32(pkt, 4, len);
        System.arraycopy(au, 0, pkt, 8, len);
        OutputStream out = rawOut;
        if (out == null) throw new IOException("stdout missing");
        synchronized (OUT_LOCK) {
            out.write(pkt);
            out.flush();
        }
    }

    private static List<byte[]> parseNals(byte[] data) {
        List<byte[]> out = new ArrayList<byte[]>();
        if (data == null || data.length < 3) return out;
        int n = data.length;
        int i = 0;
        int start = -1;
        while (i + 2 < n) {
            int sc = 0;
            if (i + 3 < n && data[i] == 0 && data[i + 1] == 0
                    && data[i + 2] == 0 && data[i + 3] == 1) {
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
        if (start >= 0 && start < n) {
            out.add(Arrays.copyOfRange(data, start, n));
        }
        if (out.isEmpty() && data.length > 0) {
            out.add(data);
        }
        return out;
    }

    private static int nalType(byte[] nal) {
        return (nal == null || nal.length == 0) ? 0 : (nal[0] & 0x1f);
    }

    private static void writeNal(ByteArrayOutputStream out, byte[] nal) {
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(1);
        out.write(nal, 0, nal.length);
    }

    private static void startTouchServer() {
        synchronized (PORT_LOCK) {
            if (touchServerStarted) return;
            touchServerStarted = true;
        }
        Thread th = new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket(0, 8,
                            InetAddress.getByName(HOST));
                    writeText(TOUCH_PORT_FILE,
                            Integer.toString(ss.getLocalPort()));
                    writeText(DISPLAY_ID_FILE, "1");
                    log("touch server port=" + ss.getLocalPort());
                    while (true) {
                        final Socket s = ss.accept();
                        try {
                            s.setTcpNoDelay(true);
                            BufferedReader br = new BufferedReader(
                                    new InputStreamReader(s.getInputStream(),
                                            "UTF-8"));
                            String line;
                            while ((line = br.readLine()) != null) {
                                handleTouchLine(line);
                            }
                        } catch (Throwable t) {
                            log("touch client: " + t);
                        } finally {
                            closeQuietly(s);
                        }
                    }
                } catch (Throwable t) {
                    log("touch server: " + t);
                } finally {
                    closeQuietly(ss);
                }
            }
        }, "carwith-touch");
        th.setDaemon(true);
        th.start();
    }

    private static void handleTouchLine(String line) {
        Round r = null;
        try {
            String[] p = line.trim().split("\\s+");
            if (p.length < 3) return;
            String act = p[0];
            int type;
            boolean actionMsg = false;
            if ("DOWN".equals(act)) {
                type = CTRL_TOUCH_DOWN;
            } else if ("MOVE".equals(act)) {
                type = CTRL_TOUCH_MOVE;
            } else if ("UP".equals(act)) {
                type = CTRL_TOUCH_UP;
            } else if ("CANCEL".equals(act)) {
                type = CTRL_TOUCH_ACTION;
                actionMsg = true;
            } else {
                return;
            }
            float fx = Float.parseFloat(p[1]);
            float fy = Float.parseFloat(p[2]);
            r = currentRound;
            if (r == null || r.closed) return;
            if (r.aesKey == null) return;
            int sx = scaleX(fx, r);
            int sy = scaleY(fy, r);
            byte[] payload = actionMsg
                    ? encodeTouchAction(3, sx, sy) : encodeXY(sx, sy);
            boolean sent;
            try {
                sent = writeCtrl(r, type, payload);
            } catch (IOException ioe) {
                log("touch write failed: " + ioe);
                r.closeAll("ctrl write error");
                return;
            }
            if (!sent) return;
            if (touchOkCount++ < 5) {
                log("touch ok action=" + act + " x=" + sx + " y=" + sy
                        + " enc=" + r.encW + "x" + r.encH);
            }
        } catch (Throwable t) {
            log("touch parse failed: " + t);
        }
    }

    private static int scaleX(float x, Round r) {
        int v = r.encW > 0 && reqW > 0
                ? Math.round(x * r.encW / reqW) : Math.round(x);
        return clamp(v, r.encW);
    }

    private static int scaleY(float y, Round r) {
        int v = r.encH > 0 && reqH > 0
                ? Math.round(y * r.encH / reqH) : Math.round(y);
        return clamp(v, r.encH);
    }

    private static int clamp(int v, int size) {
        if (size <= 0) return 0;
        if (v < 0) return 0;
        if (v >= size) return size - 1;
        return v;
    }

    private static int getBe32(byte[] data, int off) {
        return ((data[off] & 0xff) << 24)
                | ((data[off + 1] & 0xff) << 16)
                | ((data[off + 2] & 0xff) << 8)
                | (data[off + 3] & 0xff);
    }

    private static void putBe32(byte[] data, int off, int value) {
        data[off] = (byte) ((value >>> 24) & 0xff);
        data[off + 1] = (byte) ((value >>> 16) & 0xff);
        data[off + 2] = (byte) ((value >>> 8) & 0xff);
        data[off + 3] = (byte) (value & 0xff);
    }

    private static String hex32(int value) {
        String s = Integer.toHexString(value);
        while (s.length() < 8) s = "0" + s;
        return s;
    }

    private static void writeText(String path, String value) {
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(value.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            log("write " + path + " failed: " + t);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void log(String msg) {
        try {
            System.err.println(TAG + " " + msg);
            System.err.flush();
        } catch (Throwable ignored) {
        }
    }
}
