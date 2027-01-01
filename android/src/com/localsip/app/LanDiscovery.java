package com.localsip.app;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * LAN auto-discovery over UDP broadcast (port 5062).
 *
 * Phones running this app answer probes with their extension and SIP port,
 * so two phones on the same Wi-Fi can find and call each other directly
 * with no server. The LocalSIP server answers too, so the app can fill in
 * the server address automatically.
 *
 * Probe:  LOCALSIP_DISCOVER 1 <deviceId>
 * Phone:  LOCALSIP_HERE 1 <deviceId> <ext> <sipPort> <device name>
 * Server: LOCALSIP_SERVER 1 <sipPort> <httpPort>
 */
final class LanDiscovery {
    static final int DISCOVERY_PORT = 5062;

    static final class Device {
        final String id;
        final String ext;
        final String ip;
        final int sipPort;
        final String name;

        Device(String id, String ext, String ip, int sipPort, String name) {
            this.id = id;
            this.ext = ext;
            this.ip = ip;
            this.sipPort = sipPort;
            this.name = name;
        }
    }

    interface Callback {
        void onDevice(Device device);
        void onServer(String ip, int sipPort);
        void onScanDone(int deviceCount, int serverCount);
        void onLog(String line);
    }

    private final Context context;
    private final String deviceId;
    private volatile String ext = "1001";
    private volatile int sipPort = 5060;
    private volatile boolean listening;
    private DatagramSocket listenSocket;
    private WifiManager.MulticastLock multicastLock;

    LanDiscovery(Context context, String deviceId) {
        this.context = context.getApplicationContext();
        this.deviceId = deviceId;
    }

    void setIdentity(String ext, int sipPort) {
        if (ext != null && !ext.isEmpty()) this.ext = ext;
        if (sipPort > 0) this.sipPort = sipPort;
    }

