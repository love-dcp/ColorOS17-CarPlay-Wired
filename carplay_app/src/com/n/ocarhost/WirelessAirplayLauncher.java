package com.n.ocarhost;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;

/** Launches the native daemon in its standalone Wi-Fi AirPlay mode. */
public final class WirelessAirplayLauncher {
    private static final String TAG = "CarPlayWireless";
    private static final String DIR = AssetInstaller.CARPLAY_DIR;

    private WirelessAirplayLauncher() {
    }

    public static void start(Context context, WirelessIap2Session.EndpointInfo e,
                             WirelessController.Listener logger) {
        String ip = null;
        for (String s : e.ips) {
            if (s != null && s.indexOf('.') > 0 && s.indexOf(':') < 0) {
                ip = s;
                break;
            }
        }
        if (ip == null && !e.ips.isEmpty()) ip = e.ips.get(0);
        if (ip == null || ip.isEmpty() || e.port <= 0) {
            logger.onLog("无线 AirPlay 未启动：端点缺少 IPv4/端口");
            return;
        }
        final String target = ip + ":" + e.port;
        final String mac = e.peerMac == null || e.peerMac.isEmpty()
                ? "02:00:00:00:00:01" : e.peerMac;
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                // The old daemon must be stopped before replacing the binary:
                // Linux refuses to overwrite a running executable (ETXTBSY),
                // and a stale daemon would keep retrying the old endpoint.
                Shell.root("P=/data/local/tmp/carplay; "
                        + "if [ -f $P/wireless_daemon.pid ]; then "
                        + "kill $(cat $P/wireless_daemon.pid) 2>/dev/null; fi; "
                        + "sleep 0.3", 5000);
                try {
                    AssetInstaller.install(app);
                } catch (Throwable t) {
                    logger.onLog("无线 AirPlay 资源释放失败: " + t);
                    return;
                }
                String cmd = "P=/data/local/tmp/carplay; "
                        + "iw dev wlan0 set power_save off 2>/dev/null; "
                        + "cmd wifi set-scan-always-available disabled "
                        + "2>/dev/null; "
                        + "settings put global ble_scan_always_enabled 0 "
                        + "2>/dev/null; "
                        + "if [ -f $P/wireless_daemon.pid ]; then "
                        + "kill $(cat $P/wireless_daemon.pid) 2>/dev/null; sleep 0.2; fi; "
                        + "nohup $P/carplay_usb_daemon --wireless-airplay " + target
                        + " --wireless-iface wlan0 --wireless-bt-mac " + mac
                        + " > $P/wireless_daemon.out 2>&1 & echo $! > $P/wireless_daemon.pid";
                Shell.Result r = Shell.root(cmd, 15000);
                logger.onLog("无线 AirPlay 启动 rc=" + r.code + " target=" + target
                        + (r.output == null || r.output.trim().isEmpty()
                        ? "" : " " + r.output.trim()));
                try {
                    Thread.sleep(1800);
                } catch (InterruptedException ignored) {
                }
                String tail = tail(new File(DIR, "wireless_daemon.out"), 6);
                if (!tail.isEmpty()) logger.onLog("AIRPLAY " + tail.replace("\n", " | "));
            }
        }, "wireless-airplay-launch").start();
    }

    public static void stop() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                Shell.root("P=/data/local/tmp/carplay; "
                        + "if [ -f $P/wireless_daemon.pid ]; then "
                        + "kill $(cat $P/wireless_daemon.pid) 2>/dev/null; "
                        + "rm -f $P/wireless_daemon.pid; fi; "
                        + "iw dev wlan0 set power_save on 2>/dev/null; "
                        + "cmd wifi set-scan-always-available enabled "
                        + "2>/dev/null; "
                        + "settings put global ble_scan_always_enabled "
                        + "1 2>/dev/null", 8000);
            }
        }, "wireless-airplay-stop").start();
    }

    private static String tail(File f, int lines) {
        if (!f.exists() || !f.canRead()) return "";
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 8192)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            String s = new String(buf, 0, off, "UTF-8").trim();
            String[] arr = s.split("\n");
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, arr.length - lines);
            for (int i = start; i < arr.length; i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(arr[i]);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
