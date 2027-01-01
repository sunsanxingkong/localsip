package com.localsip.app;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Discovers every device on the LAN, including ones without this app and
 * without a browser open: subnet sweep (reachability + common TCP ports),
 * ARP table, reverse hostname, and mDNS/Bonjour service browsing.
 */
final class LanDeviceScanner {
    static final class Found {
        String ip;
        String hostname = "";
        String mac = "";
        String services = "";
        final List<Integer> openPorts = new ArrayList<>();

        String label() {
            StringBuilder sb = new StringBuilder();
            sb.append(ip);
            if (!hostname.isEmpty() && !hostname.equals(ip)) {
                sb.append(" ").append(hostname);
            }
            String type = guessType();
            if (!type.isEmpty()) sb.append(" · ").append(type);
            if (!openPorts.isEmpty()) sb.append(" · 端口 ").append(openPorts);
            if (!services.isEmpty()) sb.append(" · ").append(services);
            return sb.toString();
        }

        String guessType() {
            if (openPorts.contains(5060)) return "SIP设备/话机";
            if (openPorts.contains(554)) return "摄像头";
            if (openPorts.contains(62078)) return "iPhone/iPad";
            if (openPorts.contains(5555)) return "安卓(ADB开)";
            if (openPorts.contains(7000) || services.contains("AirPlay")) {
                return "电视/投屏";
            }
            if (services.contains("Chromecast")) return "Chromecast";
            if (services.contains("打印机")) return "打印机";
            if (openPorts.contains(80) || openPorts.contains(443)
                    || openPorts.contains(8080)) return "有网页服务";
            return "";
        }
    }

    interface Callback {
        void onFound(Found device);
        void onDone(int count);
        void onLog(String line);
    }

    private static final int[] PORTS =
            {80, 443, 554, 5060, 5555, 7000, 8000, 8080, 62078};
    private static final String[][] MDNS_TYPES = {
            {"_http._tcp", "网页"},
            {"_airplay._tcp", "AirPlay"},
            {"_googlecast._tcp", "Chromecast"},
            {"_ipp._tcp", "打印机"},
            {"_smb._tcp", "文件共享"},
            {"_ssh._tcp", "SSH"},
            {"_sip._udp", "SIP"},
            {"_raop._tcp", "AirPlay音频"},
    };

    private final Context context;
    private final List<NsdManager.DiscoveryListener> listeners =
            new ArrayList<>();

    LanDeviceScanner(Context context) {
        this.context = context.getApplicationContext();
    }

    void scan(Callback callback) {
        new Thread(() -> doScan(callback), "lan-device-scan").start();
    }

