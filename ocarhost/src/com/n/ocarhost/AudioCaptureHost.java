package com.n.ocarhost;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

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
            int n = rec.read(buf, got, len - got);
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

    public static void main(String[] args) {
        final int sr = args.length > 0 ? Integer.parseInt(args[0]) : 48000;
        final int mode = args.length > 1 ? Integer.parseInt(args[1]) : 0;
        AudioRecord rec = null;
        MediaCodec enc = null;
        try {
            int channel = AudioFormat.CHANNEL_IN_STEREO;
            int encFmt = AudioFormat.ENCODING_PCM_16BIT;
            int min = AudioRecord.getMinBufferSize(sr, channel, encFmt);
            int bufSize = Math.max(min * 4, 16384);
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
                log("pcm recording started state=" + rec.getRecordingState());
                byte[] buf = new byte[1408 * 4];
                long total = 0;
                long lastLog = System.currentTimeMillis();
                while (true) {
                    int n = rec.read(buf, 0, buf.length);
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
