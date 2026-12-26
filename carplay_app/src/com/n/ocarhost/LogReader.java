package com.n.ocarhost;

import java.io.File;
import java.io.RandomAccessFile;

/** Reads the tail of the root-owned runtime logs (0644) for the UI. */
public final class LogReader {
    private LogReader() {
    }

    public static String tail(File f, int maxBytes) {
        if (f == null || !f.exists() || !f.canRead()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0L, len - Math.max(1024, maxBytes));
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            int off = 0;
            while (off < buf.length) {
                int n = raf.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            String s = new String(buf, 0, off, "UTF-8");
            if (start > 0) {
                int nl = s.indexOf('\n');
                if (nl >= 0 && nl + 1 < s.length()) s = s.substring(nl + 1);
            }
            return s;
        } catch (Throwable t) {
            return "";
        }
    }

    public static String tailLines(File f, int maxLines) {
        String s = tail(f, 32 * 1024);
        if (s.isEmpty()) return "";
        String[] lines = s.split("\\r?\\n");
        int start = Math.max(0, lines.length - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            if (i > start) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    public static String collect() {
        String dir = AssetInstaller.CARPLAY_DIR;
        StringBuilder sb = new StringBuilder();
        String[] files = new String[]{
                "apk_session.state",
                "apk_session.log",
                "start.log",
                "daemon.log",
                "ocarhost.log",
                "audiocapture.log",
                "resolution_guard.log"
        };
        for (String name : files) {
            File f = new File(dir, name);
            String s = tail(f, 48 * 1024);
            if (s.isEmpty()) continue;
            sb.append("===== ").append(name).append(" =====\n");
            sb.append(s);
            if (!s.endsWith("\n")) sb.append('\n');
            sb.append('\n');
        }
        if (sb.length() == 0) return "暂无日志（可能尚未开始过连接，或日志文件不可读）。";
        return sb.toString();
    }
}
