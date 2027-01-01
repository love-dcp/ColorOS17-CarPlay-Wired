package com.n.ocarhost;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Per-vehicle wireless profile: BT MAC + Wi-Fi SSID/channel + AirPlay endpoint. */
public final class WirelessVehicleProfile {
    public String btMac = "";
    public String ssid = "";
    public String passphrase = "";
    public String host = "";
    public String ident = "";
    public String peerMac = "";
    public int port = 0;
    public int channel = 0;
    public int security = 0;

    private static String cleanMac(String mac) {
        if (mac == null) return "unknown";
        return mac.replace(':', '_').replace(' ', '_');
    }

    private static File fileFor(Context ctx, String mac) {
        return new File(ctx.getFilesDir(), "wireless_vehicle_" + cleanMac(mac) + ".json");
    }

    public static WirelessVehicleProfile load(Context ctx, String mac) {
        if (mac == null || mac.isEmpty()) return null;
        File f = fileFor(ctx, mac);
        if (!f.exists()) return null;
        WirelessVehicleProfile p = new WirelessVehicleProfile();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) Math.min(f.length(), 8192)];
            int n = in.read(b);
            if (n <= 0) return null;
            String s = new String(b, 0, n, StandardCharsets.UTF_8);
            for (String line : s.split("\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq);
                String v = line.substring(eq + 1).trim();
                switch (k) {
                    case "btmac": p.btMac = v; break;
                    case "ssid": p.ssid = v; break;
                    case "passphrase": p.passphrase = v; break;
                    case "host": p.host = v; break;
                    case "ident": p.ident = v; break;
                    case "peer": p.peerMac = v; break;
                    case "port": try { p.port = Integer.parseInt(v); } catch (Throwable ignored) {} break;
                    case "channel": try { p.channel = Integer.parseInt(v); } catch (Throwable ignored) {} break;
                    case "security": try { p.security = Integer.parseInt(v); } catch (Throwable ignored) {} break;
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        if (p.btMac.isEmpty()) p.btMac = mac;
        return (p.host.isEmpty() || p.port <= 0) ? null : p;
    }

    public static void save(Context ctx, WirelessVehicleProfile p) {
        if (p == null || p.btMac == null || p.btMac.isEmpty()) return;
        File f = fileFor(ctx, p.btMac);
        String s = "btmac=" + p.btMac + "\n"
                + "ssid=" + p.ssid + "\n"
                + "passphrase=" + p.passphrase + "\n"
                + "host=" + p.host + "\n"
                + "ident=" + p.ident + "\n"
                + "peer=" + p.peerMac + "\n"
                + "port=" + p.port + "\n"
                + "channel=" + p.channel + "\n"
                + "security=" + p.security + "\n";
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public WirelessIap2Session.EndpointInfo endpoint() {
        WirelessIap2Session.EndpointInfo e = new WirelessIap2Session.EndpointInfo();
        e.port = port;
        e.ident = ident;
        e.ips.add(host);
        e.ssid = ssid;
        e.passphrase = passphrase;
        e.channel = channel;
        e.security = security;
        e.peerMac = peerMac;
        return e;
    }
}
