package com.n.ocarhost;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Root app_process audio capture helper.
 * Captures phone media/navigation playback through REMOTE_SUBMIX (source 8)
 * as 16-bit stereo PCM at the requested sample rate.
 * mode 0: raw PCM16LE to stdout (AirPlay type 100).
 * mode 1: AAC-LC frames, each prefixed with a 4-byte big-endian length, to
 *         stdout (AirPlay type 102).
 * Diagnostics go to stderr only.
 */
public final class AudioCaptureHost {
    private static final String TAG = "AUDIOCAP";
    private static final String CAST_SOURCE_CONF =
            "/data/local/tmp/carplay/cast_source.conf";
    private static final String CARWITH_AUDIO_PORT_FILE =
            "/data/local/tmp/carplay/carwith_audio.port";

    private static void log(String s) {
        try {
            System.err.println(TAG + " " + s);
            System.err.flush();
        } catch (Throwable ignored) {
        }
    }

    private static AudioRecord openRecord(int sr, int bufSize) {
        int channel = AudioFormat.CHANNEL_IN_STEREO;
        int enc = AudioFormat.ENCODING_PCM_16BIT;
        try {
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(enc)
                    .setSampleRate(sr)
                    .setChannelMask(channel)
                    .build();
            AudioRecord r = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .build();
            log("builder state=" + r.getState());
            return r;
        } catch (Throwable t) {
            log("builder failed: " + t);
            try {
                AudioRecord r = new AudioRecord(
                        MediaRecorder.AudioSource.REMOTE_SUBMIX,
                        sr, channel, enc, bufSize);
                log("legacy state=" + r.getState());
                return r;
            } catch (Throwable t2) {
                log("legacy failed: " + t2);
                return null;
            }
        }
    }

    private static boolean readFully(AudioRecord rec, byte[] buf, int len) {
        int got = 0;
        while (got < len) {
            int n = rec.read(buf, got, len - got,
                    AudioRecord.READ_BLOCKING);
            if (n <= 0) return false;
            got += n;
        }
        return true;
    }

