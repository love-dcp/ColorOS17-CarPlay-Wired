package com.n.ocarhost;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Copies the bundled daemon/scripts from APK assets to /data/local/tmp/carplay. */
public final class AssetInstaller {
    public static final String CARPLAY_DIR = "/data/local/tmp/carplay";

    public static final String[] ASSETS = new String[]{
            "carplay_usb_daemon",
            "libcardeck_protocol.so",
            "ocarhost.dex",
            "start_carplay_wired.sh",
            "restore_oppo_usb.sh",
            "restore_phone_resolution.sh",
            "apk_session.sh",
            "run_shell_helper.sh"
    };

    private AssetInstaller() {
    }

    public static void install(Context ctx) throws IOException {
        File boot = new File(ctx.getFilesDir(), "bootstrap");
        if (!boot.exists() && !boot.mkdirs()) {
            throw new IOException("cannot create " + boot);
        }
        for (String name : ASSETS) {
            File dst = new File(boot, name);
            try (InputStream in = ctx.getAssets().open(name);
                 FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }

        StringBuilder cmd = new StringBuilder();
        cmd.append("mkdir -p ").append(CARPLAY_DIR).append("; ");
        cmd.append("chmod 777 ").append(CARPLAY_DIR).append("; ");
        for (String name : ASSETS) {
            String src = new File(boot, name).getAbsolutePath();
            cmd.append("cp '").append(src).append("' '")
                    .append(CARPLAY_DIR).append("/").append(name).append("'\u003b ");
        }
        cmd.append("chmod 755 ").append(CARPLAY_DIR)
                .append("/carplay_usb_daemon ").append(CARPLAY_DIR)
                .append("/libcardeck_protocol.so ").append(CARPLAY_DIR)
                .append("/start_carplay_wired.sh ").append(CARPLAY_DIR)
                .append("/restore_oppo_usb.sh ").append(CARPLAY_DIR)
                .append("/restore_phone_resolution.sh ").append(CARPLAY_DIR)
                .append("/apk_session.sh ").append(CARPLAY_DIR)
                .append("/run_shell_helper.sh; ");
        cmd.append("chmod 644 ").append(CARPLAY_DIR).append("/ocarhost.dex; ");
        cmd.append("chmod 644 ").append(CARPLAY_DIR).append("/*.log 2>/dev/null; ");
        cmd.append("chmod 644 ").append(CARPLAY_DIR).append("/*.state 2>/dev/null; ");
        cmd.append("sync");
        Shell.Result r = Shell.root(cmd.toString(), 30000);
        if (r.code != 0) {
            throw new IOException("root copy failed: " + r.output);
        }
    }
}