    private void doScan(Callback callback) {
        String myIp = LanDiscovery.bestLanIp();
        if (myIp == null || !myIp.contains(".")) {
            callback.onLog("没拿到局域网 IP，确认连了 WiFi");
            callback.onDone(0);
            return;
        }
        String prefix = myIp.substring(0, myIp.lastIndexOf('.') + 1);
        callback.onLog("扫描网段 " + prefix + "0/24 …");
        ConcurrentHashMap<String, Found> found = new ConcurrentHashMap<>();
        startMdns(found, callback);

        ExecutorService pool = Executors.newFixedThreadPool(48);
        AtomicInteger alive = new AtomicInteger();
        for (int i = 1; i <= 254; i++) {
            String ip = prefix + i;
            if (ip.equals(myIp)) continue;
            pool.submit(() -> {
                try {
                    InetAddress addr = InetAddress.getByName(ip);
                    boolean reachable = false;
                    try {
                        reachable = addr.isReachable(350);
                    } catch (Exception ignored) {}
                    List<Integer> open = new ArrayList<>();
                    for (int port : PORTS) {
                        try (Socket socket = new Socket()) {
                            socket.connect(new InetSocketAddress(ip, port), 220);
                            open.add(port);
                            reachable = true;
                        } catch (Exception ignored) {}
                    }
                    if (!reachable) return;
                    Found device = found.computeIfAbsent(ip, k -> {
                        Found f = new Found();
                        f.ip = k;
                        return f;
                    });
                    synchronized (device) {
                        for (int port : open) {
                            if (!device.openPorts.contains(port)) {
                                device.openPorts.add(port);
                            }
                        }
                        Collections.sort(device.openPorts);
                    }
                    try {
                        String host = addr.getCanonicalHostName();
                        if (host != null && !host.equals(ip)) {
                            device.hostname = host;
                        }
                    } catch (Exception ignored) {}
                    alive.incrementAndGet();
                    callback.onFound(device);
                } catch (Exception ignored) {}
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        readArp(found, callback);
        // give mDNS a little more time, then stop listeners
        try {
            Thread.sleep(1500);
        } catch (InterruptedException ignored) {}
        stopMdns();
        callback.onDone(found.size());
    }

    private void readArp(ConcurrentHashMap<String, Found> found,
                         Callback callback) {
        try (BufferedReader reader =
                     new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line;
            reader.readLine(); // header
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 4) continue;
                String ip = parts[0];
                String mac = parts[3];
                if (mac.equals("00:00:00:00:00:00")) continue;
                Found device = found.computeIfAbsent(ip, k -> {
                    Found f = new Found();
                    f.ip = k;
                    return f;
                });
                if (device.mac.isEmpty()) {
                    device.mac = mac;
                    callback.onFound(device);
                }
            }
        } catch (Exception ignored) {
            // Android 10+ may block ARP table access
        }
    }

    private void startMdns(ConcurrentHashMap<String, Found> found,
                           Callback callback) {
        try {
            NsdManager nsd = (NsdManager) context.getSystemService(
                    Context.NSD_SERVICE);
            if (nsd == null) return;
            for (String[] type : MDNS_TYPES) {
                NsdManager.DiscoveryListener listener =
                        new NsdManager.DiscoveryListener() {
                            @Override
                            public void onServiceFound(NsdServiceInfo info) {
                                try {
                                    nsd.resolveService(info,
                                            new NsdManager.ResolveListener() {
                                                @Override
                                                public void onServiceResolved(
                                                        NsdServiceInfo resolved) {
                                                    if (resolved.getHost() == null) {
                                                        return;
                                                    }
                                                    String ip = resolved.getHost()
                                                            .getHostAddress();
                                                    Found device = found
                                                            .computeIfAbsent(ip,
                                                                    k -> {
                                                                        Found f =
                                                                                new Found();
                                                                        f.ip = k;
                                                                        return f;
                                                                    });
                                                    synchronized (device) {
                                                        if (!device.services
                                                                .contains(type[1])) {
                                                            device.services +=
                                                                    (device.services
                                                                            .isEmpty()
                                                                            ? ""
                                                                            : ",")
                                                                            + type[1];
                                                        }
                                                        if (device.hostname
                                                                .isEmpty()) {
                                                            device.hostname =
                                                                    resolved
                                                                            .getServiceName();
                                                        }
                                                    }
                                                    callback.onFound(device);
                                                }

                                                @Override
                                                public void onResolveFailed(
                                                        NsdServiceInfo info,
                                                        int errorCode) {}
                                            });
                                } catch (Exception ignored) {}
                            }

                            @Override
                            public void onServiceLost(NsdServiceInfo info) {}

                            @Override
                            public void onDiscoveryStarted(String serviceType) {}

                            @Override
                            public void onDiscoveryStopped(String serviceType) {}

                            @Override
                            public void onStartDiscoveryFailed(
                                    String serviceType, int errorCode) {}

                            @Override
                            public void onStopDiscoveryFailed(
                                    String serviceType, int errorCode) {}
                        };
                listeners.add(listener);
                try {
                    nsd.discoverServices(type[0],
                            NsdManager.PROTOCOL_DNS_SD, listener);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private void stopMdns() {
        try {
            NsdManager nsd = (NsdManager) context.getSystemService(
                    Context.NSD_SERVICE);
            if (nsd == null) return;
            for (NsdManager.DiscoveryListener listener : listeners) {
                try {
                    nsd.stopServiceDiscovery(listener);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        listeners.clear();
    }
}
