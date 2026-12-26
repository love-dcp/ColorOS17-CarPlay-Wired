package com.n.ocarhost;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Small root-shell helper. The app has no third-party dependencies. */
public final class Shell {
    public static final class Result {
        public final int code;
        public final String output;

        Result(int code, String output) {
            this.code = code;
            this.output = output;
        }
    }

    private Shell() {
    }

    public static Result root(String command) {
        return root(command, 20000);
    }

    public static Result root(String command, long timeoutMs) {
        Process p = null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/su", "-c", command);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream in = fp.getInputStream()) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            synchronized (bos) {
                                if (bos.size() < 256 * 1024) bos.write(buf, 0, n);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
                return new Result(-2, "timeout after " + timeoutMs + "ms");
            }
            try {
                reader.join(500);
            } catch (Throwable ignored) {
            }
            String out;
            synchronized (bos) {
                out = bos.toString("UTF-8");
            }
            return new Result(p.exitValue(), out);
        } catch (Throwable t) {
            return new Result(-1, String.valueOf(t));
        } finally {
            try {
                if (p != null) p.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean isRootAvailable() {
        Result r = root("id", 15000);
        return r.code == 0 && r.output.contains("uid=0");
    }
}