    /** Answer discovery probes so other phones can find this one. */
    synchronized void startListening() {
        if (listening) return;
        listening = true;
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("localsip-discovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}
        Thread t = new Thread(() -> {
            try {
                listenSocket = new DatagramSocket(null);
                listenSocket.setReuseAddress(true);
                listenSocket.setBroadcast(true);
                listenSocket.bind(new java.net.InetSocketAddress(DISCOVERY_PORT));
            } catch (Exception e) {
                listening = false;
                return;
            }
            byte[] buf = new byte[1024];
            while (listening) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    listenSocket.receive(packet);
                } catch (Exception e) {
                    break;
                }
                String text = new String(packet.getData(), 0, packet.getLength(),
                        StandardCharsets.UTF_8).trim();
                if (!text.startsWith("LOCALSIP_DISCOVER")) continue;
                String[] parts = text.split(" ");
                if (parts.length >= 3 && parts[2].equals(deviceId)) continue; // own probe
                String reply = "LOCALSIP_HERE 1 " + deviceId + " " + ext + " "
                        + sipPort + " " + Build.MODEL;
                try {
                    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                    listenSocket.send(new DatagramPacket(bytes, bytes.length,
                            packet.getAddress(), packet.getPort()));
                } catch (Exception ignored) {}
            }
        }, "lan-discovery-listen");
        t.setDaemon(true);
        t.start();
    }

    /** Broadcast a probe and collect replies for ~2.5 seconds. */
    void scan(Callback callback) {
        new Thread(() -> {
            int devices = 0;
            int servers = 0;
            Set<String> seen = new HashSet<>();
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket(null);
                socket.setBroadcast(true);
                String lanIp = bestLanIp();
                if (lanIp != null) {
                    try {
                        socket.bind(new java.net.InetSocketAddress(
                                InetAddress.getByName(lanIp), 0));
                    } catch (Exception ignored) {}
                }
                socket.setSoTimeout(400);
                byte[] probe = ("LOCALSIP_DISCOVER 1 " + deviceId)
                        .getBytes(StandardCharsets.UTF_8);
                // global broadcast + each interface's subnet broadcast
                Set<String> targets = new HashSet<>();
                targets.add("255.255.255.255");
                try {
                    for (NetworkInterface ni : Collections.list(
                            NetworkInterface.getNetworkInterfaces())) {
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        String iname = ni.getName().toLowerCase(java.util.Locale.US);
                        if (iname.startsWith("tun") || iname.startsWith("ppp")
                                || iname.startsWith("rmnet")
                                || iname.startsWith("ccmni")) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            InetAddress b = ia.getBroadcast();
                            if (b != null) targets.add(b.getHostAddress());
                        }
                    }
                } catch (Exception ignored) {}
                for (String target : targets) {
                    try {
                        socket.send(new DatagramPacket(probe, probe.length,
                                InetAddress.getByName(target), DISCOVERY_PORT));
                    } catch (Exception ignored) {}
                }
                long deadline = System.currentTimeMillis() + 2500;
                byte[] buf = new byte[1024];
                while (System.currentTimeMillis() < deadline) {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(packet);
                    } catch (Exception e) {
                        continue; // timeout tick
                    }
                    String text = new String(packet.getData(), 0, packet.getLength(),
                            StandardCharsets.UTF_8).trim();
                    String ip = packet.getAddress().getHostAddress();
                    String[] parts = text.split(" ", 6);
                    if (parts.length >= 5 && parts[0].equals("LOCALSIP_HERE")) {
                        String id = parts[2];
                        if (id.equals(deviceId) || !seen.add("dev:" + id)) continue;
                        int port;
                        try { port = Integer.parseInt(parts[4]); }
                        catch (Exception e) { port = 5060; }
                        String name = parts.length >= 6 ? parts[5] : "手机";
                        devices++;
                        callback.onDevice(new Device(id, parts[3], ip, port, name));
                    } else if (parts.length >= 3 && parts[0].equals("LOCALSIP_SERVER")) {
                        if (!seen.add("srv:" + ip)) continue;
                        int port;
                        try { port = Integer.parseInt(parts[2]); }
                        catch (Exception e) { port = 5060; }
                        servers++;
                        callback.onServer(ip, port);
                    }
                }
            } catch (Exception e) {
                callback.onLog("扫描失败: " + e.getMessage());
            } finally {
                if (socket != null) socket.close();
            }
            callback.onScanDone(devices, servers);
        }, "lan-discovery-scan").start();
    }

    /** Hotspot gateway address (ap/swlan interface), or null. */
    static String hotspotIp() {
        String fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(java.util.Locale.US);
                if (!name.startsWith("ap") && !name.startsWith("swlan")) {
                    continue;
                }
                for (java.net.InetAddress a : Collections.list(
                        ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip == null || ip.indexOf(':') >= 0) continue;
                    if (ip.endsWith(".1")) return ip;
                    fallback = ip;
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    /** Wi-Fi/Ethernet LAN address, ignoring VPN tunnels and mobile data. */
    static String bestLanIp() {
        String best = null;
        int bestScore = -1;
        try {
            for (NetworkInterface ni : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(java.util.Locale.US);
                if (name.startsWith("tun") || name.startsWith("ppp")
                        || name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("ipsec") || name.startsWith("wg")) {
                    continue;
                }
                int score = (name.startsWith("wlan") || name.startsWith("ap")
                        || name.startsWith("swlan") || name.startsWith("eth")
                        || name.startsWith("en")) ? 100 : 0;
                for (java.net.InetAddress a : Collections.list(ni.getInetAddresses())) {
                    String ip = a.getHostAddress();
                    if (ip == null || ip.indexOf(':') >= 0
                            || ip.startsWith("169.254.")) continue;
                    int s2 = score + (ip.startsWith("192.168.") ? 50
                            : ip.startsWith("10.") ? 40
                            : ip.startsWith("172.") ? 30 : 0);
                    if (s2 > bestScore) {
                        bestScore = s2;
                        best = ip;
                    }
                }
            }
        } catch (Exception ignored) {}
        return best;
    }
}