    private static void writeBe32(OutputStream out, int v) throws Exception {
        out.write((v >>> 24) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static String runShellCapture(String cmd) {
        String out = "";
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            br.close();
            try {
                p.waitFor();
            } catch (Throwable ignored) {
            }
            out = sb.toString();
        } catch (Throwable t) {
            log("shell capture failed: " + t);
        }
        return out;
    }

    private static boolean isRemoteSubmixActive() {
        try {
            Class<?> as = Class.forName("android.media.AudioSystem");
            int mask = ((Integer) as.getMethod("getDevicesForStream", int.class)
                    .invoke(null, 3)).intValue();
            return (mask & 0x8000) != 0;
        } catch (Throwable t) {
            // fall back to dumpsys audio
        }
        try {
            String out = runShellCapture(
                    "dumpsys audio | grep -A 8 \"^- STREAM_MUSIC:\"");
            for (String line : out.split("\n")) {
                if (line.trim().startsWith("Devices:")
                        && line.contains("remote_submix")) {
                    return true;
                }
            }
        } catch (Throwable t) {
            log("remote_submix detect failed: " + t);
        }
        return false;
    }

    private static void boostRemoteSubmixVolumeAsync() {
        try {
            Thread th = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        long[] delays = {350, 2000};
                        Pattern p = Pattern.compile(
                                "volume is (\\d+) in range \\[0\\.\\.(\\d+)\\]");
                        for (int i = 0; i < delays.length; i++) {
                            int attempt = i + 1;
                            try {
                                Thread.sleep(delays[i]);
                            } catch (InterruptedException ie) {
                                return;
                            }
                            if (!isRemoteSubmixActive()) {
                                log("remote_submix not active yet (attempt "
                                        + attempt + ")");
                                continue;
                            }
                            String out = runShellCapture(
                                    "cmd media_session volume --stream 3 --get");
                            Matcher m = p.matcher(out);
                            if (m.find()) {
                                int cur = Integer.parseInt(m.group(1));
                                int max = Integer.parseInt(m.group(2));
                                if (cur < max && max > 0) {
                                    runShellCapture("cmd media_session volume --stream 3 --set " + max);
                                    log("remote_submix volume boosted: "
                                            + cur + " -> " + max);
                                } else {
                                    log("remote_submix volume already max: "
                                            + cur + "/" + max);
                                }
                            }
                            return;
                        }
                    } catch (Throwable t) {
                        log("volume boost failed: " + t);
                    }
                }
            }, "audiocap-vol");
            th.setDaemon(true);
            th.start();
        } catch (Throwable t) {
            log("volume boost start failed: " + t);
        }
    }

    private static String readSmallText(String path) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(path);
            byte[] buf = new byte[4096];
            int n = fis.read(buf);
            if (n <= 0) return "";
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean isCarWithSource() {
        String text = readSmallText(CAST_SOURCE_CONF);
        if (text == null) return false;
        for (String line : text.split("\\r?\\n")) {
            if ("source=carwith".equalsIgnoreCase(line.trim())) {
                return true;
            }
        }
        return false;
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

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void resample48To(byte[] src, int inFrames, byte[] dst,
                                     int outFrames, int targetSr) {
        double step = 48000.0 / targetSr;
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
            int off0 = idx0 * 4;
            int off1 = idx1 * 4;
            int l0 = (short) ((src[off0] & 0xff)
                    | ((src[off0 + 1] & 0xff) << 8));
            int l1 = (short) ((src[off1] & 0xff)
                    | ((src[off1 + 1] & 0xff) << 8));
            int r0 = (short) ((src[off0 + 2] & 0xff)
                    | ((src[off0 + 3] & 0xff) << 8));
            int r1 = (short) ((src[off1 + 2] & 0xff)
                    | ((src[off1 + 3] & 0xff) << 8));
            int l = clamp16((int) Math.round(l0 + (l1 - l0) * frac));
            int r = clamp16((int) Math.round(r0 + (r1 - r0) * frac));
            int o = i * 4;
            dst[o] = (byte) l;
            dst[o + 1] = (byte) (l >> 8);
            dst[o + 2] = (byte) r;
            dst[o + 3] = (byte) (r >> 8);
        }
    }

    private static final class CarWithAudioReader {
        private Socket sock;
        private InputStream in;
        private byte[] scratch = new byte[0];
        private long lastFailLogMs = 0L;

        private int readPort() {
            String text = readSmallText(CARWITH_AUDIO_PORT_FILE);
            if (text == null) return -1;
            try {
                int port = Integer.parseInt(text.trim());
                if (port > 0 && port <= 65535) return port;
            } catch (Throwable ignored) {
            }
            return -1;
        }

        private boolean ensureConnected() {
            if (in != null) return true;
            int port = readPort();
            if (port <= 0) return false;
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), port), 300);
                s.setTcpNoDelay(true);
                sock = s;
                in = s.getInputStream();
                log("carwith audio connected port=" + port);
                return true;
            } catch (Throwable t) {
                if (s != null) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastFailLogMs >= 5000L) {
                    lastFailLogMs = now;
                    log("carwith audio connect failed port=" + port
                            + ": " + t);
                }
                return false;
            }
        }

        private void closeClient() {
            InputStream oldIn = in;
            Socket oldSock = sock;
            in = null;
            sock = null;
            if (oldIn != null) {
                try {
                    oldIn.close();
                } catch (Throwable ignored) {
                }
            }
            if (oldSock != null) {
                try {
                    oldSock.close();
                } catch (Throwable ignored) {
                }
            }
            log("carwith audio disconnected");
        }

        private void read48(byte[] dst, int len) {
            int off = 0;
            while (off < len) {
                if (!ensureConnected()) {
                    int chunk = Math.min(len - off, 1920);
                    long delayNs = (long) chunk * 10000000L / 1920L;
                    sleepNanos(delayNs);
                    Arrays.fill(dst, off, off + chunk, (byte) 0);
                    off += chunk;
                    continue;
                }
                try {
                    int n = in.read(dst, off, len - off);
                    if (n < 0) {
                        closeClient();
                        continue;
                    }
                    if (n == 0) {
                        sleepMs(1);
                        continue;
                    }
                    off += n;
                } catch (Throwable t) {
                    closeClient();
                }
            }
        }

        void readPcm(byte[] dst, int len, int targetSr) {
            if (len <= 0) return;
            if (targetSr == 48000) {
                read48(dst, len);
                return;
            }
            int outFrames = len / 4;
            if (outFrames <= 0) {
                read48(dst, len);
                return;
            }
            int inFrames = (int) Math.max(1L,
                    Math.round((double) outFrames * 48000.0 / targetSr));
            int inBytes = inFrames * 4;
            if (scratch.length < inBytes) {
                scratch = new byte[inBytes];
            }
            read48(scratch, inBytes);
            resample48To(scratch, inFrames, dst, outFrames, targetSr);
        }
    }

    private static void runCarWith(int sr, int mode) {
        MediaCodec enc = null;
        try {
            CarWithAudioReader reader = new CarWithAudioReader();
            OutputStream out = new FileOutputStream(FileDescriptor.out);
            log("carwith source sr=" + sr + " mode=" + mode);
            if (mode == 0) {
                byte[] buf = new byte[1408 * 2];
                long total = 0;
                long lastLog = System.currentTimeMillis();
                while (true) {
                    reader.readPcm(buf, buf.length, sr);
                    out.write(buf, 0, buf.length);
                    out.flush();
                    total += buf.length;
                    long now = System.currentTimeMillis();
                    if (now - lastLog >= 5000) {
                        lastLog = now;
                        log("carwith pcm streamed total=" + total + " bytes");
                    }
                }
            } else {
                MediaFormat fmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, sr, 2);
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                enc = MediaCodec.createEncoderByType(
                        MediaFormat.MIMETYPE_AUDIO_AAC);
                enc.configure(fmt, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                byte[] pcm = new byte[4096];
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long ptsUs = 0;
                long frames = 0;
                long lastLog = System.currentTimeMillis();
                while (true) {
                    reader.readPcm(pcm, pcm.length, sr);
                    int inIdx = enc.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = enc.getInputBuffer(inIdx);
                        if (ib != null) {
                            ib.clear();
                            ib.put(pcm);
                            enc.queueInputBuffer(inIdx, 0, pcm.length,
                                    ptsUs, 0);
                        }
                    }
                    ptsUs += 1024L * 1000000L / sr;
                    for (;;) {
                        int oi = enc.dequeueOutputBuffer(info, 0);
                        if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            log("carwith aac output format "
                                    + enc.getOutputFormat());
                            continue;
                        }
                        if (oi == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                            continue;
                        }
                        if (oi < 0) continue;
                        try {
                            ByteBuffer ob = enc.getOutputBuffer(oi);
                            boolean cfg = (info.flags
                                    & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            if (ob != null && info.size > 0 && !cfg) {
                                byte[] frame = new byte[info.size];
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                ob.get(frame);
                                writeBe32(out, frame.length);
                                out.write(frame);
                                out.flush();
                                frames++;
                            }
                        } finally {
                            enc.releaseOutputBuffer(oi, false);
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastLog >= 5000) {
                        lastLog = now;
                        log("carwith aac frames=" + frames);
                    }
                }
            }
        } catch (Throwable t) {
            log("FAIL " + t);
            t.printStackTrace(System.err);
            if (enc != null) {
                try {
                    enc.stop();
                    enc.release();
                } catch (Throwable ignored) {
                }
            }
            System.exit(1);
        }
        System.exit(0);
    }

    public static void main(String[] args) {
        try {
            android.os.Process.setThreadPriority(-10);
        } catch (Throwable ignored) {
        }
        final int sr = args.length > 0 ? Integer.parseInt(args[0]) : 48000;
        final int mode = args.length > 1 ? Integer.parseInt(args[1]) : 0;
        if (isCarWithSource()) {
            runCarWith(sr, mode);
            return;
        }
        AudioRecord rec = null;
        MediaCodec enc = null;
        try {
            int channel = AudioFormat.CHANNEL_IN_STEREO;
            int encFmt = AudioFormat.ENCODING_PCM_16BIT;
            int min = AudioRecord.getMinBufferSize(sr, channel, encFmt);
            // Small capture buffer (one min period + small reserve) and explicit
            // READ_BLOCKING: keeps the audio capture block close to one RTP
            // packet interval instead of accumulating 4x minBufferSize.
            int bufSize = Math.max(min, 4096);
            log("start sr=" + sr + " mode=" + mode + " minBuf=" + min
                    + " buf=" + bufSize);
            rec = openRecord(sr, bufSize);
            if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord not initialized: "
                        + (rec == null ? "null" : rec.getState()));
            }
            OutputStream out = new FileOutputStream(FileDescriptor.out);
            if (mode == 0) {
                rec.startRecording();
                boostRemoteSubmixVolumeAsync();
                log("pcm recording started state=" + rec.getRecordingState());
                byte[] buf = new byte[1408 * 2];
                long total = 0;
                long lastLog = System.currentTimeMillis();
                while (true) {
                    int n = rec.read(buf, 0, buf.length,
                            AudioRecord.READ_BLOCKING);
                    if (n <= 0) {
                        log("read returned " + n);
                        break;
                    }
                    out.write(buf, 0, n);
                    out.flush();
                    total += n;
                    long now = System.currentTimeMillis();
                    if (now - lastLog >= 5000) {
                        lastLog = now;
                        log("pcm streamed total=" + total + " bytes");
                    }
                }
            } else {
                MediaFormat fmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, sr, 2);
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                enc = MediaCodec.createEncoderByType(
                        MediaFormat.MIMETYPE_AUDIO_AAC);
                enc.configure(fmt, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                rec.startRecording();
                boostRemoteSubmixVolumeAsync();
                log("aac recording started state=" + rec.getRecordingState());
                byte[] pcm = new byte[4096]; // 1024 stereo s16 samples
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long ptsUs = 0;
                long frames = 0;
                long lastLog = System.currentTimeMillis();
                while (true) {
                    if (!readFully(rec, pcm, pcm.length)) break;
                    int inIdx = enc.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = enc.getInputBuffer(inIdx);
                        if (ib != null) {
                            ib.clear();
                            ib.put(pcm);
                            enc.queueInputBuffer(inIdx, 0, pcm.length, ptsUs, 0);
                        }
                    }
                    ptsUs += 1024L * 1000000L / sr;
                    for (;;) {
                        int oi = enc.dequeueOutputBuffer(info, 0);
                        if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            log("aac output format " + enc.getOutputFormat());
                            continue;
                        }
                        if (oi == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                            continue;
                        }
                        if (oi < 0) continue;
                        try {
                            ByteBuffer ob = enc.getOutputBuffer(oi);
                            boolean cfg = (info.flags
                                    & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            if (ob != null && info.size > 0 && !cfg) {
                                byte[] frame = new byte[info.size];
                                ob.position(info.offset);
                                ob.limit(info.offset + info.size);
                                ob.get(frame);
                                writeBe32(out, frame.length);
                                out.write(frame);
                                out.flush();
                                frames++;
                            }
                        } finally {
                            enc.releaseOutputBuffer(oi, false);
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastLog >= 5000) {
                        lastLog = now;
                        log("aac frames=" + frames);
                    }
                }
            }
            try {
                rec.stop();
                rec.release();
            } catch (Throwable ignored) {
            }
            if (enc != null) {
                try {
                    enc.stop();
                    enc.release();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log("FAIL " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
        System.exit(0);
    }
}
